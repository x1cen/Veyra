use crate::config::TunnelConfig;
use crate::dns::wire::DnsName;
use crate::metrics::{TunnelMetrics, TunnelState};
use crate::slipstream::dns_codec::{
    compute_slipstream_mtu, decode_slipstream_response, encode_slipstream_query, SLIPSTREAM_ALPN,
    SLIPSTREAM_DEFAULT_EDNS0, SLIPSTREAM_SNI,
};
use crate::slipstream::ffi::{PicoquicClientParams, PicoquicHandle, QuicEvent};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::net::{lookup_host, UdpSocket};
use tokio::sync::{mpsc, oneshot, watch};

const MAX_DNS_UDP_BUF: usize = 4096;
const STREAM_RECV_CHANNEL_CAP: usize = 64;
const STREAM_MAX_QUEUED_RX_BYTES: usize = 1024 * 1024;
const STREAM_MAX_QUEUED_TX_BYTES: usize = 256 * 1024;

enum DriverCmd {
    OpenStream {
        reply: oneshot::Sender<Result<SlipstreamStream, String>>,
    },
    Write {
        stream_id: u64,
        data: Vec<u8>,
        fin: bool,
        ack: Option<oneshot::Sender<()>>,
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
    rx: mpsc::Receiver<Vec<u8>>,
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
    rx: mpsc::Receiver<Vec<u8>>,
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
        match self.rx.recv().await {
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
        if self.closed || data.is_empty() {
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
            let _ = rx.await;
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
    tx: mpsc::Sender<Vec<u8>>,
    received_offset: u64,
    consumed_offset: u64,
    overflowed: bool,
}

struct PendingWriteAck {
    stream_id: u64,
    ack: oneshot::Sender<()>,
}

/// Spawns a Slipstream QUIC-over-DNS client session on a dedicated OS thread
/// (picoquic context is single-threaded and non-Send).
/// Resolves `ready_rx` once the QUIC handshake completes or fails.
pub fn spawn_slipstream_session(
    config: TunnelConfig,
    metrics: Arc<TunnelMetrics>,
    background: Arc<AtomicBool>,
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
                background,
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
    background: Arc<AtomicBool>,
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

    let mut next_stream_id: u64 = 0;
    let mut streams: HashMap<u64, StreamRxState> = HashMap::new();
    let mut pending_acks: Vec<PendingWriteAck> = Vec::new();
    let mut multi_stream_mode = false;
    let mut secondary_paths_probed = false;
    let mut last_tx_at = Instant::now();
    let mut last_poll_at = Instant::now();
    let mut handshake_started = Instant::now();
    let mut recv_buf_v4 = vec![0u8; MAX_DNS_UDP_BUF];
    let mut recv_buf_v6 = vec![0u8; MAX_DNS_UDP_BUF];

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
                    last_tx_at: &mut Instant| {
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
            for seg in prepared.segments() {
                if seg.is_empty() {
                    continue;
                }
                let qid: u16 = rand::random();
                if let Ok(wire) = encode_slipstream_query(qid, seg, &domain, edns0_size) {
                    if sock.try_send_to(&wire, target).is_ok() {
                        metrics.inc_queries_sent();
                        sent_queries += 1;
                        *last_tx_at = Instant::now();
                    }
                }
            }
        }
        sent_queries
    };

    // Send initial ClientHello packets immediately.
    flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);

    loop {
        if *shutdown_rx.borrow() {
            pq.close(0);
            flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
            break;
        }

        // Release pending write backpressure ACKs once stream send queues have room.
        pending_acks.retain_mut(|item| {
            if pq.stream_send_queued_bytes(item.stream_id) < STREAM_MAX_QUEUED_TX_BYTES {
                // Take ownership by swapping with a dummy channel isn't needed; handle below.
                false
            } else {
                true
            }
        });

        // Handshake timeout check (20s).
        if !pq.is_ready() && handshake_started.elapsed() > Duration::from_secs(20) {
            let msg = "Slipstream QUIC handshake timed out (check resolver/domain)".to_string();
            fail_early(msg, &mut ready_tx, &metrics, &closed);
            break;
        }

        // Process all queued picoquic events.
        let mut got_closed = false;
        for ev in pq.drain_events() {
            match ev {
                QuicEvent::Ready => {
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
                    if let Some(st) = streams.get_mut(&stream_id) {
                        if !data.is_empty() {
                            st.received_offset = st.received_offset.saturating_add(data.len() as u64);
                            let queued = st.received_offset.saturating_sub(st.consumed_offset);
                            if multi_stream_mode && queued as usize > STREAM_MAX_QUEUED_RX_BYTES {
                                if !st.overflowed {
                                    st.overflowed = true;
                                    pq.stop_sending(stream_id, 1);
                                }
                                st.consumed_offset = st.received_offset;
                                pq.stream_data_consumed(stream_id, st.consumed_offset);
                            } else if !st.overflowed {
                                match st.tx.try_send(data) {
                                    Ok(()) => {}
                                    Err(mpsc::error::TrySendError::Full(d)) => {
                                        // Under multi-stream cap, shed stream; under single-stream, backpressure holds.
                                        if multi_stream_mode {
                                            st.overflowed = true;
                                            pq.stop_sending(stream_id, 1);
                                            st.consumed_offset = st.received_offset;
                                            pq.stream_data_consumed(stream_id, st.consumed_offset);
                                        } else {
                                            let _ = st.tx.try_send(d);
                                        }
                                    }
                                    Err(mpsc::error::TrySendError::Closed(_)) => {
                                        pq.stop_sending(stream_id, 0);
                                        st.consumed_offset = st.received_offset;
                                        pq.stream_data_consumed(stream_id, st.consumed_offset);
                                    }
                                }
                            }
                        }
                        if fin {
                            st.consumed_offset = st.received_offset;
                            pq.stream_data_consumed(stream_id, st.consumed_offset);
                            streams.remove(&stream_id);
                        }
                    } else {
                        // Data for an unknown or closed stream: consume to avoid blocking connection.
                        pq.stop_sending(stream_id, 0);
                    }
                }
                QuicEvent::StreamReset(stream_id) | QuicEvent::StopSending(stream_id) => {
                    streams.remove(&stream_id);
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
        let is_bg = background.load(Ordering::Relaxed);
        let effective_poll_ms = if is_bg {
            base_idle_poll_ms.saturating_mul(3).max(3000)
        } else if !streams.is_empty() {
            base_idle_poll_ms.min(80)
        } else {
            base_idle_poll_ms
        };

        if pq.is_ready()
            && last_poll_at.elapsed() >= Duration::from_millis(effective_poll_ms)
            && (!pq.has_ready_stream() || pq.is_flow_blocked())
        {
            pq.request_poll();
            last_poll_at = Instant::now();
            flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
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
            Ok(()) = rebind_rx.changed() => {
                if let Ok((new_v4, new_v6)) = bind_udp_sockets(&resolvers).await {
                    sock_v4 = new_v4;
                    sock_v6 = new_v6;
                    handshake_started = Instant::now();
                    if pq.is_ready() {
                        pq.request_poll();
                    }
                    flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
                }
            }
            Some((n, src)) = recv_v4 => {
                metrics.inc_responses_recv();
                if let Some(mut quic_pkt) = decode_slipstream_response(&recv_buf_v4[..n]) {
                    let local = local_addr_for(src, &sock_v4, &sock_v6);
                    let now_us = PicoquicHandle::current_time_us();
                    pq.incoming_packet(&mut quic_pkt, src, local, now_us);
                    let sent = flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
                    // Burst-drain: server replied with data and might have more queued packets.
                    if sent == 0 && pq.is_ready() && (!pq.has_ready_stream() || pq.is_flow_blocked()) {
                        pq.request_poll();
                        last_poll_at = Instant::now();
                        flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
                    }
                }
            }
            Some((n, src)) = recv_v6 => {
                metrics.inc_responses_recv();
                if let Some(mut quic_pkt) = decode_slipstream_response(&recv_buf_v6[..n]) {
                    let local = local_addr_for(src, &sock_v4, &sock_v6);
                    let now_us = PicoquicHandle::current_time_us();
                    pq.incoming_packet(&mut quic_pkt, src, local, now_us);
                    let sent = flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
                    if sent == 0 && pq.is_ready() && (!pq.has_ready_stream() || pq.is_flow_blocked()) {
                        pq.request_poll();
                        last_poll_at = Instant::now();
                        flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
                    }
                }
            }
            Some(cmd) = cmd_rx.recv() => {
                match cmd {
                    DriverCmd::OpenStream { reply } => {
                        let sid = next_stream_id;
                        next_stream_id += 4;
                        let (st_tx, st_rx) = mpsc::channel(STREAM_RECV_CHANNEL_CAP);
                        streams.insert(sid, StreamRxState {
                            tx: st_tx,
                            received_offset: 0,
                            consumed_offset: 0,
                            overflowed: false,
                        });
                        if streams.len() > 1 {
                            multi_stream_mode = true;
                        }
                        let stream = SlipstreamStream {
                            stream_id: sid,
                            cmd_tx: cmd_tx.clone(),
                            rx: st_rx,
                            rx_offset: 0,
                            read_buf: Vec::new(),
                            read_pos: 0,
                            eof: false,
                        };
                        let _ = reply.send(Ok(stream));
                    }
                    DriverCmd::Write { stream_id, data, fin, ack } => {
                        let _ = pq.queue_stream_write(stream_id, &data, fin);
                        flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
                        if let Some(ack_tx) = ack {
                            if pq.stream_send_queued_bytes(stream_id) < STREAM_MAX_QUEUED_TX_BYTES {
                                let _ = ack_tx.send(());
                            } else {
                                pending_acks.push(PendingWriteAck { stream_id, ack: ack_tx });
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
                        flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
                    }
                    DriverCmd::Reset { stream_id } => {
                        streams.remove(&stream_id);
                        pq.reset_stream(stream_id, 0);
                        flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
                    }
                }
            }
            _ = tokio::time::sleep(Duration::from_micros(wake_us)) => {
                flush_tx(&mut pq, &sock_v4, &sock_v6, &metrics, &mut last_tx_at);
            }
        }
    }

    // Drain any waiting write ACKs cleanly so writers don't hang.
    for item in pending_acks.drain(..) {
        let _ = item.ack.send(());
    }
    if let Some(tx) = ready_tx.take() {
        let _ = tx.send(Err("Slipstream session stopped".to_string()));
    }
    closed.store(true, Ordering::Release);
}
