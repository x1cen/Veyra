use crate::turbotunnel::noise::{NoiseReader, NoiseWriter};
use std::collections::{HashMap, VecDeque};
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
const MAX_STREAM_RECV_BYTES: usize = (DEFAULT_STREAM_WINDOW as usize) * 2;
const INITIAL_PEER_WINDOW: u32 = 262_144; // 256 KiB (matches xtaci/smux)
const KEEPALIVE_INTERVAL: Duration = Duration::from_secs(10);
const KEEPALIVE_TIMEOUT: Duration = Duration::from_secs(90);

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

struct RecvQueueInner {
    chunks: VecDeque<Vec<u8>>,
    buffered_bytes: usize,
    eof: bool,
}

/// Non-blocking byte-bounded receive queue per smux stream.
/// Because `push` never `.await`s, a slow consumer on one stream can never stall the
/// shared `SmuxSession` reader task or block other multiplexed streams.
struct StreamRecvQueue {
    inner: std::sync::Mutex<RecvQueueInner>,
    notify: Notify,
}

impl StreamRecvQueue {
    fn new() -> Self {
        Self {
            inner: std::sync::Mutex::new(RecvQueueInner {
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
        if guard.buffered_bytes.saturating_add(data.len()) > MAX_STREAM_RECV_BYTES {
            log::warn!(
                "smux stream recv buffer overflow ({} bytes), closing stream recv",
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
    rx_queue: Option<Arc<StreamRecvQueue>>,
    shared: Arc<StreamShared>,
}

pub struct SmuxSession {
    ctrl_tx: mpsc::Sender<Frame>,
    data_tx: mpsc::Sender<Frame>,
    streams: Arc<Mutex<HashMap<u32, StreamEntry>>>,
    next_sid: AtomicU32,
    closed: Arc<AtomicBool>,
    accept_rx: Mutex<mpsc::Receiver<SmuxStream>>,
}

pub struct SmuxStream {
    sid: u32,
    ctrl_tx: mpsc::Sender<Frame>,
    data_tx: mpsc::Sender<Frame>,
    rx: Arc<StreamRecvQueue>,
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

fn try_send_window_update(
    ctrl_tx: &mpsc::Sender<Frame>,
    sid: u32,
    consumed: &mut u32,
    unacked_consumed: &mut u32,
    n: u32,
) {
    *consumed = consumed.wrapping_add(n);
    *unacked_consumed = unacked_consumed.saturating_add(n);
    if *unacked_consumed >= DEFAULT_STREAM_WINDOW / 4 {
        let mut upd = [0u8; 8];
        upd[0..4].copy_from_slice(&consumed.to_le_bytes());
        upd[4..8].copy_from_slice(&DEFAULT_STREAM_WINDOW.to_le_bytes());
        // Non-blocking try_send prevents reader-to-writer AB-BA deadlock; if ctrl_tx is momentarily
        // full, keep unacked_consumed so the next read retries immediately.
        if ctrl_tx
            .try_send(Frame {
                cmd: CMD_UPD,
                sid,
                data: upd.to_vec(),
            })
            .is_ok()
        {
            *unacked_consumed = 0;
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
        let (ctrl_tx, mut ctrl_rx) = mpsc::channel::<Frame>(512);
        let (data_tx, mut data_rx) = mpsc::channel::<Frame>(256);
        let (accept_tx, accept_rx) = mpsc::channel::<SmuxStream>(64);
        let streams: Arc<Mutex<HashMap<u32, StreamEntry>>> = Arc::new(Mutex::new(HashMap::new()));
        let closed = Arc::new(AtomicBool::new(false));
        let last_activity = Arc::new(Mutex::new(Instant::now()));
        let (abort_tx, abort_rx) = watch::channel(false);

        // Writer task: prioritizes control frames (SYN/FIN/NOP/UPD) over bulk PSH data.
        let closed_w = closed.clone();
        let abort_tx_w = abort_tx.clone();
        let mut abort_rx_w = abort_rx.clone();
        let mut shutdown_w = shutdown.clone();
        tokio::spawn(async move {
            loop {
                let frame = tokio::select! {
                    biased;
                    _ = shutdown_w.changed() => {
                        if *shutdown_w.borrow() { break; }
                        continue;
                    }
                    _ = abort_rx_w.changed() => {
                        if *abort_rx_w.borrow() { break; }
                        continue;
                    }
                    maybe_ctrl = ctrl_rx.recv() => {
                        match maybe_ctrl {
                            Some(f) => f,
                            None => break,
                        }
                    }
                    maybe_data = data_rx.recv() => {
                        match maybe_data {
                            Some(f) => f,
                            None => break,
                        }
                    }
                };
                let encoded = frame.encode();
                if writer.write_all_encrypted(&encoded).await.is_err() {
                    break;
                }
            }
            closed_w.store(true, Ordering::Release);
            let _ = abort_tx_w.send(true);
        });

        // Keepalive task
        let ctrl_tx_ka = ctrl_tx.clone();
        let closed_ka = closed.clone();
        let abort_tx_ka = abort_tx.clone();
        let mut abort_rx_ka = abort_rx.clone();
        let last_act_ka = last_activity.clone();
        let mut shutdown_ka = shutdown.clone();
        let ka_interval = cfg.keepalive_interval.max(Duration::from_secs(2));
        let ka_timeout = cfg.keepalive_timeout.max(ka_interval * 2);
        tokio::spawn(async move {
            let mut interval =
                tokio::time::interval_at(tokio::time::Instant::now() + ka_interval, ka_interval);
            interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            loop {
                tokio::select! {
                    _ = shutdown_ka.changed() => {
                        if *shutdown_ka.borrow() { break; }
                    }
                    _ = abort_rx_ka.changed() => {
                        if *abort_rx_ka.borrow() { break; }
                    }
                    _ = interval.tick() => {
                        if closed_ka.load(Ordering::Acquire) {
                            break;
                        }
                        let elapsed = last_act_ka.lock().await.elapsed();
                        if elapsed > ka_timeout {
                            log::warn!(
                                "smux keepalive timeout ({}ms without frames), closing session",
                                elapsed.as_millis()
                            );
                            closed_ka.store(true, Ordering::Release);
                            let _ = abort_tx_ka.send(true);
                            break;
                        }
                        let _ = ctrl_tx_ka.try_send(Frame { cmd: CMD_NOP, sid: 0, data: Vec::new() });
                    }
                }
            }
        });

        // Reader task
        let streams_r = streams.clone();
        let closed_r = closed.clone();
        let abort_tx_r = abort_tx;
        let mut abort_rx_r = abort_rx;
        let ctrl_tx_r = ctrl_tx.clone();
        let data_tx_r = data_tx.clone();
        let last_act_r = last_activity;
        tokio::spawn(async move {
            let mut hdr = [0u8; HEADER_SIZE];
            loop {
                let read_res = tokio::select! {
                    _ = shutdown.changed() => {
                        if *shutdown.borrow() { break; }
                        continue;
                    }
                    _ = abort_rx_r.changed() => {
                        if *abort_rx_r.borrow() { break; }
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
                if len > 0 {
                    let body_res = tokio::select! {
                        _ = shutdown.changed() => {
                            if *shutdown.borrow() { break; }
                            Err("shutdown".to_string())
                        }
                        _ = abort_rx_r.changed() => {
                            if *abort_rx_r.borrow() { break; }
                            Err("aborted".to_string())
                        }
                        res = reader.read_exact_bytes(&mut body) => res,
                    };
                    if body_res.is_err() {
                        break;
                    }
                }

                match cmd {
                    CMD_SYN => {
                        let rx_queue = Arc::new(StreamRecvQueue::new());
                        let shared = Arc::new(StreamShared::new());
                        let mut guard = streams_r.lock().await;
                        if guard.contains_key(&sid) {
                            continue;
                        }
                        guard.insert(
                            sid,
                            StreamEntry {
                                rx_queue: Some(rx_queue.clone()),
                                shared: shared.clone(),
                            },
                        );
                        drop(guard);
                        let stream = SmuxStream {
                            sid,
                            ctrl_tx: ctrl_tx_r.clone(),
                            data_tx: data_tx_r.clone(),
                            rx: rx_queue,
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
                        // Peer finished writing (half-close): mark rx EOF so our reader drains
                        // queued data then sees EOF, while keeping write side open until we close.
                        let mut guard = streams_r.lock().await;
                        let should_remove = if let Some(entry) = guard.get_mut(&sid) {
                            if let Some(q) = entry.rx_queue.take() {
                                q.close_rx();
                            }
                            entry.shared.closed.load(Ordering::Acquire)
                        } else {
                            false
                        };
                        if should_remove {
                            guard.remove(&sid);
                        }
                    }
                    CMD_PSH => {
                        let q_opt = {
                            let guard = streams_r.lock().await;
                            guard.get(&sid).and_then(|e| e.rx_queue.clone())
                        };
                        if let Some(q) = q_opt {
                            if !body.is_empty() && !q.push(body) {
                                let mut guard = streams_r.lock().await;
                                if let Some(entry) = guard.get_mut(&sid) {
                                    entry.rx_queue = None;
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
            let _ = abort_tx_r.send(true);
            let mut guard = streams_r.lock().await;
            for (_, entry) in guard.drain() {
                if let Some(q) = entry.rx_queue {
                    q.close_rx();
                }
                entry.shared.closed.store(true, Ordering::Release);
                entry.shared.write_notify.notify_waiters();
            }
        });

        Arc::new(Self {
            ctrl_tx,
            data_tx,
            streams,
            next_sid: AtomicU32::new(if is_client { 1 } else { 2 }),
            closed,
            accept_rx: Mutex::new(accept_rx),
        })
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire)
    }

    /// Queues an immediate smux `CMD_NOP` keepalive frame to trigger a KCP round-trip probe
    /// after a network/VPN switch without blocking the caller.
    pub fn send_keepalive(&self) {
        if !self.is_closed() {
            let _ = self.ctrl_tx.try_send(Frame {
                cmd: CMD_NOP,
                sid: 0,
                data: Vec::new(),
            });
        }
    }

    pub async fn open_stream(&self) -> Result<SmuxStream, String> {
        if self.is_closed() {
            return Err("smux session closed".to_string());
        }
        let sid = self.next_sid.fetch_add(2, Ordering::Relaxed);
        let rx_queue = Arc::new(StreamRecvQueue::new());
        let shared = Arc::new(StreamShared::new());

        {
            let mut guard = self.streams.lock().await;
            guard.insert(
                sid,
                StreamEntry {
                    rx_queue: Some(rx_queue.clone()),
                    shared: shared.clone(),
                },
            );
        }

        if self
            .ctrl_tx
            .send(Frame {
                cmd: CMD_SYN,
                sid,
                data: Vec::new(),
            })
            .await
            .is_err()
        {
            self.streams.lock().await.remove(&sid);
            return Err("smux writer closed".to_string());
        }

        // Advertise our initial receive window immediately (smux v2).
        let mut upd = [0u8; 8];
        upd[0..4].copy_from_slice(&0u32.to_le_bytes());
        upd[4..8].copy_from_slice(&DEFAULT_STREAM_WINDOW.to_le_bytes());
        let _ = self
            .ctrl_tx
            .send(Frame {
                cmd: CMD_UPD,
                sid,
                data: upd.to_vec(),
            })
            .await;

        Ok(SmuxStream {
            sid,
            ctrl_tx: self.ctrl_tx.clone(),
            data_tx: self.data_tx.clone(),
            rx: rx_queue,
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
            try_send_window_update(
                &self.ctrl_tx,
                self.sid,
                &mut self.consumed,
                &mut self.unacked_consumed,
                take as u32,
            );
            return Ok(take);
        }

        match self.rx.pop().await {
            Some(chunk) => {
                let take = chunk.len().min(dst.len());
                dst[..take].copy_from_slice(&chunk[..take]);
                if take < chunk.len() {
                    self.pending = chunk;
                    self.pending_pos = take;
                }
                try_send_window_update(
                    &self.ctrl_tx,
                    self.sid,
                    &mut self.consumed,
                    &mut self.unacked_consumed,
                    take as u32,
                );
                Ok(take)
            }
            None => Ok(0),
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
            self.data_tx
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
                .data_tx
                .send(Frame {
                    cmd: CMD_FIN,
                    sid: self.sid,
                    data: Vec::new(),
                })
                .await;
            let mut guard = self.streams.lock().await;
            if let Some(entry) = guard.remove(&self.sid) {
                if let Some(q) = entry.rx_queue {
                    q.close_rx();
                }
            }
        }
    }

    /// Splits the stream into independent reader and writer handles for bidirectional forwarding.
    pub fn split(self) -> (SmuxStreamReader, SmuxStreamWriter) {
        let reader = SmuxStreamReader {
            sid: self.sid,
            ctrl_tx: self.ctrl_tx.clone(),
            rx: self.rx,
            consumed: self.consumed,
            unacked_consumed: self.unacked_consumed,
            pending: self.pending,
            pending_pos: self.pending_pos,
        };
        let writer = SmuxStreamWriter {
            sid: self.sid,
            data_tx: self.data_tx,
            shared: self.shared,
            streams: self.streams,
        };
        (reader, writer)
    }
}

pub struct SmuxStreamReader {
    sid: u32,
    ctrl_tx: mpsc::Sender<Frame>,
    rx: Arc<StreamRecvQueue>,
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
            try_send_window_update(
                &self.ctrl_tx,
                self.sid,
                &mut self.consumed,
                &mut self.unacked_consumed,
                take as u32,
            );
            return Ok(take);
        }
        match self.rx.pop().await {
            Some(chunk) => {
                let take = chunk.len().min(dst.len());
                dst[..take].copy_from_slice(&chunk[..take]);
                if take < chunk.len() {
                    self.pending = chunk;
                    self.pending_pos = take;
                }
                try_send_window_update(
                    &self.ctrl_tx,
                    self.sid,
                    &mut self.consumed,
                    &mut self.unacked_consumed,
                    take as u32,
                );
                Ok(take)
            }
            None => Ok(0),
        }
    }
}

pub struct SmuxStreamWriter {
    sid: u32,
    data_tx: mpsc::Sender<Frame>,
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
            self.data_tx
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
                .data_tx
                .send(Frame {
                    cmd: CMD_FIN,
                    sid: self.sid,
                    data: Vec::new(),
                })
                .await;
            let mut guard = self.streams.lock().await;
            let peer_done = guard
                .get(&self.sid)
                .map(|e| e.rx_queue.is_none())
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

    #[tokio::test]
    async fn smux_stalled_stream_does_not_block_other_streams() {
        let kp = generate_keypair().unwrap();
        let (c_pipe, s_pipe) = tokio::io::duplex(262_144);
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

        let server_task = tokio::spawn(async move {
            // Stream 1: blast 200 small frames (> old 128-frame channel cap) while client ignores it.
            let st1 = server.accept_stream().await.unwrap();
            for i in 0u8..200 {
                st1.write_all(&[i; 128]).await.unwrap();
            }
            // Stream 2: simple echo that must complete even while Stream 1 is unread.
            let mut st2 = server.accept_stream().await.unwrap();
            let mut buf = [0u8; 32];
            let n = st2.read(&mut buf).await.unwrap();
            st2.write_all(&buf[..n]).await.unwrap();
            st2.close().await;
            st1.close().await;
        });

        let mut st1 = client.open_stream().await.unwrap();
        // Give server time to flood 200 frames into st1 without reading st1 yet.
        tokio::time::sleep(Duration::from_millis(80)).await;

        let mut st2 = client.open_stream().await.unwrap();
        st2.write_all(b"not-blocked").await.unwrap();
        let mut resp = [0u8; 11];
        tokio::time::timeout(Duration::from_secs(3), async {
            let n = st2.read(&mut resp).await.unwrap();
            assert_eq!(&resp[..n], b"not-blocked");
        })
        .await
        .expect("Stream 2 was head-of-line blocked by unread Stream 1");
        st2.close().await;

        // Now drain Stream 1 and confirm all 200 * 128 bytes arrived intact.
        let mut total = 0usize;
        let mut tmp = vec![0u8; 4096];
        loop {
            let n = st1.read(&mut tmp).await.unwrap();
            if n == 0 {
                break;
            }
            total += n;
        }
        assert_eq!(total, 200 * 128);
        st1.close().await;

        server_task.await.unwrap();
        let _ = stop_tx.send(true);
    }
}
