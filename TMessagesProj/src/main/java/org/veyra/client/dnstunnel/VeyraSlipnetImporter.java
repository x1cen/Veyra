package org.veyra.client.dnstunnel;

import java.io.ByteArrayOutputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Clean-room importer and exporter for `slipnet://` (v1..v18) and `dnst://` DNS tunnel URIs.
 * Veyra supports SOCKS5-backed DNSTT, NoizDNS, VayDNS, and Slipstream profiles directly;
 * SSH/Tor/Naive/VLESS fields are cleanly ignored or reported with a clear warning.
 */
public final class VeyraSlipnetImporter {

    public static final String SCHEME_VEYRANET = "veyranet://";
    private static final String SCHEME_SLIPNET = "slipnet://";
    private static final String SCHEME_SLIPNET_ENC = "slipnet-enc://";
    private static final String SCHEME_SLIPNET_BUNDLE = "slipnet-bundle-enc://";
    private static final String SCHEME_DNST = "dnst://";

    private static final int EXPORT_FORMAT_VERSION = 16;

    public static final class ImportResult {
        public final VeyraDnsProfile profile;
        public final String error;
        public final String warning;

        private ImportResult(VeyraDnsProfile profile, String error, String warning) {
            this.profile = profile;
            this.error = error;
            this.warning = warning;
        }

        public boolean isSuccess() {
            return profile != null && (error == null || error.isEmpty());
        }

        public static ImportResult ok(VeyraDnsProfile profile, String warning) {
            return new ImportResult(profile, null, warning);
        }

        public static ImportResult fail(String error) {
            return new ImportResult(null, error, null);
        }
    }

    private VeyraSlipnetImporter() {
    }

    public static ImportResult parseUri(String rawInput) {
        if (rawInput == null) {
            return ImportResult.fail("Empty link");
        }
        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) {
            return ImportResult.fail("Empty link");
        }

        // Allow pasting multi-line text containing a veyranet://, slipnet://, or dnst:// link.
        String candidate = extractFirstLink(trimmed);
        String lower = candidate.toLowerCase(Locale.US);

        if (lower.startsWith(SCHEME_SLIPNET_ENC) || lower.startsWith(SCHEME_SLIPNET_BUNDLE)) {
            return ImportResult.fail("Encrypted SlipNet links (slipnet-enc://) are not supported. Ask for a plain veyranet:// or slipnet:// link.");
        }
        if (lower.startsWith(SCHEME_VEYRANET)) {
            return parseSlipnetUri(candidate.substring(SCHEME_VEYRANET.length()));
        }
        if (lower.startsWith(SCHEME_SLIPNET)) {
            return parseSlipnetUri(candidate.substring(SCHEME_SLIPNET.length()));
        }
        if (lower.startsWith(SCHEME_DNST)) {
            return parseDnstUri(candidate.substring(SCHEME_DNST.length()));
        }
        return ImportResult.fail("Unsupported link format. Paste a veyranet://, slipnet://, or dnst:// link.");
    }

    private static String extractFirstLink(String text) {
        String[] tokens = text.split("\\s+");
        for (String t : tokens) {
            String clean = t.trim().replaceAll("^[\"'<>\\(]+|[\"'<>\\),.;]+$", "");
            String l = clean.toLowerCase(Locale.US);
            if (l.startsWith(SCHEME_VEYRANET)
                    || l.startsWith(SCHEME_SLIPNET)
                    || l.startsWith(SCHEME_SLIPNET_ENC)
                    || l.startsWith(SCHEME_SLIPNET_BUNDLE)
                    || l.startsWith(SCHEME_DNST)) {
                return clean;
            }
        }
        return text;
    }

    private static ImportResult parseSlipnetUri(String payloadB64) {
        String cleaned = payloadB64.trim();
        int fragIdx = cleaned.indexOf('#');
        if (fragIdx >= 0) {
            cleaned = cleaned.substring(0, fragIdx);
        }
        int qIdx = cleaned.indexOf('?');
        if (qIdx >= 0) {
            cleaned = cleaned.substring(0, qIdx);
        }
        byte[] decodedBytes = decodeBase64Flexible(cleaned);
        if (decodedBytes == null || decodedBytes.length == 0) {
            return ImportResult.fail("Invalid Base64 payload in slipnet:// link");
        }
        String decoded = new String(decodedBytes, StandardCharsets.UTF_8);
        String[] f = decoded.split("\\|", -1);
        if (f.length < 4) {
            return ImportResult.fail("Malformed slipnet:// payload (too few fields)");
        }

        int version = parseIntOr(f[0], -1);
        if (version < 1 || version > 25) {
            return ImportResult.fail("Unsupported slipnet:// version: " + f[0]);
        }

        String rawType = field(f, 1).toLowerCase(Locale.US);
        String protocol;
        boolean hadSsh = false;

        if ("dnstt".equals(rawType)) {
            protocol = VeyraDnsProfile.PROTOCOL_DNSTT;
        } else if ("dnstt_ssh".equals(rawType) || "dnstt+ssh".equals(rawType)) {
            protocol = VeyraDnsProfile.PROTOCOL_DNSTT;
            hadSsh = true;
        } else if ("noizdns".equals(rawType)) {
            protocol = VeyraDnsProfile.PROTOCOL_NOIZDNS;
        } else if ("noizdns_ssh".equals(rawType) || "noizdns+ssh".equals(rawType)) {
            protocol = VeyraDnsProfile.PROTOCOL_NOIZDNS;
            hadSsh = true;
        } else if ("vaydns".equals(rawType)) {
            protocol = VeyraDnsProfile.PROTOCOL_VAYDNS;
        } else if ("vaydns_ssh".equals(rawType) || "vaydns+ssh".equals(rawType)) {
            protocol = VeyraDnsProfile.PROTOCOL_VAYDNS;
            hadSsh = true;
        } else if ("slipstream".equals(rawType)) {
            protocol = VeyraDnsProfile.PROTOCOL_SLIPSTREAM;
        } else if ("slipstream_ssh".equals(rawType) || "slipstream+ssh".equals(rawType)) {
            protocol = VeyraDnsProfile.PROTOCOL_SLIPSTREAM;
            hadSsh = true;
        } else {
            return ImportResult.fail(
                    "Unsupported tunnel type '" + rawType + "'. Veyra supports DNSTT, NoizDNS, VayDNS, and Slipstream (SOCKS5 only)."
            );
        }

        VeyraDnsProfile p = new VeyraDnsProfile();
        p.protocol = protocol;
        p.name = field(f, 2);
        p.domain = field(f, 3);
        p.authoritative = parseBool(field(f, 5));

        List<VeyraDnsProfile.ResolverEntry> resolvers = parseSlipnetResolvers(field(f, 4), p.authoritative);
        if (!resolvers.isEmpty()) {
            p.resolvers = resolvers;
        }

        int keepAlive = parseIntOr(field(f, 6), 5000);
        if (keepAlive > 0) {
            p.keepAliveMs = keepAlive;
            p.vaydnsKeepaliveMs = keepAlive;
        }

        String cc = field(f, 7).toLowerCase(Locale.US);
        if (VeyraDnsProfile.CC_DCUBIC.equals(cc) || "cubic".equals(cc)) {
            p.congestionControl = VeyraDnsProfile.CC_DCUBIC;
        } else if (VeyraDnsProfile.CC_BBR.equals(cc)) {
            p.congestionControl = VeyraDnsProfile.CC_BBR;
        }

        // Fields 8..9 are SlipNet's local listen port/host (Veyra manages local loopback port automatically).
        p.gsoEnabled = parseBool(field(f, 10));

        // Version 2+ carries pubkey, SOCKS credentials, and optional SSH fields (ignored in Veyra).
        if (version >= 2) {
            p.pubkeyHex = field(f, 11);
        }
        if (f.length > 13) {
            p.socksUsername = field(f, 12);
            p.socksPassword = field(f, 13);
        }
        if (f.length > 14 && parseBool(field(f, 14))) {
            hadSsh = true;
        }

        // Fields 15..20 are SSH credentials/host/port — intentionally ignored.

        // Extended DNS transport fields (v6+)
        if (f.length > 21) {
            String doh = field(f, 21);
            if (!doh.isEmpty()) {
                p.dohUrl = doh;
            }
        }
        if (f.length > 22) {
            String tr = field(f, 22).toLowerCase(Locale.US);
            if (VeyraDnsProfile.TRANSPORT_UDP.equals(tr)
                    || VeyraDnsProfile.TRANSPORT_TCP.equals(tr)
                    || VeyraDnsProfile.TRANSPORT_DOT.equals(tr)
                    || VeyraDnsProfile.TRANSPORT_DOH.equals(tr)) {
                p.transport = tr;
            }
        }

        // Scan later extended fields (v10..v18) conservatively for known protocol-specific tokens
        // without relying on fragile version-specific indices for SSH/Tor/Naive/VLESS slots.
        if (f.length > 25) {
            for (int i = 25; i < f.length; i++) {
                String val = field(f, i);
                if (val.isEmpty()) {
                    continue;
                }
                if (val.contains("BEGIN CERTIFICATE")) {
                    p.pinnedCertPem = val;
                } else if (VeyraDnsProfile.PROTOCOL_VAYDNS.equals(protocol)) {
                    String lv = val.toLowerCase(Locale.US);
                    if (isVaydnsRrType(lv)) {
                        p.vaydnsRrType = lv;
                    }
                }
            }
        }

        if (p.name.isEmpty()) {
            p.name = p.domain;
        }

        String warning = null;
        if (hadSsh) {
            warning = "SSH chaining settings in this link were ignored because Veyra connects directly via SOCKS5. Make sure the server accepts SOCKS5.";
        }
        return ImportResult.ok(p, warning);
    }

    /**
     * Parses `dnst://<transport>@<domain>/<backend>?tag=...&t.pubkey=...&b.user=...&b.password=...`.
     */
    private static ImportResult parseDnstUri(String rest) {
        String authorityAndPath = rest;
        String query = "";
        int qIdx = rest.indexOf('?');
        if (qIdx >= 0) {
            authorityAndPath = rest.substring(0, qIdx);
            query = rest.substring(qIdx + 1);
        }
        int atIdx = authorityAndPath.indexOf('@');
        if (atIdx <= 0) {
            return ImportResult.fail("Malformed dnst:// URI (missing transport@domain)");
        }
        String transportName = authorityAndPath.substring(0, atIdx).trim().toLowerCase(Locale.US);
        String domainAndPath = authorityAndPath.substring(atIdx + 1);
        String domain = domainAndPath;
        String backend = "socks";
        int slashIdx = domainAndPath.indexOf('/');
        if (slashIdx >= 0) {
            domain = domainAndPath.substring(0, slashIdx);
            backend = domainAndPath.substring(slashIdx + 1).trim().toLowerCase(Locale.US);
        }

        String protocol;
        if ("dnstt".equals(transportName)) {
            protocol = VeyraDnsProfile.PROTOCOL_DNSTT;
        } else if ("noizdns".equals(transportName)) {
            protocol = VeyraDnsProfile.PROTOCOL_NOIZDNS;
        } else if ("vaydns".equals(transportName)) {
            protocol = VeyraDnsProfile.PROTOCOL_VAYDNS;
        } else if ("slipstream".equals(transportName)) {
            protocol = VeyraDnsProfile.PROTOCOL_SLIPSTREAM;
        } else {
            return ImportResult.fail("Unsupported dnst:// transport '" + transportName + "'");
        }

        Map<String, String> params = parseQueryParams(query);
        VeyraDnsProfile p = new VeyraDnsProfile();
        p.protocol = protocol;
        p.domain = domain.trim();
        p.name = params.containsKey("tag") && !params.get("tag").isEmpty() ? params.get("tag") : p.domain;

        String pubkey = firstNonEmpty(params, "t.pubkey", "pubkey");
        if (!pubkey.isEmpty()) {
            p.pubkeyHex = pubkey;
        }
        String rr = firstNonEmpty(params, "t.record-type", "t.rr", "record-type");
        if (!rr.isEmpty() && isVaydnsRrType(rr.toLowerCase(Locale.US))) {
            p.vaydnsRrType = rr.toLowerCase(Locale.US);
        }
        String cidSize = firstNonEmpty(params, "t.clientid-size", "clientid-size");
        if (!cidSize.isEmpty()) {
            p.vaydnsClientIdLen = Math.max(1, Math.min(8, parseIntOr(cidSize, 2)));
        }
        String maxQname = firstNonEmpty(params, "t.max-qname-len", "max-qname-len");
        if (!maxQname.isEmpty()) {
            p.vaydnsMaxQnameLen = parseIntOr(maxQname, 101);
        }
        String compat = firstNonEmpty(params, "t.dnstt-compat", "dnstt-compat");
        if (!compat.isEmpty()) {
            p.vaydnsCompat = parseBool(compat);
        }
        String mtu = firstNonEmpty(params, "t.mtu", "mtu");
        if (!mtu.isEmpty()) {
            p.maxPayload = Math.max(0, parseIntOr(mtu, 0));
        }
        String resolversStr = firstNonEmpty(params, "t.resolvers", "resolvers", "dns");
        if (!resolversStr.isEmpty()) {
            List<VeyraDnsProfile.ResolverEntry> parsed = parseSlipnetResolvers(resolversStr, false);
            if (!parsed.isEmpty()) {
                p.resolvers = parsed;
            }
        }
        p.socksUsername = firstNonEmpty(params, "b.user", "b.username", "user");
        p.socksPassword = firstNonEmpty(params, "b.password", "b.pass", "pass");

        String warning = null;
        if (!backend.isEmpty() && !"socks".equals(backend) && !"socks5".equals(backend)) {
            warning = "This link specifies backend '" + backend + "', but Veyra uses direct SOCKS5.";
        }
        return ImportResult.ok(p, warning);
    }

    /**
     * Exports a Veyra profile into a standard `slipnet://` v16 URI (SOCKS5-only, SSH disabled).
     */
    public static String exportSlipnetUri(VeyraDnsProfile p) {
        if (p == null) {
            return "";
        }
        StringBuilder resSb = new StringBuilder();
        if (p.resolvers != null) {
            for (VeyraDnsProfile.ResolverEntry e : p.resolvers) {
                if (e == null || e.address == null || e.address.trim().isEmpty()) {
                    continue;
                }
                if (resSb.length() > 0) {
                    resSb.append(',');
                }
                String addr = e.address.trim();
                if (!addr.contains(":") || (addr.startsWith("[") && !addr.contains("]:"))) {
                    addr = addr + ":" + (VeyraDnsProfile.TRANSPORT_DOT.equals(p.transport) ? 853 : 53);
                }
                resSb.append(addr).append(':').append(e.authoritative ? '1' : '0');
            }
        }
        if (resSb.length() == 0) {
            resSb.append("8.8.8.8:53:0");
        }

        String[] parts = new String[36];
        for (int i = 0; i < parts.length; i++) {
            parts[i] = "";
        }
        parts[0] = String.valueOf(EXPORT_FORMAT_VERSION);
        parts[1] = VeyraDnsProfile.normalizeProtocol(p.protocol);
        parts[2] = sanitizeField(p.getDisplayName());
        parts[3] = sanitizeField(p.domain);
        parts[4] = resSb.toString();
        parts[5] = p.authoritative ? "1" : "0";
        parts[6] = String.valueOf(p.keepAliveMs > 0 ? p.keepAliveMs : 5000);
        parts[7] = VeyraDnsProfile.CC_DCUBIC.equalsIgnoreCase(p.congestionControl) ? "dcubic" : "bbr";
        parts[8] = "1080";
        parts[9] = "127.0.0.1";
        parts[10] = p.gsoEnabled ? "1" : "0";
        parts[11] = sanitizeField(p.pubkeyHex);
        parts[12] = sanitizeField(p.socksUsername);
        parts[13] = sanitizeField(p.socksPassword);
        parts[14] = "0"; // SSH disabled
        parts[17] = "22";
        parts[18] = "0";
        parts[19] = "127.0.0.1";
        parts[20] = "0";
        parts[21] = sanitizeField(p.dohUrl);
        parts[22] = VeyraDnsProfile.normalizeTransport(p.transport);
        parts[23] = "password";
        parts[26] = "0";
        parts[27] = "0";
        parts[28] = "443";
        parts[31] = "0";
        parts[33] = "0";
        parts[34] = "0";

        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                joined.append('|');
            }
            joined.append(parts[i]);
        }
        return SCHEME_VEYRANET + encodeBase64Standard(joined.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static List<VeyraDnsProfile.ResolverEntry> parseSlipnetResolvers(String raw, boolean globalAuth) {
        List<VeyraDnsProfile.ResolverEntry> list = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return list;
        }
        String[] entries = raw.split(",");
        for (String item : entries) {
            String s = item.trim();
            if (s.isEmpty()) {
                continue;
            }
            boolean auth = globalAuth;
            String address = s;
            if (s.startsWith("[")) {
                // Bracketed IPv6: [2001:4860:4860::8888]:53:0 or [::1]:53
                int closeBracket = s.indexOf(']');
                if (closeBracket > 0 && closeBracket + 1 < s.length() && s.charAt(closeBracket + 1) == ':') {
                    String hostPart = s.substring(0, closeBracket + 1);
                    String tail = s.substring(closeBracket + 2);
                    String[] tailParts = tail.split(":");
                    if (tailParts.length >= 2) {
                        address = hostPart + ":" + tailParts[0];
                        auth = parseBool(tailParts[1]) || globalAuth;
                    } else if (tailParts.length == 1) {
                        address = hostPart + ":" + tailParts[0];
                    }
                }
            } else {
                String[] parts = s.split(":");
                if (parts.length == 3) {
                    address = parts[0] + ":" + parts[1];
                    auth = parseBool(parts[2]) || globalAuth;
                } else if (parts.length == 2) {
                    address = parts[0] + ":" + parts[1];
                } else if (parts.length == 1) {
                    address = parts[0] + ":53";
                }
            }
            if (!address.isEmpty()) {
                list.add(new VeyraDnsProfile.ResolverEntry(address, auth));
            }
        }
        return list;
    }

    private static Map<String, String> parseQueryParams(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            map.put(urlDecode(k).toLowerCase(Locale.US), urlDecode(v));
        }
        return map;
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (UnsupportedEncodingException | IllegalArgumentException e) {
            return s;
        }
    }

    private static String firstNonEmpty(Map<String, String> map, String... keys) {
        for (String k : keys) {
            String v = map.get(k);
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }

    private static boolean isVaydnsRrType(String s) {
        for (String rr : VeyraDnsProfile.VAYDNS_RR_TYPES) {
            if (rr.equals(s)) {
                return true;
            }
        }
        return false;
    }

    private static String field(String[] arr, int index) {
        if (arr == null || index < 0 || index >= arr.length || arr[index] == null) {
            return "";
        }
        return arr[index].trim();
    }

    private static String sanitizeField(String s) {
        if (s == null) return "";
        return s.trim().replace("|", "");
    }

    private static boolean parseBool(String s) {
        if (s == null) return false;
        String l = s.trim().toLowerCase(Locale.US);
        return "1".equals(l) || "true".equals(l) || "yes".equals(l) || "on".equals(l);
    }

    private static int parseIntOr(String s, int fallback) {
        if (s == null || s.trim().isEmpty()) return fallback;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // Pure-Java Base64 codec (API 23+ safe, supports standard + URL-safe + unpadded inputs).
    private static final char[] B64_ENC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    static String encodeBase64Standard(byte[] input) {
        StringBuilder out = new StringBuilder(((input.length + 2) / 3) * 4);
        int i = 0;
        while (i < input.length) {
            int b0 = input[i++] & 0xFF;
            boolean has1 = i < input.length;
            int b1 = has1 ? (input[i++] & 0xFF) : 0;
            boolean has2 = i < input.length;
            int b2 = has2 ? (input[i++] & 0xFF) : 0;
            int triple = (b0 << 16) | (b1 << 8) | b2;
            out.append(B64_ENC[(triple >>> 18) & 0x3F]);
            out.append(B64_ENC[(triple >>> 12) & 0x3F]);
            out.append(has1 ? B64_ENC[(triple >>> 6) & 0x3F] : '=');
            out.append(has2 ? B64_ENC[triple & 0x3F] : '=');
        }
        return out.toString();
    }

    static byte[] decodeBase64Flexible(String input) {
        if (input == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((input.length() * 3) / 4);
        int buf = 0;
        int bits = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '=' || c == '\r' || c == '\n' || c == ' ' || c == '\t') {
                continue;
            }
            int val;
            if (c >= 'A' && c <= 'Z') val = c - 'A';
            else if (c >= 'a' && c <= 'z') val = c - 'a' + 26;
            else if (c >= '0' && c <= '9') val = c - '0' + 52;
            else if (c == '+' || c == '-') val = 62;
            else if (c == '/' || c == '_') val = 63;
            else return null;

            buf = (buf << 6) | val;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >>> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }
}
