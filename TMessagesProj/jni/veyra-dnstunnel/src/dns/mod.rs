pub mod transport;
pub mod wire;

pub use transport::{probe_resolver_udp, DnsTransport, ResolverProbeResult};
pub use wire::{
    base32_decode, base32_encode_lower, decode_rdata_caa, decode_rdata_multi_rr,
    decode_rdata_name_payload, decode_rdata_txt, dns_name_capacity, encode_rdata_caa,
    encode_rdata_multi_rr, encode_rdata_name_payload, encode_rdata_txt, rr_type_from_str,
    DnsHeader, DnsMessage, DnsName, DnsQuestion, DnsRecord, CLASS_IN, RCODE_NOERROR, RR_A,
    RR_AAAA, RR_CAA, RR_CNAME, RR_MX, RR_NS, RR_NULL, RR_OPT, RR_SRV, RR_TXT,
};
