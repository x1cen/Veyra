use std::fmt;

pub const CLASS_IN: u16 = 1;
pub const RCODE_NOERROR: u16 = 0;

pub const RR_A: u16 = 1;
pub const RR_NS: u16 = 2;
pub const RR_CNAME: u16 = 5;
pub const RR_NULL: u16 = 10;
pub const RR_MX: u16 = 15;
pub const RR_TXT: u16 = 16;
pub const RR_AAAA: u16 = 28;
pub const RR_SRV: u16 = 33;
pub const RR_OPT: u16 = 41;
pub const RR_CAA: u16 = 257;

pub fn rr_type_from_str(s: &str) -> u16 {
    match s.trim().to_ascii_lowercase().as_str() {
        "a" => RR_A,
        "ns" => RR_NS,
        "cname" => RR_CNAME,
        "null" => RR_NULL,
        "mx" => RR_MX,
        "aaaa" => RR_AAAA,
        "srv" => RR_SRV,
        "caa" => RR_CAA,
        _ => RR_TXT,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DnsName {
    pub labels: Vec<Vec<u8>>,
}

impl DnsName {
    pub fn root() -> Self {
        Self { labels: Vec::new() }
    }

    pub fn parse(domain: &str) -> Result<Self, String> {
        let trimmed = domain.trim().trim_end_matches('.');
        if trimmed.is_empty() {
            return Ok(Self::root());
        }
        let mut labels = Vec::new();
        for part in trimmed.split('.') {
            let b = part.as_bytes();
            if b.is_empty() || b.len() > 63 {
                return Err(format!("Invalid DNS label length in '{domain}'"));
            }
            labels.push(b.to_vec());
        }
        let name = Self { labels };
        if name.wire_len() > 255 {
            return Err(format!("DNS name exceeds 255 octets: '{domain}'"));
        }
        Ok(name)
    }

    pub fn from_labels(labels: Vec<Vec<u8>>) -> Result<Self, String> {
        for label in &labels {
            if label.is_empty() || label.len() > 63 {
                return Err(format!("Invalid label length {}", label.len()));
            }
        }
        let name = Self { labels };
        if name.wire_len() > 255 {
            return Err(format!("DNS name exceeds 255 octets ({})", name.wire_len()));
        }
        Ok(name)
    }

    pub fn wire_len(&self) -> usize {
        self.labels.iter().map(|l| l.len() + 1).sum::<usize>() + 1
    }

    pub fn encode(&self, out: &mut Vec<u8>) {
        for label in &self.labels {
            out.push(label.len() as u8);
            out.extend_from_slice(label);
        }
        out.push(0);
    }

    pub fn decode(packet: &[u8], offset: &mut usize) -> Result<Self, String> {
        let mut labels = Vec::new();
        let mut pos = *offset;
        let mut jumped = false;
        let mut jumps = 0usize;
        let mut total_wire = 1usize;

        loop {
            if pos >= packet.len() {
                return Err("Truncated DNS name".to_string());
            }
            let len = packet[pos];
            if len == 0 {
                if !jumped {
                    *offset = pos + 1;
                }
                break;
            }
            if (len & 0xC0) == 0xC0 {
                if pos + 1 >= packet.len() {
                    return Err("Truncated DNS compression pointer".to_string());
                }
                let ptr = (((len & 0x3F) as usize) << 8) | (packet[pos + 1] as usize);
                if ptr >= packet.len() {
                    return Err("Out-of-bounds DNS compression pointer".to_string());
                }
                if !jumped {
                    *offset = pos + 2;
                    jumped = true;
                }
                jumps += 1;
                if jumps > 16 {
                    return Err("DNS compression pointer loop".to_string());
                }
                pos = ptr;
                continue;
            }
            if (len & 0xC0) != 0 {
                return Err(format!("Unsupported DNS label type 0x{len:02x}"));
            }
            let label_len = len as usize;
            let start = pos + 1;
            let end = start + label_len;
            if end > packet.len() {
                return Err("Truncated DNS label".to_string());
            }
            total_wire += label_len + 1;
            if total_wire > 255 {
                return Err("Decoded DNS name exceeds 255 octets".to_string());
            }
            labels.push(packet[start..end].to_vec());
            pos = end;
        }

        Ok(Self { labels })
    }

    /// Returns the prefix labels before `suffix` if this name ends with `suffix`
    /// (case-insensitive ASCII comparison, per RFC 1035).
    pub fn trim_suffix(&self, suffix: &DnsName) -> Option<Vec<Vec<u8>>> {
        if self.labels.len() < suffix.labels.len() {
            return None;
        }
        let split = self.labels.len() - suffix.labels.len();
        for (a, b) in self.labels[split..].iter().zip(suffix.labels.iter()) {
            if !a.eq_ignore_ascii_case(b) {
                return None;
            }
        }
        Some(self.labels[..split].to_vec())
    }
}

impl fmt::Display for DnsName {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        for (i, label) in self.labels.iter().enumerate() {
            if i > 0 {
                write!(f, ".")?;
            }
            write!(f, "{}", String::from_utf8_lossy(label))?;
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DnsHeader {
    pub id: u16,
    pub flags: u16,
}

impl DnsHeader {
    pub fn is_response(&self) -> bool {
        (self.flags & 0x8000) != 0
    }

    pub fn rcode(&self) -> u16 {
        self.flags & 0x000F
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DnsQuestion {
    pub name: DnsName,
    pub qtype: u16,
    pub qclass: u16,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DnsRecord {
    pub name: DnsName,
    pub rtype: u16,
    pub rclass: u16,
    pub ttl: u32,
    pub rdata: Vec<u8>,
    /// Byte offset of `rdata` inside the original wire packet (0 when constructed locally).
    pub rdata_offset: usize,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DnsMessage {
    pub header: DnsHeader,
    pub questions: Vec<DnsQuestion>,
    pub answers: Vec<DnsRecord>,
    pub authorities: Vec<DnsRecord>,
    pub additionals: Vec<DnsRecord>,
}

impl DnsMessage {
    pub fn new_query(id: u16, name: DnsName, qtype: u16, edns0_size: u16, rd: bool) -> Self {
        let flags = if rd { 0x0100 } else { 0x0000 };
        let mut additionals = Vec::new();
        if edns0_size > 0 {
            additionals.push(DnsRecord {
                name: DnsName::root(),
                rtype: RR_OPT,
                rclass: edns0_size,
                ttl: 0,
                rdata: Vec::new(),
                rdata_offset: 0,
            });
        }
        Self {
            header: DnsHeader { id, flags },
            questions: vec![DnsQuestion {
                name,
                qtype,
                qclass: CLASS_IN,
            }],
            answers: Vec::new(),
            authorities: Vec::new(),
            additionals,
        }
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(512);
        out.extend_from_slice(&self.header.id.to_be_bytes());
        out.extend_from_slice(&self.header.flags.to_be_bytes());
        out.extend_from_slice(&(self.questions.len() as u16).to_be_bytes());
        out.extend_from_slice(&(self.answers.len() as u16).to_be_bytes());
        out.extend_from_slice(&(self.authorities.len() as u16).to_be_bytes());
        out.extend_from_slice(&(self.additionals.len() as u16).to_be_bytes());

        for q in &self.questions {
            q.name.encode(&mut out);
            out.extend_from_slice(&q.qtype.to_be_bytes());
            out.extend_from_slice(&q.qclass.to_be_bytes());
        }
        for rr in self
            .answers
            .iter()
            .chain(self.authorities.iter())
            .chain(self.additionals.iter())
        {
            rr.name.encode(&mut out);
            out.extend_from_slice(&rr.rtype.to_be_bytes());
            out.extend_from_slice(&rr.rclass.to_be_bytes());
            out.extend_from_slice(&rr.ttl.to_be_bytes());
            out.extend_from_slice(&(rr.rdata.len() as u16).to_be_bytes());
            out.extend_from_slice(&rr.rdata);
        }
        out
    }

    pub fn decode(packet: &[u8]) -> Result<Self, String> {
        if packet.len() < 12 {
            return Err("DNS packet shorter than 12-byte header".to_string());
        }
        let id = u16::from_be_bytes([packet[0], packet[1]]);
        let flags = u16::from_be_bytes([packet[2], packet[3]]);
        let qdcount = u16::from_be_bytes([packet[4], packet[5]]) as usize;
        let ancount = u16::from_be_bytes([packet[6], packet[7]]) as usize;
        let nscount = u16::from_be_bytes([packet[8], packet[9]]) as usize;
        let arcount = u16::from_be_bytes([packet[10], packet[11]]) as usize;

        let mut offset = 12usize;
        let mut questions = Vec::with_capacity(qdcount.min(16));
        for _ in 0..qdcount {
            let name = DnsName::decode(packet, &mut offset)?;
            if offset + 4 > packet.len() {
                return Err("Truncated DNS question".to_string());
            }
            let qtype = u16::from_be_bytes([packet[offset], packet[offset + 1]]);
            let qclass = u16::from_be_bytes([packet[offset + 2], packet[offset + 3]]);
            offset += 4;
            questions.push(DnsQuestion {
                name,
                qtype,
                qclass,
            });
        }

        let decode_rrs = |count: usize, off: &mut usize| -> Result<Vec<DnsRecord>, String> {
            let mut list = Vec::with_capacity(count.min(32));
            for _ in 0..count {
                let name = DnsName::decode(packet, off)?;
                if *off + 10 > packet.len() {
                    return Err("Truncated DNS resource record header".to_string());
                }
                let rtype = u16::from_be_bytes([packet[*off], packet[*off + 1]]);
                let rclass = u16::from_be_bytes([packet[*off + 2], packet[*off + 3]]);
                let ttl = u32::from_be_bytes([
                    packet[*off + 4],
                    packet[*off + 5],
                    packet[*off + 6],
                    packet[*off + 7],
                ]);
                let rdlen = u16::from_be_bytes([packet[*off + 8], packet[*off + 9]]) as usize;
                *off += 10;
                if *off + rdlen > packet.len() {
                    return Err("Truncated DNS resource record RDATA".to_string());
                }
                let rdata_offset = *off;
                let rdata = packet[*off..*off + rdlen].to_vec();
                *off += rdlen;
                list.push(DnsRecord {
                    name,
                    rtype,
                    rclass,
                    ttl,
                    rdata,
                    rdata_offset,
                });
            }
            Ok(list)
        };

        let answers = decode_rrs(ancount, &mut offset)?;
        let authorities = decode_rrs(nscount, &mut offset)?;
        let additionals = decode_rrs(arcount, &mut offset)?;

        Ok(Self {
            header: DnsHeader { id, flags },
            questions,
            answers,
            authorities,
            additionals,
        })
    }
}

/// Encodes raw bytes into DNS TXT RDATA format (chunks of up to 255 bytes each prefixed by u8 len).
pub fn encode_rdata_txt(payload: &[u8]) -> Vec<u8> {
    if payload.is_empty() {
        return vec![0];
    }
    let mut out = Vec::with_capacity(payload.len() + (payload.len() / 255) + 1);
    for chunk in payload.chunks(255) {
        out.push(chunk.len() as u8);
        out.extend_from_slice(chunk);
    }
    out
}

/// Decodes DNS TXT RDATA into concatenated raw bytes.
pub fn decode_rdata_txt(rdata: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::with_capacity(rdata.len());
    let mut pos = 0usize;
    while pos < rdata.len() {
        let len = rdata[pos] as usize;
        pos += 1;
        if pos + len > rdata.len() {
            return Err("Truncated TXT character-string".to_string());
        }
        out.extend_from_slice(&rdata[pos..pos + len]);
        pos += len;
    }
    Ok(out)
}

/// Encodes payload into RFC 8659 CAA RDATA using tag "issue" (matches VayDNS).
pub fn encode_rdata_caa(payload: &[u8]) -> Vec<u8> {
    const TAG: &[u8] = b"issue";
    let mut out = Vec::with_capacity(2 + TAG.len() + payload.len());
    out.push(0); // flags
    out.push(TAG.len() as u8);
    out.extend_from_slice(TAG);
    out.extend_from_slice(payload);
    out
}

/// Decodes RFC 8659 CAA RDATA and returns the value payload.
pub fn decode_rdata_caa(rdata: &[u8]) -> Result<Vec<u8>, String> {
    if rdata.len() < 2 {
        return Err("Truncated CAA RDATA".to_string());
    }
    let tag_len = rdata[1] as usize;
    if 2 + tag_len > rdata.len() {
        return Err("Truncated CAA tag".to_string());
    }
    Ok(rdata[2 + tag_len..].to_vec())
}

/// Encodes raw bytes as a base32 subdomain under `domain` (used by VayDNS CNAME/NS/MX/SRV).
pub fn encode_rdata_name_payload(payload: &[u8], domain: &DnsName) -> Result<Vec<u8>, String> {
    let b32 = base32_encode_lower(payload);
    let mut labels: Vec<Vec<u8>> = b32.chunks(63).map(|c| c.to_vec()).collect();
    labels.extend(domain.labels.iter().cloned());
    let name = DnsName::from_labels(labels)?;
    let mut wire = Vec::with_capacity(name.wire_len());
    name.encode(&mut wire);
    Ok(wire)
}

/// Decodes a base32 payload encoded as a DNS name inside `packet` starting at `name_offset`,
/// handling RFC 1035 compression pointers cleanly.
pub fn decode_rdata_name_payload(
    packet: &[u8],
    name_offset: usize,
    domain: &DnsName,
) -> Result<Vec<u8>, String> {
    let mut off = name_offset;
    let name = DnsName::decode(packet, &mut off)?;
    let prefix = name
        .trim_suffix(domain)
        .ok_or_else(|| "Name RDATA does not end with tunnel domain".to_string())?;
    let joined: Vec<u8> = prefix.into_iter().flatten().collect();
    base32_decode(&joined)
}

/// Encodes payload as fixed-size chunks (4B for A, 16B for AAAA) prefixed with u16 BE length.
pub fn encode_rdata_multi_rr(payload: &[u8], chunk_size: usize) -> Vec<Vec<u8>> {
    let mut buf = Vec::with_capacity(2 + payload.len());
    buf.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    buf.extend_from_slice(payload);
    let mut out = Vec::new();
    for chunk in buf.chunks(chunk_size) {
        let mut padded = vec![0u8; chunk_size];
        padded[..chunk.len()].copy_from_slice(chunk);
        out.push(padded);
    }
    out
}

/// Decodes concatenated A (4B) or AAAA (16B) RDATA chunks prefixed with u16 BE payload length.
pub fn decode_rdata_multi_rr(chunks: &[&[u8]]) -> Result<Vec<u8>, String> {
    let total: usize = chunks.iter().map(|c| c.len()).sum();
    let mut data = Vec::with_capacity(total);
    for c in chunks {
        data.extend_from_slice(c);
    }
    if data.len() < 2 {
        return Err("Multi-RR RDATA too short".to_string());
    }
    let len = u16::from_be_bytes([data[0], data[1]]) as usize;
    if 2 + len > data.len() {
        return Err("Multi-RR payload length exceeds available RDATA".to_string());
    }
    Ok(data[2..2 + len].to_vec())
}

/// Calculates raw payload capacity in bytes available inside a DNS QNAME before `domain`,
/// matching upstream DNSTT `dnsNameCapacity`.
pub fn dns_name_capacity(domain: &DnsName) -> usize {
    let mut cap = 255usize.saturating_sub(1); // null terminator
    for label in &domain.labels {
        cap = cap.saturating_sub(label.len() + 1);
    }
    cap = (cap * 63) / 64;
    (cap * 5) / 8
}

const B32_LOWER: &[u8; 32] = b"abcdefghijklmnopqrstuvwxyz234567";

/// RFC 4648 Base32 encoding without padding, lowercase.
pub fn base32_encode_lower(input: &[u8]) -> Vec<u8> {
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
            let idx = ((buf >> bits) & 0x1F) as usize;
            out.push(B32_LOWER[idx]);
        }
    }
    if bits > 0 {
        let idx = ((buf << (5 - bits)) & 0x1F) as usize;
        out.push(B32_LOWER[idx]);
    }
    out
}

/// RFC 4648 Base32 decoding without padding (case-insensitive).
pub fn base32_decode(input: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::with_capacity((input.len() * 5) / 8);
    let mut buf: u32 = 0;
    let mut bits: u32 = 0;

    for &b in input {
        if b == b'=' {
            break;
        }
        let val: u32 = match b {
            b'a'..=b'z' => (b - b'a') as u32,
            b'A'..=b'Z' => (b - b'A') as u32,
            b'2'..=b'7' => (b - b'2' + 26) as u32,
            _ => return Err(format!("Invalid base32 byte 0x{b:02x}")),
        };
        buf = (buf << 5) | val;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xFF) as u8);
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base32_roundtrip_and_dnstt_vector() {
        let sample = b"hello dnstt world!";
        let enc = base32_encode_lower(sample);
        let dec = base32_decode(&enc).unwrap();
        assert_eq!(dec, sample);
        assert_eq!(
            String::from_utf8(base32_encode_lower(b"foobar")).unwrap(),
            "mzxw6ytboi"
        );
    }

    #[test]
    fn dns_message_roundtrip_and_compression() {
        let domain = DnsName::parse("t.example.com").unwrap();
        let qname = DnsName::parse("abc123.t.example.com").unwrap();
        let query = DnsMessage::new_query(0x1234, qname.clone(), RR_TXT, 1232, true);
        let raw = query.encode();
        let parsed = DnsMessage::decode(&raw).unwrap();
        assert_eq!(parsed.header.id, 0x1234);
        assert_eq!(parsed.questions[0].name, qname);
        assert_eq!(parsed.additionals[0].rtype, RR_OPT);
        assert_eq!(parsed.additionals[0].rclass, 1232);
        assert!(parsed.questions[0].name.trim_suffix(&domain).is_some());

        // Construct a compressed response where Answer name points to offset 12 (Question name).
        let mut resp = Vec::new();
        resp.extend_from_slice(&0x1234u16.to_be_bytes());
        resp.extend_from_slice(&0x8180u16.to_be_bytes()); // QR=1, RD=1, RA=1, NOERROR
        resp.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT
        resp.extend_from_slice(&1u16.to_be_bytes()); // ANCOUNT
        resp.extend_from_slice(&0u16.to_be_bytes());
        resp.extend_from_slice(&0u16.to_be_bytes());
        qname.encode(&mut resp);
        resp.extend_from_slice(&RR_TXT.to_be_bytes());
        resp.extend_from_slice(&CLASS_IN.to_be_bytes());
        // Answer with compression pointer 0xC00C
        resp.extend_from_slice(&[0xC0, 0x0C]);
        resp.extend_from_slice(&RR_TXT.to_be_bytes());
        resp.extend_from_slice(&CLASS_IN.to_be_bytes());
        resp.extend_from_slice(&60u32.to_be_bytes());
        let txt = encode_rdata_txt(b"payload-data");
        resp.extend_from_slice(&(txt.len() as u16).to_be_bytes());
        resp.extend_from_slice(&txt);

        let decoded = DnsMessage::decode(&resp).unwrap();
        assert!(decoded.header.is_response());
        assert_eq!(decoded.answers.len(), 1);
        assert_eq!(decoded.answers[0].name, qname);
        assert_eq!(
            decode_rdata_txt(&decoded.answers[0].rdata).unwrap(),
            b"payload-data"
        );
    }

    #[test]
    fn capacity_matches_dnstt() {
        let d = DnsName::parse("t.example.com").unwrap();
        // 255 - 1 - (2 + 8 + 4) = 240; 240 * 63 / 64 = 236; 236 * 5 / 8 = 147
        assert_eq!(dns_name_capacity(&d), 147);
    }
}
