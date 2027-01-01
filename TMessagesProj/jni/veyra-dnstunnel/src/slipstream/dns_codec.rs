use crate::dns::wire::{
    base32_decode, decode_rdata_txt, encode_rdata_txt, DnsHeader, DnsMessage, DnsName,
    DnsQuestion, DnsRecord, RCODE_NOERROR, RR_OPT, RR_TXT,
};

pub const SLIPSTREAM_ALPN: &str = "picoquic_sample";
pub const SLIPSTREAM_SNI: &str = "test.example.com";
pub const SLIPSTREAM_MIN_MTU: usize = 129;
pub const SLIPSTREAM_SERVER_MTU: usize = 900;
pub const SLIPSTREAM_DEFAULT_EDNS0: u16 = 1232;
pub const SLIPSTREAM_INLINE_LABEL_LEN: usize = 57;

const B32_UPPER: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
const RCODE_NXDOMAIN: u16 = 3;

/// Computes Slipstream client QUIC MTU from the tunnel domain length:
/// `floor((240 - domain_len) / 1.6)` (clamped if a valid override is requested).
pub fn compute_slipstream_mtu(domain: &str, max_payload_override: usize) -> Result<usize, String> {
    let trimmed = domain.trim().trim_end_matches('.');
    if trimmed.is_empty() {
        return Err("Slipstream tunnel domain is required".to_string());
    }
    let parsed = DnsName::parse(trimmed)?;
    let domain_len = trimmed.len();
    if domain_len >= 240 {
        return Err("Slipstream domain is too long for DNS encapsulation".to_string());
    }
    // Exact integer equivalent of floor((240 - domain_len) / 1.6) = floor((240 - domain_len) * 5 / 8).
    let mut mtu = ((240 - domain_len) * 5) / 8;
    // Also verify the resulting QNAME wire length stays within RFC 1035's 255-byte limit.
    while mtu >= SLIPSTREAM_MIN_MTU {
        let b32_len = (mtu * 8).div_ceil(5);
        let num_labels = b32_len.div_ceil(SLIPSTREAM_INLINE_LABEL_LEN).max(1);
        let prefix_wire = b32_len + num_labels;
        if prefix_wire + parsed.wire_len() <= 255 {
            break;
        }
        mtu -= 1;
    }
    if mtu < SLIPSTREAM_MIN_MTU {
        return Err(format!(
            "Tunnel domain '{trimmed}' is too long for Slipstream QUIC (derived MTU {mtu} < {SLIPSTREAM_MIN_MTU})"
        ));
    }
    if max_payload_override > 0 {
        mtu = max_payload_override.clamp(SLIPSTREAM_MIN_MTU, mtu);
    }
    Ok(mtu)
}

/// RFC 4648 uppercase Base32 without padding.
pub fn base32_encode_upper(input: &[u8]) -> Vec<u8> {
    if input.is_empty() {
        return Vec::new();
    }
    let out_len = (input.len() * 8).div_ceil(5);
    let mut out = Vec::with_capacity(out_len);
    let mut buf: u32 = 0;
    let mut bits: u32 = 0;
    for &b in input {
        buf = (buf << 8) | (b as u32);
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            out.push(B32_UPPER[((buf >> bits) & 0x1F) as usize]);
        }
    }
    if bits > 0 {
        out.push(B32_UPPER[((buf << (5 - bits)) & 0x1F) as usize]);
    }
    out
}

/// Splits Base32 bytes into DNS labels by inserting dots every 57 characters from the right
/// so every label is <= 57 bytes (matches Slipstream inline-dot specification).
pub fn split_inline_dot_labels(b32: &[u8]) -> Vec<Vec<u8>> {
    if b32.is_empty() {
        return Vec::new();
    }
    let rem = b32.len() % SLIPSTREAM_INLINE_LABEL_LEN;
    let mut labels = Vec::with_capacity(b32.len().div_ceil(SLIPSTREAM_INLINE_LABEL_LEN));
    let mut pos = 0usize;
    if rem > 0 {
        labels.push(b32[..rem].to_vec());
        pos = rem;
    }
    while pos < b32.len() {
        let end = (pos + SLIPSTREAM_INLINE_LABEL_LEN).min(b32.len());
        labels.push(b32[pos..end].to_vec());
        pos = end;
    }
    labels
}

/// Encodes a single QUIC packet into a Slipstream DNS TXT query wire packet.
pub fn encode_slipstream_query(
    id: u16,
    quic_packet: &[u8],
    domain: &DnsName,
    edns0_size: u16,
) -> Result<Vec<u8>, String> {
    if quic_packet.is_empty() {
        return Err("Empty QUIC packet cannot be encoded into DNS query".to_string());
    }
    let b32 = base32_encode_upper(quic_packet);
    let mut labels = split_inline_dot_labels(&b32);
    labels.extend(domain.labels.iter().cloned());
    let qname = DnsName::from_labels(labels)?;
    let udp_size = if edns0_size >= 512 {
        edns0_size
    } else {
        SLIPSTREAM_DEFAULT_EDNS0
    };
    let msg = DnsMessage::new_query(id, qname, RR_TXT, udp_size, true);
    Ok(msg.encode())
}

/// Decodes a Slipstream DNS TXT response into a raw QUIC packet.
/// Returns `None` for NXDOMAIN (no data), non-TXT responses, or malformed packets.
pub fn decode_slipstream_response(packet: &[u8]) -> Option<Vec<u8>> {
    let msg = DnsMessage::decode(packet).ok()?;
    if !msg.header.is_response() {
        return None;
    }
    if msg.header.rcode() != RCODE_NOERROR {
        return None;
    }
    if msg.answers.len() != 1 || msg.answers[0].rtype != RR_TXT {
        return None;
    }
    let payload = decode_rdata_txt(&msg.answers[0].rdata).ok()?;
    if payload.is_empty() {
        None
    } else {
        Some(payload)
    }
}

/// Server-side query decoder (used in unit tests and loopback integration tests).
pub fn decode_slipstream_query(
    packet: &[u8],
    domain: &DnsName,
) -> Option<(u16, DnsQuestion, Vec<u8>)> {
    let msg = DnsMessage::decode(packet).ok()?;
    if msg.header.is_response() || msg.questions.len() != 1 {
        return None;
    }
    let q = &msg.questions[0];
    if q.qtype != RR_TXT {
        return None;
    }
    let prefix = q.name.trim_suffix(domain)?;
    if prefix.is_empty() {
        return None;
    }
    let joined: Vec<u8> = prefix.into_iter().flatten().collect();
    let payload = base32_decode(&joined).ok()?;
    Some((msg.header.id, q.clone(), payload))
}

/// Server-side response encoder (used in unit tests and loopback integration tests).
pub fn encode_slipstream_response(
    id: u16,
    question: DnsQuestion,
    payload: &[u8],
    edns0_size: u16,
) -> Vec<u8> {
    let (rcode, answers) = if payload.is_empty() {
        (RCODE_NXDOMAIN, Vec::new())
    } else {
        (
            RCODE_NOERROR,
            vec![DnsRecord {
                name: question.name.clone(),
                rtype: RR_TXT,
                rclass: question.qclass,
                ttl: 60,
                rdata: encode_rdata_txt(payload),
                rdata_offset: 0,
            }],
        )
    };
    let flags = 0x8400 | 0x0100 | (rcode & 0x000F); // QR=1, AA=1, RD=1
    let msg = DnsMessage {
        header: DnsHeader { id, flags },
        questions: vec![question],
        answers,
        authorities: Vec::new(),
        additionals: vec![DnsRecord {
            name: DnsName::root(),
            rtype: RR_OPT,
            rclass: edns0_size.max(SLIPSTREAM_DEFAULT_EDNS0),
            ttl: 0,
            rdata: Vec::new(),
            rdata_offset: 0,
        }],
    };
    msg.encode()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mtu_matches_slipstream_formula() {
        // len("s.example.com") = 13 -> floor((240 - 13) / 1.6) = floor(141.875) = 141
        assert_eq!(compute_slipstream_mtu("s.example.com", 0).unwrap(), 141);
        // len("a.bc") = 4 -> floor(236 / 1.6) = 147
        assert_eq!(compute_slipstream_mtu("a.bc", 0).unwrap(), 147);
        // Override within range respected
        assert_eq!(compute_slipstream_mtu("s.example.com", 132).unwrap(), 132);
        // Excessively long domain rejected
        let long_dom = "sub.very-long-tunnel-domain-name-exceeding-limit.example.com";
        assert!(compute_slipstream_mtu(long_dom, 0).is_err());
    }

    #[test]
    fn query_and_response_roundtrip_with_inline_dots() {
        let domain = DnsName::parse("s.example.com").unwrap();
        let quic_pkt: Vec<u8> = (0u8..141u8).collect();
        let wire_q = encode_slipstream_query(0xBEEF, &quic_pkt, &domain, 1232).unwrap();

        let parsed_msg = DnsMessage::decode(&wire_q).unwrap();
        assert_eq!(parsed_msg.questions[0].qtype, RR_TXT);
        let prefix = parsed_msg.questions[0].name.trim_suffix(&domain).unwrap();
        assert!(prefix.len() >= 4);
        // Every inline-dot label must be <= 57 chars and uppercase Base32
        for lbl in &prefix {
            assert!(!lbl.is_empty() && lbl.len() <= SLIPSTREAM_INLINE_LABEL_LEN);
            assert!(lbl.iter().all(|b| b.is_ascii_uppercase() || (b'2'..=b'7').contains(b)));
        }

        let (id, q, decoded_pkt) = decode_slipstream_query(&wire_q, &domain).unwrap();
        assert_eq!(id, 0xBEEF);
        assert_eq!(decoded_pkt, quic_pkt);

        // Non-empty TXT response
        let server_pkt: Vec<u8> = (0u8..=255u8).cycle().take(600).collect();
        let wire_r = encode_slipstream_response(id, q.clone(), &server_pkt, 1232);
        let got = decode_slipstream_response(&wire_r).unwrap();
        assert_eq!(got, server_pkt);

        // Empty response -> NXDOMAIN -> None
        let empty_r = encode_slipstream_response(id, q, &[], 1232);
        assert!(decode_slipstream_response(&empty_r).is_none());
    }
}
