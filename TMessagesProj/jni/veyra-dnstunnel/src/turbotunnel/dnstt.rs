use crate::config::TunnelConfig;
use crate::dns::transport::DnsTransport;
use crate::dns::wire::{
    base32_encode_lower, decode_rdata_txt, dns_name_capacity, DnsMessage, DnsName, RCODE_NOERROR,
    RR_TXT,
};
use rand::RngCore;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{mpsc, watch};

pub const DNSTT_CLIENT_ID_LEN: usize = 8;
pub const DNSTT_NUM_PADDING_DATA: usize = 3;
pub const DNSTT_NUM_PADDING_POLL: usize = 8;

/// Pluggable DNS packet codec used by TurboTunnel (DNSTT, NoizDNS, VayDNS).
pub trait DnsPacketCodec: Send + Sync + 'static {
    /// Effective KCP MTU allowed by this codec for the configured domain.
    fn effective_mtu(&self) -> usize;

    /// Encodes a single KCP packet (or empty slice for a poll query) into a complete DNS query wire packet.
    fn encode_query(&self, payload: &[u8]) -> Result<Vec<u8>, String>;

    /// Decodes zero or more KCP packets from a received DNS response wire packet.
    fn decode_response(&self, wire: &[u8]) -> Vec<Vec<u8>>;

    /// Optional extra delay / rate-limiting hook before sending a query (used by VayDNS RPS & NoizDNS jitter).
    fn pre_send_delay(&self) -> Option<Duration> {
        None
    }

    /// Whether poll jitter (±30%) should be applied to idle poll delays.
    fn poll_jitter(&self) -> bool {
        false
    }

    /// Whether burst/slow-poll idle pattern should be used.
    fn burst_mode(&self) -> bool {
        false
    }
}

/// Standard DNSTT wire codec (`[ClientID:8][224+n][pad:n][len:1][kcp_pkt]` -> Base32 -> 63B labels).
pub struct DnsttCodec {
    pub client_id: [u8; DNSTT_CLIENT_ID_LEN],
    pub domain: DnsName,
    pub edns0_size: u16,
    pub rd: bool,
    pub mtu: usize,
    pub data_padding: usize,
}

impl DnsttCodec {
    pub fn new(config: &TunnelConfig) -> Result<Self, String> {
        let domain = DnsName::parse(&config.domain)?;
        let cap = dns_name_capacity(&domain);
        let data_padding = DNSTT_NUM_PADDING_DATA;
        let overhead = DNSTT_CLIENT_ID_LEN + 1 + data_padding + 1;
        let mut mtu = cap.saturating_sub(overhead).min(223);
        if config.max_payload > 0 && config.max_payload < mtu {
            mtu = config.max_payload;
        }
        if mtu < 64 {
            return Err(format!(
                "Tunnel domain '{}' leaves only {} bytes for payload (need >= 64); use a shorter domain",
                config.domain, mtu
            ));
        }
        let mut client_id = [0u8; DNSTT_CLIENT_ID_LEN];
        rand::thread_rng().fill_bytes(&mut client_id);
        Ok(Self {
            client_id,
            domain,
            edns0_size: if config.edns0_size > 0 {
                config.edns0_size
            } else {
                1232
            },
            rd: !config.authoritative,
            mtu,
            data_padding,
        })
    }
}

impl DnsPacketCodec for DnsttCodec {
    fn effective_mtu(&self) -> usize {
        self.mtu
    }

    fn encode_query(&self, payload: &[u8]) -> Result<Vec<u8>, String> {
        if payload.len() >= 224 {
            return Err(format!(
                "DNSTT packet too long ({} bytes, max 223)",
                payload.len()
            ));
        }
        let pad_len = if payload.is_empty() {
            DNSTT_NUM_PADDING_POLL
        } else {
            self.data_padding
        };
        let mut raw = Vec::with_capacity(DNSTT_CLIENT_ID_LEN + 1 + pad_len + 1 + payload.len());
        raw.extend_from_slice(&self.client_id);
        raw.push((224 + pad_len) as u8);
        if pad_len > 0 {
            let start = raw.len();
            raw.resize(start + pad_len, 0);
            rand::thread_rng().fill_bytes(&mut raw[start..]);
        }
        if !payload.is_empty() {
            raw.push(payload.len() as u8);
            raw.extend_from_slice(payload);
        }

        let b32 = base32_encode_lower(&raw);
        let mut labels: Vec<Vec<u8>> = b32.chunks(63).map(|c| c.to_vec()).collect();
        labels.extend(self.domain.labels.iter().cloned());
        let qname = DnsName::from_labels(labels)?;

        let id: u16 = rand::random();
        let msg = DnsMessage::new_query(id, qname, RR_TXT, self.edns0_size, self.rd);
        Ok(msg.encode())
    }

    fn decode_response(&self, wire: &[u8]) -> Vec<Vec<u8>> {
        decode_dnstt_txt_response(wire, &self.domain)
    }
}

/// Decodes downstream `[u16 BE len][kcp_pkt]...` packets from a DNS TXT response for `domain`.
pub fn decode_dnstt_txt_response(wire: &[u8], domain: &DnsName) -> Vec<Vec<u8>> {
    let Ok(msg) = DnsMessage::decode(wire) else {
        return Vec::new();
    };
    if !msg.header.is_response() || msg.header.rcode() != RCODE_NOERROR {
        return Vec::new();
    }
    let mut packets = Vec::new();
    for ans in &msg.answers {
        if ans.rtype != RR_TXT {
            continue;
        }
        if ans.name.trim_suffix(domain).is_none() {
            continue;
        }
        if let Ok(payload) = decode_rdata_txt(&ans.rdata) {
            packets.extend(unpack_length_prefixed_packets(&payload));
        }
    }
    packets
}

/// Extracts `[u16 BE len][packet]` sequence from a DNS downstream payload.
pub fn unpack_length_prefixed_packets(payload: &[u8]) -> Vec<Vec<u8>> {
    let mut packets = Vec::new();
    let mut pos = 0usize;
    while pos + 2 <= payload.len() {
        let len = u16::from_be_bytes([payload[pos], payload[pos + 1]]) as usize;
        pos += 2;
        if pos + len > payload.len() {
            break;
        }
        if len > 0 {
            packets.push(payload[pos..pos + len].to_vec());
        }
        pos += len;
    }
    packets
}

/// Packs packets as `[u16 BE len][packet]` (used by mock servers and tests).
pub fn pack_length_prefixed_packets(packets: &[&[u8]]) -> Vec<u8> {
    let total: usize = packets.iter().map(|p| 2 + p.len()).sum();
    let mut out = Vec::with_capacity(total);
    for p in packets {
        out.extend_from_slice(&(p.len() as u16).to_be_bytes());
        out.extend_from_slice(p);
    }
    out
}

fn apply_jitter(base: Duration, enabled: bool) -> Duration {
    if !enabled {
        return base;
    }
    let r: u16 = rand::random();
    let factor = 0.7 + 0.6 * (r as f64 / 65535.0);
    Duration::from_secs_f64((base.as_secs_f64() * factor).max(0.01))
}

/// Spawns the adaptive DNS polling send/recv loops connecting KCP packet channels to `DnsTransport`.
/// Returns `(kcp_out_tx, kcp_in_rx, kcp_rx_packets)` where `kcp_rx_packets` increments on each
/// DNS response carrying at least one valid decoded KCP packet.
pub fn spawn_dns_packet_loop(
    transport: Arc<DnsTransport>,
    codec: Arc<dyn DnsPacketCodec>,
    config: &TunnelConfig,
    mut background_rx: watch::Receiver<bool>,
    mut rebind_rx: watch::Receiver<u64>,
    shutdown: watch::Receiver<bool>,
) -> (mpsc::Sender<Vec<u8>>, mpsc::Receiver<Vec<u8>>, Arc<AtomicU64>) {
    let (kcp_out_tx, mut kcp_out_rx) = mpsc::channel::<Vec<u8>>(1024);
    let (kcp_in_tx, kcp_in_rx) = mpsc::channel::<Vec<u8>>(512);
    let kcp_rx_packets = Arc::new(AtomicU64::new(0));

    let poll_limit = config.poll_limit.clamp(1, 32);
    let (poll_tx, mut poll_rx) = mpsc::channel::<()>(poll_limit);

    // Recv loop: transport -> decode -> kcp_in_tx + immediate poll trigger
    let transport_r = transport.clone();
    let codec_r = codec.clone();
    let kcp_rx_packets_r = kcp_rx_packets.clone();
    let mut shutdown_r = shutdown.clone();
    tokio::spawn(async move {
        loop {
            let wire = tokio::select! {
                _ = shutdown_r.changed() => {
                    if *shutdown_r.borrow() { break; }
                    continue;
                }
                maybe = transport_r.recv() => {
                    match maybe {
                        Some(w) => w,
                        None => break,
                    }
                }
            };
            let pkts = codec_r.decode_response(&wire);
            let mut got_any = false;
            for pkt in pkts {
                got_any = true;
                if kcp_in_tx.send(pkt).await.is_err() {
                    return;
                }
            }
            if got_any {
                kcp_rx_packets_r.fetch_add(1, Ordering::Relaxed);
                // Match upstream dnstt-client: queue up to 2 polls when data arrives so
                // downstream concurrency ramps to poll_limit and survives single drops.
                let _ = poll_tx.try_send(());
                let _ = poll_tx.try_send(());
            }
        }
    });

    // Send & adaptive poll loop
    let init_delay = Duration::from_millis(config.init_poll_ms.clamp(20, 2000));
    let max_delay = Duration::from_millis(config.max_poll_ms.clamp(200, 30_000));
    let mut shutdown_s = shutdown;

    tokio::spawn(async move {
        let mut poll_delay = init_delay;
        let mut burst_remaining: u8 = 3;
        // Soft micro-burst pacing: allow 8 immediate queries, then space sustained bursts by 2ms
        // so resolver/NAT UDP queues don't drop packets during multi-connection surges.
        let mut burst_tokens: u32 = 8;
        let mut last_send_at = std::time::Instant::now();

        loop {
            let is_bg = *background_rx.borrow();
            let effective_max = if is_bg {
                max_delay.max(Duration::from_secs(4))
            } else {
                max_delay
            };
            let wait_dur = apply_jitter(poll_delay.min(effective_max), codec.poll_jitter());
            let mut poll_timer_expired = false;

            // Prioritize outgoing KCP data packets over empty polls.
            let payload: Vec<u8> = match kcp_out_rx.try_recv() {
                Ok(p) => {
                    let _ = poll_rx.try_recv(); // data displaces one pending poll
                    p
                }
                Err(_) => {
                    tokio::select! {
                        biased;
                        _ = shutdown_s.changed() => {
                            if *shutdown_s.borrow() { break; }
                            continue;
                        }
                        Ok(()) = rebind_rx.changed() => {
                            // Network/VPN socket rebound: wake immediately and poll on the fresh socket.
                            poll_delay = init_delay;
                            burst_remaining = 3;
                            Vec::new()
                        }
                        Ok(()) = background_rx.changed() => {
                            // Immediately wake up and poll when returning from background to foreground.
                            if !*background_rx.borrow() {
                                poll_delay = init_delay;
                                burst_remaining = 3;
                                Vec::new()
                            } else {
                                continue;
                            }
                        }
                        maybe_data = kcp_out_rx.recv() => {
                            match maybe_data {
                                Some(p) => {
                                    let _ = poll_rx.try_recv();
                                    p
                                }
                                None => break,
                            }
                        }
                        Some(()) = poll_rx.recv() => {
                            Vec::new()
                        }
                        _ = tokio::time::sleep(wait_dur) => {
                            poll_timer_expired = true;
                            Vec::new()
                        }
                    }
                }
            };

            if poll_timer_expired {
                if codec.burst_mode() {
                    if burst_remaining > 0 {
                        poll_delay = Duration::from_millis(120)
                            + apply_jitter(Duration::from_millis(80), true);
                        burst_remaining -= 1;
                    } else {
                        let slow_pause = Duration::from_millis(1500)
                            + apply_jitter(Duration::from_millis(1500), true);
                        poll_delay = slow_pause.min(effective_max.max(Duration::from_secs(3)));
                        burst_remaining = 2 + (rand::random::<u8>() % 3);
                    }
                } else {
                    poll_delay = (poll_delay * 2).min(effective_max);
                }
            } else {
                poll_delay = init_delay;
                // Keep rapid follow-up polls armed right after active traffic so server responses
                // aren't delayed by a multi-second NoizDNS slow-poll window.
                burst_remaining = 3;
            }

            if let Some(delay) = codec.pre_send_delay() {
                if !delay.is_zero() {
                    tokio::time::sleep(delay).await;
                }
            } else {
                let elapsed_ms = last_send_at.elapsed().as_millis() as u32;
                if elapsed_ms >= 2 {
                    burst_tokens = (burst_tokens + elapsed_ms / 2).min(8);
                }
                if burst_tokens == 0 {
                    tokio::time::sleep(Duration::from_millis(2)).await;
                } else {
                    burst_tokens -= 1;
                }
                last_send_at = std::time::Instant::now();
            }

            match codec.encode_query(&payload) {
                Ok(wire) => {
                    if transport.send(wire).await.is_err() {
                        break;
                    }
                }
                Err(e) => {
                    log::warn!("DNS encode_query error: {e}");
                }
            }
        }
    });

    (kcp_out_tx, kcp_in_rx, kcp_rx_packets)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::{Protocol, ResolverEntry};
    use crate::dns::wire::{base32_decode, encode_rdata_txt, CLASS_IN, DnsRecord};

    #[test]
    fn dnstt_query_and_response_wire_format() {
        let cfg = TunnelConfig {
            protocol: Protocol::Dnstt,
            domain: "t.example.com".to_string(),
            pubkey_hex: "00".repeat(32),
            resolvers: vec![ResolverEntry {
                address: "127.0.0.1:5353".to_string(),
                authoritative: false,
            }],
            transport: crate::config::DnsTransportMode::Udp,
            doh_url: String::new(),
            dot_sni: String::new(),
            resolver_mode: crate::config::ResolverMode::RoundRobin,
            rr_spread_count: 3,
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

        let codec = DnsttCodec::new(&cfg).unwrap();
        let sample = b"kcp-packet-bytes";
        let q_wire = codec.encode_query(sample).unwrap();
        let q_msg = DnsMessage::decode(&q_wire).unwrap();
        assert_eq!(q_msg.questions.len(), 1);
        assert_eq!(q_msg.questions[0].qtype, RR_TXT);

        // Verify prefix decodes back to [ClientID:8][224+3][pad:3][len][sample]
        let prefix_labels = q_msg.questions[0]
            .name
            .trim_suffix(&codec.domain)
            .unwrap();
        let joined: Vec<u8> = prefix_labels.into_iter().flatten().collect();
        let decoded = base32_decode(&joined).unwrap();
        assert_eq!(&decoded[..8], &codec.client_id);
        assert_eq!(decoded[8], (224 + DNSTT_NUM_PADDING_DATA) as u8);
        let len_off = 9 + DNSTT_NUM_PADDING_DATA;
        assert_eq!(decoded[len_off] as usize, sample.len());
        assert_eq!(&decoded[len_off + 1..], sample);

        // Two queries for the exact same payload must have randomized padding to prevent DNS caching.
        let q_wire2 = codec.encode_query(sample).unwrap();
        let q_msg2 = DnsMessage::decode(&q_wire2).unwrap();
        assert_ne!(q_msg.questions[0].name, q_msg2.questions[0].name);

        // Empty poll has 8 bytes random padding (prefix byte = 232)
        let poll_wire = codec.encode_query(&[]).unwrap();
        let poll_msg = DnsMessage::decode(&poll_wire).unwrap();
        let poll_joined: Vec<u8> = poll_msg.questions[0]
            .name
            .trim_suffix(&codec.domain)
            .unwrap()
            .into_iter()
            .flatten()
            .collect();
        let poll_dec = base32_decode(&poll_joined).unwrap();
        assert_eq!(poll_dec[8], 224 + 8);
        assert_eq!(poll_dec.len(), 8 + 1 + 8);

        // Downstream TXT response decoding
        let packed = pack_length_prefixed_packets(&[b"pkt1", b"packet-two"]);
        let resp = DnsMessage {
            header: crate::dns::wire::DnsHeader {
                id: q_msg.header.id,
                flags: 0x8180,
            },
            questions: q_msg.questions.clone(),
            answers: vec![DnsRecord {
                name: q_msg.questions[0].name.clone(),
                rtype: RR_TXT,
                rclass: CLASS_IN,
                ttl: 60,
                rdata: encode_rdata_txt(&packed),
                rdata_offset: 0,
            }],
            authorities: Vec::new(),
            additionals: Vec::new(),
        };
        let out = codec.decode_response(&resp.encode());
        assert_eq!(out, vec![b"pkt1".to_vec(), b"packet-two".to_vec()]);
    }
}
