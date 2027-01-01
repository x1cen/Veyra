use crate::turbotunnel::noise::{NoiseReader, NoiseWriter};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::{mpsc, watch, Mutex, Notify};

pub const SMUX_VERSION: u8 = 2;
const CMD_SYN: u8 = 0;
const CMD_FIN: u8 = 1;
const CMD_PSH: u8 = 2;
const CMD_NOP: u8 = 3;
const CMD_UPD: u8 = 4;

const HEADER_SIZE: usize = 8;
const MAX_FRAME_SIZE: usize = 32_768;
const DEFAULT_STREAM_WINDOW: u32 = 1_048_576; // 1 MiB (matches dnstt)
const INITIAL_PEER_WINDOW: u32 = 262_144; // 256 KiB (matches xtaci/smux)
const KEEPALIVE_INTERVAL: Duration = Duration::from_secs(10);
const KEEPALIVE_TIMEOUT: Duration = Duration::from_secs(120);

#[derive(Debug, Clone)]
struct Frame {
    cmd: u8,
    sid: u32,
    data: Vec<u8>,
}

impl Frame {
    fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(HEADER_SIZE + self.data.len());
        out.push(SMUX_VERSION);
        out.push(self.cmd);
        out.extend_from_slice(&(self.data.len() as u16).to_le_bytes());
        out.extend_from_slice(&self.sid.to_le_bytes());
        out.extend_from_slice(&self.data);
        out
    }
}

struct StreamShared {
    peer_window: AtomicU32,
    peer_consumed: AtomicU32,
    written: AtomicU32,
    write_notify: Notify,
    closed: AtomicBool,
}

impl StreamShared {
    fn new() -> Self {
        Self {
            peer_window: AtomicU32::new(INITIAL_PEER_WINDOW),
            peer_consumed: AtomicU32::new(0),
            written: AtomicU32::new(0),
            write_notify: Notify::new(),
            closed: AtomicBool::new(false),
        }
    }

    fn available_send_window(&self) -> u32 {
        let consumed = self.peer_consumed.load(Ordering::Acquire);
        let written = self.written.load(Ordering::Acquire);
        let window = self.peer_window.load(Ordering::Acquire);
        let inflight = written.wrapping_sub(consumed);
        window.saturating_sub(inflight)
    }

    fn update_peer_window(&self, consumed: u32, window: u32) {
        self.peer_consumed.store(consumed, Ordering::Release);
        self.peer_window.store(window, Ordering::Release);
        self.write_notify.notify_waiters();
    }
}

struct StreamEntry {
    rx_tx: Option<mpsc::Sender<Vec<u8>>>,
    shared: Arc<StreamShared>,
}

pub struct SmuxSession {
    frame_tx: mpsc::Sender<Frame>,
    streams: Arc<Mutex<HashMap<u32, StreamEntry>>>,
    next_sid: AtomicU32,
    closed: Arc<AtomicBool>,
    accept_rx: Mutex<mpsc::Receiver<SmuxStream>>,
}

pub struct SmuxStream {
    sid: u32,
    frame_tx: mpsc::Sender<Frame>,
    rx: mpsc::Receiver<Vec<u8>>,
    shared: Arc<StreamShared>,
    consumed: u32,
    unacked_consumed: u32,
    pending: Vec<u8>,
    pending_pos: usize,
    streams: Arc<Mutex<HashMap<u32, StreamEntry>>>,
}

#[derive(Debug, Clone, Copy)]
pub struct SmuxConfig {
    pub keepalive_interval: Duration,
    pub keepalive_timeout: Duration,
}

impl Default for SmuxConfig {
    fn default() -> Self {
        Self {
            keepalive_interval: KEEPALIVE_INTERVAL,
            keepalive_timeout: KEEPALIVE_TIMEOUT,
        }
    }
}

impl SmuxSession {
    pub fn client<R, W>(
        reader: NoiseReader<R>,
        writer: NoiseWriter<W>,
        shutdown: watch::Receiver<bool>,
    ) -> Arc<Self>
    where
        R: AsyncRead + Unpin + Send + 'static,
        W: AsyncWrite + Unpin + Send + 'static,
    {
        Self::new(reader, writer, true, SmuxConfig::default(), shutdown)
    }

    pub fn client_with_config<R, W>(
        reader: NoiseReader<R>,
        writer: NoiseWriter<W>,
        cfg: SmuxConfig,
        shutdown: watch::Receiver<bool>,
    ) -> Arc<Self>
    where
        R: AsyncRead + Unpin + Send + 'static,
        W: AsyncWrite + Unpin + Send + 'static,
    {
        Self::new(reader, writer, true, cfg, shutdown)
    }

    pub fn server<R, W>(
        reader: NoiseReader<R>,
        writer: NoiseWriter<W>,
        shutdown: watch::Receiver<bool>,
    ) -> Arc<Self>
    where
        R: AsyncRead + Unpin + Send + 'static,
        W: AsyncWrite + Unpin + Send + 'static,
    {
        Self::new(reader, writer, false, SmuxConfig::default(), shutdown)
    }

    fn new<R, W>(
        mut reader: NoiseReader<R>,
        mut writer: NoiseWriter<W>,
        is_client: bool,
        cfg: SmuxConfig,
        mut shutdown: watch::Receiver<bool>,
    ) -> Arc<Self>
    where
        R: AsyncRead + Unpin + Send + 'static,
        W: AsyncWrite + Unpin + Send + 'static,
    {
        let (frame_tx, mut frame_rx) = mpsc::channel::<Frame>(256);
        let (accept_tx, accept_rx) = mpsc::channel::<SmuxStream>(64);
        let streams: Arc<Mutex<HashMap<u32, StreamEntry>>> = Arc::new(Mutex::new(HashMap::new()));
        let closed = Arc::new(AtomicBool::new(false));
        let last_activity = Arc::new(Mutex::new(Instant::now()));

        // Writer task
        let closed_w = closed.clone();
        let mut shutdown_w = shutdown.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = shutdown_w.changed() => {
                        if *shutdown_w.borrow() { break; }
                    }
                    maybe = frame_rx.recv() => {
                        let Some(frame) = maybe else { break; };
                        let encoded = frame.encode();
                        if writer.write_all_encrypted(&encoded).await.is_err() {
                            break;
                        }
                    }
                }
            }
            closed_w.store(true, Ordering::Release);
        });

        // Keepalive task
        let frame_tx_ka = frame_tx.clone();
        let closed_ka = closed.clone();
        let last_act_ka = last_activity.clone();
        let mut shutdown_ka = shutdown.clone();
        let ka_interval = cfg.keepalive_interval.max(Duration::from_secs(2));
        let ka_timeout = cfg.keepalive_timeout.max(ka_interval * 2);
        tokio::spawn(async move {
            let mut interval = tokio::time::interval(ka_interval);
            loop {
                tokio::select! {
                    _ = shutdown_ka.changed() => {
                        if *shutdown_ka.borrow() { break; }
                    }
                    _ = interval.tick() => {
                        if closed_ka.load(Ordering::Acquire) {
                            break;
                        }
                        let elapsed = last_act_ka.lock().await.elapsed();
                        if elapsed > ka_timeout {
                            closed_ka.store(true, Ordering::Release);
                            break;
                        }
                        let _ = frame_tx_ka.try_send(Frame { cmd: CMD_NOP, sid: 0, data: Vec::new() });
                    }
                }
            }
        });

        // Reader task
        let streams_r = streams.clone();
        let closed_r = closed.clone();
        let frame_tx_r = frame_tx.clone();
        let last_act_r = last_activity.clone();
        tokio::spawn(async move {
            let mut hdr = [0u8; HEADER_SIZE];
            loop {
                let read_res = tokio::select! {
                    _ = shutdown.changed() => {
                        if *shutdown.borrow() { break; }
                        continue;
                    }
                    res = reader.read_exact_bytes(&mut hdr) => res,
                };
                if read_res.is_err() {
                    break;
                }
                *last_act_r.lock().await = Instant::now();

                let ver = hdr[0];
                let cmd = hdr[1];
                let len = u16::from_le_bytes([hdr[2], hdr[3]]) as usize;
                let sid = u32::from_le_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]);

                if ver != SMUX_VERSION && ver != 1 {
                    break;
                }

                let mut body = vec![0u8; len];
                if len > 0 && reader.read_exact_bytes(&mut body).await.is_err() {
                    break;
                }

                match cmd {
                    CMD_SYN => {
                        let (rx_tx, rx) = mpsc::channel::<Vec<u8>>(128);
                        let shared = Arc::new(StreamShared::new());
                        let mut guard = streams_r.lock().await;
                        if guard.contains_key(&sid) {
                            continue;
                        }
                        guard.insert(
                            sid,
                            StreamEntry {
                                rx_tx: Some(rx_tx),
                                shared: shared.clone(),
                            },
                        );
                        drop(guard);
                        let stream = SmuxStream {
                            sid,
                            frame_tx: frame_tx_r.clone(),
                            rx,
                            shared,
                            consumed: 0,
                            unacked_consumed: 0,
                            pending: Vec::new(),
                            pending_pos: 0,
                            streams: streams_r.clone(),
                        };
                        if accept_tx.send(stream).await.is_err() {
                            break;
                        }
                    }
                    CMD_FIN => {
                        // Peer finished writing (half-close): drop rx_tx so our reader sees EOF
                        // once queued data drains, while keeping our write side open until we close.
                        let mut guard = streams_r.lock().await;
                        let should_remove = if let Some(entry) = guard.get_mut(&sid) {
                            entry.rx_tx = None;
                            entry.shared.closed.load(Ordering::Acquire)
                        } else {
                            false
                        };
                        if should_remove {
                            guard.remove(&sid);
                        }
                    }
                    CMD_PSH => {
                        let tx_opt = {
                            let guard = streams_r.lock().await;
                            guard.get(&sid).and_then(|e| e.rx_tx.clone())
                        };
                        if let Some(tx) = tx_opt {
                            if !body.is_empty() && tx.send(body).await.is_err() {
                                let mut guard = streams_r.lock().await;
                                if let Some(entry) = guard.get_mut(&sid) {
                                    entry.rx_tx = None;
                                }
                            }
                        }
                    }
                    CMD_NOP => {}
                    CMD_UPD => {
                        if body.len() == 8 {
                            let consumed = u32::from_le_bytes([body[0], body[1], body[2], body[3]]);
                            let window = u32::from_le_bytes([body[4], body[5], body[6], body[7]]);
                            let guard = streams_r.lock().await;
                            if let Some(entry) = guard.get(&sid) {
                                entry.shared.update_peer_window(consumed, window);
                            }
                        }
                    }
                    _ => break,
                }
            }
            closed_r.store(true, Ordering::Release);
            let mut guard = streams_r.lock().await;
            for (_, entry) in guard.drain() {
                entry.shared.closed.store(true, Ordering::Release);
                entry.shared.write_notify.notify_waiters();
            }
        });

        Arc::new(Self {
            frame_tx,
            streams,
            next_sid: AtomicU32::new(if is_client { 1 } else { 2 }),
            closed,
            accept_rx: Mutex::new(accept_rx),
        })
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire)
    }

    pub async fn open_stream(&self) -> Result<SmuxStream, String> {
        if self.is_closed() {
            return Err("smux session closed".to_string());
        }
        let sid = self.next_sid.fetch_add(2, Ordering::Relaxed);
        let (rx_tx, rx) = mpsc::channel::<Vec<u8>>(128);
        let shared = Arc::new(StreamShared::new());

        {
            let mut guard = self.streams.lock().await;
            guard.insert(
                sid,
                StreamEntry {
                    rx_tx: Some(rx_tx),
                    shared: shared.clone(),
                },
            );
        }

        self.frame_tx
            .send(Frame {
                cmd: CMD_SYN,
                sid,
                data: Vec::new(),
            })
            .await
            .map_err(|_| "smux writer closed".to_string())?;

        // Advertise our initial receive window immediately (smux v2).
        let mut upd = [0u8; 8];
        upd[0..4].copy_from_slice(&0u32.to_le_bytes());
        upd[4..8].copy_from_slice(&DEFAULT_STREAM_WINDOW.to_le_bytes());
        let _ = self
            .frame_tx
            .send(Frame {
                cmd: CMD_UPD,
                sid,
                data: upd.to_vec(),
            })
            .await;

        Ok(SmuxStream {
            sid,
            frame_tx: self.frame_tx.clone(),
            rx,
            shared,
            consumed: 0,
            unacked_consumed: 0,
            pending: Vec::new(),
            pending_pos: 0,
            streams: self.streams.clone(),
        })
    }

    pub async fn accept_stream(&self) -> Option<SmuxStream> {
        self.accept_rx.lock().await.recv().await
    }
}

impl SmuxStream {
    pub fn id(&self) -> u32 {
        self.sid
    }

    pub async fn read(&mut self, dst: &mut [u8]) -> Result<usize, String> {
        if self.pending_pos < self.pending.len() {
            let avail = self.pending.len() - self.pending_pos;
            let take = avail.min(dst.len());
            dst[..take].copy_from_slice(&self.pending[self.pending_pos..self.pending_pos + take]);
            self.pending_pos += take;
            if self.pending_pos == self.pending.len() {
                self.pending.clear();
                self.pending_pos = 0;
            }
            self.on_consumed(take as u32).await;
            return Ok(take);
        }

        match self.rx.recv().await {
            Some(chunk) => {
                let take = chunk.len().min(dst.len());
                dst[..take].copy_from_slice(&chunk[..take]);
                if take < chunk.len() {
                    self.pending = chunk;
                    self.pending_pos = take;
                }
                self.on_consumed(take as u32).await;
                Ok(take)
            }
            None => Ok(0),
        }
    }

    async fn on_consumed(&mut self, n: u32) {
        self.consumed = self.consumed.wrapping_add(n);
        self.unacked_consumed = self.unacked_consumed.saturating_add(n);
        if self.unacked_consumed >= DEFAULT_STREAM_WINDOW / 4 {
            self.unacked_consumed = 0;
            let mut upd = [0u8; 8];
            upd[0..4].copy_from_slice(&self.consumed.to_le_bytes());
            upd[4..8].copy_from_slice(&DEFAULT_STREAM_WINDOW.to_le_bytes());
            let _ = self
                .frame_tx
                .send(Frame {
                    cmd: CMD_UPD,
                    sid: self.sid,
                    data: upd.to_vec(),
                })
                .await;
        }
    }

    pub async fn write_all(&self, mut data: &[u8]) -> Result<(), String> {
        while !data.is_empty() {
            if self.shared.closed.load(Ordering::Acquire) {
                return Err("smux stream closed".to_string());
            }
            let avail = self.shared.available_send_window();
            if avail == 0 {
                let notified = self.shared.write_notify.notified();
                if self.shared.available_send_window() == 0
                    && !self.shared.closed.load(Ordering::Acquire)
                {
                    let _ = tokio::time::timeout(Duration::from_secs(15), notified).await;
                }
                continue;
            }
            let take = data.len().min(MAX_FRAME_SIZE).min(avail as usize);
            self.frame_tx
                .send(Frame {
                    cmd: CMD_PSH,
                    sid: self.sid,
                    data: data[..take].to_vec(),
                })
                .await
                .map_err(|_| "smux writer closed".to_string())?;
            self.shared
                .written
                .fetch_add(take as u32, Ordering::Release);
            data = &data[take..];
        }
        Ok(())
    }

    pub async fn close(&self) {
        if !self.shared.closed.swap(true, Ordering::AcqRel) {
            let _ = self
                .frame_tx
                .send(Frame {
                    cmd: CMD_FIN,
                    sid: self.sid,
                    data: Vec::new(),
                })
                .await;
            let mut guard = self.streams.lock().await;
            guard.remove(&self.sid);
        }
    }

    /// Splits the stream into independent reader and writer handles for bidirectional forwarding.
    pub fn split(self) -> (SmuxStreamReader, SmuxStreamWriter) {
        let reader = SmuxStreamReader {
            sid: self.sid,
            frame_tx: self.frame_tx.clone(),
            rx: self.rx,
            consumed: self.consumed,
            unacked_consumed: self.unacked_consumed,
            pending: self.pending,
            pending_pos: self.pending_pos,
        };
        let writer = SmuxStreamWriter {
            sid: self.sid,
            frame_tx: self.frame_tx,
            shared: self.shared,
            streams: self.streams,
        };
        (reader, writer)
    }
}

pub struct SmuxStreamReader {
    sid: u32,
    frame_tx: mpsc::Sender<Frame>,
    rx: mpsc::Receiver<Vec<u8>>,
    consumed: u32,
    unacked_consumed: u32,
    pending: Vec<u8>,
    pending_pos: usize,
}

impl SmuxStreamReader {
    pub async fn read(&mut self, dst: &mut [u8]) -> Result<usize, String> {
        if self.pending_pos < self.pending.len() {
            let avail = self.pending.len() - self.pending_pos;
            let take = avail.min(dst.len());
            dst[..take].copy_from_slice(&self.pending[self.pending_pos..self.pending_pos + take]);
            self.pending_pos += take;
            if self.pending_pos == self.pending.len() {
                self.pending.clear();
                self.pending_pos = 0;
            }
            self.on_consumed(take as u32).await;
            return Ok(take);
        }
        match self.rx.recv().await {
            Some(chunk) => {
                let take = chunk.len().min(dst.len());
                dst[..take].copy_from_slice(&chunk[..take]);
                if take < chunk.len() {
                    self.pending = chunk;
                    self.pending_pos = take;
                }
                self.on_consumed(take as u32).await;
                Ok(take)
            }
            None => Ok(0),
        }
    }

    async fn on_consumed(&mut self, n: u32) {
        self.consumed = self.consumed.wrapping_add(n);
        self.unacked_consumed = self.unacked_consumed.saturating_add(n);
        if self.unacked_consumed >= DEFAULT_STREAM_WINDOW / 4 {
            self.unacked_consumed = 0;
            let mut upd = [0u8; 8];
            upd[0..4].copy_from_slice(&self.consumed.to_le_bytes());
            upd[4..8].copy_from_slice(&DEFAULT_STREAM_WINDOW.to_le_bytes());
            let _ = self
                .frame_tx
                .send(Frame {
                    cmd: CMD_UPD,
                    sid: self.sid,
                    data: upd.to_vec(),
                })
                .await;
        }
    }
}

pub struct SmuxStreamWriter {
    sid: u32,
    frame_tx: mpsc::Sender<Frame>,
    shared: Arc<StreamShared>,
    streams: Arc<Mutex<HashMap<u32, StreamEntry>>>,
}

impl SmuxStreamWriter {
    pub async fn write_all(&self, mut data: &[u8]) -> Result<(), String> {
        while !data.is_empty() {
            if self.shared.closed.load(Ordering::Acquire) {
                return Err("smux stream closed".to_string());
            }
            let avail = self.shared.available_send_window();
            if avail == 0 {
                let notified = self.shared.write_notify.notified();
                if self.shared.available_send_window() == 0
                    && !self.shared.closed.load(Ordering::Acquire)
                {
                    let _ = tokio::time::timeout(Duration::from_secs(15), notified).await;
                }
                continue;
            }
            let take = data.len().min(MAX_FRAME_SIZE).min(avail as usize);
            self.frame_tx
                .send(Frame {
                    cmd: CMD_PSH,
                    sid: self.sid,
                    data: data[..take].to_vec(),
                })
                .await
                .map_err(|_| "smux writer closed".to_string())?;
            self.shared
                .written
                .fetch_add(take as u32, Ordering::Release);
            data = &data[take..];
        }
        Ok(())
    }

    pub async fn close(&self) {
        if !self.shared.closed.swap(true, Ordering::AcqRel) {
            let _ = self
                .frame_tx
                .send(Frame {
                    cmd: CMD_FIN,
                    sid: self.sid,
                    data: Vec::new(),
                })
                .await;
            let mut guard = self.streams.lock().await;
            let peer_done = guard
                .get(&self.sid)
                .map(|e| e.rx_tx.is_none())
                .unwrap_or(false);
            if peer_done {
                guard.remove(&self.sid);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::turbotunnel::noise::{client_handshake, generate_keypair, server_handshake};

    #[tokio::test]
    async fn smux_v2_multiplex_and_flow_control() {
        let kp = generate_keypair().unwrap();
        let (c_pipe, s_pipe) = tokio::io::duplex(65536);
        let (cr, cw) = tokio::io::split(c_pipe);
        let (sr, sw) = tokio::io::split(s_pipe);
        let (stop_tx, stop_rx) = watch::channel(false);

        let (c_res, s_res) = tokio::join!(
            client_handshake(cr, cw, &kp.public),
            server_handshake(sr, sw, &kp.private)
        );
        let (c_nr, c_nw) = c_res.unwrap();
        let (s_nr, s_nw) = s_res.unwrap();

        let client = SmuxSession::client(c_nr, c_nw, stop_rx.clone());
        let server = SmuxSession::server(s_nr, s_nw, stop_rx);

        // Echo server accepting 2 concurrent streams
        let server_task = tokio::spawn(async move {
            for _ in 0..2 {
                let mut stream = server.accept_stream().await.unwrap();
                tokio::spawn(async move {
                    let mut buf = vec![0u8; 8192];
                    loop {
                        let n = stream.read(&mut buf).await.unwrap();
                        if n == 0 {
                            break;
                        }
                        stream.write_all(&buf[..n]).await.unwrap();
                    }
                    stream.close().await;
                });
            }
        });

        // Stream 1: large payload > INITIAL_PEER_WINDOW (300 KiB) to verify cmdUPD flow control!
        let st1 = client.open_stream().await.unwrap();
        let big: Vec<u8> = (0..320_000).map(|i| (i % 253) as u8).collect();
        let (mut st1_r, st1_w) = st1.split();
        let write_big = tokio::spawn({
            let big = big.clone();
            async move {
                st1_w.write_all(&big).await.unwrap();
                st1_w.close().await;
            }
        });
        let mut echoed = Vec::with_capacity(big.len());
        let mut tmp = vec![0u8; 8192];
        while echoed.len() < big.len() {
            let n = st1_r.read(&mut tmp).await.unwrap();
            assert!(n > 0);
            echoed.extend_from_slice(&tmp[..n]);
        }
        assert_eq!(echoed, big);
        write_big.await.unwrap();

        // Stream 2: concurrent small payload
        let mut st2 = client.open_stream().await.unwrap();
        st2.write_all(b"second stream").await.unwrap();
        let mut b2 = [0u8; 13];
        let n = st2.read(&mut b2).await.unwrap();
        assert_eq!(&b2[..n], b"second stream");
        st2.close().await;

        server_task.await.unwrap();
        let _ = stop_tx.send(true);
    }
}
