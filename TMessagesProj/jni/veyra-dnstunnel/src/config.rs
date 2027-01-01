use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Protocol {
    Dnstt,
    Noizdns,
    Vaydns,
    Slipstream,
}

impl Default for Protocol {
    fn default() -> Self {
        Self::Dnstt
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DnsTransportMode {
    Udp,
    Tcp,
    Dot,
    Doh,
}

impl Default for DnsTransportMode {
    fn default() -> Self {
        Self::Udp
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ResolverMode {
    RoundRobin,
    Fanout,
}

impl Default for ResolverMode {
    fn default() -> Self {
        Self::RoundRobin
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ResolverEntry {
    pub address: String,
    #[serde(default)]
    pub authoritative: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TunnelConfig {
    #[serde(default)]
    pub protocol: Protocol,
    pub domain: String,
    #[serde(default)]
    pub pubkey_hex: String,
    #[serde(default)]
    pub resolvers: Vec<ResolverEntry>,
    #[serde(default)]
    pub transport: DnsTransportMode,
    #[serde(default)]
    pub doh_url: String,
    #[serde(default)]
    pub dot_sni: String,
    #[serde(default)]
    pub resolver_mode: ResolverMode,
    #[serde(default = "default_rr_spread")]
    pub rr_spread_count: usize,
    #[serde(default)]
    pub authoritative: bool,
    #[serde(default = "default_listen_host")]
    pub listen_host: String,
    #[serde(default = "default_listen_port")]
    pub listen_port: u16,
    #[serde(default = "default_edns0_size")]
    pub edns0_size: u16,
    /// Optional payload/MTU override (0 = auto computed from domain length).
    #[serde(default)]
    pub max_payload: usize,
    /// Initial poll delay in milliseconds.
    #[serde(default = "default_init_poll_ms")]
    pub init_poll_ms: u64,
    /// Maximum idle poll delay in milliseconds.
    #[serde(default = "default_max_poll_ms")]
    pub max_poll_ms: u64,
    /// Burst limit for immediate polls after receiving downstream data.
    #[serde(default = "default_poll_limit")]
    pub poll_limit: usize,

    // NoizDNS options (used in Phase 2)
    #[serde(default = "default_true")]
    pub noiz_zero_pad: bool,
    #[serde(default = "default_true")]
    pub stealth_mode: bool,
    #[serde(default = "default_true")]
    pub poll_jitter: bool,
    #[serde(default = "default_true")]
    pub burst_mode: bool,
    #[serde(default)]
    pub cover_traffic: bool,

    // VayDNS options (used in Phase 2)
    #[serde(default)]
    pub vaydns_compat: bool,
    #[serde(default = "default_vaydns_client_id_len")]
    pub vaydns_client_id_len: usize,
    #[serde(default = "default_vaydns_rr_type")]
    pub vaydns_rr_type: String,
    #[serde(default = "default_vaydns_max_qname_len")]
    pub vaydns_max_qname_len: usize,
    #[serde(default)]
    pub vaydns_max_num_labels: usize,
    #[serde(default)]
    pub vaydns_rps: u32,
    #[serde(default = "default_vaydns_keepalive_ms")]
    pub vaydns_keepalive_ms: u64,
    #[serde(default = "default_vaydns_idle_timeout_ms")]
    pub vaydns_idle_timeout_ms: u64,
    #[serde(default = "default_vaydns_udp_timeout_ms")]
    pub vaydns_udp_timeout_ms: u64,

    // Slipstream options (used in Phase 3)
    #[serde(default = "default_congestion_control")]
    pub congestion_control: String,
    #[serde(default = "default_keep_alive_ms")]
    pub keep_alive_ms: u64,
    #[serde(default = "default_idle_poll_ms")]
    pub idle_poll_ms: u64,
    #[serde(default = "default_idle_timeout_ms")]
    pub idle_timeout_ms: u64,
    #[serde(default)]
    pub gso_enabled: bool,
    #[serde(default)]
    pub pinned_cert_pem: String,
}

fn default_rr_spread() -> usize {
    3
}
fn default_listen_host() -> String {
    "127.0.0.1".to_string()
}
fn default_listen_port() -> u16 {
    10800
}
fn default_edns0_size() -> u16 {
    1232
}
fn default_init_poll_ms() -> u64 {
    50
}
fn default_max_poll_ms() -> u64 {
    2000
}
fn default_poll_limit() -> usize {
    8
}
fn default_true() -> bool {
    true
}
fn default_vaydns_client_id_len() -> usize {
    2
}
fn default_vaydns_rr_type() -> String {
    "txt".to_string()
}
fn default_vaydns_max_qname_len() -> usize {
    101
}
fn default_vaydns_keepalive_ms() -> u64 {
    5000
}
fn default_vaydns_idle_timeout_ms() -> u64 {
    45000
}
fn default_vaydns_udp_timeout_ms() -> u64 {
    10000
}
fn default_congestion_control() -> String {
    "bbr".to_string()
}
fn default_keep_alive_ms() -> u64 {
    5000
}
fn default_idle_poll_ms() -> u64 {
    1000
}
fn default_idle_timeout_ms() -> u64 {
    60000
}

impl TunnelConfig {
    pub fn validate(&self) -> Result<(), String> {
        let domain = self.domain.trim().trim_end_matches('.');
        if domain.is_empty() {
            return Err("Tunnel domain is required".to_string());
        }
        if domain.len() > 220 {
            return Err("Tunnel domain is too long".to_string());
        }
        match self.protocol {
            Protocol::Dnstt | Protocol::Noizdns | Protocol::Vaydns => {
                let key = hex::decode(self.pubkey_hex.trim())
                    .map_err(|e| format!("Invalid public key hex: {e}"))?;
                if key.len() != 32 {
                    return Err(format!(
                        "Public key must be 32 bytes (64 hex chars), got {} bytes",
                        key.len()
                    ));
                }
            }
            Protocol::Slipstream => {}
        }
        match self.transport {
            DnsTransportMode::Doh => {
                if self.doh_url.trim().is_empty() {
                    return Err("DoH URL is required when DNS transport is DoH".to_string());
                }
            }
            _ => {
                if self.resolvers.is_empty() {
                    return Err("At least one DNS resolver is required".to_string());
                }
            }
        }
        Ok(())
    }

    pub fn decoded_pubkey(&self) -> Result<[u8; 32], String> {
        let bytes = hex::decode(self.pubkey_hex.trim())
            .map_err(|e| format!("Invalid public key hex: {e}"))?;
        if bytes.len() != 32 {
            return Err(format!("Expected 32-byte public key, got {}", bytes.len()));
        }
        let mut out = [0u8; 32];
        out.copy_from_slice(&bytes);
        Ok(out)
    }

    pub fn normalized_resolvers(&self) -> Vec<(String, bool)> {
        let default_port = match self.transport {
            DnsTransportMode::Dot => 853,
            _ => 53,
        };
        self.resolvers
            .iter()
            .filter_map(|entry| {
                let raw = entry.address.trim();
                if raw.is_empty() {
                    return None;
                }
                let addr = normalize_host_port(raw, default_port);
                Some((addr, entry.authoritative || self.authoritative))
            })
            .collect()
    }
}

pub fn normalize_host_port(raw: &str, default_port: u16) -> String {
    let trimmed = raw
        .trim()
        .trim_start_matches("udp://")
        .trim_start_matches("tcp://")
        .trim_start_matches("tls://");
    if trimmed.starts_with('[') {
        if trimmed.contains("]:") {
            return trimmed.to_string();
        }
        return format!("{trimmed}:{default_port}");
    }
    // Check if IPv6 literal without brackets
    if trimmed.matches(':').count() > 1 {
        return format!("[{trimmed}]:{default_port}");
    }
    if trimmed.contains(':') {
        trimmed.to_string()
    } else {
        format!("{trimmed}:{default_port}")
    }
}
