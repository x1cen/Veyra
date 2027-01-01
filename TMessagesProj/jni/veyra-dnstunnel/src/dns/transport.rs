use crate::config::{DnsTransportMode, ResolverMode, TunnelConfig};
use crate::dns::wire::{DnsMessage, DnsName, RCODE_NOERROR, RR_TXT};
use crate::metrics::TunnelMetrics;
use serde::Serialize;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{lookup_host, TcpStream, UdpSocket};
use tokio::sync::{mpsc, watch, Mutex};
use tokio_rustls::rustls::pki_types::ServerName;
use tokio_rustls::rustls::{ClientConfig, RootCertStore};
use tokio_rustls::TlsConnector;

const MAX_DNS_PACKET: usize = 4096;

/// Asynchronous transport that exchanges raw DNS wire messages with one or more resolvers.
pub struct DnsTransport {
    tx_out: mpsc::Sender<Vec<u8>>,
    rx_in: Mutex<mpsc::Receiver<Vec<u8>>>,
    rebind_tx: watch::Sender<u64>,
}

impl DnsTransport {
    pub async fn connect(
        config: &TunnelConfig,
        metrics: Arc<TunnelMetrics>,
        shutdown: watch::Receiver<bool>,
    ) -> Result<Self, String> {
        let (tx_out, rx_out) = mpsc::channel::<Vec<u8>>(512);
        let (tx_in, rx_in) = mpsc::channel::<Vec<u8>>(512);
        let (rebind_tx, rebind_rx) = watch::channel(0u64);

        match config.transport {
            DnsTransportMode::Udp => {
                let resolvers = resolve_all(&config.normalized_resolvers()).await?;
                if resolvers.is_empty() {
                    return Err("No reachable DNS resolvers could be resolved".to_string());
                }
                let mode = config.resolver_mode;
                let spread = config.rr_spread_count.max(1);
                spawn_udp_transport(
                    resolvers,
                    mode,
                    spread,
                    rx_out,
                    tx_in,
                    metrics,
                    rebind_rx,
                    shutdown,
                )
                .await?;
            }
            DnsTransportMode::Tcp => {
                let resolvers = config.normalized_resolvers();
                let addr = resolvers
                    .first()
                    .map(|(a, _)| a.clone())
                    .ok_or_else(|| "TCP DNS resolver is required".to_string())?;
                spawn_tcp_transport(addr, rx_out, tx_in, metrics, rebind_rx, shutdown);
            }
            DnsTransportMode::Dot => {
                let resolvers = config.normalized_resolvers();
                let addr = resolvers
                    .first()
                    .map(|(a, _)| a.clone())
                    .ok_or_else(|| "DoT resolver is required".to_string())?;
                let sni = if !config.dot_sni.trim().is_empty() {
                    config.dot_sni.trim().to_string()
                } else {
                    extract_host_from_addr(&addr)
                };
                spawn_dot_transport(addr, sni, rx_out, tx_in, metrics, rebind_rx, shutdown)?;
            }
            DnsTransportMode::Doh => {
                let url = config.doh_url.trim().to_string();
                let parsed = ParsedDohUrl::parse(&url)?;
                spawn_doh_transport(parsed, rx_out, tx_in, metrics, rebind_rx, shutdown)?;
            }
        }

        Ok(Self {
            tx_out,
            rx_in: Mutex::new(rx_in),
            rebind_tx,
        })
    }

    pub async fn send(&self, query: Vec<u8>) -> Result<(), String> {
        self.tx_out
            .send(query)
            .await
            .map_err(|_| "DNS transport closed".to_string())
    }

    pub async fn recv(&self) -> Option<Vec<u8>> {
        self.rx_in.lock().await.recv().await
    }

    /// Discards any stale responses queued from a previous session before a fresh handshake starts.
    pub async fn drain_incoming(&self) {
        let mut rx = self.rx_in.lock().await;
        while rx.try_recv().is_ok() {}
    }

    pub fn trigger_rebind(&self) {
        let next = self.rebind_tx.borrow().wrapping_add(1);
        let _ = self.rebind_tx.send(next);
    }

    pub fn subscribe_rebind(&self) -> watch::Receiver<u64> {
        self.rebind_tx.subscribe()
    }
}

async fn resolve_all(entries: &[(String, bool)]) -> Result<Vec<SocketAddr>, String> {
    let mut out = Vec::new();
    for (addr_str, _) in entries {
        if let Ok(sock) = addr_str.parse::<SocketAddr>() {
            out.push(sock);
            continue;
        }
        match lookup_host(addr_str).await {
            Ok(iter) => {
                if let Some(first) = iter.into_iter().next() {
                    out.push(first);
                }
            }
            Err(e) => {
                log::warn!("Failed to resolve DNS resolver '{addr_str}': {e}");
            }
        }
    }
    if out.is_empty() {
        return Err("Failed to resolve any configured DNS resolver".to_string());
    }
    Ok(out)
}

async fn bind_udp_for(target: SocketAddr) -> Result<UdpSocket, String> {
    let bind_addr = if target.is_ipv6() {
        "[::]:0"
    } else {
        "0.0.0.0:0"
    };
    UdpSocket::bind(bind_addr)
        .await
        .map_err(|e| format!("UDP bind failed: {e}"))
}

struct ResolverHealth {
    addr: SocketAddr,
    unanswered: u32,
    first_unanswered_at: Option<Instant>,
    cooldown_until: Option<Instant>,
    consecutive_cooldowns: u32,
}

const RESOLVER_FAIL_THRESHOLD: u32 = 10;
const RESOLVER_FAIL_WINDOW: Duration = Duration::from_secs(5);
const RESOLVER_BASE_COOLDOWN: Duration = Duration::from_secs(10);
const RESOLVER_MAX_COOLDOWN: Duration = Duration::from_secs(30);

/// Lightweight fixed-size query timestamp tracker for accurate per-query DNS RTT measurement.
struct QueryRttTracker {
    slots: [Option<(u16, Instant)>; 64],
}

impl QueryRttTracker {
    fn new() -> Self {
        Self { slots: [None; 64] }
    }

    fn record_sent(&mut self, pkt: &[u8], now: Instant) {
        if pkt.len() >= 2 {
            let qid = u16::from_be_bytes([pkt[0], pkt[1]]);
            self.slots[(qid as usize) & 63] = Some((qid, now));
        }
    }

    fn take_rtt_ms(&mut self, pkt: &[u8], now: Instant) -> Option<u32> {
        if pkt.len() < 2 {
            return None;
        }
        let qid = u16::from_be_bytes([pkt[0], pkt[1]]);
        let slot = &mut self.slots[(qid as usize) & 63];
        if let Some((stored_id, sent_at)) = *slot {
            if stored_id == qid {
                *slot = None;
                let rtt = now.duration_since(sent_at).as_millis().min(60_000) as u32;
                if rtt > 0 && rtt < 15_000 {
                    return Some(rtt);
                }
            }
        }
        None
    }
}

fn mark_resolver_reply(health: &std::sync::Mutex<Vec<ResolverHealth>>, src: SocketAddr) {
    if let Ok(mut list) = health.lock() {
        for entry in list.iter_mut() {
            if entry.addr == src
                || (entry.addr.port() == src.port()
                    && match (entry.addr.ip(), src.ip()) {
                        (std::net::IpAddr::V4(v4), std::net::IpAddr::V6(v6)) => {
                            v6.to_ipv4_mapped() == Some(v4)
                        }
                        (std::net::IpAddr::V6(v6), std::net::IpAddr::V4(v4)) => {
                            v6.to_ipv4_mapped() == Some(v4)
                        }
                        _ => false,
                    })
            {
                entry.unanswered = 0;
                entry.first_unanswered_at = None;
                entry.cooldown_until = None;
                entry.consecutive_cooldowns = 0;
                break;
            }
        }
    }
}

fn pick_round_robin_resolver_at(
    health: &std::sync::Mutex<Vec<ResolverHealth>>,
    rr_index: &AtomicUsize,
    now: Instant,
) -> Option<SocketAddr> {
    let mut list = health.lock().ok()?;
    if list.is_empty() {
        return None;
    }
    let len = list.len();
    if len == 1 {
        return Some(list[0].addr);
    }
    let start = rr_index.fetch_add(1, Ordering::Relaxed) % len;

    // Prefer a resolver that is not currently on cooldown.
    let mut chosen = None;
    for offset in 0..len {
        let idx = (start + offset) % len;
        let ready = list[idx]
            .cooldown_until
            .map(|until| now >= until)
            .unwrap_or(true);
        if ready {
            chosen = Some(idx);
            break;
        }
    }
    // If all resolvers are in cooldown (e.g. transient network outage), fall back to round-robin.
    let idx = chosen.unwrap_or(start);
    let addr = list[idx].addr;
    if list[idx].first_unanswered_at.is_none() {
        list[idx].first_unanswered_at = Some(now);
    }
    list[idx].unanswered = list[idx].unanswered.saturating_add(1);

    // Require BOTH sufficient unanswered queries AND elapsed time before deprioritizing so normal
    // multi-packet bursts over high-RTT links never falsely blacklist a healthy resolver.
    let silent_long_enough = list[idx]
        .first_unanswered_at
        .map(|since| now.duration_since(since) >= RESOLVER_FAIL_WINDOW)
        .unwrap_or(false);

    if list[idx].unanswered >= RESOLVER_FAIL_THRESHOLD && silent_long_enough {
        let has_other_healthy = list.iter().enumerate().any(|(i, e)| {
            i != idx && e.cooldown_until.map(|until| now >= until).unwrap_or(true)
        });
        if has_other_healthy {
            let mult = 1u32 << list[idx].consecutive_cooldowns.min(2);
            let cooldown = (RESOLVER_BASE_COOLDOWN * mult).min(RESOLVER_MAX_COOLDOWN);
            list[idx].cooldown_until = Some(now + cooldown);
            list[idx].unanswered = 0;
            list[idx].first_unanswered_at = None;
            list[idx].consecutive_cooldowns = list[idx].consecutive_cooldowns.saturating_add(1);
            log::info!(
                "Deprioritizing unresponsive UDP DNS resolver {addr} for {}s",
                cooldown.as_secs()
            );
        }
    }
    Some(addr)
}

fn pick_round_robin_resolver(
    health: &std::sync::Mutex<Vec<ResolverHealth>>,
    rr_index: &AtomicUsize,
) -> Option<SocketAddr> {
    pick_round_robin_resolver_at(health, rr_index, Instant::now())
}

#[allow(clippy::too_many_arguments)]
async fn spawn_udp_transport(
    resolvers: Vec<SocketAddr>,
    mode: ResolverMode,
    spread_count: usize,
    mut rx_out: mpsc::Receiver<Vec<u8>>,
    tx_in: mpsc::Sender<Vec<u8>>,
    metrics: Arc<TunnelMetrics>,
    mut rebind_rx: watch::Receiver<u64>,
    mut shutdown: watch::Receiver<bool>,
) -> Result<(), String> {
    let has_v4 = resolvers.iter().any(|r| r.is_ipv4());
    let has_v6 = resolvers.iter().any(|r| r.is_ipv6());

    let sock_v4 = if has_v4 {
        Some(Arc::new(
            UdpSocket::bind("0.0.0.0:0")
                .await
                .map_err(|e| format!("UDP v4 bind failed: {e}"))?,
        ))
    } else {
        None
    };
    let sock_v6 = if has_v6 {
        Some(Arc::new(
            UdpSocket::bind("[::]:0")
                .await
                .map_err(|e| format!("UDP v6 bind failed: {e}"))?,
        ))
    } else {
        None
    };

    let active_v4 = Arc::new(tokio::sync::RwLock::new(sock_v4));
    let active_v6 = Arc::new(tokio::sync::RwLock::new(sock_v6));
    let rr_index = Arc::new(AtomicUsize::new(0));
    let rtt_tracker = Arc::new(std::sync::Mutex::new(QueryRttTracker::new()));
    let health = Arc::new(std::sync::Mutex::new(
        resolvers
            .iter()
            .map(|&addr| ResolverHealth {
                addr,
                unanswered: 0,
                first_unanswered_at: None,
                cooldown_until: None,
                consecutive_cooldowns: 0,
            })
            .collect::<Vec<_>>(),
    ));

    // Recv loop helper
    let spawn_recv = |sock: Arc<UdpSocket>,
                      tx_in: mpsc::Sender<Vec<u8>>,
                      metrics: Arc<TunnelMetrics>,
                      rtt_tracker: Arc<std::sync::Mutex<QueryRttTracker>>,
                      health: Arc<std::sync::Mutex<Vec<ResolverHealth>>>,
                      mut stop: watch::Receiver<bool>| {
        tokio::spawn(async move {
            let mut buf = vec![0u8; MAX_DNS_PACKET];
            loop {
                tokio::select! {
                    _ = stop.changed() => {
                        if *stop.borrow() { break; }
                    }
                    res = sock.recv_from(&mut buf) => {
                        match res {
                            Ok((n, src)) if n >= 12 => {
                                metrics.inc_responses_recv();
                                mark_resolver_reply(&health, src);
                                if let Ok(mut tracker) = rtt_tracker.try_lock() {
                                    if let Some(rtt) = tracker.take_rtt_ms(&buf[..n], Instant::now()) {
                                        metrics.set_rtt_ms(rtt);
                                    }
                                }
                                // Non-blocking try_send ensures a reconnecting session never stalls
                                // the OS UDP socket reader loop.
                                match tx_in.try_send(buf[..n].to_vec()) {
                                    Ok(()) => {}
                                    Err(mpsc::error::TrySendError::Full(_)) => {}
                                    Err(mpsc::error::TrySendError::Closed(_)) => break,
                                }
                            }
                            Ok(_) => {}
                            Err(e) => {
                                log::debug!("UDP recv error: {e}");
                                tokio::time::sleep(Duration::from_millis(50)).await;
                            }
                        }
                    }
                }
            }
        })
    };

    let (mut gen_stop_tx, gen_stop_rx) = watch::channel(false);
    if let Some(s) = active_v4.read().await.clone() {
        spawn_recv(
            s,
            tx_in.clone(),
            metrics.clone(),
            rtt_tracker.clone(),
            health.clone(),
            gen_stop_rx.clone(),
        );
    }
    if let Some(s) = active_v6.read().await.clone() {
        spawn_recv(
            s,
            tx_in.clone(),
            metrics.clone(),
            rtt_tracker.clone(),
            health.clone(),
            gen_stop_rx.clone(),
        );
    }

    tokio::spawn(async move {
        let active_count = resolvers.len().min(spread_count.max(1));
        let mut consecutive_send_errors: u32 = 0;

        let rebind_sockets = |gen_stop_tx: &mut watch::Sender<bool>,
                              health: &Arc<std::sync::Mutex<Vec<ResolverHealth>>>| {
            let _ = gen_stop_tx.send(true);
            let (new_stop_tx, new_stop_rx) = watch::channel(false);
            *gen_stop_tx = new_stop_tx;
            if let Ok(mut list) = health.lock() {
                for entry in list.iter_mut() {
                    entry.unanswered = 0;
                    entry.first_unanswered_at = None;
                    entry.cooldown_until = None;
                    entry.consecutive_cooldowns = 0;
                }
            }
            new_stop_rx
        };

        loop {
            tokio::select! {
                _ = shutdown.changed() => {
                    if *shutdown.borrow() {
                        let _ = gen_stop_tx.send(true);
                        break;
                    }
                }
                Ok(()) = rebind_rx.changed() => {
                    consecutive_send_errors = 0;
                    let new_stop_rx = rebind_sockets(&mut gen_stop_tx, &health);
                    if has_v4 {
                        if let Ok(s) = UdpSocket::bind("0.0.0.0:0").await {
                            let arc = Arc::new(s);
                            *active_v4.write().await = Some(arc.clone());
                            spawn_recv(
                                arc,
                                tx_in.clone(),
                                metrics.clone(),
                                rtt_tracker.clone(),
                                health.clone(),
                                new_stop_rx.clone(),
                            );
                        }
                    }
                    if has_v6 {
                        if let Ok(s) = UdpSocket::bind("[::]:0").await {
                            let arc = Arc::new(s);
                            *active_v6.write().await = Some(arc.clone());
                            spawn_recv(
                                arc,
                                tx_in.clone(),
                                metrics.clone(),
                                rtt_tracker.clone(),
                                health.clone(),
                                new_stop_rx.clone(),
                            );
                        }
                    }
                }
                maybe_pkt = rx_out.recv() => {
                    let Some(pkt) = maybe_pkt else {
                        let _ = gen_stop_tx.send(true);
                        break;
                    };
                    if let Ok(mut tracker) = rtt_tracker.try_lock() {
                        tracker.record_sent(&pkt, Instant::now());
                    }
                    let mut had_err = false;
                    match mode {
                        ResolverMode::Fanout => {
                            let targets = &resolvers[..active_count];
                            for &target in targets {
                                if !send_udp_one(&active_v4, &active_v6, target, &pkt).await {
                                    had_err = true;
                                }
                                metrics.inc_queries_sent();
                            }
                        }
                        ResolverMode::RoundRobin => {
                            if let Some(target) = pick_round_robin_resolver(&health, &rr_index) {
                                if !send_udp_one(&active_v4, &active_v6, target, &pkt).await {
                                    had_err = true;
                                }
                                metrics.inc_queries_sent();
                            }
                        }
                    }
                    if had_err {
                        consecutive_send_errors = consecutive_send_errors.saturating_add(1);
                        if consecutive_send_errors >= 5 {
                            consecutive_send_errors = 0;
                            log::info!("Auto-rebinding UDP DNS sockets after consecutive send errors");
                            let new_stop_rx = rebind_sockets(&mut gen_stop_tx, &health);
                            if has_v4 {
                                if let Ok(s) = UdpSocket::bind("0.0.0.0:0").await {
                                    let arc = Arc::new(s);
                                    *active_v4.write().await = Some(arc.clone());
                                    spawn_recv(
                                        arc,
                                        tx_in.clone(),
                                        metrics.clone(),
                                        rtt_tracker.clone(),
                                        health.clone(),
                                        new_stop_rx.clone(),
                                    );
                                }
                            }
                            if has_v6 {
                                if let Ok(s) = UdpSocket::bind("[::]:0").await {
                                    let arc = Arc::new(s);
                                    *active_v6.write().await = Some(arc.clone());
                                    spawn_recv(
                                        arc,
                                        tx_in.clone(),
                                        metrics.clone(),
                                        rtt_tracker.clone(),
                                        health.clone(),
                                        new_stop_rx.clone(),
                                    );
                                }
                            }
                        }
                    } else {
                        consecutive_send_errors = 0;
                    }
                }
            }
        }
    });

    Ok(())
}

async fn send_udp_one(
    v4: &tokio::sync::RwLock<Option<Arc<UdpSocket>>>,
    v6: &tokio::sync::RwLock<Option<Arc<UdpSocket>>>,
    target: SocketAddr,
    pkt: &[u8],
) -> bool {
    let sock = if target.is_ipv6() {
        v6.read().await.clone()
    } else {
        v4.read().await.clone()
    };
    if let Some(s) = sock {
        match s.send_to(pkt, target).await {
            Ok(_) => true,
            Err(e) => {
                log::debug!("UDP send_to {target} error: {e}");
                false
            }
        }
    } else {
        false
    }
}

fn spawn_tcp_transport(
    addr: String,
    mut rx_out: mpsc::Receiver<Vec<u8>>,
    tx_in: mpsc::Sender<Vec<u8>>,
    metrics: Arc<TunnelMetrics>,
    mut rebind_rx: watch::Receiver<u64>,
    mut shutdown: watch::Receiver<bool>,
) {
    tokio::spawn(async move {
        let mut backoff = Duration::from_millis(200);
        loop {
            if *shutdown.borrow() {
                break;
            }
            let conn = tokio::select! {
                _ = shutdown.changed() => break,
                res = tokio::time::timeout(Duration::from_secs(15), TcpStream::connect(&addr)) => res,
            };
            let stream = match conn {
                Ok(Ok(s)) => {
                    let _ = s.set_nodelay(true);
                    backoff = Duration::from_millis(200);
                    s
                }
                _ => {
                    tokio::time::sleep(backoff).await;
                    backoff = (backoff * 2).min(Duration::from_secs(5));
                    continue;
                }
            };

            let (mut reader, mut writer) = stream.into_split();
            let tx_in_clone = tx_in.clone();
            let metrics_r = metrics.clone();
            let mut read_task = tokio::spawn(async move {
                let mut len_buf = [0u8; 2];
                loop {
                    if reader.read_exact(&mut len_buf).await.is_err() {
                        break;
                    }
                    let len = u16::from_be_bytes(len_buf) as usize;
                    if len == 0 || len > MAX_DNS_PACKET {
                        break;
                    }
                    let mut body = vec![0u8; len];
                    if reader.read_exact(&mut body).await.is_err() {
                        break;
                    }
                    metrics_r.inc_responses_recv();
                    match tx_in_clone.try_send(body) {
                        Ok(()) | Err(mpsc::error::TrySendError::Full(_)) => {}
                        Err(mpsc::error::TrySendError::Closed(_)) => break,
                    }
                }
            });

            let mut closed = false;
            loop {
                tokio::select! {
                    _ = shutdown.changed() => {
                        if *shutdown.borrow() { closed = true; break; }
                    }
                    Ok(()) = rebind_rx.changed() => {
                        break;
                    }
                    _ = &mut read_task => {
                        break;
                    }
                    maybe_pkt = rx_out.recv() => {
                        let Some(pkt) = maybe_pkt else { closed = true; break; };
                        let len = (pkt.len() as u16).to_be_bytes();
                        if writer.write_all(&len).await.is_err() || writer.write_all(&pkt).await.is_err() {
                            break;
                        }
                        metrics.inc_queries_sent();
                    }
                }
            }
            read_task.abort();
            if closed {
                break;
            }
        }
    });
}

fn build_tls_connector() -> Result<TlsConnector, String> {
    let mut roots = RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let provider = Arc::new(tokio_rustls::rustls::crypto::ring::default_provider());
    let cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| format!("TLS protocol config error: {e}"))?
        .with_root_certificates(roots)
        .with_no_client_auth();
    Ok(TlsConnector::from(Arc::new(cfg)))
}

fn extract_host_from_addr(addr: &str) -> String {
    let s = addr
        .trim()
        .trim_start_matches("tls://")
        .trim_start_matches("tcp://");
    if let Some(rest) = s.strip_prefix('[') {
        if let Some(end) = rest.find(']') {
            return rest[..end].to_string();
        }
    }
    if let Some((host, _port)) = s.rsplit_once(':') {
        host.to_string()
    } else {
        s.to_string()
    }
}

fn spawn_dot_transport(
    addr: String,
    sni: String,
    mut rx_out: mpsc::Receiver<Vec<u8>>,
    tx_in: mpsc::Sender<Vec<u8>>,
    metrics: Arc<TunnelMetrics>,
    mut rebind_rx: watch::Receiver<u64>,
    mut shutdown: watch::Receiver<bool>,
) -> Result<(), String> {
    let connector = build_tls_connector()?;
    let server_name = ServerName::try_from(sni.clone())
        .map_err(|_| format!("Invalid DoT SNI / server name: '{sni}'"))?;

    tokio::spawn(async move {
        let mut backoff = Duration::from_millis(250);
        loop {
            if *shutdown.borrow() {
                break;
            }
            let tcp = tokio::select! {
                _ = shutdown.changed() => break,
                res = tokio::time::timeout(Duration::from_secs(15), TcpStream::connect(&addr)) => res,
            };
            let tcp_stream = match tcp {
                Ok(Ok(s)) => {
                    let _ = s.set_nodelay(true);
                    s
                }
                _ => {
                    tokio::time::sleep(backoff).await;
                    backoff = (backoff * 2).min(Duration::from_secs(5));
                    continue;
                }
            };

            let tls = match tokio::time::timeout(
                Duration::from_secs(15),
                connector.connect(server_name.clone(), tcp_stream),
            )
            .await
            {
                Ok(Ok(s)) => {
                    backoff = Duration::from_millis(250);
                    s
                }
                _ => {
                    tokio::time::sleep(backoff).await;
                    backoff = (backoff * 2).min(Duration::from_secs(5));
                    continue;
                }
            };

            let (mut reader, mut writer) = tokio::io::split(tls);
            let tx_in_clone = tx_in.clone();
            let metrics_r = metrics.clone();
            let mut read_task = tokio::spawn(async move {
                let mut len_buf = [0u8; 2];
                loop {
                    if reader.read_exact(&mut len_buf).await.is_err() {
                        break;
                    }
                    let len = u16::from_be_bytes(len_buf) as usize;
                    if len == 0 || len > MAX_DNS_PACKET {
                        break;
                    }
                    let mut body = vec![0u8; len];
                    if reader.read_exact(&mut body).await.is_err() {
                        break;
                    }
                    metrics_r.inc_responses_recv();
                    match tx_in_clone.try_send(body) {
                        Ok(()) | Err(mpsc::error::TrySendError::Full(_)) => {}
                        Err(mpsc::error::TrySendError::Closed(_)) => break,
                    }
                }
            });

            let mut closed = false;
            loop {
                tokio::select! {
                    _ = shutdown.changed() => {
                        if *shutdown.borrow() { closed = true; break; }
                    }
                    Ok(()) = rebind_rx.changed() => {
                        break;
                    }
                    _ = &mut read_task => {
                        break;
                    }
                    maybe_pkt = rx_out.recv() => {
                        let Some(pkt) = maybe_pkt else { closed = true; break; };
                        let len = (pkt.len() as u16).to_be_bytes();
                        if writer.write_all(&len).await.is_err()
                            || writer.write_all(&pkt).await.is_err()
                            || writer.flush().await.is_err()
                        {
                            break;
                        }
                        metrics.inc_queries_sent();
                    }
                }
            }
            read_task.abort();
            if closed {
                break;
            }
        }
    });
    Ok(())
}

#[derive(Clone)]
struct ParsedDohUrl {
    host: String,
    port: u16,
    path: String,
    tls: bool,
}

impl ParsedDohUrl {
    fn parse(url: &str) -> Result<Self, String> {
        let (tls, rest) = if let Some(r) = url.strip_prefix("https://") {
            (true, r)
        } else if let Some(r) = url.strip_prefix("http://") {
            (false, r)
        } else {
            return Err("DoH URL must start with https:// or http://".to_string());
        };
        let (authority, path) = match rest.find('/') {
            Some(idx) => (&rest[..idx], rest[idx..].to_string()),
            None => (rest, "/dns-query".to_string()),
        };
        let default_port = if tls { 443 } else { 80 };
        let (host, port) = if let Some(stripped) = authority.strip_prefix('[') {
            let end = stripped
                .find(']')
                .ok_or_else(|| "Invalid IPv6 host in DoH URL".to_string())?;
            let h = stripped[..end].to_string();
            let after = &stripped[end + 1..];
            let p = if let Some(ps) = after.strip_prefix(':') {
                ps.parse::<u16>().unwrap_or(default_port)
            } else {
                default_port
            };
            (h, p)
        } else if let Some((h, ps)) = authority.rsplit_once(':') {
            (h.to_string(), ps.parse::<u16>().unwrap_or(default_port))
        } else {
            (authority.to_string(), default_port)
        };
        if host.is_empty() {
            return Err("Empty host in DoH URL".to_string());
        }
        Ok(Self {
            host,
            port,
            path,
            tls,
        })
    }
}

enum DohStream {
    Tls(tokio_rustls::client::TlsStream<TcpStream>),
    Plain(TcpStream),
}

impl DohStream {
    async fn connect(
        url: &ParsedDohUrl,
        connector: Option<&TlsConnector>,
        server_name: Option<&ServerName<'static>>,
    ) -> Result<Self, String> {
        let addr = format!("{}:{}", url.host, url.port);
        let tcp = tokio::time::timeout(Duration::from_secs(12), TcpStream::connect(&addr))
            .await
            .map_err(|_| "DoH connect timeout".to_string())?
            .map_err(|e| format!("DoH connect error: {e}"))?;
        let _ = tcp.set_nodelay(true);

        if let (Some(conn), Some(sni)) = (connector, server_name) {
            let tls = tokio::time::timeout(Duration::from_secs(12), conn.connect(sni.clone(), tcp))
                .await
                .map_err(|_| "DoH TLS handshake timeout".to_string())?
                .map_err(|e| format!("DoH TLS error: {e}"))?;
            Ok(Self::Tls(tls))
        } else {
            Ok(Self::Plain(tcp))
        }
    }

    async fn exchange(
        &mut self,
        url: &ParsedDohUrl,
        query: &[u8],
    ) -> Result<(DohOutcome, bool), String> {
        let req = format!(
            "POST {} HTTP/1.1\r\nHost: {}\r\nContent-Type: application/dns-message\r\nAccept: application/dns-message\r\nContent-Length: {}\r\nConnection: keep-alive\r\n\r\n",
            url.path,
            url.host,
            query.len()
        );
        match self {
            Self::Tls(s) => {
                s.write_all(req.as_bytes())
                    .await
                    .map_err(|e| format!("DoH write error: {e}"))?;
                s.write_all(query)
                    .await
                    .map_err(|e| format!("DoH write body error: {e}"))?;
                s.flush().await.map_err(|e| format!("DoH flush: {e}"))?;
                read_http_dns_response(s).await
            }
            Self::Plain(s) => {
                s.write_all(req.as_bytes())
                    .await
                    .map_err(|e| format!("DoH write error: {e}"))?;
                s.write_all(query)
                    .await
                    .map_err(|e| format!("DoH write body error: {e}"))?;
                s.flush().await.map_err(|e| format!("DoH flush: {e}"))?;
                read_http_dns_response(s).await
            }
        }
    }
}

fn spawn_doh_transport(
    url: ParsedDohUrl,
    rx_out: mpsc::Receiver<Vec<u8>>,
    tx_in: mpsc::Sender<Vec<u8>>,
    metrics: Arc<TunnelMetrics>,
    rebind_rx: watch::Receiver<u64>,
    shutdown: watch::Receiver<bool>,
) -> Result<(), String> {
    let connector = if url.tls {
        Some(build_tls_connector()?)
    } else {
        None
    };
    let server_name = if url.tls {
        Some(
            ServerName::try_from(url.host.clone())
                .map_err(|_| format!("Invalid DoH TLS host '{}'", url.host))?,
        )
    } else {
        None
    };

    let rx_shared = Arc::new(Mutex::new(rx_out));
    let workers = 6usize;

    for _ in 0..workers {
        let rx_shared = rx_shared.clone();
        let tx_in = tx_in.clone();
        let metrics = metrics.clone();
        let url = url.clone();
        let connector = connector.clone();
        let server_name = server_name.clone();
        let mut rebind_rx = rebind_rx.clone();
        let mut shutdown = shutdown.clone();

        tokio::spawn(async move {
            let mut cached: Option<DohStream> = None;
            loop {
                let pkt = tokio::select! {
                    _ = shutdown.changed() => {
                        if *shutdown.borrow() { break; }
                        continue;
                    }
                    Ok(()) = rebind_rx.changed() => {
                        cached = None;
                        continue;
                    }
                    maybe = async { rx_shared.lock().await.recv().await } => {
                        match maybe {
                            Some(p) => p,
                            None => break,
                        }
                    }
                };

                metrics.inc_queries_sent();
                let started = Instant::now();

                // Reuse persistent connection if available; retry once with a fresh connection
                // if the server closed an idle keep-alive socket.
                let res = if let Some(mut stream) = cached.take() {
                    match stream.exchange(&url, &pkt).await {
                        Ok((outcome, keep_alive)) => {
                            if keep_alive {
                                cached = Some(stream);
                            }
                            Ok(outcome)
                        }
                        Err(_) => {
                            // Stale keep-alive connection; reconnect once immediately.
                            match DohStream::connect(&url, connector.as_ref(), server_name.as_ref())
                                .await
                            {
                                Ok(mut fresh) => match fresh.exchange(&url, &pkt).await {
                                    Ok((outcome, keep_alive)) => {
                                        if keep_alive {
                                            cached = Some(fresh);
                                        }
                                        Ok(outcome)
                                    }
                                    Err(e) => Err(e),
                                },
                                Err(e) => Err(e),
                            }
                        }
                    }
                } else {
                    match DohStream::connect(&url, connector.as_ref(), server_name.as_ref()).await {
                        Ok(mut fresh) => match fresh.exchange(&url, &pkt).await {
                            Ok((outcome, keep_alive)) => {
                                if keep_alive {
                                    cached = Some(fresh);
                                }
                                Ok(outcome)
                            }
                            Err(e) => Err(e),
                        },
                        Err(e) => Err(e),
                    }
                };

                match res {
                    Ok(DohOutcome::Response(resp)) => {
                        metrics.inc_responses_recv();
                        let rtt = started.elapsed().as_millis().min(60_000) as u32;
                        if rtt > 0 {
                            metrics.set_rtt_ms(rtt);
                        }
                        match tx_in.try_send(resp) {
                            Ok(()) | Err(mpsc::error::TrySendError::Full(_)) => {}
                            Err(mpsc::error::TrySendError::Closed(_)) => break,
                        }
                    }
                    Ok(DohOutcome::RateLimited(retry_secs)) => {
                        cached = None;
                        tokio::time::sleep(Duration::from_secs(retry_secs.clamp(1, 30))).await;
                    }
                    Err(e) => {
                        cached = None;
                        log::debug!("DoH request failed: {e}");
                        tokio::time::sleep(Duration::from_millis(400)).await;
                    }
                }
            }
        });
    }

    Ok(())
}

enum DohOutcome {
    Response(Vec<u8>),
    RateLimited(u64),
}

async fn read_http_dns_response<S: tokio::io::AsyncRead + Unpin>(
    stream: &mut S,
) -> Result<(DohOutcome, bool), String> {
    let mut raw = Vec::with_capacity(2048);
    let mut tmp = [0u8; 2048];
    let header_end = loop {
        let n = tokio::time::timeout(Duration::from_secs(12), stream.read(&mut tmp))
            .await
            .map_err(|_| "DoH read timeout".to_string())?
            .map_err(|e| format!("DoH read error: {e}"))?;
        if n == 0 {
            return Err("DoH EOF before headers".to_string());
        }
        raw.extend_from_slice(&tmp[..n]);
        if let Some(pos) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
            break pos + 4;
        }
        if raw.len() > 16_384 {
            return Err("DoH HTTP headers too large".to_string());
        }
    };

    let header_str = String::from_utf8_lossy(&raw[..header_end]);
    let status_code = header_str
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(0);

    if status_code == 429 {
        let retry = header_str
            .lines()
            .find_map(|line| {
                let (k, v) = line.split_once(':')?;
                if k.trim().eq_ignore_ascii_case("retry-after") {
                    v.trim().parse::<u64>().ok()
                } else {
                    None
                }
            })
            .unwrap_or(5);
        return Ok((DohOutcome::RateLimited(retry), false));
    }
    if status_code != 200 {
        return Err(format!("DoH HTTP status {status_code}"));
    }

    let peer_wants_close = header_str.lines().any(|line| {
        line.split_once(':')
            .map(|(k, v)| {
                k.trim().eq_ignore_ascii_case("connection")
                    && v.to_ascii_lowercase().contains("close")
            })
            .unwrap_or(false)
    });
    let is_chunked = header_str.lines().any(|line| {
        line.split_once(':')
            .map(|(k, v)| {
                k.trim().eq_ignore_ascii_case("transfer-encoding")
                    && v.to_ascii_lowercase().contains("chunked")
            })
            .unwrap_or(false)
    });
    let content_len = header_str.lines().find_map(|line| {
        let (k, v) = line.split_once(':')?;
        if k.trim().eq_ignore_ascii_case("content-length") {
            v.trim().parse::<usize>().ok()
        } else {
            None
        }
    });

    let mut body = raw[header_end..].to_vec();
    let mut can_keep_alive = !peer_wants_close && (content_len.is_some() || is_chunked);

    while body.len() < MAX_DNS_PACKET * 2 {
        if let Some(cl) = content_len {
            if body.len() >= cl {
                body.truncate(cl);
                break;
            }
        } else if is_chunked && chunked_is_complete(&body) {
            break;
        }
        let n = tokio::time::timeout(Duration::from_secs(5), stream.read(&mut tmp))
            .await
            .unwrap_or(Ok(0))
            .unwrap_or(0);
        if n == 0 {
            can_keep_alive = false;
            break;
        }
        body.extend_from_slice(&tmp[..n]);
    }

    if is_chunked {
        body = decode_chunked(&body)?;
    }
    if body.len() < 12 {
        return Err("DoH DNS body too short".to_string());
    }
    Ok((DohOutcome::Response(body), can_keep_alive))
}

fn chunked_is_complete(input: &[u8]) -> bool {
    let mut pos = 0usize;
    while pos < input.len() {
        let Some(crlf) = input[pos..].windows(2).position(|w| w == b"\r\n") else {
            return false;
        };
        let size_str = std::str::from_utf8(&input[pos..pos + crlf])
            .unwrap_or("0")
            .split(';')
            .next()
            .unwrap_or("0")
            .trim();
        let Ok(size) = usize::from_str_radix(size_str, 16) else {
            return false;
        };
        pos += crlf + 2;
        if size == 0 {
            return pos + 2 <= input.len() && &input[pos..pos + 2] == b"\r\n";
        }
        if pos + size + 2 > input.len() {
            return false;
        }
        pos += size + 2;
    }
    false
}

fn decode_chunked(input: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    let mut pos = 0usize;
    while pos < input.len() {
        let Some(crlf) = input[pos..].windows(2).position(|w| w == b"\r\n") else {
            break;
        };
        let size_str = std::str::from_utf8(&input[pos..pos + crlf])
            .unwrap_or("0")
            .split(';')
            .next()
            .unwrap_or("0")
            .trim();
        let size = usize::from_str_radix(size_str, 16).unwrap_or(0);
        pos += crlf + 2;
        if size == 0 {
            break;
        }
        if pos + size > input.len() {
            return Err("Truncated HTTP chunk".to_string());
        }
        out.extend_from_slice(&input[pos..pos + size]);
        pos += size + 2;
    }
    Ok(out)
}

#[derive(Debug, Clone, Serialize)]
pub struct ResolverProbeResult {
    pub resolver: String,
    pub reachable: bool,
    pub supports_edns0: bool,
    pub supports_txt: bool,
    pub rtt_ms: u32,
    pub max_qname_len: usize,
    pub probes_sent: u32,
    pub success_count: u32,
    pub error: String,
}

async fn send_and_recv_dns(
    sock: &UdpSocket,
    target: SocketAddr,
    query: &[u8],
    expected_id: u16,
    timeout: Duration,
    buf: &mut [u8],
) -> Option<(DnsMessage, u32)> {
    let started = Instant::now();
    if sock.send_to(query, target).await.is_err() {
        return None;
    }
    let deadline = started + timeout;
    loop {
        let now = Instant::now();
        if now >= deadline {
            return None;
        }
        let remain = deadline - now;
        match tokio::time::timeout(remain, sock.recv_from(buf)).await {
            Ok(Ok((n, _))) => {
                if let Ok(parsed) = DnsMessage::decode(&buf[..n]) {
                    if parsed.header.id == expected_id {
                        let rtt = started.elapsed().as_millis().clamp(1, 60_000) as u32;
                        return Some((parsed, rtt));
                    }
                }
            }
            _ => return None,
        }
    }
}

/// Probes a UDP DNS resolver for reachability, multi-probe reliability, median RTT,
/// EDNS0/TXT support, and safe QNAME length.
pub async fn probe_resolver_udp(
    resolver: &str,
    domain: &str,
    timeout_ms: u64,
) -> ResolverProbeResult {
    let normalized = crate::config::normalize_host_port(resolver, 53);
    let target = match lookup_host(&normalized).await.ok().and_then(|mut i| i.next()) {
        Some(a) => a,
        None => {
            return ResolverProbeResult {
                resolver: resolver.to_string(),
                reachable: false,
                supports_edns0: false,
                supports_txt: false,
                rtt_ms: 0,
                max_qname_len: 0,
                probes_sent: 0,
                success_count: 0,
                error: "Cannot resolve address".to_string(),
            };
        }
    };

    let sock = match bind_udp_for(target).await {
        Ok(s) => s,
        Err(e) => {
            return ResolverProbeResult {
                resolver: resolver.to_string(),
                reachable: false,
                supports_edns0: false,
                supports_txt: false,
                rtt_ms: 0,
                max_qname_len: 0,
                probes_sent: 0,
                success_count: 0,
                error: e,
            };
        }
    };

    let timeout = Duration::from_millis(timeout_ms.clamp(300, 10_000));
    let per_probe_timeout = timeout.min(Duration::from_millis(1200));
    let base_domain = if domain.trim().is_empty() {
        "example.com"
    } else {
        domain.trim().trim_end_matches('.')
    };

    // 1. Multi-packet TXT + EDNS0 probe (up to 3 spaced packets for reliability & median RTT).
    // Stop early after 2 consecutive timeouts so dead resolvers do not stall Auto-Tune.
    let mut buf = vec![0u8; MAX_DNS_PACKET];
    let mut rtts: Vec<u32> = Vec::with_capacity(3);
    let mut probes_sent = 0u32;
    let mut success_count = 0u32;
    let mut supports_txt = false;
    let mut supports_edns0 = false;

    for attempt in 0..3u32 {
        if attempt > 0 {
            tokio::time::sleep(Duration::from_millis(35)).await;
        }
        let probe_name = match DnsName::parse(&format!(
            "p{:04x}{:x}.{base_domain}",
            rand::random::<u16>(),
            attempt
        )) {
            Ok(n) => n,
            Err(e) => {
                return ResolverProbeResult {
                    resolver: resolver.to_string(),
                    reachable: false,
                    supports_edns0: false,
                    supports_txt: false,
                    rtt_ms: 0,
                    max_qname_len: 0,
                    probes_sent,
                    success_count,
                    error: e,
                };
            }
        };
        let id: u16 = rand::random();
        let msg = DnsMessage::new_query(id, probe_name, RR_TXT, 1232, true).encode();
        probes_sent += 1;

        if let Some((parsed, rtt)) =
            send_and_recv_dns(&sock, target, &msg, id, per_probe_timeout, &mut buf).await
        {
            let rcode = parsed.header.rcode();
            // NOERROR(0) or NXDOMAIN(3) both confirm the resolver processed the TXT/EDNS0 query cleanly.
            let ok_rcode = rcode == RCODE_NOERROR || rcode == 3;
            let edns = parsed
                .additionals
                .iter()
                .any(|r| r.rtype == crate::dns::wire::RR_OPT)
                || ok_rcode;
            if ok_rcode {
                supports_txt = true;
            }
            if edns {
                supports_edns0 = true;
            }
            success_count += 1;
            rtts.push(rtt);
        } else if attempt == 1 && success_count == 0 {
            // Two consecutive misses: resolver is unreachable on UDP.
            break;
        }
    }

    if success_count == 0 {
        return ResolverProbeResult {
            resolver: resolver.to_string(),
            reachable: false,
            supports_edns0: false,
            supports_txt: false,
            rtt_ms: 0,
            max_qname_len: 0,
            probes_sent,
            success_count: 0,
            error: "Timeout".to_string(),
        };
    }

    rtts.sort_unstable();
    let rtt_ms = rtts[rtts.len() / 2];

    // 2. Test long QNAME support (step down from 220 -> 160 -> 120 -> 101) with random nonce prefix
    // to prevent stale negative-cache hits from earlier probes.
    let mut best_qname = 63usize;
    let qname_timeout = timeout.min(Duration::from_millis(1200));
    for &target_len in &[220usize, 160, 120, 101] {
        if target_len <= base_domain.len() + 6 {
            continue;
        }
        let needed = target_len - base_domain.len() - 1;
        let nonce = format!("q{:04x}", rand::random::<u16>());
        let mut labels = Vec::new();
        let mut rem = needed;
        let mut first = true;
        while rem > 0 {
            let chunk = rem.min(50);
            let s: String = if first && chunk >= nonce.len() {
                first = false;
                let mut head = nonce.clone();
                for i in nonce.len()..chunk {
                    head.push((b'a' + ((i % 26) as u8)) as char);
                }
                head
            } else {
                first = false;
                (0..chunk)
                    .map(|i| (b'a' + ((i % 26) as u8)) as char)
                    .collect()
            };
            labels.push(s);
            rem = rem.saturating_sub(chunk + 1);
        }
        let qstr = format!("{}.{base_domain}", labels.join("."));
        if let Ok(qname) = DnsName::parse(&qstr) {
            let qid: u16 = rand::random();
            let q = DnsMessage::new_query(qid, qname, RR_TXT, 1232, true).encode();
            if let Some((r, _)) =
                send_and_recv_dns(&sock, target, &q, qid, qname_timeout, &mut buf).await
            {
                let rc = r.header.rcode();
                if rc == RCODE_NOERROR || rc == 3 {
                    best_qname = target_len;
                    break;
                }
            }
        }
    }

    ResolverProbeResult {
        resolver: resolver.to_string(),
        reachable: true,
        supports_edns0,
        supports_txt,
        rtt_ms,
        max_qname_len: best_qname,
        probes_sent,
        success_count,
        error: String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn udp_resolver_health_deprioritizes_dead_resolver() {
        let dead: SocketAddr = "198.51.100.1:53".parse().unwrap();
        let good: SocketAddr = "198.51.100.2:53".parse().unwrap();
        let health = std::sync::Mutex::new(vec![
            ResolverHealth {
                addr: dead,
                unanswered: 0,
                first_unanswered_at: None,
                cooldown_until: None,
                consecutive_cooldowns: 0,
            },
            ResolverHealth {
                addr: good,
                unanswered: 0,
                first_unanswered_at: None,
                cooldown_until: None,
                consecutive_cooldowns: 0,
            },
        ]);
        let rr = AtomicUsize::new(0);
        let t0 = Instant::now();

        // Short multi-packet burst (before RESOLVER_FAIL_WINDOW elapses) must NOT blacklist either resolver.
        let mut dead_burst_picks = 0usize;
        let mut good_burst_picks = 0usize;
        for _ in 0..(RESOLVER_FAIL_THRESHOLD * 4) {
            let picked = pick_round_robin_resolver_at(&health, &rr, t0 + Duration::from_millis(200)).unwrap();
            if picked == dead {
                dead_burst_picks += 1;
            } else if picked == good {
                good_burst_picks += 1;
            }
        }
        assert!(dead_burst_picks >= RESOLVER_FAIL_THRESHOLD as usize);
        assert!(good_burst_picks >= RESOLVER_FAIL_THRESHOLD as usize);

        // Once `good` replies and RESOLVER_FAIL_WINDOW elapses with `dead` still silent,
        // `dead` must enter cooldown and subsequent picks go exclusively to `good`.
        mark_resolver_reply(&health, good);
        let t_after = t0 + RESOLVER_FAIL_WINDOW + Duration::from_secs(1);
        for _ in 0..4 {
            let picked = pick_round_robin_resolver_at(&health, &rr, t_after).unwrap();
            if picked == good {
                mark_resolver_reply(&health, good);
            }
        }

        for _ in 0..10 {
            let picked = pick_round_robin_resolver_at(&health, &rr, t_after + Duration::from_millis(50)).unwrap();
            assert_eq!(picked, good);
            mark_resolver_reply(&health, good);
        }
    }

    #[tokio::test]
    async fn probe_resolver_udp_measures_multi_probe_reliability() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();

        let srv_task = tokio::spawn(async move {
            let mut buf = vec![0u8; MAX_DNS_PACKET];
            for _ in 0..4 {
                let Ok((n, from)) = server.recv_from(&mut buf).await else {
                    break;
                };
                if let Ok(req) = DnsMessage::decode(&buf[..n]) {
                    let resp = DnsMessage {
                        header: crate::dns::wire::DnsHeader {
                            id: req.header.id,
                            flags: 0x8180,
                        },
                        questions: req.questions,
                        answers: Vec::new(),
                        authorities: Vec::new(),
                        additionals: Vec::new(),
                    };
                    let _ = server.send_to(&resp.encode(), from).await;
                }
            }
        });

        let res = probe_resolver_udp(&addr.to_string(), "t.example.com", 1500).await;
        let _ = srv_task.await;

        assert!(res.reachable);
        assert!(res.supports_txt);
        assert_eq!(res.probes_sent, 3);
        assert_eq!(res.success_count, 3);
        assert_eq!(res.max_qname_len, 220);
        assert!(res.rtt_ms >= 1);
    }
}
