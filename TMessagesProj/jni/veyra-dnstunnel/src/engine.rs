use crate::config::{Protocol, TunnelConfig};
use crate::dns::{probe_resolver_udp, DnsTransport, ResolverProbeResult};
use crate::metrics::{TunnelMetrics, TunnelMetricsSnapshot, TunnelState};
use crate::slipstream::{compute_slipstream_mtu, spawn_slipstream_session, SlipstreamSession};
use crate::turbotunnel::dnstt::{spawn_dns_packet_loop, DnsPacketCodec, DnsttCodec};
use crate::turbotunnel::kcp_conn::{spawn_kcp_stream, KcpConfig};
use crate::turbotunnel::noise::client_handshake;
use crate::turbotunnel::noizdns::{spawn_cover_traffic, NoizDnsCodec};
use crate::turbotunnel::smux::{SmuxConfig, SmuxSession};
use crate::turbotunnel::vaydns::VayDnsCodec;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::runtime::Runtime;
use tokio::sync::{watch, RwLock};

const LOCAL_TCP_SESSION_WAIT: Duration = Duration::from_secs(9);

enum RebindHandle {
    DnsTransport(Arc<DnsTransport>),
    Watch(watch::Sender<u64>),
}

impl RebindHandle {
    fn trigger(&self) {
        match self {
            Self::DnsTransport(t) => t.trigger_rebind(),
            Self::Watch(tx) => {
                let next = tx.borrow().wrapping_add(1);
                let _ = tx.send(next);
            }
        }
    }
}

struct ActiveSession {
    shutdown_tx: watch::Sender<bool>,
    rebind: RebindHandle,
    background_tx: watch::Sender<bool>,
    local_port: u16,
}

/// Top-level native DNS tunnel engine owning a dedicated Tokio runtime.
pub struct TunnelEngine {
    rt: Runtime,
    metrics: Arc<TunnelMetrics>,
    active: Mutex<Option<ActiveSession>>,
}

impl TunnelEngine {
    pub fn new() -> Result<Self, String> {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("veyra-dnstunnel")
            .enable_all()
            .build()
            .map_err(|e| format!("Failed to create Tokio runtime: {e}"))?;
        Ok(Self {
            rt,
            metrics: Arc::new(TunnelMetrics::new()),
            active: Mutex::new(None),
        })
    }

    /// Starts the tunnel and returns the actual local loopback TCP port bound.
    pub fn start(&self, config: TunnelConfig) -> Result<u16, String> {
        config.validate()?;
        self.stop();

        self.metrics.reset();
        self.metrics.set_state(TunnelState::Starting);

        match config.protocol {
            Protocol::Dnstt | Protocol::Noizdns | Protocol::Vaydns => {
                self.start_turbotunnel(config)
            }
            Protocol::Slipstream => self.start_slipstream(config),
        }
    }

    fn build_turbotunnel_codec(config: &TunnelConfig) -> Result<Arc<dyn DnsPacketCodec>, String> {
        match config.protocol {
            Protocol::Dnstt => Ok(Arc::new(DnsttCodec::new(config)?)),
            Protocol::Noizdns => Ok(Arc::new(NoizDnsCodec::new(config)?)),
            Protocol::Vaydns => Ok(Arc::new(VayDnsCodec::new(config)?)),
            Protocol::Slipstream => unreachable!(),
        }
    }

    fn start_turbotunnel(&self, config: TunnelConfig) -> Result<u16, String> {
        let pubkey = config.decoded_pubkey()?;
        // Validate codec/domain configuration up front and record effective MTU.
        let initial_codec = Self::build_turbotunnel_codec(&config)?;
        let mtu = initial_codec.effective_mtu();
        self.metrics.set_effective_mtu(mtu);

        let smux_cfg = match config.protocol {
            Protocol::Vaydns => SmuxConfig {
                keepalive_interval: Duration::from_millis(config.vaydns_keepalive_ms.max(2000)),
                keepalive_timeout: Duration::from_millis(config.vaydns_idle_timeout_ms.max(45_000)),
            },
            _ => SmuxConfig::default(),
        };

        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let (background_tx, background_rx) = watch::channel(false);
        let metrics = self.metrics.clone();

        let (listener, local_port, transport) = self.rt.block_on(async {
            let listener = bind_local_tcp(&config.listen_host, config.listen_port).await?;
            let port = listener
                .local_addr()
                .map_err(|e| format!("local_addr failed: {e}"))?
                .port();
            let transport = Arc::new(
                DnsTransport::connect(&config, metrics.clone(), shutdown_rx.clone()).await?,
            );
            Ok::<_, String>((listener, port, transport))
        })?;

        if config.protocol == Protocol::Noizdns && config.cover_traffic {
            let t_cov = transport.clone();
            let s_cov = shutdown_rx.clone();
            self.rt.spawn(async move {
                spawn_cover_traffic(t_cov, s_cov);
            });
        }

        self.metrics.set_local_port(local_port);
        self.metrics.set_state(TunnelState::Connecting);

        let shared_session: Arc<RwLock<Option<Arc<SmuxSession>>>> = Arc::new(RwLock::new(None));
        let session_notify = Arc::new(tokio::sync::Notify::new());

        // Session maintainer: establishes KCP -> Noise_NK -> smux v2 and reconnects automatically
        // with a fresh random ClientID on each attempt so dnstt-server creates a clean KCP session.
        let maint_session = shared_session.clone();
        let maint_notify = session_notify.clone();
        let maint_transport = transport.clone();
        let maint_metrics = self.metrics.clone();
        let maint_bg = background_rx;
        let maint_cfg = config.clone();
        let mut maint_shutdown = shutdown_rx.clone();

        self.rt.spawn(async move {
            let mut retry_delay = Duration::from_millis(250);
            let mut pending_codec = Some(initial_codec);
            let mut attempt: u32 = 0;
            loop {
                if *maint_shutdown.borrow() {
                    break;
                }
                if attempt > 0 {
                    // Rebind sockets & drain stale DNS packets before re-handshaking so a dead
                    // NAT mapping or interface change never blackholes subsequent retries.
                    maint_transport.trigger_rebind();
                    maint_transport.drain_incoming().await;
                }
                attempt = attempt.saturating_add(1);

                let codec = match pending_codec.take() {
                    Some(c) => c,
                    None => match Self::build_turbotunnel_codec(&maint_cfg) {
                        Ok(c) => c,
                        Err(e) => {
                            maint_metrics.set_error(e);
                            maint_metrics.set_state(TunnelState::Error);
                            break;
                        }
                    },
                };
                let session_mtu = codec.effective_mtu();

                maint_metrics.set_state(TunnelState::Connecting);
                let (sess_stop_tx, sess_stop_rx) = watch::channel(false);

                // Forward global shutdown into per-session shutdown.
                let mut global_rx = maint_shutdown.clone();
                let fwd_tx = sess_stop_tx.clone();
                let fwd_task = tokio::spawn(async move {
                    while global_rx.changed().await.is_ok() {
                        if *global_rx.borrow() {
                            let _ = fwd_tx.send(true);
                            break;
                        }
                    }
                });

                let (kcp_tx, kcp_rx, kcp_rx_packets) = spawn_dns_packet_loop(
                    maint_transport.clone(),
                    codec,
                    &maint_cfg,
                    maint_bg.clone(),
                    maint_transport.subscribe_rebind(),
                    sess_stop_rx.clone(),
                );
                let conv: u32 = rand::random::<u32>() | 1;
                let kcp_stream = match spawn_kcp_stream(
                    KcpConfig::dnstt_default(conv, session_mtu),
                    kcp_tx,
                    kcp_rx,
                    sess_stop_rx.clone(),
                ) {
                    Ok(s) => s,
                    Err(e) => {
                        maint_metrics.set_error(e);
                        maint_metrics.set_state(TunnelState::Error);
                        let _ = sess_stop_tx.send(true);
                        fwd_task.abort();
                        break;
                    }
                };

                let (kr, kw) = tokio::io::split(kcp_stream);
                let hs_res = tokio::select! {
                    _ = maint_shutdown.changed() => {
                        let _ = sess_stop_tx.send(true);
                        fwd_task.abort();
                        break;
                    }
                    res = tokio::time::timeout(
                        Duration::from_secs(15),
                        client_handshake(kr, kw, &pubkey),
                    ) => res,
                };

                match hs_res {
                    Ok(Ok((nr, nw))) => {
                        retry_delay = Duration::from_millis(250);
                        log::info!(
                            "TurboTunnel connected (conv={conv:#x}, mtu={session_mtu}, proto={:?})",
                            maint_cfg.protocol
                        );
                        let smux =
                            SmuxSession::client_with_config(nr, nw, smux_cfg, sess_stop_rx.clone());
                        *maint_session.write().await = Some(smux.clone());
                        maint_metrics.clear_error();
                        maint_metrics.set_state(TunnelState::Connected);
                        maint_notify.notify_waiters();

                        let mut monitor_rebind_rx = maint_transport.subscribe_rebind();
                        let mut rebind_verify: Option<(Instant, u64)> = None;
                        let mut monitor_tick = tokio::time::interval(Duration::from_millis(200));
                        monitor_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

                        // Monitor session health until closed, post-rebind liveness fails, or shutdown
                        loop {
                            if *maint_shutdown.borrow() || smux.is_closed() {
                                break;
                            }
                            tokio::select! {
                                _ = maint_shutdown.changed() => {
                                    if *maint_shutdown.borrow() {
                                        break;
                                    }
                                }
                                Ok(()) = monitor_rebind_rx.changed() => {
                                    // Probe KCP round-trip on the rebound socket so a broken
                                    // VPN/interface handover reconnects within ~8s instead of
                                    // waiting up to 60s for KCP stall timeout.
                                    smux.send_keepalive();
                                    let baseline = kcp_rx_packets.load(Ordering::Relaxed);
                                    rebind_verify = Some((Instant::now() + Duration::from_secs(8), baseline));
                                }
                                _ = monitor_tick.tick() => {
                                    if let Some((deadline, baseline)) = rebind_verify {
                                        if kcp_rx_packets.load(Ordering::Relaxed) > baseline {
                                            rebind_verify = None;
                                        } else if Instant::now() >= deadline {
                                            log::warn!(
                                                "TurboTunnel post-rebind liveness timed out (conv={conv:#x}); forcing fresh reconnect"
                                            );
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                        if !*maint_shutdown.borrow() {
                            log::warn!("TurboTunnel session (conv={conv:#x}) closed, reconnecting with fresh client_id");
                        }
                        *maint_session.write().await = None;
                    }
                    Ok(Err(e)) => {
                        log::warn!("TurboTunnel handshake failed (conv={conv:#x}): {e}");
                        maint_metrics.set_error(format!("Handshake failed: {e}"));
                        maint_metrics.set_state(TunnelState::Reconnecting);
                    }
                    Err(_) => {
                        log::warn!("TurboTunnel handshake timed out (conv={conv:#x})");
                        maint_metrics.set_error("Handshake timed out (check resolver/domain/pubkey)");
                        maint_metrics.set_state(TunnelState::Reconnecting);
                    }
                }

                let _ = sess_stop_tx.send(true);
                fwd_task.abort();

                if *maint_shutdown.borrow() {
                    break;
                }
                let mut retry_rebind_rx = maint_transport.subscribe_rebind();
                tokio::select! {
                    _ = maint_shutdown.changed() => {
                        if *maint_shutdown.borrow() { break; }
                    }
                    Ok(()) = retry_rebind_rx.changed() => {
                        retry_delay = Duration::from_millis(250);
                    }
                    _ = tokio::time::sleep(retry_delay) => {
                        retry_delay = (retry_delay * 2).min(Duration::from_secs(4));
                    }
                }
            }
            *maint_session.write().await = None;
            maint_metrics.set_state(TunnelState::Stopped);
        });

        // Local TCP accept loop forwarding each tgnet SOCKS5 connection into a smux stream.
        let accept_session = shared_session;
        let accept_notify = session_notify;
        let accept_metrics = self.metrics.clone();
        let mut accept_shutdown = shutdown_rx;

        self.rt.spawn(async move {
            loop {
                tokio::select! {
                    _ = accept_shutdown.changed() => {
                        if *accept_shutdown.borrow() { break; }
                    }
                    res = listener.accept() => {
                        let Ok((tcp, _peer)) = res else { break; };
                        let _ = tcp.set_nodelay(true);
                        let sess_lock = accept_session.clone();
                        let notify = accept_notify.clone();
                        let metrics = accept_metrics.clone();
                        let stop = accept_shutdown.clone();
                        tokio::spawn(async move {
                            handle_local_tcp(tcp, sess_lock, notify, metrics, stop).await;
                        });
                    }
                }
            }
        });

        if let Ok(mut guard) = self.active.lock() {
            *guard = Some(ActiveSession {
                shutdown_tx,
                rebind: RebindHandle::DnsTransport(transport),
                background_tx,
                local_port,
            });
        }

        Ok(local_port)
    }

    fn start_slipstream(&self, config: TunnelConfig) -> Result<u16, String> {
        let mtu = compute_slipstream_mtu(&config.domain, config.max_payload)?;
        self.metrics.set_effective_mtu(mtu);

        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let (rebind_tx, rebind_rx) = watch::channel(0u64);
        let (background_tx, background_rx) = watch::channel(false);

        let (listener, local_port) = self.rt.block_on(async {
            let listener = bind_local_tcp(&config.listen_host, config.listen_port).await?;
            let port = listener
                .local_addr()
                .map_err(|e| format!("local_addr failed: {e}"))?
                .port();
            Ok::<_, String>((listener, port))
        })?;

        self.metrics.set_local_port(local_port);
        self.metrics.set_state(TunnelState::Connecting);

        let shared_session: Arc<RwLock<Option<SlipstreamSession>>> = Arc::new(RwLock::new(None));
        let session_notify = Arc::new(tokio::sync::Notify::new());

        let maint_session = shared_session.clone();
        let maint_notify = session_notify.clone();
        let maint_metrics = self.metrics.clone();
        let maint_bg = background_rx;
        let maint_cfg = config.clone();
        let maint_rebind = rebind_rx;
        let mut maint_shutdown = shutdown_rx.clone();

        self.rt.spawn(async move {
            let mut retry_delay = Duration::from_millis(400);
            loop {
                if *maint_shutdown.borrow() {
                    break;
                }
                maint_metrics.set_state(TunnelState::Connecting);
                let (sess_stop_tx, sess_stop_rx) = watch::channel(false);

                let mut global_rx = maint_shutdown.clone();
                let fwd_tx = sess_stop_tx.clone();
                let fwd_task = tokio::spawn(async move {
                    while global_rx.changed().await.is_ok() {
                        if *global_rx.borrow() {
                            let _ = fwd_tx.send(true);
                            break;
                        }
                    }
                });

                let (session, ready_rx) = spawn_slipstream_session(
                    maint_cfg.clone(),
                    maint_metrics.clone(),
                    maint_bg.clone(),
                    maint_rebind.clone(),
                    sess_stop_rx,
                );

                let hs_res = tokio::select! {
                    _ = maint_shutdown.changed() => {
                        let _ = sess_stop_tx.send(true);
                        fwd_task.abort();
                        break;
                    }
                    res = ready_rx => res,
                };

                match hs_res {
                    Ok(Ok(())) => {
                        retry_delay = Duration::from_millis(400);
                        *maint_session.write().await = Some(session.clone());
                        maint_metrics.clear_error();
                        maint_metrics.set_state(TunnelState::Connected);
                        maint_notify.notify_waiters();

                        loop {
                            if *maint_shutdown.borrow() || session.is_closed() {
                                break;
                            }
                            tokio::time::sleep(Duration::from_millis(300)).await;
                        }
                        *maint_session.write().await = None;
                    }
                    Ok(Err(e)) => {
                        maint_metrics.set_error(e);
                        maint_metrics.set_state(TunnelState::Reconnecting);
                    }
                    Err(_) => {
                        maint_metrics.set_error("Slipstream session terminated unexpectedly");
                        maint_metrics.set_state(TunnelState::Reconnecting);
                    }
                }

                let _ = sess_stop_tx.send(true);
                fwd_task.abort();

                if *maint_shutdown.borrow() {
                    break;
                }
                let mut retry_rebind_rx = maint_rebind.clone();
                retry_rebind_rx.borrow_and_update();
                tokio::select! {
                    _ = maint_shutdown.changed() => {
                        if *maint_shutdown.borrow() { break; }
                    }
                    Ok(()) = retry_rebind_rx.changed() => {
                        retry_delay = Duration::from_millis(400);
                    }
                    _ = tokio::time::sleep(retry_delay) => {
                        retry_delay = (retry_delay * 2).min(Duration::from_secs(5));
                    }
                }
            }
            *maint_session.write().await = None;
            maint_metrics.set_state(TunnelState::Stopped);
        });

        let accept_session = shared_session;
        let accept_notify = session_notify;
        let accept_metrics = self.metrics.clone();
        let mut accept_shutdown = shutdown_rx;

        self.rt.spawn(async move {
            loop {
                tokio::select! {
                    _ = accept_shutdown.changed() => {
                        if *accept_shutdown.borrow() { break; }
                    }
                    res = listener.accept() => {
                        let Ok((tcp, _peer)) = res else { break; };
                        let _ = tcp.set_nodelay(true);
                        let sess_lock = accept_session.clone();
                        let notify = accept_notify.clone();
                        let metrics = accept_metrics.clone();
                        let stop = accept_shutdown.clone();
                        tokio::spawn(async move {
                            handle_local_tcp_slipstream(tcp, sess_lock, notify, metrics, stop).await;
                        });
                    }
                }
            }
        });

        if let Ok(mut guard) = self.active.lock() {
            *guard = Some(ActiveSession {
                shutdown_tx,
                rebind: RebindHandle::Watch(rebind_tx),
                background_tx,
                local_port,
            });
        }

        Ok(local_port)
    }

    pub fn stop(&self) {
        if let Ok(mut guard) = self.active.lock() {
            if let Some(session) = guard.take() {
                let _ = session.shutdown_tx.send(true);
            }
        }
        self.metrics.set_state(TunnelState::Stopped);
        self.metrics.set_local_port(0);
    }

    pub fn is_running(&self) -> bool {
        if let Ok(guard) = self.active.lock() {
            if guard.is_some() {
                return self.metrics.state() != TunnelState::Stopped;
            }
        }
        false
    }

    pub fn local_port(&self) -> u16 {
        self.active
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|s| s.local_port))
            .unwrap_or(0)
    }

    pub fn set_background(&self, is_bg: bool) {
        if let Ok(guard) = self.active.lock() {
            if let Some(s) = guard.as_ref() {
                let _ = s.background_tx.send(is_bg);
            }
        }
    }

    pub fn rebind_network(&self) {
        if let Ok(guard) = self.active.lock() {
            if let Some(s) = guard.as_ref() {
                s.rebind.trigger();
            }
        }
    }

    pub fn metrics_snapshot(&self) -> TunnelMetricsSnapshot {
        self.metrics.snapshot()
    }

    pub fn metrics_json(&self) -> String {
        serde_json::to_string(&self.metrics.snapshot()).unwrap_or_else(|_| "{}".to_string())
    }

    pub fn last_error(&self) -> String {
        self.metrics.last_error()
    }

    pub fn probe_resolver(&self, resolver: &str, domain: &str, timeout_ms: u64) -> ResolverProbeResult {
        self.rt
            .block_on(probe_resolver_udp(resolver, domain, timeout_ms))
    }
}

async fn bind_local_tcp(host: &str, preferred_port: u16) -> Result<TcpListener, String> {
    let bind_host = if host.trim().is_empty() {
        "127.0.0.1"
    } else {
        host.trim()
    };
    if preferred_port == 0 {
        return TcpListener::bind((bind_host, 0u16))
            .await
            .map_err(|e| format!("Failed to bind local TCP listener: {e}"));
    }
    for offset in 0..50u16 {
        let port = preferred_port.saturating_add(offset);
        if port == 0 {
            continue;
        }
        if let Ok(listener) = TcpListener::bind((bind_host, port)).await {
            return Ok(listener);
        }
    }
    TcpListener::bind((bind_host, 0u16))
        .await
        .map_err(|e| format!("Failed to bind fallback local TCP port: {e}"))
}

async fn handle_local_tcp(
    tcp: TcpStream,
    session_lock: Arc<RwLock<Option<Arc<SmuxSession>>>>,
    notify: Arc<tokio::sync::Notify>,
    metrics: Arc<TunnelMetrics>,
    mut shutdown: watch::Receiver<bool>,
) {
    // Wait up to LOCAL_TCP_SESSION_WAIT (9s, below tgnet's 12s connect_timeout) for a live session.
    let wait_deadline = Instant::now() + LOCAL_TCP_SESSION_WAIT;
    let session = loop {
        if *shutdown.borrow() || metrics.state() == TunnelState::Error {
            return;
        }
        if let Some(s) = session_lock.read().await.clone() {
            if !s.is_closed() {
                break s;
            }
        }
        let now = Instant::now();
        if now >= wait_deadline {
            return;
        }
        let notified = notify.notified();
        tokio::select! {
            _ = shutdown.changed() => return,
            res = tokio::time::timeout(wait_deadline - now, notified) => {
                if res.is_err() {
                    return;
                }
            }
        }
    };

    let Ok(smux_stream) = session.open_stream().await else {
        return;
    };
    metrics.inc_streams();

    let (mut tcp_r, mut tcp_w) = tcp.into_split();
    let (mut smux_r, smux_w) = smux_stream.split();

    let m_up = metrics.clone();
    let mut stop_up = shutdown.clone();
    let mut upload = tokio::spawn(async move {
        let mut buf = vec![0u8; 16_384];
        let mut tcp_err = false;
        loop {
            let n = tokio::select! {
                _ = stop_up.changed() => break,
                res = tcp_r.read(&mut buf) => match res {
                    Ok(0) => break,
                    Err(_) => {
                        tcp_err = true;
                        break;
                    }
                    Ok(n) => n,
                }
            };
            if smux_w.write_all(&buf[..n]).await.is_err() {
                break;
            }
            m_up.add_tx(n as u64);
        }
        smux_w.close().await;
        tcp_err
    });

    let m_down = metrics.clone();
    let mut download = tokio::spawn(async move {
        let mut buf = vec![0u8; 16_384];
        let mut tcp_err = false;
        loop {
            let n = tokio::select! {
                _ = shutdown.changed() => break,
                res = smux_r.read(&mut buf) => match res {
                    Ok(0) | Err(_) => break,
                    Ok(n) => n,
                }
            };
            if tcp_w.write_all(&buf[..n]).await.is_err() {
                tcp_err = true;
                break;
            }
            m_down.add_rx(n as u64);
        }
        let _ = tcp_w.shutdown().await;
        tcp_err
    });

    tokio::select! {
        up_res = &mut upload => {
            let tcp_err = up_res.unwrap_or(true);
            if tcp_err {
                download.abort();
            } else if tokio::time::timeout(Duration::from_secs(5), &mut download).await.is_err() {
                download.abort();
            }
        }
        down_res = &mut download => {
            let tcp_err = down_res.unwrap_or(true);
            if tcp_err {
                upload.abort();
            } else if tokio::time::timeout(Duration::from_secs(5), &mut upload).await.is_err() {
                upload.abort();
            }
        }
    }
    metrics.dec_streams();
}

async fn handle_local_tcp_slipstream(
    tcp: TcpStream,
    session_lock: Arc<RwLock<Option<SlipstreamSession>>>,
    notify: Arc<tokio::sync::Notify>,
    metrics: Arc<TunnelMetrics>,
    mut shutdown: watch::Receiver<bool>,
) {
    let wait_deadline = Instant::now() + LOCAL_TCP_SESSION_WAIT;
    let session = loop {
        if *shutdown.borrow() || metrics.state() == TunnelState::Error {
            return;
        }
        if let Some(s) = session_lock.read().await.clone() {
            if !s.is_closed() {
                break s;
            }
        }
        let now = Instant::now();
        if now >= wait_deadline {
            return;
        }
        let notified = notify.notified();
        tokio::select! {
            _ = shutdown.changed() => return,
            res = tokio::time::timeout(wait_deadline - now, notified) => {
                if res.is_err() {
                    return;
                }
            }
        }
    };

    let Ok(quic_stream) = session.open_stream().await else {
        return;
    };
    metrics.inc_streams();

    let (mut tcp_r, mut tcp_w) = tcp.into_split();
    let (mut qr, qw) = quic_stream.split();

    let m_up = metrics.clone();
    let mut stop_up = shutdown.clone();
    let mut upload = tokio::spawn(async move {
        let mut buf = vec![0u8; 16_384];
        let mut tcp_err = false;
        loop {
            let n = tokio::select! {
                _ = stop_up.changed() => break,
                res = tcp_r.read(&mut buf) => match res {
                    Ok(0) => break,
                    Err(_) => {
                        tcp_err = true;
                        break;
                    }
                    Ok(n) => n,
                }
            };
            if qw.write_all(&buf[..n]).await.is_err() {
                break;
            }
            m_up.add_tx(n as u64);
        }
        qw.close().await;
        tcp_err
    });

    let m_down = metrics.clone();
    let mut download = tokio::spawn(async move {
        let mut buf = vec![0u8; 16_384];
        let mut tcp_err = false;
        loop {
            let n = tokio::select! {
                _ = shutdown.changed() => break,
                res = qr.read(&mut buf) => match res {
                    Ok(0) | Err(_) => break,
                    Ok(n) => n,
                }
            };
            if tcp_w.write_all(&buf[..n]).await.is_err() {
                tcp_err = true;
                break;
            }
            m_down.add_rx(n as u64);
        }
        let _ = tcp_w.shutdown().await;
        tcp_err
    });

    tokio::select! {
        up_res = &mut upload => {
            let tcp_err = up_res.unwrap_or(true);
            if tcp_err {
                download.abort();
            } else if tokio::time::timeout(Duration::from_secs(5), &mut download).await.is_err() {
                download.abort();
            }
        }
        down_res = &mut download => {
            let tcp_err = down_res.unwrap_or(true);
            if tcp_err {
                upload.abort();
            } else if tokio::time::timeout(Duration::from_secs(5), &mut upload).await.is_err() {
                upload.abort();
            }
        }
    }
    metrics.dec_streams();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::{DnsTransportMode, ResolverEntry, ResolverMode};
    use crate::dns::wire::{
        base32_decode, encode_rdata_txt, DnsHeader, DnsMessage, DnsName, DnsRecord, CLASS_IN,
        RR_TXT,
    };
    use crate::turbotunnel::dnstt::pack_length_prefixed_packets;
    use crate::turbotunnel::noise::{generate_keypair, server_handshake};
    use std::collections::VecDeque;
    use tokio::net::UdpSocket;
    use tokio::sync::mpsc;

    /// End-to-end integration test:
    /// Local TCP client -> TunnelEngine (DNSTT UDP -> KCP -> Noise_NK -> smux v2)
    /// -> Real UDP loopback Mock DNSTT server -> Echo backend (simulating SOCKS5 server).
    #[test]
    fn dnstt_end_to_end_udp_loopback() {
        let kp = generate_keypair().unwrap();
        let engine = TunnelEngine::new().unwrap();

        let (server_stop_tx, mut server_stop_rx) = watch::channel(false);
        let server_addr = engine.rt.block_on(async {
            let sock = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let addr = sock.local_addr().unwrap();
            let domain = DnsName::parse("t.test.local").unwrap();
            let privkey = kp.private;

            // Spawn mock DNSTT server handling full DNS -> KCP -> Noise_NK -> smux v2!
            tokio::spawn(async move {
                let mut buf = vec![0u8; 4096];
                let mut session_started = false;
                let (kcp_in_tx, mut kcp_in_rx_opt) = {
                    let (tx, rx) = mpsc::channel::<Vec<u8>>(256);
                    (tx, Some(rx))
                };
                let (kcp_out_tx, mut kcp_out_rx) = mpsc::channel::<Vec<u8>>(256);
                let mut out_queue: VecDeque<Vec<u8>> = VecDeque::new();

                loop {
                    while let Ok(p) = kcp_out_rx.try_recv() {
                        out_queue.push_back(p);
                    }
                    let (n, peer) = tokio::select! {
                        _ = server_stop_rx.changed() => {
                            if *server_stop_rx.borrow() { break; }
                            continue;
                        }
                        res = sock.recv_from(&mut buf) => match res {
                            Ok(v) => v,
                            Err(_) => break,
                        }
                    };
                    let Ok(q) = DnsMessage::decode(&buf[..n]) else {
                        continue;
                    };
                    if q.questions.is_empty() {
                        continue;
                    }
                    let qname = &q.questions[0].name;
                    let Some(prefix) = qname.trim_suffix(&domain) else {
                        continue;
                    };
                    let b32: Vec<u8> = prefix.into_iter().flatten().collect();
                    let Ok(raw) = base32_decode(&b32) else {
                        continue;
                    };
                    if raw.len() < 9 {
                        continue;
                    }
                    // Parse padding prefix + optional data packet
                    let mut pos = 8usize;
                    let mut incoming_kcp: Option<Vec<u8>> = None;
                    while pos < raw.len() {
                        let tag = raw[pos];
                        pos += 1;
                        if tag >= 224 {
                            let skip = (tag - 224) as usize;
                            pos += skip;
                        } else {
                            let plen = tag as usize;
                            if pos + plen <= raw.len() {
                                incoming_kcp = Some(raw[pos..pos + plen].to_vec());
                            }
                            pos += plen;
                        }
                    }

                    if let Some(pkt) = incoming_kcp {
                        if !session_started && pkt.len() >= 4 {
                            session_started = true;
                            let conv = u32::from_le_bytes([pkt[0], pkt[1], pkt[2], pkt[3]]);
                            let kcp_rx = kcp_in_rx_opt.take().unwrap();
                            let s_stop = server_stop_rx.clone();
                            let kcp_stream = spawn_kcp_stream(
                                KcpConfig::dnstt_default(conv, 120),
                                kcp_out_tx.clone(),
                                kcp_rx,
                                s_stop.clone(),
                            )
                            .unwrap();
                            tokio::spawn(async move {
                                let (kr, kw) = tokio::io::split(kcp_stream);
                                if let Ok((nr, nw)) = server_handshake(kr, kw, &privkey).await {
                                    let smux = SmuxSession::server(nr, nw, s_stop);
                                    while let Some(mut st) = smux.accept_stream().await {
                                        tokio::spawn(async move {
                                            let mut b = vec![0u8; 4096];
                                            loop {
                                                match st.read(&mut b).await {
                                                    Ok(0) | Err(_) => break,
                                                    Ok(m) => {
                                                        if st.write_all(&b[..m]).await.is_err() {
                                                            break;
                                                        }
                                                    }
                                                }
                                            }
                                            st.close().await;
                                        });
                                    }
                                }
                            });
                        }
                        let _ = kcp_in_tx.send(pkt).await;
                    }

                    // Give KCP a tiny moment to emit ACKs / responses
                    tokio::time::sleep(Duration::from_millis(2)).await;
                    while let Ok(p) = kcp_out_rx.try_recv() {
                        out_queue.push_back(p);
                    }

                    let mut batch: Vec<Vec<u8>> = Vec::new();
                    let mut batch_bytes = 0usize;
                    while let Some(front) = out_queue.front() {
                        if batch_bytes + 2 + front.len() > 900 && !batch.is_empty() {
                            break;
                        }
                        let item = out_queue.pop_front().unwrap();
                        batch_bytes += 2 + item.len();
                        batch.push(item);
                    }
                    let refs: Vec<&[u8]> = batch.iter().map(|v| v.as_slice()).collect();
                    let packed = pack_length_prefixed_packets(&refs);

                    let resp = DnsMessage {
                        header: DnsHeader {
                            id: q.header.id,
                            flags: 0x8180,
                        },
                        questions: q.questions.clone(),
                        answers: vec![DnsRecord {
                            name: qname.clone(),
                            rtype: RR_TXT,
                            rclass: CLASS_IN,
                            ttl: 0,
                            rdata: encode_rdata_txt(&packed),
                            rdata_offset: 0,
                        }],
                        authorities: Vec::new(),
                        additionals: Vec::new(),
                    };
                    let _ = sock.send_to(&resp.encode(), peer).await;
                }
            });
            addr
        });

        let cfg = TunnelConfig {
            protocol: Protocol::Dnstt,
            domain: "t.test.local".to_string(),
            pubkey_hex: hex::encode(kp.public),
            resolvers: vec![ResolverEntry {
                address: server_addr.to_string(),
                authoritative: false,
            }],
            transport: DnsTransportMode::Udp,
            doh_url: String::new(),
            dot_sni: String::new(),
            resolver_mode: ResolverMode::RoundRobin,
            rr_spread_count: 1,
            authoritative: false,
            listen_host: "127.0.0.1".to_string(),
            listen_port: 0,
            edns0_size: 1232,
            max_payload: 0,
            init_poll_ms: 25,
            max_poll_ms: 200,
            poll_limit: 8,
            noiz_zero_pad: true,
            stealth_mode: false,
            poll_jitter: false,
            burst_mode: false,
            cover_traffic: false,
            vaydns_compat: false,
            vaydns_client_id_len: 2,
            vaydns_rr_type: "txt".to_string(),
            vaydns_max_qname_len: 101,
            vaydns_max_num_labels: 0,
            vaydns_rps: 0,
            vaydns_keepalive_ms: 5000,
            vaydns_idle_timeout_ms: 45000,
            vaydns_udp_timeout_ms: 10000,
            congestion_control: "bbr".to_string(),
            keep_alive_ms: 5000,
            idle_poll_ms: 1000,
            idle_timeout_ms: 60000,
            gso_enabled: false,
            pinned_cert_pem: String::new(),
        };

        let local_port = engine.start(cfg).unwrap();
        assert!(local_port > 0);

        // Connect to local loopback port (as tgnet SOCKS5 client would) and verify bidirectional echo!
        engine.rt.block_on(async {
            let mut tcp = TcpStream::connect(("127.0.0.1", local_port)).await.unwrap();
            let msg = b"\x05\x01\x00hello-veyra-native-dnstt-socks5-tunnel!";
            tcp.write_all(msg).await.unwrap();
            let mut got = vec![0u8; msg.len()];
            tokio::time::timeout(Duration::from_secs(10), tcp.read_exact(&mut got))
                .await
                .expect("Timed out waiting for tunneled response")
                .unwrap();
            assert_eq!(&got, msg);
        });

        let snap = engine.metrics_snapshot();
        assert_eq!(snap.state, TunnelState::Connected);
        assert!(snap.tx_bytes > 0);
        assert!(snap.rx_bytes > 0);
        assert!(snap.queries_sent > 0);
        assert!(snap.responses_recv > 0);

        engine.stop();
        let _ = server_stop_tx.send(true);
    }

    #[test]
    fn vaydns_compact_cname_end_to_end_udp_loopback() {
        use crate::dns::wire::{encode_rdata_name_payload, RR_CNAME};

        let kp = generate_keypair().unwrap();
        let engine = TunnelEngine::new().unwrap();
        let (server_stop_tx, mut server_stop_rx) = watch::channel(false);

        let server_addr = engine.rt.block_on(async {
            let sock = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let addr = sock.local_addr().unwrap();
            let domain = DnsName::parse("v.test.local").unwrap();
            let privkey = kp.private;

            tokio::spawn(async move {
                let mut buf = vec![0u8; 4096];
                let mut session_started = false;
                let (kcp_in_tx, mut kcp_in_rx_opt) = {
                    let (tx, rx) = mpsc::channel::<Vec<u8>>(256);
                    (tx, Some(rx))
                };
                let (kcp_out_tx, mut kcp_out_rx) = mpsc::channel::<Vec<u8>>(256);
                let mut out_queue: VecDeque<Vec<u8>> = VecDeque::new();

                loop {
                    while let Ok(p) = kcp_out_rx.try_recv() {
                        out_queue.push_back(p);
                    }
                    let (n, peer) = tokio::select! {
                        _ = server_stop_rx.changed() => {
                            if *server_stop_rx.borrow() { break; }
                            continue;
                        }
                        res = sock.recv_from(&mut buf) => match res {
                            Ok(v) => v,
                            Err(_) => break,
                        }
                    };
                    let Ok(q) = DnsMessage::decode(&buf[..n]) else { continue; };
                    if q.questions.is_empty() || q.questions[0].qtype != RR_CNAME {
                        continue;
                    }
                    let qname = &q.questions[0].name;
                    let Some(prefix) = qname.trim_suffix(&domain) else { continue; };
                    let b32: Vec<u8> = prefix.into_iter().flatten().collect();
                    let Ok(raw) = base32_decode(&b32) else { continue; };
                    // VayDNS compact: [ClientID:2][DataLen:1][Data] vs poll [ClientID:2][Nonce:4]
                    if raw.len() >= 3 {
                        let plen = raw[2] as usize;
                        if raw.len() == 3 + plen && plen > 0 {
                            let pkt = raw[3..3 + plen].to_vec();
                            if !session_started && pkt.len() >= 4 {
                                session_started = true;
                                let conv = u32::from_le_bytes([pkt[0], pkt[1], pkt[2], pkt[3]]);
                                let kcp_rx = kcp_in_rx_opt.take().unwrap();
                                let s_stop = server_stop_rx.clone();
                                let kcp_stream = spawn_kcp_stream(
                                    KcpConfig::dnstt_default(conv, 80),
                                    kcp_out_tx.clone(),
                                    kcp_rx,
                                    s_stop.clone(),
                                )
                                .unwrap();
                                tokio::spawn(async move {
                                    let (kr, kw) = tokio::io::split(kcp_stream);
                                    if let Ok((nr, nw)) = server_handshake(kr, kw, &privkey).await {
                                        let smux = SmuxSession::server(nr, nw, s_stop);
                                        while let Some(mut st) = smux.accept_stream().await {
                                            tokio::spawn(async move {
                                                let mut b = vec![0u8; 4096];
                                                loop {
                                                    match st.read(&mut b).await {
                                                        Ok(0) | Err(_) => break,
                                                        Ok(m) => {
                                                            if st.write_all(&b[..m]).await.is_err() {
                                                                break;
                                                            }
                                                        }
                                                    }
                                                }
                                                st.close().await;
                                            });
                                        }
                                    }
                                });
                            }
                            let _ = kcp_in_tx.send(pkt).await;
                        }
                    }

                    tokio::time::sleep(Duration::from_millis(2)).await;
                    while let Ok(p) = kcp_out_rx.try_recv() {
                        out_queue.push_back(p);
                    }

                    // CNAME response holds <= ~130 raw bytes cleanly
                    let mut batch: Vec<Vec<u8>> = Vec::new();
                    let mut batch_bytes = 0usize;
                    while let Some(front) = out_queue.front() {
                        if batch_bytes + 2 + front.len() > 120 && !batch.is_empty() {
                            break;
                        }
                        if batch_bytes + 2 + front.len() > 130 {
                            break;
                        }
                        let item = out_queue.pop_front().unwrap();
                        batch_bytes += 2 + item.len();
                        batch.push(item);
                    }
                    let refs: Vec<&[u8]> = batch.iter().map(|v| v.as_slice()).collect();
                    let packed = pack_length_prefixed_packets(&refs);
                    let Ok(rdata) = encode_rdata_name_payload(&packed, &domain) else {
                        continue;
                    };

                    let resp = DnsMessage {
                        header: DnsHeader {
                            id: q.header.id,
                            flags: 0x8180,
                        },
                        questions: q.questions.clone(),
                        answers: vec![DnsRecord {
                            name: qname.clone(),
                            rtype: RR_CNAME,
                            rclass: CLASS_IN,
                            ttl: 0,
                            rdata,
                            rdata_offset: 0,
                        }],
                        authorities: Vec::new(),
                        additionals: Vec::new(),
                    };
                    let _ = sock.send_to(&resp.encode(), peer).await;
                }
            });
            addr
        });

        let cfg = TunnelConfig {
            protocol: Protocol::Vaydns,
            domain: "v.test.local".to_string(),
            pubkey_hex: hex::encode(kp.public),
            resolvers: vec![ResolverEntry {
                address: server_addr.to_string(),
                authoritative: false,
            }],
            transport: DnsTransportMode::Udp,
            doh_url: String::new(),
            dot_sni: String::new(),
            resolver_mode: ResolverMode::RoundRobin,
            rr_spread_count: 1,
            authoritative: false,
            listen_host: "127.0.0.1".to_string(),
            listen_port: 0,
            edns0_size: 4096,
            max_payload: 80,
            init_poll_ms: 25,
            max_poll_ms: 200,
            poll_limit: 8,
            noiz_zero_pad: true,
            stealth_mode: false,
            poll_jitter: false,
            burst_mode: false,
            cover_traffic: false,
            vaydns_compat: false,
            vaydns_client_id_len: 2,
            vaydns_rr_type: "cname".to_string(),
            vaydns_max_qname_len: 160,
            vaydns_max_num_labels: 0,
            vaydns_rps: 200,
            vaydns_keepalive_ms: 5000,
            vaydns_idle_timeout_ms: 45000,
            vaydns_udp_timeout_ms: 10000,
            congestion_control: "bbr".to_string(),
            keep_alive_ms: 5000,
            idle_poll_ms: 1000,
            idle_timeout_ms: 60000,
            gso_enabled: false,
            pinned_cert_pem: String::new(),
        };

        let local_port = engine.start(cfg).unwrap();
        engine.rt.block_on(async {
            let mut tcp = TcpStream::connect(("127.0.0.1", local_port)).await.unwrap();
            let msg = b"hello-vaydns-compact-cname-tunnel!";
            tcp.write_all(msg).await.unwrap();
            let mut got = vec![0u8; msg.len()];
            tokio::time::timeout(Duration::from_secs(10), tcp.read_exact(&mut got))
                .await
                .expect("Timed out waiting for VayDNS CNAME response")
                .unwrap();
            assert_eq!(&got, msg);
        });

        engine.stop();
        let _ = server_stop_tx.send(true);
    }

    fn spawn_mock_slipstream_server(
        domain_str: &str,
        mut stop_rx: watch::Receiver<bool>,
    ) -> (std::net::SocketAddr, String) {
        use crate::slipstream::ffi::{PicoquicHandle, QuicEvent};
        use crate::slipstream::{
            decode_slipstream_query, encode_slipstream_response, SLIPSTREAM_ALPN,
            SLIPSTREAM_SERVER_MTU,
        };
        use std::net::{IpAddr, Ipv4Addr, SocketAddr};

        let (ready_tx, ready_rx) = std::sync::mpsc::channel();
        let domain_owned = domain_str.to_string();

        std::thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .unwrap();
            rt.block_on(async move {
                let sock = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                let addr = sock.local_addr().unwrap();
                let domain = DnsName::parse(&domain_owned).unwrap();
                let (mut server_pq, cert_pem) =
                    PicoquicHandle::new_test_server(SLIPSTREAM_ALPN, SLIPSTREAM_SERVER_MTU as u32)
                        .unwrap();
                let _ = ready_tx.send((addr, cert_pem));

                let dummy_peer = SocketAddr::new(IpAddr::V4(Ipv4Addr::new(192, 0, 2, 1)), 12345);
                let dummy_local = SocketAddr::new(IpAddr::V4(Ipv4Addr::new(192, 0, 2, 2)), 53);
                let mut out_queue: VecDeque<Vec<u8>> = VecDeque::new();
                let mut buf = vec![0u8; 4096];

                loop {
                    let (n, peer) = tokio::select! {
                        _ = stop_rx.changed() => {
                            if *stop_rx.borrow() { break; }
                            continue;
                        }
                        res = sock.recv_from(&mut buf) => match res {
                            Ok(v) => v,
                            Err(_) => break,
                        }
                    };

                    let Some((qid, question, mut payload)) =
                        decode_slipstream_query(&buf[..n], &domain)
                    else {
                        continue;
                    };

                    let now_us = PicoquicHandle::current_time_us();
                    server_pq.incoming_packet(&mut payload, dummy_peer, dummy_local, now_us);

                    // Echo any received stream bytes back on the same QUIC stream.
                    for ev in server_pq.drain_events() {
                        if let QuicEvent::StreamData {
                            stream_id,
                            data,
                            fin,
                        } = ev
                        {
                            if !data.is_empty() || fin {
                                let _ = server_pq.queue_stream_write(stream_id, &data, fin);
                            }
                        }
                    }

                    // Drain newly generated server QUIC packets into response queue.
                    let now_us = PicoquicHandle::current_time_us();
                    for _ in 0..8 {
                        if let Some(pkt) =
                            server_pq.prepare_next_packet(now_us, SLIPSTREAM_SERVER_MTU, false)
                        {
                            out_queue.push_back(pkt.data);
                        } else {
                            break;
                        }
                    }

                    let reply_payload = out_queue.pop_front().unwrap_or_default();
                    let wire_resp =
                        encode_slipstream_response(qid, question, &reply_payload, 1232);
                    let _ = sock.send_to(&wire_resp, peer).await;
                }
            });
        });

        ready_rx.recv().unwrap()
    }

    fn slipstream_test_config(
        server_addr: std::net::SocketAddr,
        cc: &str,
        gso: bool,
        pinned_cert_pem: String,
    ) -> TunnelConfig {
        TunnelConfig {
            protocol: Protocol::Slipstream,
            domain: "s.test.local".to_string(),
            pubkey_hex: String::new(),
            resolvers: vec![ResolverEntry {
                address: server_addr.to_string(),
                authoritative: false,
            }],
            transport: DnsTransportMode::Udp,
            doh_url: String::new(),
            dot_sni: String::new(),
            resolver_mode: ResolverMode::RoundRobin,
            rr_spread_count: 1,
            authoritative: false,
            listen_host: "127.0.0.1".to_string(),
            listen_port: 0,
            edns0_size: 1232,
            max_payload: 0,
            init_poll_ms: 50,
            max_poll_ms: 2000,
            poll_limit: 8,
            noiz_zero_pad: true,
            stealth_mode: true,
            poll_jitter: true,
            burst_mode: true,
            cover_traffic: false,
            vaydns_compat: false,
            vaydns_client_id_len: 2,
            vaydns_rr_type: "txt".to_string(),
            vaydns_max_qname_len: 101,
            vaydns_max_num_labels: 0,
            vaydns_rps: 0,
            vaydns_keepalive_ms: 5000,
            vaydns_idle_timeout_ms: 45000,
            vaydns_udp_timeout_ms: 10000,
            congestion_control: cc.to_string(),
            keep_alive_ms: 5000,
            idle_poll_ms: 100,
            idle_timeout_ms: 30000,
            gso_enabled: gso,
            pinned_cert_pem,
        }
    }

    #[test]
    fn slipstream_end_to_end_udp_loopback() {
        let (stop_tx, stop_rx) = watch::channel(false);
        let (server_addr, _cert_pem) = spawn_mock_slipstream_server("s.test.local", stop_rx);

        let engine = TunnelEngine::new().unwrap();
        let cfg = slipstream_test_config(server_addr, "bbr", false, String::new());
        let local_port = engine.start(cfg).unwrap();
        assert!(local_port > 0);

        engine.rt.block_on(async {
            let mut tcp = TcpStream::connect(("127.0.0.1", local_port)).await.unwrap();
            let msg = b"\x05\x01\x00hello-veyra-native-slipstream-quic-over-dns!";
            tcp.write_all(msg).await.unwrap();
            let mut got = vec![0u8; msg.len()];
            let res = tokio::time::timeout(Duration::from_secs(5), tcp.read_exact(&mut got)).await;
            if let Err(e) = res {
                panic!(
                    "Timed out waiting for Slipstream echo response: {e}; snap={:?}",
                    engine.metrics_snapshot()
                );
            }
            res.unwrap().unwrap();
            assert_eq!(&got, msg);
        });

        let snap = engine.metrics_snapshot();
        assert_eq!(snap.state, TunnelState::Connected);
        assert!(snap.effective_mtu >= 129);
        assert!(snap.tx_bytes > 0);
        assert!(snap.rx_bytes > 0);
        assert!(snap.queries_sent > 0);
        assert!(snap.responses_recv > 0);

        engine.stop();
        let _ = stop_tx.send(true);
    }

    #[test]
    fn slipstream_pinned_cert_and_dcubic_gso() {
        let (stop_tx, stop_rx) = watch::channel(false);
        let (server_addr, cert_pem) = spawn_mock_slipstream_server("s.test.local", stop_rx);
        assert!(cert_pem.contains("BEGIN CERTIFICATE"));

        // 1. Matching pinned cert + DCUBIC + GSO succeeds
        let engine = TunnelEngine::new().unwrap();
        let cfg = slipstream_test_config(server_addr, "dcubic", true, cert_pem);
        let local_port = engine.start(cfg).unwrap();

        engine.rt.block_on(async {
            let mut tcp = TcpStream::connect(("127.0.0.1", local_port)).await.unwrap();
            let msg = b"slipstream-pinned-cert-dcubic-gso-payload-0123456789";
            tcp.write_all(msg).await.unwrap();
            let mut got = vec![0u8; msg.len()];
            tokio::time::timeout(Duration::from_secs(12), tcp.read_exact(&mut got))
                .await
                .expect("Timed out waiting for pinned Slipstream echo")
                .unwrap();
            assert_eq!(&got, msg);
        });
        engine.stop();

        // 2. Mismatched SHA-256 pinned fingerprint must NOT reach Connected state
        let bad_pin = "0000000000000000000000000000000000000000000000000000000000000000".to_string();
        let cfg_bad = slipstream_test_config(server_addr, "bbr", false, bad_pin);
        let _ = engine.start(cfg_bad).unwrap();
        std::thread::sleep(Duration::from_millis(800));
        assert_ne!(engine.metrics_snapshot().state, TunnelState::Connected);
        engine.stop();

        let _ = stop_tx.send(true);
    }
}
