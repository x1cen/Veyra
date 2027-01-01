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
}

impl KcpConfig {
    pub fn dnstt_default(conv: u32, mtu: usize) -> Self {
        Self {
            conv,
            mtu: mtu.clamp(64, 1400),
            nodelay: false,
            interval_ms: 40,
            resend: 0,
            no_congestion: true,
            snd_wnd: 64,
            rcv_wnd: 64,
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
    let mut kcp = Kcp::new_stream(cfg.conv, ChannelOutput { tx: pkt_tx });
    kcp.set_mtu(cfg.mtu)
        .map_err(|e| format!("KCP set_mtu({}) failed: {e}", cfg.mtu))?;
    kcp.set_wndsize(cfg.snd_wnd, cfg.rcv_wnd);
    kcp.set_nodelay(cfg.nodelay, cfg.interval_ms, cfg.resend, cfg.no_congestion);

    let (client_end, bridge_end) = tokio::io::duplex(256 * 1024);
    let (mut app_read, mut app_write) = tokio::io::split(bridge_end);

    tokio::spawn(async move {
        let start = Instant::now();
        let mut tick = tokio::time::interval(Duration::from_millis(10));
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

        let mut app_in_buf = vec![0u8; 16_384];
        let mut kcp_out_buf = vec![0u8; 32_768];
        let mut pending_to_app: Vec<u8> = Vec::new();
        let mut pending_pos: usize = 0;

        loop {
            let now_ms = start.elapsed().as_millis() as u32;
            let can_accept_app = kcp.wait_snd() < (cfg.snd_wnd as usize) * 2;

            // Drain any ready KCP data to app_write first.
            while pending_pos < pending_to_app.len() {
                match app_write.write(&pending_to_app[pending_pos..]).await {
                    Ok(0) | Err(_) => return,
                    Ok(n) => {
                        pending_pos += n;
                    }
                }
            }
            if pending_pos > 0 {
                pending_to_app.clear();
                pending_pos = 0;
            }

            tokio::select! {
                _ = shutdown.changed() => {
                    if *shutdown.borrow() {
                        break;
                    }
                }
                maybe_pkt = pkt_rx.recv() => {
                    let Some(pkt) = maybe_pkt else { break; };
                    let _ = kcp.input(&pkt);
                    // Drain any additional buffered packets before updating.
                    while let Ok(more) = pkt_rx.try_recv() {
                        let _ = kcp.input(&more);
                    }
                    let t = start.elapsed().as_millis() as u32;
                    let _ = kcp.update(t);
                    while let Ok(n) = kcp.recv(&mut kcp_out_buf) {
                        if n == 0 { break; }
                        pending_to_app.extend_from_slice(&kcp_out_buf[..n]);
                    }
                    let _ = kcp.flush();
                }
                res = app_read.read(&mut app_in_buf), if can_accept_app => {
                    match res {
                        Ok(0) | Err(_) => break,
                        Ok(n) => {
                            let _ = kcp.send(&app_in_buf[..n]);
                            let t = start.elapsed().as_millis() as u32;
                            let _ = kcp.update(t);
                            let _ = kcp.flush();
                        }
                    }
                }
                _ = tick.tick() => {
                    let _ = kcp.update(now_ms);
                    while let Ok(n) = kcp.recv(&mut kcp_out_buf) {
                        if n == 0 { break; }
                        pending_to_app.extend_from_slice(&kcp_out_buf[..n]);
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
}
