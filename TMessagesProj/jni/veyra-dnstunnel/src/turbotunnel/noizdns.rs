use crate::config::TunnelConfig;
use crate::dns::transport::DnsTransport;
use crate::dns::wire::{base32_encode_lower, DnsMessage, DnsName, RR_A, RR_AAAA, RR_TXT};
use crate::turbotunnel::dnstt::{
    decode_dnstt_txt_response, DnsPacketCodec, DNSTT_CLIENT_ID_LEN, DNSTT_NUM_PADDING_POLL,
};
use rand::{Rng, RngCore};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;

const STEALTH_LABEL_MIN: usize = 25;
const STEALTH_LABEL_MAX: usize = 40;

const COVER_DOMAINS: &[&str] = &[
    "connectivitycheck.gstatic.com",
    "clients3.google.com",
    "cdn.jsdelivr.net",
    "api.github.com",
    "cloudflare.com",
    "www.wikipedia.org",
    "fonts.googleapis.com",
    "ajax.googleapis.com",
];

/// Clean-room DPI-evasion codec for NoizDNS (compatible with dnstt/noizdns servers).
///
/// - Normal mode (`stealth_mode = false`): zero-padding on data queries + 63-byte labels.
/// - Stealth mode (`stealth_mode = true`): variable 25..=40 char labels defeating 63-char DPI
///   fingerprinting, combined with ±30% poll jitter, burst/slow-poll shaping, and optional cover traffic.
pub struct NoizDnsCodec {
    pub client_id: [u8; DNSTT_CLIENT_ID_LEN],
    pub domain: DnsName,
    pub edns0_size: u16,
    pub rd: bool,
    pub mtu: usize,
    pub data_padding: usize,
    pub stealth_mode: bool,
    pub poll_jitter: bool,
    pub burst_mode: bool,
}

impl NoizDnsCodec {
    pub fn new(config: &TunnelConfig) -> Result<Self, String> {
        let domain = DnsName::parse(&config.domain)?;
        let data_padding = if config.noiz_zero_pad { 0 } else { 3 };
        let overhead = DNSTT_CLIENT_ID_LEN + 1 + data_padding + 1;

        // Calculate worst-case capacity accounting for variable label overhead in stealth mode.
        let mut avail = 255usize.saturating_sub(1); // root zero octet
        for label in &domain.labels {
            avail = avail.saturating_sub(label.len() + 1);
        }
        let max_b32 = if config.stealth_mode {
            // Worst case: every label is STEALTH_LABEL_MIN (25 chars + 1 len octet = 26 wire bytes)
            (avail * STEALTH_LABEL_MIN) / (STEALTH_LABEL_MIN + 1)
        } else {
            (avail * 63) / 64
        };
        let raw_cap = (max_b32 * 5) / 8;

        let mut mtu = raw_cap.saturating_sub(overhead).min(223);
        if config.max_payload > 0 && config.max_payload < mtu {
            mtu = config.max_payload;
        }
        if mtu < 64 {
            return Err(format!(
                "Tunnel domain '{}' leaves only {} bytes under NoizDNS{} (need >= 64)",
                config.domain,
                mtu,
                if config.stealth_mode { " Stealth" } else { "" }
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
            stealth_mode: config.stealth_mode,
            poll_jitter: config.poll_jitter,
            burst_mode: config.burst_mode && config.poll_jitter,
        })
    }
}

/// Splits base32 bytes into randomized labels of length `STEALTH_LABEL_MIN..=STEALTH_LABEL_MAX`
/// while guaranteeing the total wire length fits within 255 bytes alongside `domain`.
fn split_stealth_labels(encoded: &[u8]) -> Vec<Vec<u8>> {
    let mut rng = rand::thread_rng();
    let mut labels = Vec::new();
    let mut pos = 0usize;
    while pos < encoded.len() {
        let rem = encoded.len() - pos;
        let take = if rem <= STEALTH_LABEL_MAX {
            rem
        } else if rem < STEALTH_LABEL_MIN * 2 {
            // Split evenly to avoid a tiny trailing 1-2 char label fingerprint
            rem / 2
        } else {
            rng.gen_range(STEALTH_LABEL_MIN..=STEALTH_LABEL_MAX)
        };
        labels.push(encoded[pos..pos + take].to_vec());
        pos += take;
    }
    labels
}

impl DnsPacketCodec for NoizDnsCodec {
    fn effective_mtu(&self) -> usize {
        self.mtu
    }

    fn encode_query(&self, payload: &[u8]) -> Result<Vec<u8>, String> {
        if payload.len() >= 224 {
            return Err(format!(
                "NoizDNS packet too long ({} bytes, max 223)",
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
        let mut labels = if self.stealth_mode {
            split_stealth_labels(&b32)
        } else {
            b32.chunks(63).map(|c| c.to_vec()).collect()
        };
        labels.extend(self.domain.labels.iter().cloned());
        let qname = DnsName::from_labels(labels)?;

        let id: u16 = rand::random();
        let msg = DnsMessage::new_query(id, qname, RR_TXT, self.edns0_size, self.rd);
        Ok(msg.encode())
    }

    fn decode_response(&self, wire: &[u8]) -> Vec<Vec<u8>> {
        decode_dnstt_txt_response(wire, &self.domain)
    }

    fn poll_jitter(&self) -> bool {
        self.poll_jitter
    }

    fn burst_mode(&self) -> bool {
        self.burst_mode
    }
}

/// Optional lightweight decoy cover traffic generator sending benign A/AAAA queries
/// at randomized 6..20s intervals so DPI observes realistic mixed DNS traffic.
pub fn spawn_cover_traffic(transport: Arc<DnsTransport>, mut shutdown: watch::Receiver<bool>) {
    tokio::spawn(async move {
        loop {
            let delay_ms: u64 = 6_000 + (rand::random::<u64>() % 14_000);
            tokio::select! {
                _ = shutdown.changed() => {
                    if *shutdown.borrow() { break; }
                    continue;
                }
                _ = tokio::time::sleep(Duration::from_millis(delay_ms)) => {}
            }
            let idx = (rand::random::<u32>() as usize) % COVER_DOMAINS.len();
            let qtype = if rand::random::<bool>() { RR_A } else { RR_AAAA };
            if let Ok(name) = DnsName::parse(COVER_DOMAINS[idx]) {
                let query = DnsMessage::new_query(rand::random(), name, qtype, 1232, true).encode();
                if transport.send(query).await.is_err() {
                    break;
                }
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::{DnsTransportMode, Protocol, ResolverEntry, ResolverMode};
    use crate::dns::wire::base32_decode;

    fn sample_cfg(stealth: bool) -> TunnelConfig {
        TunnelConfig {
            protocol: Protocol::Noizdns,
            domain: "n.example.com".to_string(),
            pubkey_hex: "11".repeat(32),
            resolvers: vec![ResolverEntry {
                address: "8.8.8.8:53".to_string(),
                authoritative: false,
            }],
            transport: DnsTransportMode::Udp,
            doh_url: String::new(),
            dot_sni: String::new(),
            resolver_mode: ResolverMode::RoundRobin,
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
            stealth_mode: stealth,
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
            congestion_control: "bbr".to_string(),
            keep_alive_ms: 5000,
            idle_poll_ms: 1000,
            idle_timeout_ms: 60000,
            gso_enabled: false,
            pinned_cert_pem: String::new(),
        }
    }

    #[test]
    fn noizdns_stealth_uses_variable_labels_and_roundtrips() {
        let codec = NoizDnsCodec::new(&sample_cfg(true)).unwrap();
        assert!(codec.effective_mtu() >= 100);
        assert!(codec.poll_jitter());
        assert!(codec.burst_mode());

        let payload = vec![0xABu8; codec.effective_mtu()];
        let wire = codec.encode_query(&payload).unwrap();
        let msg = DnsMessage::decode(&wire).unwrap();
        let prefix = msg.questions[0].name.trim_suffix(&codec.domain).unwrap();
        assert!(prefix.len() >= 3);
        for lbl in &prefix {
            assert!(
                lbl.len() <= STEALTH_LABEL_MAX,
                "Stealth label exceeded 40 chars: {}",
                lbl.len()
            );
        }
        let joined: Vec<u8> = prefix.into_iter().flatten().collect();
        let raw = base32_decode(&joined).unwrap();
        assert_eq!(&raw[..8], &codec.client_id);
        assert_eq!(raw[8], 224); // zero padding on data query
        assert_eq!(raw[9] as usize, payload.len());
        assert_eq!(&raw[10..], &payload[..]);
    }
}
