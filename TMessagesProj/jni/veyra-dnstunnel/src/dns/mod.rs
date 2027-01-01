pub mod transport;
pub mod wire;

pub use transport::{DnsTransport, ResolverProbeResult, probe_resolver_udp};
pub use wire::{
    base32_decode, base32_encode_lower, decode_rdata_txt, dns_name_capacity, encode_rdata_txt,
    DnsHeader, DnsMessage, DnsName, DnsQuestion, DnsRecord, CLASS_IN, RCODE_NOERROR, RR_A,
    RR_AAAA, RR_CAA, RR_CNAME, RR_MX, RR_NS, RR_NULL, RR_OPT, RR_SRV, RR_TXT,
};
