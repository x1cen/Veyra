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
        let (tx_out, rx_out) = mpsc::channel::<Vec<u8>>(256);
        let (tx_in, rx_in) = mpsc::channel::<Vec<u8>>(256);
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
                spawn_doh_transport(parsed, rx_out, tx_in, metrics, shutdown)?;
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

    pub fn trigger_rebind(&self) {
        let next = self.rebind_tx.borrow().wrapping_add(1);
        let _ = self.rebind_tx.send(next);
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
    let last_send = Arc::new(Mutex::new(Instant::now()));

    // Recv loop helper
    let spawn_recv = |sock: Arc<UdpSocket>,
                      tx_in: mpsc::Sender<Vec<u8>>,
                      metrics: Arc<TunnelMetrics>,
                      last_send: Arc<Mutex<Instant>>,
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
                            Ok((n, _src)) if n >= 12 => {
                                metrics.inc_responses_recv();
                                if let Ok(sent_at) = last_send.try_lock() {
                                    let rtt = sent_at.elapsed().as_millis().min(60_000) as u32;
                                    if rtt > 0 && rtt < 15_000 {
                                        metrics.set_rtt_ms(rtt);
                                    }
                                }
                                if tx_in.send(buf[..n].to_vec()).await.is_err() {
                                    break;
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
        spawn_recv(s, tx_in.clone(), metrics.clone(), last_send.clone(), gen_stop_rx.clone());
    }
    if let Some(s) = active_v6.read().await.clone() {
        spawn_recv(s, tx_in.clone(), metrics.clone(), last_send.clone(), gen_stop_rx.clone());
    }

    tokio::spawn(async move {
        let active_count = resolvers.len().min(spread_count.max(1));
        loop {
            tokio::select! {
                _ = shutdown.changed() => {
                    if *shutdown.borrow() {
                        let _ = gen_stop_tx.send(true);
                        break;
                    }
                }
                Ok(()) = rebind_rx.changed() => {
                    let _ = gen_stop_tx.send(true);
                    let (new_stop_tx, new_stop_rx) = watch::channel(false);
                    gen_stop_tx = new_stop_tx;
                    if has_v4 {
                        if let Ok(s) = UdpSocket::bind("0.0.0.0:0").await {
                            let arc = Arc::new(s);
                            *active_v4.write().await = Some(arc.clone());
                            spawn_recv(arc, tx_in.clone(), metrics.clone(), last_send.clone(), new_stop_rx.clone());
                        }
                    }
                    if has_v6 {
                        if let Ok(s) = UdpSocket::bind("[::]:0").await {
                            let arc = Arc::new(s);
                            *active_v6.write().await = Some(arc.clone());
                            spawn_recv(arc, tx_in.clone(), metrics.clone(), last_send.clone(), new_stop_rx.clone());
                        }
                    }
                }
                maybe_pkt = rx_out.recv() => {
                    let Some(pkt) = maybe_pkt else {
                        let _ = gen_stop_tx.send(true);
                        break;
                    };
                    if let Ok(mut guard) = last_send.try_lock() {
                        *guard = Instant::now();
                    }
                    match mode {
                        ResolverMode::Fanout => {
                            let targets = &resolvers[..active_count];
                            for &target in targets {
                                send_udp_one(&active_v4, &active_v6, target, &pkt).await;
                                metrics.inc_queries_sent();
                            }
                        }
                        ResolverMode::RoundRobin => {
                            let idx = rr_index.fetch_add(1, Ordering::Relaxed) % resolvers.len();
                            let target = resolvers[idx];
                            send_udp_one(&active_v4, &active_v6, target, &pkt).await;
                            metrics.inc_queries_sent();
                        }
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
) {
    let sock = if target.is_ipv6() {
        v6.read().await.clone()
    } else {
        v4.read().await.clone()
    };
    if let Some(s) = sock {
        if let Err(e) = s.send_to(pkt, target).await {
            log::debug!("UDP send_to {target} error: {e}");
        }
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
            let read_task = tokio::spawn(async move {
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
                    if tx_in_clone.send(body).await.is_err() {
                        break;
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
            let read_task = tokio::spawn(async move {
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
                    if tx_in_clone.send(body).await.is_err() {
                        break;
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

fn spawn_doh_transport(
    url: ParsedDohUrl,
    rx_out: mpsc::Receiver<Vec<u8>>,
    tx_in: mpsc::Sender<Vec<u8>>,
    metrics: Arc<TunnelMetrics>,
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
        let mut shutdown = shutdown.clone();

        tokio::spawn(async move {
            loop {
                let pkt = tokio::select! {
                    _ = shutdown.changed() => {
                        if *shutdown.borrow() { break; }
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
                match doh_exchange_once(&url, connector.as_ref(), server_name.as_ref(), &pkt).await {
                    Ok(DohOutcome::Response(resp)) => {
                        metrics.inc_responses_recv();
                        let rtt = started.elapsed().as_millis().min(60_000) as u32;
                        if rtt > 0 {
                            metrics.set_rtt_ms(rtt);
                        }
                        if tx_in.send(resp).await.is_err() {
                            break;
                        }
                    }
                    Ok(DohOutcome::RateLimited(retry_secs)) => {
                        tokio::time::sleep(Duration::from_secs(retry_secs.clamp(1, 30))).await;
                    }
                    Err(e) => {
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

async fn doh_exchange_once(
    url: &ParsedDohUrl,
    connector: Option<&TlsConnector>,
    server_name: Option<&ServerName<'static>>,
    query: &[u8],
) -> Result<DohOutcome, String> {
    let addr = format!("{}:{}", url.host, url.port);
    let tcp = tokio::time::timeout(Duration::from_secs(12), TcpStream::connect(&addr))
        .await
        .map_err(|_| "DoH connect timeout".to_string())?
        .map_err(|e| format!("DoH connect error: {e}"))?;
    let _ = tcp.set_nodelay(true);

    let req = format!(
        "POST {} HTTP/1.1\r\nHost: {}\r\nContent-Type: application/dns-message\r\nAccept: application/dns-message\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        url.path,
        url.host,
        query.len()
    );

    if let (Some(conn), Some(sni)) = (connector, server_name) {
        let mut tls = tokio::time::timeout(Duration::from_secs(12), conn.connect(sni.clone(), tcp))
            .await
            .map_err(|_| "DoH TLS handshake timeout".to_string())?
            .map_err(|e| format!("DoH TLS error: {e}"))?;
        tls.write_all(req.as_bytes())
            .await
            .map_err(|e| format!("DoH write error: {e}"))?;
        tls.write_all(query)
            .await
            .map_err(|e| format!("DoH write body error: {e}"))?;
        tls.flush().await.map_err(|e| format!("DoH flush: {e}"))?;
        read_http_dns_response(&mut tls).await
    } else {
        let mut plain = tcp;
        plain
            .write_all(req.as_bytes())
            .await
            .map_err(|e| format!("DoH write error: {e}"))?;
        plain
            .write_all(query)
            .await
            .map_err(|e| format!("DoH write body error: {e}"))?;
        plain.flush().await.map_err(|e| format!("DoH flush: {e}"))?;
        read_http_dns_response(&mut plain).await
    }
}

async fn read_http_dns_response<S: tokio::io::AsyncRead + Unpin>(
    stream: &mut S,
) -> Result<DohOutcome, String> {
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
        return Ok(DohOutcome::RateLimited(retry));
    }
    if status_code != 200 {
        return Err(format!("DoH HTTP status {status_code}"));
    }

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
    while body.len() < MAX_DNS_PACKET * 2 {
        if let Some(cl) = content_len {
            if body.len() >= cl {
                body.truncate(cl);
                break;
            }
        }
        let n = tokio::time::timeout(Duration::from_secs(5), stream.read(&mut tmp))
            .await
            .unwrap_or(Ok(0))
            .unwrap_or(0);
        if n == 0 {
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
    Ok(DohOutcome::Response(body))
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
    pub error: String,
}

/// Probes a UDP DNS resolver for reachability, RTT, EDNS0/TXT support, and safe QNAME length.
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
                error: e,
            };
        }
    };

    let timeout = Duration::from_millis(timeout_ms.clamp(300, 10_000));
    let base_domain = if domain.trim().is_empty() {
        "example.com"
    } else {
        domain.trim().trim_end_matches('.')
    };

    // 1. Basic TXT + EDNS0 probe
    let probe_name = match DnsName::parse(&format!("p{:04x}.{base_domain}", rand::random::<u16>())) {
        Ok(n) => n,
        Err(e) => {
            return ResolverProbeResult {
                resolver: resolver.to_string(),
                reachable: false,
                supports_edns0: false,
                supports_txt: false,
                rtt_ms: 0,
                max_qname_len: 0,
                error: e,
            };
        }
    };
    let id: u16 = rand::random();
    let msg = DnsMessage::new_query(id, probe_name, RR_TXT, 1232, true).encode();
    let started = Instant::now();
    if let Err(e) = sock.send_to(&msg, target).await {
        return ResolverProbeResult {
            resolver: resolver.to_string(),
            reachable: false,
            supports_edns0: false,
            supports_txt: false,
            rtt_ms: 0,
            max_qname_len: 0,
            error: format!("Send failed: {e}"),
        };
    }

    let mut buf = vec![0u8; MAX_DNS_PACKET];
    let resp = match tokio::time::timeout(timeout, sock.recv_from(&mut buf)).await {
        Ok(Ok((n, _))) => DnsMessage::decode(&buf[..n]).ok(),
        _ => None,
    };
    let rtt_ms = started.elapsed().as_millis().min(60_000) as u32;

    let Some(parsed) = resp else {
        return ResolverProbeResult {
            resolver: resolver.to_string(),
            reachable: false,
            supports_edns0: false,
            supports_txt: false,
            rtt_ms: 0,
            max_qname_len: 0,
            error: "Timeout".to_string(),
        };
    };

    let rcode = parsed.header.rcode();
    // NOERROR(0) or NXDOMAIN(3) both confirm the resolver processed the TXT/EDNS0 query cleanly.
    let ok_rcode = rcode == RCODE_NOERROR || rcode == 3;
    let supports_edns0 = parsed.additionals.iter().any(|r| r.rtype == crate::dns::wire::RR_OPT)
        || ok_rcode;

    // 2. Test long QNAME support (step down from 220 -> 150 -> 101)
    let mut best_qname = 63usize;
    for &target_len in &[220usize, 160, 120, 101] {
        if target_len <= base_domain.len() + 6 {
            continue;
        }
        let needed = target_len - base_domain.len() - 1;
        let mut labels = Vec::new();
        let mut rem = needed;
        while rem > 0 {
            let chunk = rem.min(50);
            let s: String = (0..chunk).map(|i| (b'a' + ((i % 26) as u8)) as char).collect();
            labels.push(s);
            rem = rem.saturating_sub(chunk + 1);
        }
        let qstr = format!("{}.{base_domain}", labels.join("."));
        if let Ok(qname) = DnsName::parse(&qstr) {
            let q = DnsMessage::new_query(rand::random(), qname, RR_TXT, 1232, true).encode();
            if sock.send_to(&q, target).await.is_ok() {
                if let Ok(Ok((n, _))) = tokio::time::timeout(timeout, sock.recv_from(&mut buf)).await {
                    if let Ok(r) = DnsMessage::decode(&buf[..n]) {
                        let rc = r.header.rcode();
                        if rc == RCODE_NOERROR || rc == 3 {
                            best_qname = target_len;
                            break;
                        }
                    }
                }
            }
        }
    }

    ResolverProbeResult {
        resolver: resolver.to_string(),
        reachable: true,
        supports_edns0,
        supports_txt: ok_rcode,
        rtt_ms,
        max_qname_len: best_qname,
        error: String::new(),
    }
}
