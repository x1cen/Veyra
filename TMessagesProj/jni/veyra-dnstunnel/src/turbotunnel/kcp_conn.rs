use kcp::Kcp;
use std::io::{self, Write};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt, DuplexStream};
use tokio::sync::{mpsc, watch};

struct ChannelOutput {
    tx: mpsc::Sender<Vec<u8>>,
}

impl Write for ChannelOutput {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        // Non-blocking try_send keeps KCP update loop responsive; KCP handles retransmit on drop.
        let _ = self.tx.try_send(buf.to_vec());
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[derive(Debug, Clone, Copy)]
pub struct KcpConfig {
    pub conv: u32,
    pub mtu: usize,
    pub nodelay: bool,
    pub interval_ms: i32,
    pub resend: i32,
    pub no_congestion: bool,
    pub snd_wnd: u16,
    pub rcv_wnd: u16,
    pub min_rto_ms: u32,
    pub stall_timeout_ms: u64,
}

impl KcpConfig {
    pub fn dnstt_default(conv: u32, mtu: usize) -> Self {
        // Tuned for high-latency, lossy, multi-resolver DNS paths (matching upstream dnstt):
        // - nodelay=false + resend=0 prevents fast-retransmit storms caused by normal out-of-order
        //   replies across multiple DNS resolvers and uses smooth 2x RTO backoff.
        // - interval_ms=50 coalesces small smux frames into full-MSS segments while staying responsive.
        // - no_congestion=true avoids collapsing throughput on single DNS packet drops.
        Self {
            conv,
            mtu: mtu.clamp(64, 1400),
            nodelay: false,
            interval_ms: 50,
            resend: 0,
            no_congestion: true,
            snd_wnd: 64,
            rcv_wnd: 128,
            min_rto_ms: 250,
            stall_timeout_ms: 60_000,
        }
    }
}

const MAX_PENDING_TO_APP: usize = 256 * 1024;
const PKT_TX_LOW_WATERMARK: usize = 64;

fn send_chunked_kcp<W: Write>(kcp: &mut Kcp<W>, data: &[u8]) -> Result<(), kcp::Error> {
    // kcp 0.5 rejects any single send() needing >= KCP_WND_RCV (128) segments with UserBufTooBig
    // (after partially mutating snd_queue in stream mode). Chunk strictly below that ceiling.
    let mss = kcp.mss().max(1);
    let max_chunk = mss.saturating_mul(64).max(mss);
    for chunk in data.chunks(max_chunk) {
        kcp.send(chunk)?;
    }
    Ok(())
}

fn drain_kcp_recv<W: Write>(
    kcp: &mut Kcp<W>,
    kcp_out_buf: &mut [u8],
    pending_to_app: &mut Vec<u8>,
    pending_pos: usize,
) {
    while pending_to_app.len().saturating_sub(pending_pos) < MAX_PENDING_TO_APP {
        match kcp.recv(kcp_out_buf) {
            Ok(0) | Err(_) => break,
            Ok(n) => pending_to_app.extend_from_slice(&kcp_out_buf[..n]),
        }
    }
}

/// Spawns an async KCP stream session bridged to packet channels (`pkt_tx` outgoing, `pkt_rx` incoming).
/// Returns a `DuplexStream` that Noise/smux can read and write as a reliable byte stream.
pub fn spawn_kcp_stream(
    cfg: KcpConfig,
    pkt_tx: mpsc::Sender<Vec<u8>>,
    mut pkt_rx: mpsc::Receiver<Vec<u8>>,
    mut shutdown: watch::Receiver<bool>,
) -> Result<DuplexStream, String> {
    let pkt_tx_check = pkt_tx.clone();
    let mut kcp = Kcp::new_stream(cfg.conv, ChannelOutput { tx: pkt_tx });
    kcp.set_mtu(cfg.mtu)
        .map_err(|e| format!("KCP set_mtu({}) failed: {e}", cfg.mtu))?;
    kcp.set_wndsize(cfg.snd_wnd, cfg.rcv_wnd);
    kcp.set_nodelay(cfg.nodelay, cfg.interval_ms, cfg.resend, cfg.no_congestion);
    kcp.set_rx_minrto(cfg.min_rto_ms.max(30));
    // High resend budget prevents premature dead_link teardown during transient DNS/cellular hiccups;
    // truly dead sessions are caught cleanly by stall_timeout and smux keepalive.
    kcp.set_maximum_resend_times(60);

    let mss = kcp.mss().max(1);
    let app_buf_size = mss.saturating_mul(32).clamp(256, 8192);
    let stall_timeout = Duration::from_millis(cfg.stall_timeout_ms.max(5_000));

    let (client_end, bridge_end) = tokio::io::duplex(256 * 1024);
    let (mut app_read, mut app_write) = tokio::io::split(bridge_end);

    tokio::spawn(async move {
        let start = Instant::now();
        let mut tick = tokio::time::interval(Duration::from_millis(10));
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

        let mut app_in_buf = vec![0u8; app_buf_size];
        let mut kcp_out_buf = vec![0u8; 32_768];
        let mut pending_to_app: Vec<u8> = Vec::new();
        let mut pending_pos: usize = 0;

        let mut last_rx = Instant::now();
        let mut unacked_since: Option<Instant> = None;

        loop {
            let can_accept_app = kcp.wait_snd() < (cfg.snd_wnd as usize) * 2
                && pkt_tx_check.capacity() > PKT_TX_LOW_WATERMARK;
            let has_pending_to_app = pending_pos < pending_to_app.len();

            tokio::select! {
                _ = shutdown.changed() => {
                    if *shutdown.borrow() {
                        break;
                    }
                }
                res = app_write.write(&pending_to_app[pending_pos..]), if has_pending_to_app => {
                    match res {
                        Ok(0) | Err(_) => break,
                        Ok(n) => {
                            pending_pos += n;
                            if pending_pos >= pending_to_app.len() {
                                pending_to_app.clear();
                                pending_pos = 0;
                                drain_kcp_recv(&mut kcp, &mut kcp_out_buf, &mut pending_to_app, pending_pos);
                            }
                        }
                    }
                }
                maybe_pkt = pkt_rx.recv() => {
                    let Some(pkt) = maybe_pkt else { break; };
                    if kcp.input(&pkt).is_ok() {
                        last_rx = Instant::now();
                    }
                    // Drain any additional buffered packets before updating.
                    while let Ok(more) = pkt_rx.try_recv() {
                        if kcp.input(&more).is_ok() {
                            last_rx = Instant::now();
                        }
                    }
                    let t = start.elapsed().as_millis() as u32;
                    let _ = kcp.update(t);
                    drain_kcp_recv(&mut kcp, &mut kcp_out_buf, &mut pending_to_app, pending_pos);
                    if kcp.wait_snd() == 0 {
                        unacked_since = None;
                    }
                }
                res = app_read.read(&mut app_in_buf), if can_accept_app => {
                    match res {
                        Ok(0) | Err(_) => break,
                        Ok(n) => {
                            if let Err(e) = send_chunked_kcp(&mut kcp, &app_in_buf[..n]) {
                                log::warn!("KCP send failed, closing session: {e}");
                                break;
                            }
                            if unacked_since.is_none() && kcp.wait_snd() > 0 {
                                unacked_since = Some(Instant::now());
                            }
                            let t = start.elapsed().as_millis() as u32;
                            let _ = kcp.update(t);
                            // Flush immediately on light/interactive writes (e.g. handshake, RPC)
                            // while allowing KCP stream-mode coalescing on sustained bulk traffic.
                            if kcp.wait_snd() <= 4 {
                                let _ = kcp.flush();
                            }
                        }
                    }
                }
                _ = tick.tick() => {
                    let now = Instant::now();
                    let now_ms = start.elapsed().as_millis() as u32;
                    let _ = kcp.update(now_ms);
                    drain_kcp_recv(&mut kcp, &mut kcp_out_buf, &mut pending_to_app, pending_pos);

                    if kcp.is_dead_link() {
                        log::warn!("KCP dead_link reached, closing session");
                        break;
                    }
                    if kcp.wait_snd() > 0 {
                        let since = *unacked_since.get_or_insert(now);
                        if now.duration_since(since) >= stall_timeout
                            && now.duration_since(last_rx) >= stall_timeout
                        {
                            log::warn!(
                                "KCP link stalled for {}ms with {} unacked segments, closing session",
                                now.duration_since(last_rx).as_millis(),
                                kcp.wait_snd()
                            );
                            break;
                        }
                    } else {
                        unacked_since = None;
                    }
                }
            }
        }
        let _ = app_write.shutdown().await;
    });

    Ok(client_end)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn kcp_stream_roundtrip() {
        let (c_to_s_tx, c_to_s_rx) = mpsc::channel::<Vec<u8>>(256);
        let (s_to_c_tx, s_to_c_rx) = mpsc::channel::<Vec<u8>>(256);
        let (stop_tx, stop_rx) = watch::channel(false);

        let conv = 0x11223344;
        let mut c =
            spawn_kcp_stream(KcpConfig::dnstt_default(conv, 120), c_to_s_tx, s_to_c_rx, stop_rx.clone())
                .unwrap();
        let mut s =
            spawn_kcp_stream(KcpConfig::dnstt_default(conv, 120), s_to_c_tx, c_to_s_rx, stop_rx)
                .unwrap();

        let payload: Vec<u8> = (0..4096).map(|i| (i % 251) as u8).collect();
        let writer = tokio::spawn({
            let payload = payload.clone();
            async move {
                c.write_all(&payload).await.unwrap();
                c.flush().await.unwrap();
                c
            }
        });

        let mut received = vec![0u8; payload.len()];
        s.read_exact(&mut received).await.unwrap();
        assert_eq!(received, payload);

        let _c = writer.await.unwrap();
        let _ = stop_tx.send(true);
    }

    #[tokio::test]
    async fn kcp_large_burst_small_mtu_never_drops_bytes() {
        let (c_to_s_tx, c_to_s_rx) = mpsc::channel::<Vec<u8>>(512);
        let (s_to_c_tx, s_to_c_rx) = mpsc::channel::<Vec<u8>>(512);
        let (stop_tx, stop_rx) = watch::channel(false);

        // Tiny MTU (80 -> mss=56): a 16 KiB read would require ~293 segments (> KCP_WND_RCV=128)
        // and previously failed silently with Error::UserBufTooBig.
        let conv = 0x55667788;
        let mut c = spawn_kcp_stream(
            KcpConfig::dnstt_default(conv, 80),
            c_to_s_tx,
            s_to_c_rx,
            stop_rx.clone(),
        )
        .unwrap();
        let mut s = spawn_kcp_stream(
            KcpConfig::dnstt_default(conv, 80),
            s_to_c_tx,
            c_to_s_rx,
            stop_rx,
        )
        .unwrap();

        let payload: Vec<u8> = (0..65_536).map(|i| ((i * 31) % 251) as u8).collect();
        let writer = tokio::spawn({
            let payload = payload.clone();
            async move {
                c.write_all(&payload).await.unwrap();
                c.flush().await.unwrap();
                c
            }
        });

        let mut received = vec![0u8; payload.len()];
        tokio::time::timeout(Duration::from_secs(10), s.read_exact(&mut received))
            .await
            .expect("Timed out reading large small-MTU burst")
            .unwrap();
        assert_eq!(received, payload);

        let _c = writer.await.unwrap();
        let _ = stop_tx.send(true);
    }

    #[tokio::test]
    async fn kcp_detects_stalled_link_and_closes() {
        let (c_to_s_tx, mut c_to_s_rx) = mpsc::channel::<Vec<u8>>(256);
        let (_s_to_c_tx, s_to_c_rx) = mpsc::channel::<Vec<u8>>(256);
        let (stop_tx, stop_rx) = watch::channel(false);

        // Drain outgoing packets into a blackhole (simulating dead DNS path).
        tokio::spawn(async move {
            while c_to_s_rx.recv().await.is_some() {}
        });

        let mut cfg = KcpConfig::dnstt_default(0x99887766, 120);
        cfg.stall_timeout_ms = 5_000;
        let mut c = spawn_kcp_stream(cfg, c_to_s_tx, s_to_c_rx, stop_rx).unwrap();

        c.write_all(b"ping-into-blackhole").await.unwrap();
        let mut buf = [0u8; 16];
        let res = tokio::time::timeout(Duration::from_secs(7), c.read(&mut buf))
            .await
            .expect("KCP failed to close stalled session promptly")
            .unwrap();
        assert_eq!(res, 0);
        let _ = stop_tx.send(true);
    }

    #[tokio::test]
    async fn kcp_out_of_order_multi_resolver_stability() {
        let (c_to_s_tx, mut c_to_s_rx) = mpsc::channel::<Vec<u8>>(1024);
        let (s_in_tx, s_in_rx) = mpsc::channel::<Vec<u8>>(1024);
        let (s_to_c_tx, mut s_to_c_rx) = mpsc::channel::<Vec<u8>>(1024);
        let (c_in_tx, c_in_rx) = mpsc::channel::<Vec<u8>>(1024);
        let (stop_tx, stop_rx) = watch::channel(false);

        // Simulate multi-resolver reordering: reverse every batch of 4 packets and drop 1 in 25.
        tokio::spawn(async move {
            let mut batch: Vec<Vec<u8>> = Vec::with_capacity(4);
            let mut count = 0usize;
            while let Some(pkt) = c_to_s_rx.recv().await {
                count += 1;
                if count % 25 == 0 {
                    continue; // 4% packet loss
                }
                batch.push(pkt);
                if batch.len() >= 4 || c_to_s_rx.is_empty() {
                    while let Some(p) = batch.pop() {
                        if s_in_tx.send(p).await.is_err() {
                            return;
                        }
                    }
                }
            }
        });
        tokio::spawn(async move {
            while let Some(pkt) = s_to_c_rx.recv().await {
                if c_in_tx.send(pkt).await.is_err() {
                    break;
                }
            }
        });

        let conv = 0xCAFEBABE;
        let mut c = spawn_kcp_stream(
            KcpConfig::dnstt_default(conv, 120),
            c_to_s_tx,
            c_in_rx,
            stop_rx.clone(),
        )
        .unwrap();
        let mut s = spawn_kcp_stream(
            KcpConfig::dnstt_default(conv, 120),
            s_to_c_tx,
            s_in_rx,
            stop_rx,
        )
        .unwrap();

        let payload: Vec<u8> = (0..16_384).map(|i| ((i * 17) % 251) as u8).collect();
        let writer = tokio::spawn({
            let payload = payload.clone();
            async move {
                c.write_all(&payload).await.unwrap();
                c.flush().await.unwrap();
                c
            }
        });

        let mut got = vec![0u8; payload.len()];
        tokio::time::timeout(Duration::from_secs(10), s.read_exact(&mut got))
            .await
            .expect("KCP stalled under out-of-order + packet loss")
            .unwrap();
        assert_eq!(got, payload);

        let _c = writer.await.unwrap();
        let _ = stop_tx.send(true);
    }
}
