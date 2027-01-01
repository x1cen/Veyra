use crate::config::TunnelConfig;
use crate::dns::wire::DnsName;
use crate::metrics::{TunnelMetrics, TunnelState};
use crate::slipstream::dns_codec::{
    compute_slipstream_mtu, decode_slipstream_response, encode_slipstream_query, SLIPSTREAM_ALPN,
    SLIPSTREAM_DEFAULT_EDNS0, SLIPSTREAM_SNI,
};
use crate::slipstream::ffi::{PicoquicClientParams, PicoquicHandle, QuicEvent};
use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::net::{lookup_host, UdpSocket};
use tokio::sync::{mpsc, oneshot, watch, Notify};

const MAX_DNS_UDP_BUF: usize = 4096;
/// Byte ceiling for each QUIC stream's local receive buffer (2x QUIC's 1 MiB stream window).
/// Because picoquic runs in stream_data_consumption_mode, QUIC flow control natively bounds
/// unread bytes to 1 MiB; this cap guarantees zero silent packet drops and never spuriously
/// resets streams on small-packet bursts.
const STREAM_MAX_QUEUED_RX_BYTES: usize = 2 * 1024 * 1024;
const STREAM_MAX_QUEUED_TX_BYTES: usize = 256 * 1024;
const REBIND_VERIFY_TIMEOUT: Duration = Duration::from_secs(6);

struct SlipstreamRecvInner {
    chunks: VecDeque<Vec<u8>>,
    buffered_bytes: usize,
    eof: bool,
}

/// Non-blocking byte-bounded receive queue per Slipstream QUIC stream.
struct SlipstreamRecvQueue {
    inner: std::sync::Mutex<SlipstreamRecvInner>,
    notify: Notify,
}

impl SlipstreamRecvQueue {
    fn new() -> Self {
        Self {
            inner: std::sync::Mutex::new(SlipstreamRecvInner {
                chunks: VecDeque::new(),
                buffered_bytes: 0,
                eof: false,
            }),
            notify: Notify::new(),
        }
    }

    fn push(&self, data: Vec<u8>) -> bool {
        if data.is_empty() {
            return true;
        }
        let mut guard = match self.inner.lock() {
            Ok(g) => g,
            Err(_) => return false,
        };
        if guard.eof {
            return false;
        }
        if guard.buffered_bytes.saturating_add(data.len()) > STREAM_MAX_QUEUED_RX_BYTES {
            log::warn!(
                "Slipstream stream recv buffer overflow ({} bytes), closing stream recv",
                guard.buffered_bytes
            );
            guard.eof = true;
            drop(guard);
            self.notify.notify_waiters();
            return false;
        }
        guard.buffered_bytes += data.len();
        guard.chunks.push_back(data);
        drop(guard);
        self.notify.notify_one();
        true
    }

    fn close_rx(&self) {
        if let Ok(mut guard) = self.inner.lock() {
            guard.eof = true;
        }
        self.notify.notify_waiters();
    }

    async fn pop(&self) -> Option<Vec<u8>> {
        loop {
            let notified = self.notify.notified();
            {
                let mut guard = self.inner.lock().ok()?;
                if let Some(chunk) = guard.chunks.pop_front() {
                    guard.buffered_bytes = guard.buffered_bytes.saturating_sub(chunk.len());
                    return Some(chunk);
                }
                if guard.eof {
                    return None;
                }
            }
            notified.await;
        }
    }
}

enum DriverCmd {
    OpenStream {
        reply: oneshot::Sender<Result<SlipstreamStream, String>>,
    },
    Write {
        stream_id: u64,
        data: Vec<u8>,
        fin: bool,
        ack: Option<oneshot::Sender<Result<(), String>>>,
    },
    Consumed {
        stream_id: u64,
        new_offset: u64,
    },
    Reset {
        stream_id: u64,
    },
}

#[derive(Clone)]
pub struct SlipstreamSession {
    cmd_tx: mpsc::Sender<DriverCmd>,
    closed: Arc<AtomicBool>,
}

impl SlipstreamSession {
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire) || self.cmd_tx.is_closed()
    }

    pub async fn open_stream(&self) -> Result<SlipstreamStream, String> {
        if self.is_closed() {
            return Err("Slipstream session is closed".to_string());
        }
        let (tx, rx) = oneshot::channel();
        self.cmd_tx
            .send(DriverCmd::OpenStream { reply: tx })
            .await
            .map_err(|_| "Slipstream driver stopped".to_string())?;
        rx.await
            .map_err(|_| "Slipstream session closed while opening stream".to_string())?
    }
}

pub struct SlipstreamStream {
    stream_id: u64,
    cmd_tx: mpsc::Sender<DriverCmd>,
    rx: Arc<SlipstreamRecvQueue>,
    rx_offset: u64,
    read_buf: Vec<u8>,
    read_pos: usize,
    eof: bool,
}

impl SlipstreamStream {
    pub fn split(self) -> (SlipstreamReader, SlipstreamWriter) {
        let reader = SlipstreamReader {
            stream_id: self.stream_id,
            cmd_tx: self.cmd_tx.clone(),
            rx: self.rx,
            rx_offset: self.rx_offset,
            read_buf: self.read_buf,
            read_pos: self.read_pos,
            eof: self.eof,
        };
        let writer = SlipstreamWriter {
            stream_id: self.stream_id,
            cmd_tx: self.cmd_tx,
            closed: false,
        };
        (reader, writer)
    }
}

pub struct SlipstreamReader {
    stream_id: u64,
    cmd_tx: mpsc::Sender<DriverCmd>,
    rx: Arc<SlipstreamRecvQueue>,
    rx_offset: u64,
    read_buf: Vec<u8>,
    read_pos: usize,
    eof: bool,
}

impl SlipstreamReader {
    pub async fn read(&mut self, out: &mut [u8]) -> Result<usize, String> {
        if out.is_empty() {
            return Ok(0);
        }
        if self.read_pos < self.read_buf.len() {
            let avail = self.read_buf.len() - self.read_pos;
            let n = avail.min(out.len());
            out[..n].copy_from_slice(&self.read_buf[self.read_pos..self.read_pos + n]);
            self.read_pos += n;
            if self.read_pos >= self.read_buf.len() {
                self.read_buf.clear();
                self.read_pos = 0;
            }
            return Ok(n);
        }
        if self.eof {
            return Ok(0);
        }
        match self.rx.pop().await {
            Some(chunk) if !chunk.is_empty() => {
                self.rx_offset = self.rx_offset.saturating_add(chunk.len() as u64);
                let _ = self.cmd_tx.try_send(DriverCmd::Consumed {
                    stream_id: self.stream_id,
                    new_offset: self.rx_offset,
                });
                let n = chunk.len().min(out.len());
                out[..n].copy_from_slice(&chunk[..n]);
                if n < chunk.len() {
                    self.read_buf = chunk;
                    self.read_pos = n;
                }
                Ok(n)
            }
            Some(_) | None => {
                self.eof = true;
                Ok(0)
            }
        }
    }
}

pub struct SlipstreamWriter {
    stream_id: u64,
    cmd_tx: mpsc::Sender<DriverCmd>,
    closed: bool,
}

impl SlipstreamWriter {
    pub async fn write_all(&self, data: &[u8]) -> Result<(), String> {
        if self.closed {
            return Err("Slipstream stream writer closed".to_string());
        }
        if data.is_empty() {
            return Ok(());
        }
        for chunk in data.chunks(16_384) {
            let (tx, rx) = oneshot::channel();
            self.cmd_tx
                .send(DriverCmd::Write {
                    stream_id: self.stream_id,
                    data: chunk.to_vec(),
                    fin: false,
                    ack: Some(tx),
                })
                .await
                .map_err(|_| "Slipstream driver closed".to_string())?;
            rx.await
                .map_err(|_| "Slipstream driver closed while writing".to_string())??;
        }
        Ok(())
    }

    pub async fn close(mut self) {
        if self.closed {
            return;
        }
        self.closed = true;
        let _ = self
            .cmd_tx
            .send(DriverCmd::Write {
                stream_id: self.stream_id,
                data: Vec::new(),
                fin: true,
                ack: None,
            })
            .await;
    }
}

impl Drop for SlipstreamWriter {
    fn drop(&mut self) {
        if !self.closed {
            let _ = self.cmd_tx.try_send(DriverCmd::Reset {
                stream_id: self.stream_id,
            });
        }
    }
}

struct StreamRxState {
    rx_queue: Arc<SlipstreamRecvQueue>,
    received_offset: u64,
    consumed_offset: u64,
    overflowed: bool,
    write_closed: bool,
    read_closed: bool,
}

struct PendingWriteAck {
    stream_id: u64,
    ack: oneshot::Sender<Result<(), String>>,
}

/// Spawns a Slipstream QUIC-over-DNS client session on a dedicated OS thread
/// (picoquic context is single-threaded and non-Send).
/// Resolves `ready_rx` once the QUIC handshake completes or fails.
pub fn spawn_slipstream_session(
    config: TunnelConfig,
    metrics: Arc<TunnelMetrics>,
    background_rx: watch::Receiver<bool>,
    rebind_rx: watch::Receiver<u64>,
    shutdown_rx: watch::Receiver<bool>,
) -> (SlipstreamSession, oneshot::Receiver<Result<(), String>>) {
    let (cmd_tx, cmd_rx) = mpsc::channel::<DriverCmd>(256);
    let closed = Arc::new(AtomicBool::new(false));
    let (ready_tx, ready_rx) = oneshot::channel();

    let session = SlipstreamSession {
        cmd_tx: cmd_tx.clone(),
        closed: closed.clone(),
    };

    let spawn_res = std::thread::Builder::new()
        .name("veyra-slipstream".to_string())
        .spawn(move || {
            let rt = match tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
            {
                Ok(r) => r,
                Err(e) => {
                    let msg = format!("Failed to create Slipstream runtime: {e}");
                    metrics.set_error(msg.clone());
                    let _ = ready_tx.send(Err(msg));
                    closed.store(true, Ordering::Release);
                    return;
                }
            };
            rt.block_on(run_slipstream_loop(
                config,
                metrics,
                background_rx,
                rebind_rx,
                shutdown_rx,
                cmd_tx,
                cmd_rx,
                closed,
                ready_tx,
            ));
        });

    if let Err(e) = spawn_res {
        let msg = format!("Failed to spawn Slipstream thread: {e}");
        session.closed.store(true, Ordering::Release);
        let (_tx, rx) = oneshot::channel();
        let _ = _tx.send(Err(msg));
        return (session, rx);
    }

    (session, ready_rx)
}

async fn resolve_slipstream_resolvers(
    config: &TunnelConfig,
) -> Result<Vec<(SocketAddr, bool)>, String> {
    let mut out = Vec::new();
    for (addr_str, authoritative) in config.normalized_resolvers() {
        if let Ok(sock) = addr_str.parse::<SocketAddr>() {
            out.push((sock, authoritative));
            continue;
        }
        if let Ok(mut iter) = lookup_host(&addr_str).await {
            if let Some(first) = iter.next() {
                out.push((first, authoritative));
            }
        }
    }
    if out.is_empty() {
        return Err("No reachable DNS resolvers configured for Slipstream".to_string());
    }
    Ok(out)
}

async fn bind_udp_sockets(
    resolvers: &[(SocketAddr, bool)],
) -> Result<(Option<UdpSocket>, Option<UdpSocket>), String> {
    let has_v4 = resolvers.iter().any(|(a, _)| a.is_ipv4());
    let has_v6 = resolvers.iter().any(|(a, _)| a.is_ipv6());
    let sock_v4 = if has_v4 {
        Some(
            UdpSocket::bind("0.0.0.0:0")
                .await
                .map_err(|e| format!("Slipstream UDP v4 bind failed: {e}"))?,
        )
    } else {
        None
    };
    let sock_v6 = if has_v6 {
        Some(
            UdpSocket::bind("[::]:0")
                .await
                .map_err(|e| format!("Slipstream UDP v6 bind failed: {e}"))?,
        )
    } else {
        None
    };
    Ok((sock_v4, sock_v6))
}

#[allow(clippy::too_many_arguments)]
async fn run_slipstream_loop(
    config: TunnelConfig,
    metrics: Arc<TunnelMetrics>,
    mut background_rx: watch::Receiver<bool>,
    mut rebind_rx: watch::Receiver<u64>,
    mut shutdown_rx: watch::Receiver<bool>,
    cmd_tx: mpsc::Sender<DriverCmd>,
    mut cmd_rx: mpsc::Receiver<DriverCmd>,
    closed: Arc<AtomicBool>,
    ready_tx: oneshot::Sender<Result<(), String>>,
) {
    let mut ready_tx = Some(ready_tx);

    let fail_early = |msg: String,
                      ready_tx: &mut Option<oneshot::Sender<Result<(), String>>>,
                      metrics: &TunnelMetrics,
                      closed: &AtomicBool| {
        metrics.set_error(msg.clone());
        if let Some(tx) = ready_tx.take() {
            let _ = tx.send(Err(msg));
        }
        closed.store(true, Ordering::Release);
    };

    let domain = match DnsName::parse(&config.domain) {
        Ok(d) => d,
        Err(e) => {
            fail_early(e, &mut ready_tx, &metrics, &closed);
            return;
        }
    };
    let client_mtu = match compute_slipstream_mtu(&config.domain, config.max_payload) {
        Ok(m) => m,
        Err(e) => {
            fail_early(e, &mut ready_tx, &metrics, &closed);
            return;
        }
    };
    metrics.set_effective_mtu(client_mtu);

    let resolvers = match resolve_slipstream_resolvers(&config).await {
        Ok(r) => r,
        Err(e) => {
            fail_early(e, &mut ready_tx, &metrics, &closed);
            return;
        }
    };

    let (mut sock_v4, mut sock_v6) = match bind_udp_sockets(&resolvers).await {
        Ok(s) => s,
        Err(e) => {
            fail_early(e, &mut ready_tx, &metrics, &closed);
            return;
        }
    };

    let (primary_peer, primary_auth) = resolvers[0];
    let mut pq = match PicoquicHandle::new_client(PicoquicClientParams {
        alpn: SLIPSTREAM_ALPN,
        sni: SLIPSTREAM_SNI,
        client_mtu: client_mtu as u32,
        recv_mtu: 1200,
        congestion_control: &config.congestion_control,
        keep_alive_ms: config.keep_alive_ms,
        idle_timeout_ms: config.idle_timeout_ms,
        multipath_paths: resolvers.len(),
        primary_peer,
        primary_authoritative: primary_auth,
        pinned_cert_pem: &config.pinned_cert_pem,
    }) {
        Ok(h) => h,
        Err(e) => {
            fail_early(e, &mut ready_tx, &metrics, &closed);
            return;
        }
    };

    let edns0_size = if config.edns0_size >= 512 {
        config.edns0_size
    } else {
        SLIPSTREAM_DEFAULT_EDNS0
    };
    let gso_enabled = config.gso_enabled;
    let gso_buf_cap = if gso_enabled {
        client_mtu * 8
    } else {
        client_mtu
    };
    let base_idle_poll_ms = config.idle_poll_ms.clamp(50, 10_000);
    let dead_rx_timeout = Duration::from_millis(config.idle_timeout_ms.clamp(30_000, 90_000));

    let mut next_stream_id: u64 = 0;
    let mut streams: HashMap<u64, StreamRxState> = HashMap::new();
    let mut pending_acks: Vec<PendingWriteAck> = Vec::new();
    let mut secondary_paths_probed = false;
    let mut last_tx_at = Instant::now();
    let mut last_poll_at = Instant::now();
    let mut last_valid_rx_at = Instant::now();
    let mut handshake_started = Instant::now();
    let mut rebind_verify_deadline: Option<Instant> = None;
    let mut consecutive_send_errors: u32 = 0;
    let mut recv_buf_v4 = vec![0u8; MAX_DNS_UDP_BUF];
    let mut recv_buf_v6 = vec![0u8; MAX_DNS_UDP_BUF];

    let is_authoritative_target = |target: SocketAddr| -> bool {
        resolvers
            .iter()
            .find(|(addr, _)| *addr == target)
            .map(|(_, auth)| *auth)
            .unwrap_or(primary_auth)
    };

    let local_addr_for = |target: SocketAddr,
                          v4: &Option<UdpSocket>,
                          v6: &Option<UdpSocket>|
     -> SocketAddr {
        if target.is_ipv6() {
            v6.as_ref()
                .and_then(|s| s.local_addr().ok())
                .unwrap_or_else(|| SocketAddr::new(IpAddr::V6(Ipv6Addr::UNSPECIFIED), 0))
        } else {
            v4.as_ref()
                .and_then(|s| s.local_addr().ok())
                .unwrap_or_else(|| SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0))
        }
    };

    // Helper: flush all outgoing QUIC packets prepared by picoquic over DNS TXT queries.
    let flush_tx = |pq: &mut PicoquicHandle,
                    v4: &Option<UdpSocket>,
                    v6: &Option<UdpSocket>,
                    metrics: &TunnelMetrics,
                    last_tx_at: &mut Instant,
                    consecutive_send_errors: &mut u32| {
        let mut sent_queries = 0usize;
        let now_us = PicoquicHandle::current_time_us();
        for _ in 0..32 {
            let Some(prepared) = pq.prepare_next_packet(now_us, gso_buf_cap, gso_enabled) else {
                break;
            };
            let target = if prepared.peer_addr.port() == 0 {
                primary_peer
            } else {
                prepared.peer_addr
            };
            let sock = if target.is_ipv6() {
                v6.as_ref()
            } else {
                v4.as_ref()
            };
            let Some(sock) = sock else {
                continue;
            };
            let rd = !is_authoritative_target(target);
            for seg in prepared.segments() {
                if seg.is_empty() {
                    continue;
                }
                let qid: u16 = rand::random();
                if let Ok(wire) = encode_slipstream_query(qid, seg, &domain, edns0_size, rd) {
                    match sock.try_send_to(&wire, target) {
                        Ok(_) => {
                            metrics.inc_queries_sent();
                            sent_queries += 1;
                            *last_tx_at = Instant::now();
                            *consecutive_send_errors = 0;
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                        Err(e) => {
                            log::debug!("Slipstream UDP send_to {target} error: {e}");
                            *consecutive_send_errors = consecutive_send_errors.saturating_add(1);
                        }
                    }
                }
            }
        }
        sent_queries
    };

    // Send initial ClientHello packets immediately.
    flush_tx(
        &mut pq,
        &sock_v4,
        &sock_v6,
        &metrics,
        &mut last_tx_at,
        &mut consecutive_send_errors,
    );

    loop {
        if *shutdown_rx.borrow() {
            pq.close(0);
            flush_tx(
                &mut pq,
                &sock_v4,
                &sock_v6,
                &metrics,
                &mut last_tx_at,
                &mut consecutive_send_errors,
            );
            break;
        }

        // Release pending write backpressure ACKs cleanly once stream send queues have room.
        let mut still_pending = Vec::with_capacity(pending_acks.len());
        for item in pending_acks.drain(..) {
            if !streams.contains_key(&item.stream_id) {
                let _ = item.ack.send(Err("Slipstream stream closed".to_string()));
            } else if pq.stream_send_queued_bytes(item.stream_id) < STREAM_MAX_QUEUED_TX_BYTES {
                let _ = item.ack.send(Ok(()));
            } else {
                still_pending.push(item);
            }
        }
        pending_acks = still_pending;

        // Handshake timeout check (20s).
        if !pq.is_ready() && handshake_started.elapsed() > Duration::from_secs(20) {
            let msg = "Slipstream QUIC handshake timed out (check resolver/domain)".to_string();
            fail_early(msg, &mut ready_tx, &metrics, &closed);
            break;
        }

        // If a network switch rebind did not produce any valid QUIC reply within 6s, reconnect cleanly.
        if let Some(deadline) = rebind_verify_deadline {
            if Instant::now() >= deadline {
                let msg = "Slipstream path unresponsive after network change, reconnecting".to_string();
                log::info!("{msg}");
                metrics.set_error(msg);
                break;
            }
        }

        // Detect silent dead peer after handshake (e.g. NAT expiration without ICMP/QUIC close).
        if pq.is_ready() && last_valid_rx_at.elapsed() >= dead_rx_timeout {
            let msg = "Slipstream session silent beyond idle timeout, reconnecting".to_string();
            log::warn!("{msg}");
            metrics.set_error(msg);
            break;
        }

        // Auto-rebind UDP sockets if OS reports repeated send failures (e.g. VPN/interface change).
        if consecutive_send_errors >= 5 {
            consecutive_send_errors = 0;
            log::info!("Slipstream auto-rebinding UDP sockets after consecutive send errors");
            if let Ok((new_v4, new_v6)) = bind_udp_sockets(&resolvers).await {
                sock_v4 = new_v4;
                sock_v6 = new_v6;
                if pq.is_ready() {
                    rebind_verify_deadline = Some(Instant::now() + REBIND_VERIFY_TIMEOUT);
                    pq.request_poll();
                }
                flush_tx(
                    &mut pq,
                    &sock_v4,
                    &sock_v6,
                    &metrics,
                    &mut last_tx_at,
                    &mut consecutive_send_errors,
                );
            }
        }

        // Process all queued picoquic events.
        let mut got_closed = false;
        for ev in pq.drain_events() {
            match ev {
                QuicEvent::Ready => {
                    last_valid_rx_at = Instant::now();
                    metrics.clear_error();
                    metrics.set_state(TunnelState::Connected);
                    if let Some(tx) = ready_tx.take() {
                        let _ = tx.send(Ok(()));
                    }
                    // Probe secondary resolvers for multipath once primary path is established.
                    if !secondary_paths_probed && resolvers.len() > 1 {
                        secondary_paths_probed = true;
                        let now_us = PicoquicHandle::current_time_us();
                        for &(peer, auth) in resolvers.iter().skip(1) {
                            let local = local_addr_for(peer, &sock_v4, &sock_v6);
                            let _ = pq.probe_path(peer, local, auth, now_us);
                        }
                    }
                }
                QuicEvent::Closed {
                    app_err,
                    local_err,
                    remote_err,
                } => {
                    let msg = format!(
                        "Slipstream QUIC closed (app=0x{app_err:x}, local=0x{local_err:x}, remote=0x{remote_err:x})"
                    );
                    metrics.set_error(msg.clone());
                    if let Some(tx) = ready_tx.take() {
                        let _ = tx.send(Err(msg));
                    }
                    got_closed = true;
                }
                QuicEvent::StreamData {
                    stream_id,
                    data,
                    fin,
                } => {
                    let mut remove_stream = false;
                    if let Some(st) = streams.get_mut(&stream_id) {
                        if !data.is_empty() {
                            st.received_offset = st.received_offset.saturating_add(data.len() as u64);
                            if !st.overflowed && !st.rx_queue.push(data) {
                                st.overflowed = true;
                                pq.stop_sending(stream_id, 1);
                                st.consumed_offset = st.received_offset;
                                pq.stream_data_consumed(stream_id, st.consumed_offset);
                            } else if st.overflowed {
                                st.consumed_offset = st.received_offset;
                                pq.stream_data_consumed(stream_id, st.consumed_offset);
                            }
                        }
                        if fin {
                            st.read_closed = true;
                            st.consumed_offset = st.received_offset;
                            pq.stream_data_consumed(stream_id, st.consumed_offset);
                            st.rx_queue.close_rx();
                            if st.write_closed {
                                remove_stream = true;
                            }
                        }
                    } else {
                        // Data for an unknown or closed stream: consume to avoid blocking connection.
                        pq.stop_sending(stream_id, 0);
                    }
                    if remove_stream {
                        streams.remove(&stream_id);
                    }
                }
                QuicEvent::StreamReset(stream_id) | QuicEvent::StopSending(stream_id) => {
                    if let Some(st) = streams.remove(&stream_id) {
                        st.rx_queue.close_rx();
                    }
                }
                QuicEvent::PathEvent { .. } => {}
            }
        }

        if got_closed || pq.is_closed() {
            break;
        }

        let rtt = pq.rtt_ms();
        if rtt > 0 {
            metrics.set_rtt_ms(rtt);
        }

        // Compute adaptive poll interval (faster with open streams, slower in background).
        let is_bg = *background_rx.borrow();
        let effective_poll_ms = if is_bg {
            base_idle_poll_ms.saturating_mul(3).max(3000)
        } else if !streams.is_empty() {
            base_idle_poll_ms.min(60)
        } else {
            base_idle_poll_ms
        };

        if pq.is_ready()
            && last_poll_at.elapsed() >= Duration::from_millis(effective_poll_ms)
            && (!pq.has_ready_stream() || pq.is_flow_blocked())
        {
            pq.request_poll();
            last_poll_at = Instant::now();
            flush_tx(
                &mut pq,
                &sock_v4,
                &sock_v6,
                &metrics,
                &mut last_tx_at,
                &mut consecutive_send_errors,
            );
        }

        let now_us = PicoquicHandle::current_time_us();
        let wake_us = pq
            .next_wake_delay_us(now_us, (effective_poll_ms as i64) * 1000)
            .clamp(5_000, 1_000_000) as u64;

        let recv_v4 = async {
            if let Some(s) = sock_v4.as_ref() {
                s.recv_from(&mut recv_buf_v4).await.ok()
            } else {
                std::future::pending().await
            }
        };
        let recv_v6 = async {
            if let Some(s) = sock_v6.as_ref() {
                s.recv_from(&mut recv_buf_v6).await.ok()
            } else {
                std::future::pending().await
            }
        };

        tokio::select! {
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    continue;
                }
            }
            Ok(()) = background_rx.changed() => {
                if !*background_rx.borrow() && pq.is_ready() {
                    pq.request_poll();
                    last_poll_at = Instant::now();
                    flush_tx(
                        &mut pq,
                        &sock_v4,
                        &sock_v6,
                        &metrics,
                        &mut last_tx_at,
                        &mut consecutive_send_errors,
                    );
                }
            }
            Ok(()) = rebind_rx.changed() => {
                consecutive_send_errors = 0;
                if let Ok((new_v4, new_v6)) = bind_udp_sockets(&resolvers).await {
                    sock_v4 = new_v4;
                    sock_v6 = new_v6;
                    if pq.is_ready() {
                        // Verify path survives the new socket/network; otherwise trigger fast reconnect.
                        rebind_verify_deadline = Some(Instant::now() + REBIND_VERIFY_TIMEOUT);
                        pq.request_poll();
                    } else {
                        handshake_started = Instant::now();
                    }
                    flush_tx(
                        &mut pq,
                        &sock_v4,
                        &sock_v6,
                        &metrics,
                        &mut last_tx_at,
                        &mut consecutive_send_errors,
                    );
                }
            }
            Some((n, src)) = recv_v4 => {
                metrics.inc_responses_recv();
                if let Some(mut quic_pkt) = decode_slipstream_response(&recv_buf_v4[..n]) {
                    last_valid_rx_at = Instant::now();
                    rebind_verify_deadline = None;
                    let local = local_addr_for(src, &sock_v4, &sock_v6);
                    let now_us = PicoquicHandle::current_time_us();
                    pq.incoming_packet(&mut quic_pkt, src, local, now_us);
                    let sent = flush_tx(
                        &mut pq,
                        &sock_v4,
                        &sock_v6,
                        &metrics,
                        &mut last_tx_at,
                        &mut consecutive_send_errors,
                    );
                    // Burst-drain: server replied with data and might have more queued packets.
                    if pq.is_ready() && (!pq.has_ready_stream() || pq.is_flow_blocked()) {
                        let extra_polls = if sent == 0 {
                            if !streams.is_empty() { 2 } else { 1 }
                        } else {
                            0
                        };
                        for _ in 0..extra_polls {
                            pq.request_poll();
                            last_poll_at = Instant::now();
                            flush_tx(
                                &mut pq,
                                &sock_v4,
                                &sock_v6,
                                &metrics,
                                &mut last_tx_at,
                                &mut consecutive_send_errors,
                            );
                        }
                    }
                }
            }
            Some((n, src)) = recv_v6 => {
                metrics.inc_responses_recv();
                if let Some(mut quic_pkt) = decode_slipstream_response(&recv_buf_v6[..n]) {
                    last_valid_rx_at = Instant::now();
                    rebind_verify_deadline = None;
                    let local = local_addr_for(src, &sock_v4, &sock_v6);
                    let now_us = PicoquicHandle::current_time_us();
                    pq.incoming_packet(&mut quic_pkt, src, local, now_us);
                    let sent = flush_tx(
                        &mut pq,
                        &sock_v4,
                        &sock_v6,
                        &metrics,
                        &mut last_tx_at,
                        &mut consecutive_send_errors,
                    );
                    if pq.is_ready() && (!pq.has_ready_stream() || pq.is_flow_blocked()) {
                        let extra_polls = if sent == 0 {
                            if !streams.is_empty() { 2 } else { 1 }
                        } else {
                            0
                        };
                        for _ in 0..extra_polls {
                            pq.request_poll();
                            last_poll_at = Instant::now();
                            flush_tx(
                                &mut pq,
                                &sock_v4,
                                &sock_v6,
                                &metrics,
                                &mut last_tx_at,
                                &mut consecutive_send_errors,
                            );
                        }
                    }
                }
            }
            Some(cmd) = cmd_rx.recv() => {
                match cmd {
                    DriverCmd::OpenStream { reply } => {
                        let sid = next_stream_id;
                        next_stream_id += 4;
                        let rx_queue = Arc::new(SlipstreamRecvQueue::new());
                        streams.insert(sid, StreamRxState {
                            rx_queue: rx_queue.clone(),
                            received_offset: 0,
                            consumed_offset: 0,
                            overflowed: false,
                            write_closed: false,
                            read_closed: false,
                        });
                        let stream = SlipstreamStream {
                            stream_id: sid,
                            cmd_tx: cmd_tx.clone(),
                            rx: rx_queue,
                            rx_offset: 0,
                            read_buf: Vec::new(),
                            read_pos: 0,
                            eof: false,
                        };
                        let _ = reply.send(Ok(stream));
                    }
                    DriverCmd::Write { stream_id, data, fin, ack } => {
                        let is_open = streams.contains_key(&stream_id);
                        if !is_open {
                            if let Some(ack_tx) = ack {
                                let _ = ack_tx.send(Err("Slipstream stream closed".to_string()));
                            }
                            continue;
                        }
                        let qres = pq.queue_stream_write(stream_id, &data, fin);
                        if fin {
                            let should_remove = if let Some(st) = streams.get_mut(&stream_id) {
                                st.write_closed = true;
                                st.read_closed
                            } else {
                                false
                            };
                            if should_remove {
                                streams.remove(&stream_id);
                            }
                        }
                        flush_tx(
                            &mut pq,
                            &sock_v4,
                            &sock_v6,
                            &metrics,
                            &mut last_tx_at,
                            &mut consecutive_send_errors,
                        );
                        if let Some(ack_tx) = ack {
                            match qres {
                                Err(e) => {
                                    let _ = ack_tx.send(Err(e));
                                }
                                Ok(()) => {
                                    if pq.stream_send_queued_bytes(stream_id) < STREAM_MAX_QUEUED_TX_BYTES {
                                        let _ = ack_tx.send(Ok(()));
                                    } else {
                                        pending_acks.push(PendingWriteAck { stream_id, ack: ack_tx });
                                    }
                                }
                            }
                        }
                    }
                    DriverCmd::Consumed { stream_id, new_offset } => {
                        if let Some(st) = streams.get_mut(&stream_id) {
                            if new_offset > st.consumed_offset {
                                st.consumed_offset = new_offset;
                                pq.stream_data_consumed(stream_id, new_offset);
                            }
                        }
                        flush_tx(
                            &mut pq,
                            &sock_v4,
                            &sock_v6,
                            &metrics,
                            &mut last_tx_at,
                            &mut consecutive_send_errors,
                        );
                    }
                    DriverCmd::Reset { stream_id } => {
                        if let Some(st) = streams.remove(&stream_id) {
                            st.rx_queue.close_rx();
                        }
                        pq.reset_stream(stream_id, 0);
                        flush_tx(
                            &mut pq,
                            &sock_v4,
                            &sock_v6,
                            &metrics,
                            &mut last_tx_at,
                            &mut consecutive_send_errors,
                        );
                    }
                }
            }
            _ = tokio::time::sleep(Duration::from_micros(wake_us)) => {
                flush_tx(
                    &mut pq,
                    &sock_v4,
                    &sock_v6,
                    &metrics,
                    &mut last_tx_at,
                    &mut consecutive_send_errors,
                );
            }
        }
    }

    // Close all stream queues and drain waiting write ACKs cleanly so callers don't hang.
    for (_, st) in streams.drain() {
        st.rx_queue.close_rx();
    }
    for item in pending_acks.drain(..) {
        let _ = item.ack.send(Err("Slipstream session closed".to_string()));
    }
    if let Some(tx) = ready_tx.take() {
        let _ = tx.send(Err("Slipstream session stopped".to_string()));
    }
    closed.store(true, Ordering::Release);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn slipstream_recv_queue_handles_small_packet_bursts_without_dropping() {
        let q = Arc::new(SlipstreamRecvQueue::new());
        // Push 300 small QUIC stream chunks (previously overflowed 64-slot mpsc channel and dropped/killed stream).
        let mut expected = Vec::new();
        for i in 0u32..300 {
            let chunk = vec![(i % 251) as u8; 256];
            expected.extend_from_slice(&chunk);
            assert!(q.push(chunk), "chunk {i} should never be dropped");
        }
        q.close_rx();

        let mut got = Vec::new();
        while let Some(c) = q.pop().await {
            got.extend_from_slice(&c);
        }
        assert_eq!(got, expected);
    }
}
