use crate::config::TunnelConfig;
use crate::dns::wire::{
    base32_encode_lower, decode_rdata_caa, decode_rdata_multi_rr, decode_rdata_name_payload,
    decode_rdata_txt, rr_type_from_str, DnsMessage, DnsName, RCODE_NOERROR, RR_A, RR_AAAA, RR_CAA,
    RR_CNAME, RR_MX, RR_NS, RR_NULL, RR_SRV, RR_TXT,
};
use crate::turbotunnel::dnstt::{unpack_length_prefixed_packets, DnsPacketCodec};
use rand::RngCore;
use std::sync::Mutex;
use std::time::{Duration, Instant};

const VAYDNS_POLL_NONCE_LEN: usize = 4;

struct TokenBucket {
    tokens: f64,
    capacity: f64,
    rate: f64,
    last: Instant,
}

impl TokenBucket {
    fn new(rps: u32) -> Self {
        let rate = rps as f64;
        Self {
            tokens: rate,
            capacity: rate,
            rate,
            last: Instant::now(),
        }
    }

    fn take_wait(&mut self) -> Duration {
        let now = Instant::now();
        let elapsed = now.duration_since(self.last).as_secs_f64();
        self.last = now;
        self.tokens = (self.tokens + elapsed * self.rate).min(self.capacity);
        if self.tokens >= 1.0 {
            self.tokens -= 1.0;
            Duration::ZERO
        } else {
            let needed = 1.0 - self.tokens;
            self.tokens = 0.0;
            Duration::from_secs_f64(needed / self.rate)
        }
    }
}

/// VayDNS wire codec supporting both compact VayDNS mode (2B/configurable ClientID, 4B poll nonce,
/// up to 255B payload) and DNSTT compatibility mode, all 9 RR types (`TXT`, `CNAME`, `A`, `AAAA`,
/// `MX`, `NS`, `SRV`, `NULL`, `CAA`), `maxQnameLen`/`maxNumLabels` caps, and token-bucket RPS limiting.
pub struct VayDnsCodec {
    pub client_id: Vec<u8>,
    pub domain: DnsName,
    pub rr_type: u16,
    pub compat_dnstt: bool,
    pub max_qname_len: usize,
    pub max_num_labels: usize,
    pub edns0_size: u16,
    pub rd: bool,
    pub mtu: usize,
    rate_limiter: Option<Mutex<TokenBucket>>,
}

impl VayDnsCodec {
    pub fn new(config: &TunnelConfig) -> Result<Self, String> {
        let domain = DnsName::parse(&config.domain)?;
        let compat_dnstt = config.vaydns_compat;
        let client_id_len = if compat_dnstt {
            8
        } else {
            config.vaydns_client_id_len.clamp(1, 8)
        };
        let rr_type = rr_type_from_str(&config.vaydns_rr_type);
        let max_qname_len = if config.vaydns_max_qname_len == 0 || config.vaydns_max_qname_len > 253
        {
            253
        } else {
            config.vaydns_max_qname_len
        };
        let max_num_labels = config.vaydns_max_num_labels;

        let domain_wire_len: usize = domain.labels.iter().map(|l| 1 + l.len()).sum();
        let avail_wire = max_qname_len.saturating_sub(domain_wire_len);
        if avail_wire == 0 {
            return Err(format!(
                "Domain '{}' exceeds VayDNS max_qname_len ({})",
                config.domain, max_qname_len
            ));
        }

        let mut encoded_cap = (avail_wire * 63) / 64;
        if max_num_labels > 0 {
            encoded_cap = encoded_cap.min(max_num_labels * 63);
        }
        let raw_cap = (encoded_cap * 5) / 8;

        let (overhead, max_data_len) = if compat_dnstt {
            // [ClientID:8][PaddingPrefix:1][Padding:3][DataLen:1]
            (client_id_len + 1 + 3 + 1, 223usize)
        } else {
            // [ClientID:N][DataLen:1]
            (client_id_len + 1, 255usize)
        };

        let mut mtu = raw_cap.saturating_sub(overhead).min(max_data_len);
        if config.max_payload > 0 && config.max_payload < mtu {
            mtu = config.max_payload;
        }
        if mtu < 48 {
            return Err(format!(
                "VayDNS config leaves only {} bytes payload (domain='{}', max_qname_len={}); increase max_qname_len or shorten domain",
                mtu, config.domain, max_qname_len
            ));
        }

        let mut client_id = vec![0u8; client_id_len];
        rand::thread_rng().fill_bytes(&mut client_id);

        let rate_limiter = if config.vaydns_rps > 0 {
            Some(Mutex::new(TokenBucket::new(config.vaydns_rps)))
        } else {
            None
        };

        Ok(Self {
            client_id,
            domain,
            rr_type,
            compat_dnstt,
            max_qname_len,
            max_num_labels,
            edns0_size: if config.edns0_size > 0 {
                config.edns0_size
            } else {
                4096
            },
            rd: !config.authoritative,
            mtu,
            rate_limiter,
        })
    }

    fn encoded_capacity(&self) -> usize {
        let domain_wire_len: usize = self.domain.labels.iter().map(|l| 1 + l.len()).sum();
        let avail_wire = self.max_qname_len.saturating_sub(domain_wire_len);
        let mut cap = (avail_wire * 63) / 64;
        if self.max_num_labels > 0 {
            cap = cap.min(self.max_num_labels * 63);
        }
        cap
    }
}

impl DnsPacketCodec for VayDnsCodec {
    fn effective_mtu(&self) -> usize {
        self.mtu
    }

    fn encode_query(&self, payload: &[u8]) -> Result<Vec<u8>, String> {
        let max_data = if self.compat_dnstt { 223 } else { 255 };
        if payload.len() > max_data {
            return Err(format!(
                "VayDNS packet too long ({} bytes, max {})",
                payload.len(),
                max_data
            ));
        }

        let mut raw = Vec::with_capacity(self.client_id.len() + 10 + payload.len());
        raw.extend_from_slice(&self.client_id);
        if !payload.is_empty() {
            if self.compat_dnstt {
                raw.push(224 + 3);
                let mut pad = [0u8; 3];
                rand::thread_rng().fill_bytes(&mut pad);
                raw.extend_from_slice(&pad);
            }
            raw.push(payload.len() as u8);
            raw.extend_from_slice(payload);
        } else if self.compat_dnstt {
            raw.push(224 + 8);
            let mut pad = [0u8; 8];
            rand::thread_rng().fill_bytes(&mut pad);
            raw.extend_from_slice(&pad);
        } else {
            let mut nonce = [0u8; VAYDNS_POLL_NONCE_LEN];
            rand::thread_rng().fill_bytes(&mut nonce);
            raw.extend_from_slice(&nonce);
        }

        let mut b32 = base32_encode_lower(&raw);
        let enc_cap = self.encoded_capacity();
        if b32.len() > enc_cap {
            b32.truncate(enc_cap);
        }
        let mut labels: Vec<Vec<u8>> = b32.chunks(63).map(|c| c.to_vec()).collect();
        labels.extend(self.domain.labels.iter().cloned());
        let qname = DnsName::from_labels(labels)?;

        let id: u16 = rand::random();
        let msg = DnsMessage::new_query(id, qname, self.rr_type, self.edns0_size, self.rd);
        Ok(msg.encode())
    }

    fn decode_response(&self, wire: &[u8]) -> Vec<Vec<u8>> {
        let Ok(msg) = DnsMessage::decode(wire) else {
            return Vec::new();
        };
        if !msg.header.is_response() || msg.header.rcode() != RCODE_NOERROR {
            return Vec::new();
        }
        if msg.answers.is_empty() {
            return Vec::new();
        }

        let payload_res = if self.rr_type == RR_A || self.rr_type == RR_AAAA {
            if msg.answers.iter().any(|a| a.rtype != self.rr_type) {
                return Vec::new();
            }
            let chunks: Vec<&[u8]> = msg.answers.iter().map(|a| a.rdata.as_slice()).collect();
            decode_rdata_multi_rr(&chunks)
        } else {
            if msg.answers.len() != 1 {
                return Vec::new();
            }
            let ans = &msg.answers[0];
            if ans.rtype != self.rr_type || ans.name.trim_suffix(&self.domain).is_none() {
                return Vec::new();
            }
            match self.rr_type {
                RR_TXT => decode_rdata_txt(&ans.rdata),
                RR_NULL => Ok(ans.rdata.clone()),
                RR_CAA => decode_rdata_caa(&ans.rdata),
                RR_CNAME | RR_NS => decode_rdata_name_payload(wire, ans.rdata_offset, &self.domain),
                RR_MX => {
                    if ans.rdata.len() < 2 {
                        return Vec::new();
                    }
                    decode_rdata_name_payload(wire, ans.rdata_offset + 2, &self.domain)
                }
                RR_SRV => {
                    if ans.rdata.len() < 6 {
                        return Vec::new();
                    }
                    decode_rdata_name_payload(wire, ans.rdata_offset + 6, &self.domain)
                }
                _ => decode_rdata_txt(&ans.rdata),
            }
        };

        let Ok(payload) = payload_res else {
            return Vec::new();
        };
        unpack_length_prefixed_packets(&payload)
    }

    fn pre_send_delay(&self) -> Option<Duration> {
        let limiter = self.rate_limiter.as_ref()?;
        let wait = limiter
            .lock()
            .map(|mut b| b.take_wait())
            .unwrap_or(Duration::ZERO);
        if wait.is_zero() {
            None
        } else {
            Some(wait)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::{DnsTransportMode, Protocol, ResolverEntry, ResolverMode};
    use crate::dns::wire::{
        base32_decode, encode_rdata_caa, encode_rdata_multi_rr, encode_rdata_name_payload,
        encode_rdata_txt, DnsHeader, DnsRecord, CLASS_IN,
    };
    use crate::turbotunnel::dnstt::pack_length_prefixed_packets;

    fn vaydns_cfg(rr: &str, compat: bool) -> TunnelConfig {
        TunnelConfig {
            protocol: Protocol::Vaydns,
            domain: "v.test.org".to_string(),
            pubkey_hex: "22".repeat(32),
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
            edns0_size: 4096,
            max_payload: 0,
            init_poll_ms: 50,
            max_poll_ms: 2000,
            poll_limit: 8,
            noiz_zero_pad: true,
            stealth_mode: false,
            poll_jitter: false,
            burst_mode: false,
            cover_traffic: false,
            vaydns_compat: compat,
            vaydns_client_id_len: 2,
            vaydns_rr_type: rr.to_string(),
            vaydns_max_qname_len: 180,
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
    fn vaydns_compact_and_compat_queries() {
        // Compact 2B ClientID
        let codec = VayDnsCodec::new(&vaydns_cfg("txt", false)).unwrap();
        assert_eq!(codec.client_id.len(), 2);

        let data = b"vaydns-compact-kcp-frame";
        let q = DnsMessage::decode(&codec.encode_query(data).unwrap()).unwrap();
        let joined: Vec<u8> = q.questions[0]
            .name
            .trim_suffix(&codec.domain)
            .unwrap()
            .into_iter()
            .flatten()
            .collect();
        let raw = base32_decode(&joined).unwrap();
        assert_eq!(&raw[..2], &codec.client_id[..]);
        assert_eq!(raw[2] as usize, data.len());
        assert_eq!(&raw[3..], data);

        // Compact poll: [ClientID:2][Nonce:4]
        let pq = DnsMessage::decode(&codec.encode_query(&[]).unwrap()).unwrap();
        let pjoined: Vec<u8> = pq.questions[0]
            .name
            .trim_suffix(&codec.domain)
            .unwrap()
            .into_iter()
            .flatten()
            .collect();
        let praw = base32_decode(&pjoined).unwrap();
        assert_eq!(praw.len(), 2 + 4);
        assert_eq!(&praw[..2], &codec.client_id[..]);

        // Compat mode: [ClientID:8][224+3][3B pad][len][data]
        let compat = VayDnsCodec::new(&vaydns_cfg("txt", true)).unwrap();
        let cq = DnsMessage::decode(&compat.encode_query(data).unwrap()).unwrap();
        let cjoined: Vec<u8> = cq.questions[0]
            .name
            .trim_suffix(&compat.domain)
            .unwrap()
            .into_iter()
            .flatten()
            .collect();
        let craw = base32_decode(&cjoined).unwrap();
        assert_eq!(&craw[..8], &compat.client_id[..]);
        assert_eq!(craw[8], 227);
        assert_eq!(craw[12] as usize, data.len());
        assert_eq!(&craw[13..], data);
    }

    #[test]
    fn vaydns_decodes_all_rr_types() {
        let packed = pack_length_prefixed_packets(&[b"pkt-alpha", b"pkt-beta-123"]);
        let qname = DnsName::parse("aa.v.test.org").unwrap();

        for &(rr_str, rr_code) in &[
            ("txt", RR_TXT),
            ("null", RR_NULL),
            ("caa", RR_CAA),
            ("cname", RR_CNAME),
            ("ns", RR_NS),
            ("mx", RR_MX),
            ("srv", RR_SRV),
            ("a", RR_A),
            ("aaaa", RR_AAAA),
        ] {
            let codec = VayDnsCodec::new(&vaydns_cfg(rr_str, false)).unwrap();
            let answers = match rr_code {
                RR_A => encode_rdata_multi_rr(&packed, 4)
                    .into_iter()
                    .map(|rdata| DnsRecord {
                        name: qname.clone(),
                        rtype: RR_A,
                        rclass: CLASS_IN,
                        ttl: 0,
                        rdata,
                        rdata_offset: 0,
                    })
                    .collect(),
                RR_AAAA => encode_rdata_multi_rr(&packed, 16)
                    .into_iter()
                    .map(|rdata| DnsRecord {
                        name: qname.clone(),
                        rtype: RR_AAAA,
                        rclass: CLASS_IN,
                        ttl: 0,
                        rdata,
                        rdata_offset: 0,
                    })
                    .collect(),
                _ => {
                    let rdata = match rr_code {
                        RR_TXT => encode_rdata_txt(&packed),
                        RR_NULL => packed.clone(),
                        RR_CAA => encode_rdata_caa(&packed),
                        RR_CNAME | RR_NS => encode_rdata_name_payload(&packed, &codec.domain).unwrap(),
                        RR_MX => {
                            let mut d = vec![0u8, 10u8];
                            d.extend_from_slice(
                                &encode_rdata_name_payload(&packed, &codec.domain).unwrap(),
                            );
                            d
                        }
                        RR_SRV => {
                            let mut d = vec![0u8; 6];
                            d.extend_from_slice(
                                &encode_rdata_name_payload(&packed, &codec.domain).unwrap(),
                            );
                            d
                        }
                        _ => unreachable!(),
                    };
                    vec![DnsRecord {
                        name: qname.clone(),
                        rtype: rr_code,
                        rclass: CLASS_IN,
                        ttl: 0,
                        rdata,
                        rdata_offset: 0,
                    }]
                }
            };

            let resp = DnsMessage {
                header: DnsHeader {
                    id: 0x4242,
                    flags: 0x8180,
                },
                questions: vec![crate::dns::wire::DnsQuestion {
                    name: qname.clone(),
                    qtype: rr_code,
                    qclass: CLASS_IN,
                }],
                answers,
                authorities: Vec::new(),
                additionals: Vec::new(),
            };
            let decoded = codec.decode_response(&resp.encode());
            assert_eq!(
                decoded,
                vec![b"pkt-alpha".to_vec(), b"pkt-beta-123".to_vec()],
                "Failed RR type '{rr_str}'"
            );
        }
    }
}
