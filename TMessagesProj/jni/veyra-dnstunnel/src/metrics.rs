use serde::Serialize;
use std::sync::atomic::{AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::Mutex;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
#[repr(u8)]
pub enum TunnelState {
    Stopped = 0,
    Starting = 1,
    Connecting = 2,
    Connected = 3,
    Reconnecting = 4,
    Error = 5,
}

impl TunnelState {
    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Starting,
            2 => Self::Connecting,
            3 => Self::Connected,
            4 => Self::Reconnecting,
            5 => Self::Error,
            _ => Self::Stopped,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct TunnelMetricsSnapshot {
    pub state: TunnelState,
    pub local_port: u16,
    pub tx_bytes: u64,
    pub rx_bytes: u64,
    pub queries_sent: u64,
    pub responses_recv: u64,
    pub active_streams: u32,
    pub last_rtt_ms: u32,
    pub effective_mtu: u32,
    pub last_error: String,
}

pub struct TunnelMetrics {
    state: AtomicU8,
    local_port: AtomicU32,
    tx_bytes: AtomicU64,
    rx_bytes: AtomicU64,
    queries_sent: AtomicU64,
    responses_recv: AtomicU64,
    active_streams: AtomicU32,
    last_rtt_ms: AtomicU32,
    effective_mtu: AtomicU32,
    last_error: Mutex<String>,
}

impl Default for TunnelMetrics {
    fn default() -> Self {
        Self::new()
    }
}

impl TunnelMetrics {
    pub fn new() -> Self {
        Self {
            state: AtomicU8::new(TunnelState::Stopped as u8),
            local_port: AtomicU32::new(0),
            tx_bytes: AtomicU64::new(0),
            rx_bytes: AtomicU64::new(0),
            queries_sent: AtomicU64::new(0),
            responses_recv: AtomicU64::new(0),
            active_streams: AtomicU32::new(0),
            last_rtt_ms: AtomicU32::new(0),
            effective_mtu: AtomicU32::new(0),
            last_error: Mutex::new(String::new()),
        }
    }

    pub fn reset(&self) {
        self.state.store(TunnelState::Starting as u8, Ordering::Relaxed);
        self.local_port.store(0, Ordering::Relaxed);
        self.tx_bytes.store(0, Ordering::Relaxed);
        self.rx_bytes.store(0, Ordering::Relaxed);
        self.queries_sent.store(0, Ordering::Relaxed);
        self.responses_recv.store(0, Ordering::Relaxed);
        self.active_streams.store(0, Ordering::Relaxed);
        self.last_rtt_ms.store(0, Ordering::Relaxed);
        self.effective_mtu.store(0, Ordering::Relaxed);
        if let Ok(mut err) = self.last_error.lock() {
            err.clear();
        }
    }

    pub fn set_state(&self, state: TunnelState) {
        self.state.store(state as u8, Ordering::Relaxed);
    }

    pub fn state(&self) -> TunnelState {
        TunnelState::from_u8(self.state.load(Ordering::Relaxed))
    }

    pub fn set_local_port(&self, port: u16) {
        self.local_port.store(port as u32, Ordering::Relaxed);
    }

    pub fn set_effective_mtu(&self, mtu: usize) {
        self.effective_mtu.store(mtu as u32, Ordering::Relaxed);
    }

    pub fn add_tx(&self, bytes: u64) {
        self.tx_bytes.fetch_add(bytes, Ordering::Relaxed);
    }

    pub fn add_rx(&self, bytes: u64) {
        self.rx_bytes.fetch_add(bytes, Ordering::Relaxed);
    }

    pub fn inc_queries_sent(&self) {
        self.queries_sent.fetch_add(1, Ordering::Relaxed);
    }

    pub fn inc_responses_recv(&self) {
        self.responses_recv.fetch_add(1, Ordering::Relaxed);
    }

    pub fn inc_streams(&self) {
        self.active_streams.fetch_add(1, Ordering::Relaxed);
    }

    pub fn dec_streams(&self) {
        let mut cur = self.active_streams.load(Ordering::Relaxed);
        while cur > 0 {
            match self.active_streams.compare_exchange_weak(
                cur,
                cur - 1,
                Ordering::Relaxed,
                Ordering::Relaxed,
            ) {
                Ok(_) => break,
                Err(next) => cur = next,
            }
        }
    }

    pub fn set_rtt_ms(&self, rtt_ms: u32) {
        self.last_rtt_ms.store(rtt_ms, Ordering::Relaxed);
    }

    pub fn set_error(&self, msg: impl Into<String>) {
        if let Ok(mut err) = self.last_error.lock() {
            *err = msg.into();
        }
    }

    pub fn clear_error(&self) {
        if let Ok(mut err) = self.last_error.lock() {
            err.clear();
        }
    }

    pub fn last_error(&self) -> String {
        self.last_error
            .lock()
            .map(|s| s.clone())
            .unwrap_or_default()
    }

    pub fn snapshot(&self) -> TunnelMetricsSnapshot {
        TunnelMetricsSnapshot {
            state: self.state(),
            local_port: self.local_port.load(Ordering::Relaxed) as u16,
            tx_bytes: self.tx_bytes.load(Ordering::Relaxed),
            rx_bytes: self.rx_bytes.load(Ordering::Relaxed),
            queries_sent: self.queries_sent.load(Ordering::Relaxed),
            responses_recv: self.responses_recv.load(Ordering::Relaxed),
            active_streams: self.active_streams.load(Ordering::Relaxed),
            last_rtt_ms: self.last_rtt_ms.load(Ordering::Relaxed),
            effective_mtu: self.effective_mtu.load(Ordering::Relaxed),
            last_error: self.last_error(),
        }
    }
}
