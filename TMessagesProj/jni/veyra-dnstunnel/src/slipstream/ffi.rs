extern crate openssl_sys;

use std::collections::{HashMap, VecDeque};
use std::ffi::{c_char, c_int, c_void, CString};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

#[repr(C)]
struct VeyraPqCtx {
    _private: [u8; 0],
}

#[repr(C)]
struct VeyraPqCallbacks {
    user_data: *mut c_void,
    on_ready: Option<extern "C" fn(*mut c_void)>,
    on_close: Option<extern "C" fn(*mut c_void, u64, u64, u64)>,
    on_stream_data: Option<extern "C" fn(*mut c_void, u64, *const u8, usize, c_int)>,
    on_stream_reset: Option<extern "C" fn(*mut c_void, u64)>,
    on_stop_sending: Option<extern "C" fn(*mut c_void, u64)>,
    on_prepare_to_send: Option<extern "C" fn(*mut c_void, u64, *mut c_void, usize)>,
    on_path_event: Option<extern "C" fn(*mut c_void, u64, c_int)>,
}

extern "C" {
    fn veyra_pq_current_time() -> u64;

    fn veyra_pq_create_client(
        alpn: *const c_char,
        sni: *const c_char,
        client_mtu: u32,
        recv_mtu: u32,
        cc_name: *const c_char,
        keep_alive_ms: u64,
        idle_timeout_ms: u64,
        multipath_paths: c_int,
        peer_is_v6: c_int,
        peer_ip: *const u8,
        peer_port: u16,
        primary_authoritative: c_int,
        pinned_cert_pem: *const c_char,
        pinned_cert_len: usize,
        cbs: *const VeyraPqCallbacks,
        out_err: *mut c_int,
    ) -> *mut VeyraPqCtx;

    fn veyra_pq_probe_path(
        ctx: *mut VeyraPqCtx,
        peer_is_v6: c_int,
        peer_ip: *const u8,
        peer_port: u16,
        local_is_v6: c_int,
        local_ip: *const u8,
        local_port: u16,
        authoritative: c_int,
        now_us: u64,
    ) -> c_int;

    fn veyra_pq_incoming_packet(
        ctx: *mut VeyraPqCtx,
        bytes: *mut u8,
        len: usize,
        from_is_v6: c_int,
        from_ip: *const u8,
        from_port: u16,
        to_is_v6: c_int,
        to_ip: *const u8,
        to_port: u16,
        now_us: u64,
    ) -> c_int;

    fn veyra_pq_prepare_next_packet(
        ctx: *mut VeyraPqCtx,
        now_us: u64,
        out_buf: *mut u8,
        out_cap: usize,
        out_len: *mut usize,
        out_msg_size: *mut usize,
        out_to_is_v6: *mut c_int,
        out_to_ip: *mut u8,
        out_to_port: *mut u16,
        enable_gso: c_int,
    ) -> c_int;

    fn veyra_pq_get_next_wake_delay(
        ctx: *mut VeyraPqCtx,
        now_us: u64,
        delay_max_us: i64,
    ) -> i64;

    fn veyra_pq_request_poll(ctx: *mut VeyraPqCtx);
    fn veyra_pq_has_ready_stream(ctx: *mut VeyraPqCtx) -> c_int;
    fn veyra_pq_is_flow_blocked(ctx: *mut VeyraPqCtx) -> c_int;
    fn veyra_pq_get_rtt_ms(ctx: *mut VeyraPqCtx) -> u32;
    fn veyra_pq_is_ready(ctx: *mut VeyraPqCtx) -> c_int;
    fn veyra_pq_is_closed(ctx: *mut VeyraPqCtx) -> c_int;
    fn veyra_pq_mark_active_stream(ctx: *mut VeyraPqCtx, stream_id: u64, is_active: c_int)
        -> c_int;
    fn veyra_pq_provide_stream_data(
        send_ctx: *mut c_void,
        nb_bytes: usize,
        is_fin: c_int,
        is_still_active: c_int,
    ) -> *mut u8;
    fn veyra_pq_add_to_stream(
        ctx: *mut VeyraPqCtx,
        stream_id: u64,
        data: *const u8,
        len: usize,
        set_fin: c_int,
    ) -> c_int;
    fn veyra_pq_stream_data_consumed(
        ctx: *mut VeyraPqCtx,
        stream_id: u64,
        new_offset: u64,
    ) -> c_int;
    fn veyra_pq_reset_stream(ctx: *mut VeyraPqCtx, stream_id: u64, err_code: u64) -> c_int;
    fn veyra_pq_stop_sending(ctx: *mut VeyraPqCtx, stream_id: u64, err_code: u64) -> c_int;
    fn veyra_pq_close(ctx: *mut VeyraPqCtx, app_err: u64) -> c_int;
    fn veyra_pq_free(ctx: *mut VeyraPqCtx);

    #[cfg(test)]
    fn veyra_pq_create_test_server(
        alpn: *const c_char,
        server_mtu: u32,
        cbs: *const VeyraPqCallbacks,
        out_cert_pem: *mut c_char,
        out_cert_pem_cap: usize,
    ) -> *mut VeyraPqCtx;
}

#[derive(Debug)]
pub enum QuicEvent {
    Ready,
    Closed {
        app_err: u64,
        local_err: u64,
        remote_err: u64,
    },
    StreamData {
        stream_id: u64,
        data: Vec<u8>,
        fin: bool,
    },
    StreamReset(u64),
    StopSending(u64),
    PathEvent {
        unique_path_id: u64,
        kind: i32,
    },
}

#[derive(Default)]
struct StreamSendBuf {
    data: VecDeque<u8>,
    fin_pending: bool,
    fin_sent: bool,
}

#[derive(Default)]
struct CallbackState {
    events: VecDeque<QuicEvent>,
    send_queues: HashMap<u64, StreamSendBuf>,
}

extern "C" fn cb_on_ready(user_data: *mut c_void) {
    let state = unsafe { &mut *(user_data as *mut CallbackState) };
    state.events.push_back(QuicEvent::Ready);
}

extern "C" fn cb_on_close(user_data: *mut c_void, app_err: u64, local_err: u64, remote_err: u64) {
    let state = unsafe { &mut *(user_data as *mut CallbackState) };
    state.events.push_back(QuicEvent::Closed {
        app_err,
        local_err,
        remote_err,
    });
}

extern "C" fn cb_on_stream_data(
    user_data: *mut c_void,
    stream_id: u64,
    data: *const u8,
    len: usize,
    is_fin: c_int,
) {
    let state = unsafe { &mut *(user_data as *mut CallbackState) };
    let slice = if !data.is_null() && len > 0 {
        unsafe { std::slice::from_raw_parts(data, len).to_vec() }
    } else {
        Vec::new()
    };
    state.events.push_back(QuicEvent::StreamData {
        stream_id,
        data: slice,
        fin: is_fin != 0,
    });
}

extern "C" fn cb_on_stream_reset(user_data: *mut c_void, stream_id: u64) {
    let state = unsafe { &mut *(user_data as *mut CallbackState) };
    state.send_queues.remove(&stream_id);
    state.events.push_back(QuicEvent::StreamReset(stream_id));
}

extern "C" fn cb_on_stop_sending(user_data: *mut c_void, stream_id: u64) {
    let state = unsafe { &mut *(user_data as *mut CallbackState) };
    state.send_queues.remove(&stream_id);
    state.events.push_back(QuicEvent::StopSending(stream_id));
}

extern "C" fn cb_on_prepare_to_send(
    user_data: *mut c_void,
    stream_id: u64,
    send_ctx: *mut c_void,
    max_len: usize,
) {
    let state = unsafe { &mut *(user_data as *mut CallbackState) };
    let Some(entry) = state.send_queues.get_mut(&stream_id) else {
        unsafe {
            veyra_pq_provide_stream_data(send_ctx, 0, 0, 0);
        }
        return;
    };
    let take = entry.data.len().min(max_len);
    let send_fin = entry.fin_pending && !entry.fin_sent && take == entry.data.len();
    let still_active = entry.data.len() > take || (entry.fin_pending && !entry.fin_sent && !send_fin);

    let dst = unsafe {
        veyra_pq_provide_stream_data(
            send_ctx,
            take,
            if send_fin { 1 } else { 0 },
            if still_active { 1 } else { 0 },
        )
    };
    if !dst.is_null() && take > 0 {
        let out_slice = unsafe { std::slice::from_raw_parts_mut(dst, take) };
        for byte in out_slice.iter_mut() {
            *byte = entry.data.pop_front().unwrap_or(0);
        }
    }
    if send_fin {
        entry.fin_sent = true;
    }
    if entry.data.is_empty() && entry.fin_sent {
        state.send_queues.remove(&stream_id);
    }
}

extern "C" fn cb_on_path_event(user_data: *mut c_void, unique_path_id: u64, kind: c_int) {
    let state = unsafe { &mut *(user_data as *mut CallbackState) };
    state.events.push_back(QuicEvent::PathEvent {
        unique_path_id,
        kind,
    });
}

fn split_addr(addr: SocketAddr) -> (c_int, [u8; 16], u16) {
    let mut ip = [0u8; 16];
    match addr.ip() {
        IpAddr::V4(v4) => {
            ip[..4].copy_from_slice(&v4.octets());
            (0, ip, addr.port())
        }
        IpAddr::V6(v6) => {
            ip.copy_from_slice(&v6.octets());
            (1, ip, addr.port())
        }
    }
}

fn join_addr(is_v6: c_int, ip: [u8; 16], port: u16) -> SocketAddr {
    if is_v6 != 0 {
        SocketAddr::new(IpAddr::V6(Ipv6Addr::from(ip)), port)
    } else {
        SocketAddr::new(
            IpAddr::V4(Ipv4Addr::new(ip[0], ip[1], ip[2], ip[3])),
            port,
        )
    }
}

pub struct PreparedPackets {
    pub data: Vec<u8>,
    pub msg_size: usize,
    pub peer_addr: SocketAddr,
}

impl PreparedPackets {
    pub fn segments(&self) -> impl Iterator<Item = &[u8]> {
        let seg = self.msg_size.max(1);
        self.data.chunks(seg)
    }
}

pub struct PicoquicClientParams<'a> {
    pub alpn: &'a str,
    pub sni: &'a str,
    pub client_mtu: u32,
    pub recv_mtu: u32,
    pub congestion_control: &'a str,
    pub keep_alive_ms: u64,
    pub idle_timeout_ms: u64,
    pub multipath_paths: usize,
    pub primary_peer: SocketAddr,
    pub primary_authoritative: bool,
    pub pinned_cert_pem: &'a str,
}

/// Safe single-threaded Rust handle over a picoquic context.
pub struct PicoquicHandle {
    ctx: *mut VeyraPqCtx,
    state: Box<CallbackState>,
}

impl PicoquicHandle {
    pub fn current_time_us() -> u64 {
        unsafe { veyra_pq_current_time() }
    }

    pub fn new_client(params: PicoquicClientParams<'_>) -> Result<Self, String> {
        let alpn_c = CString::new(params.alpn).map_err(|_| "Invalid ALPN".to_string())?;
        let sni_c = CString::new(params.sni).map_err(|_| "Invalid SNI".to_string())?;
        let cc_c = CString::new(params.congestion_control.trim().to_ascii_lowercase())
            .map_err(|_| "Invalid congestion control name".to_string())?;

        let mut state = Box::new(CallbackState::default());
        let cbs = VeyraPqCallbacks {
            user_data: (&mut *state as *mut CallbackState) as *mut c_void,
            on_ready: Some(cb_on_ready),
            on_close: Some(cb_on_close),
            on_stream_data: Some(cb_on_stream_data),
            on_stream_reset: Some(cb_on_stream_reset),
            on_stop_sending: Some(cb_on_stop_sending),
            on_prepare_to_send: Some(cb_on_prepare_to_send),
            on_path_event: Some(cb_on_path_event),
        };

        let (peer_v6, peer_ip, peer_port) = split_addr(params.primary_peer);
        let pinned_trimmed = params.pinned_cert_pem.trim();
        let (pin_ptr, pin_len) = if pinned_trimmed.is_empty() {
            (std::ptr::null(), 0)
        } else {
            (pinned_trimmed.as_ptr() as *const c_char, pinned_trimmed.len())
        };

        let mut err: c_int = 0;
        let ctx = unsafe {
            veyra_pq_create_client(
                alpn_c.as_ptr(),
                sni_c.as_ptr(),
                params.client_mtu,
                params.recv_mtu,
                cc_c.as_ptr(),
                params.keep_alive_ms,
                params.idle_timeout_ms,
                params.multipath_paths as c_int,
                peer_v6,
                peer_ip.as_ptr(),
                peer_port,
                if params.primary_authoritative { 1 } else { 0 },
                pin_ptr,
                pin_len,
                &cbs,
                &mut err,
            )
        };
        if ctx.is_null() {
            let reason = match err {
                -3 => "Invalid pinned certificate PEM or SHA-256 fingerprint",
                -4 => "Failed to create picoquic client connection",
                -5 => "Failed to start picoquic client handshake",
                _ => "Failed to initialize picoquic context",
            };
            return Err(format!("{reason} (code {err})"));
        }

        Ok(Self { ctx, state })
    }

    #[cfg(test)]
    pub fn new_test_server(alpn: &str, server_mtu: u32) -> Result<(Self, String), String> {
        let alpn_c = CString::new(alpn).map_err(|_| "Invalid ALPN".to_string())?;
        let mut state = Box::new(CallbackState::default());
        let cbs = VeyraPqCallbacks {
            user_data: (&mut *state as *mut CallbackState) as *mut c_void,
            on_ready: Some(cb_on_ready),
            on_close: Some(cb_on_close),
            on_stream_data: Some(cb_on_stream_data),
            on_stream_reset: Some(cb_on_stream_reset),
            on_stop_sending: Some(cb_on_stop_sending),
            on_prepare_to_send: Some(cb_on_prepare_to_send),
            on_path_event: Some(cb_on_path_event),
        };
        let mut cert_buf = vec![0u8; 4096];
        let ctx = unsafe {
            veyra_pq_create_test_server(
                alpn_c.as_ptr(),
                server_mtu,
                &cbs,
                cert_buf.as_mut_ptr() as *mut c_char,
                cert_buf.len(),
            )
        };
        if ctx.is_null() {
            return Err("Failed to initialize test picoquic server".to_string());
        }
        let nul = cert_buf.iter().position(|&b| b == 0).unwrap_or(0);
        let cert_pem = String::from_utf8_lossy(&cert_buf[..nul]).to_string();
        Ok((Self { ctx, state }, cert_pem))
    }

    pub fn probe_path(
        &mut self,
        peer: SocketAddr,
        local: SocketAddr,
        authoritative: bool,
        now_us: u64,
    ) -> i32 {
        let (pv6, pip, pport) = split_addr(peer);
        let (lv6, lip, lport) = split_addr(local);
        unsafe {
            veyra_pq_probe_path(
                self.ctx,
                pv6,
                pip.as_ptr(),
                pport,
                lv6,
                lip.as_ptr(),
                lport,
                if authoritative { 1 } else { 0 },
                now_us,
            )
        }
    }

    pub fn incoming_packet(
        &mut self,
        packet: &mut [u8],
        from: SocketAddr,
        to: SocketAddr,
        now_us: u64,
    ) -> i32 {
        let (fv6, fip, fport) = split_addr(from);
        let (tv6, tip, tport) = split_addr(to);
        unsafe {
            veyra_pq_incoming_packet(
                self.ctx,
                packet.as_mut_ptr(),
                packet.len(),
                fv6,
                fip.as_ptr(),
                fport,
                tv6,
                tip.as_ptr(),
                tport,
                now_us,
            )
        }
    }

    pub fn prepare_next_packet(
        &mut self,
        now_us: u64,
        buf_cap: usize,
        enable_gso: bool,
    ) -> Option<PreparedPackets> {
        let mut buf = vec![0u8; buf_cap.max(256)];
        let mut out_len: usize = 0;
        let mut out_msg_size: usize = 0;
        let mut to_v6: c_int = 0;
        let mut to_ip = [0u8; 16];
        let mut to_port: u16 = 0;

        let ret = unsafe {
            veyra_pq_prepare_next_packet(
                self.ctx,
                now_us,
                buf.as_mut_ptr(),
                buf.len(),
                &mut out_len,
                &mut out_msg_size,
                &mut to_v6,
                to_ip.as_mut_ptr(),
                &mut to_port,
                if enable_gso { 1 } else { 0 },
            )
        };
        if ret == 0 && out_len > 0 {
            buf.truncate(out_len);
            Some(PreparedPackets {
                data: buf,
                msg_size: if out_msg_size > 0 {
                    out_msg_size
                } else {
                    out_len
                },
                peer_addr: join_addr(to_v6, to_ip, to_port),
            })
        } else {
            None
        }
    }

    pub fn next_wake_delay_us(&self, now_us: u64, max_delay_us: i64) -> i64 {
        unsafe { veyra_pq_get_next_wake_delay(self.ctx, now_us, max_delay_us) }
    }

    pub fn request_poll(&mut self) {
        unsafe { veyra_pq_request_poll(self.ctx) }
    }

    pub fn has_ready_stream(&self) -> bool {
        unsafe { veyra_pq_has_ready_stream(self.ctx) != 0 }
    }

    pub fn is_flow_blocked(&self) -> bool {
        unsafe { veyra_pq_is_flow_blocked(self.ctx) != 0 }
    }

    pub fn rtt_ms(&self) -> u32 {
        unsafe { veyra_pq_get_rtt_ms(self.ctx) }
    }

    pub fn is_ready(&self) -> bool {
        unsafe { veyra_pq_is_ready(self.ctx) != 0 }
    }

    pub fn is_closed(&self) -> bool {
        unsafe { veyra_pq_is_closed(self.ctx) != 0 }
    }

    pub fn queue_stream_write(&mut self, stream_id: u64, data: &[u8], fin: bool) -> Result<(), String> {
        let entry = self.state.send_queues.entry(stream_id).or_default();
        if !data.is_empty() {
            entry.data.extend(data);
        }
        if fin {
            entry.fin_pending = true;
        }
        let ret = unsafe { veyra_pq_mark_active_stream(self.ctx, stream_id, 1) };
        if ret != 0 {
            return Err(format!("mark_active_stream failed ({ret})"));
        }
        Ok(())
    }

    pub fn stream_send_queued_bytes(&self, stream_id: u64) -> usize {
        self.state
            .send_queues
            .get(&stream_id)
            .map(|e| e.data.len())
            .unwrap_or(0)
    }

    #[allow(dead_code)]
    pub fn add_to_stream(&mut self, stream_id: u64, data: &[u8], fin: bool) -> i32 {
        unsafe {
            veyra_pq_add_to_stream(
                self.ctx,
                stream_id,
                data.as_ptr(),
                data.len(),
                if fin { 1 } else { 0 },
            )
        }
    }

    pub fn stream_data_consumed(&mut self, stream_id: u64, new_offset: u64) -> i32 {
        unsafe { veyra_pq_stream_data_consumed(self.ctx, stream_id, new_offset) }
    }

    pub fn reset_stream(&mut self, stream_id: u64, err_code: u64) -> i32 {
        self.state.send_queues.remove(&stream_id);
        unsafe { veyra_pq_reset_stream(self.ctx, stream_id, err_code) }
    }

    pub fn stop_sending(&mut self, stream_id: u64, err_code: u64) -> i32 {
        unsafe { veyra_pq_stop_sending(self.ctx, stream_id, err_code) }
    }

    pub fn close(&mut self, app_err: u64) {
        unsafe {
            veyra_pq_close(self.ctx, app_err);
        }
    }

    pub fn drain_events(&mut self) -> Vec<QuicEvent> {
        self.state.events.drain(..).collect()
    }
}

impl Drop for PicoquicHandle {
    fn drop(&mut self) {
        if !self.ctx.is_null() {
            unsafe {
                veyra_pq_free(self.ctx);
            }
            self.ctx = std::ptr::null_mut();
        }
    }
}
