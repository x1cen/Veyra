package org.veyra.client.dnstunnel;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Configuration profile for Veyra's native in-app DNS Tunnel (SOCKS5-only).
 * Mirrors the exact JSON schema accepted by the Rust native engine (`TunnelConfig`).
 */
public final class VeyraDnsProfile {

    public static final String PROTOCOL_DNSTT = "dnstt";
    public static final String PROTOCOL_NOIZDNS = "noizdns";
    public static final String PROTOCOL_VAYDNS = "vaydns";
    public static final String PROTOCOL_SLIPSTREAM = "slipstream";

    public static final String TRANSPORT_UDP = "udp";
    public static final String TRANSPORT_TCP = "tcp";
    public static final String TRANSPORT_DOT = "dot";
    public static final String TRANSPORT_DOH = "doh";

    public static final String MODE_ROUND_ROBIN = "round_robin";
    public static final String MODE_FANOUT = "fanout";

    public static final String CC_BBR = "bbr";
    public static final String CC_DCUBIC = "dcubic";

    public static final String[] VAYDNS_RR_TYPES = {
            "txt", "cname", "a", "aaaa", "mx", "ns", "srv", "null", "caa"
    };

    public static final class ResolverEntry {
        public String address;
        public boolean authoritative;

        public ResolverEntry(String address, boolean authoritative) {
            this.address = address != null ? address.trim() : "";
            this.authoritative = authoritative;
        }

        public ResolverEntry copy() {
            return new ResolverEntry(address, authoritative);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("address", address != null ? address.trim() : "");
            obj.put("authoritative", authoritative);
            return obj;
        }

        public static ResolverEntry fromJson(JSONObject obj) {
            if (obj == null) {
                return new ResolverEntry("8.8.8.8:53", false);
            }
            return new ResolverEntry(
                    obj.optString("address", ""),
                    obj.optBoolean("authoritative", false)
            );
        }
    }

    public String id;
    public String name;
    public String protocol;
    public String domain;
    public String pubkeyHex;
    public List<ResolverEntry> resolvers;
    public String socksUsername;
    public String socksPassword;

    // Common DNS transport & polling options
    public String transport;
    public String dohUrl;
    public String dotSni;
    public String resolverMode;
    public int rrSpreadCount;
    public boolean authoritative;
    public int edns0Size;
    public int maxPayload;
    public int initPollMs;
    public int maxPollMs;
    public int pollLimit;

    // NoizDNS anti-DPI options
    public boolean noizZeroPad;
    public boolean stealthMode;
    public boolean pollJitter;
    public boolean burstMode;
    public boolean coverTraffic;

    // VayDNS options
    public boolean vaydnsCompat;
    public int vaydnsClientIdLen;
    public String vaydnsRrType;
    public int vaydnsMaxQnameLen;
    public int vaydnsMaxNumLabels;
    public int vaydnsRps;
    public int vaydnsKeepaliveMs;
    public int vaydnsIdleTimeoutMs;
    public int vaydnsUdpTimeoutMs;

    // Slipstream QUIC options
    public String congestionControl;
    public int keepAliveMs;
    public int idlePollMs;
    public int idleTimeoutMs;
    public boolean gsoEnabled;
    public String pinnedCertPem;

    // Routing options (Calls default On, In-App Browser default Off)
    public boolean useForCalls = true;
    public boolean useForBrowser = false;

    // Last measured RTT from prober (UI metadata only)
    public int lastPingMs;

    public VeyraDnsProfile() {
        this.id = UUID.randomUUID().toString();
        this.name = "";
        this.protocol = PROTOCOL_DNSTT;
        this.domain = "";
        this.pubkeyHex = "";
        this.resolvers = defaultResolvers();
        this.socksUsername = "";
        this.socksPassword = "";
        this.useForCalls = true;
        this.useForBrowser = false;
        resetAdvancedToOptimalDefaults();
    }

    public static List<ResolverEntry> defaultResolvers() {
        List<ResolverEntry> list = new ArrayList<>();
        list.add(new ResolverEntry("8.8.8.8:53", false));
        list.add(new ResolverEntry("1.1.1.1:53", false));
        return list;
    }

    public void resetAdvancedToOptimalDefaults() {
        this.transport = TRANSPORT_UDP;
        this.dohUrl = "";
        this.dotSni = "";
        this.resolverMode = MODE_ROUND_ROBIN;
        this.rrSpreadCount = 3;
        this.authoritative = false;
        this.edns0Size = 1232;
        this.maxPayload = 0;
        this.initPollMs = 50;
        this.maxPollMs = 2000;
        this.pollLimit = 8;

        this.noizZeroPad = true;
        this.stealthMode = true;
        this.pollJitter = true;
        this.burstMode = true;
        this.coverTraffic = false;

        this.vaydnsCompat = false;
        this.vaydnsClientIdLen = 2;
        this.vaydnsRrType = "txt";
        this.vaydnsMaxQnameLen = 101;
        this.vaydnsMaxNumLabels = 0;
        this.vaydnsRps = 0;
        this.vaydnsKeepaliveMs = 5000;
        this.vaydnsIdleTimeoutMs = 45000;
        this.vaydnsUdpTimeoutMs = 10000;

        this.congestionControl = CC_BBR;
        this.keepAliveMs = 5000;
        this.idlePollMs = 1000;
        this.idleTimeoutMs = 60000;
        this.gsoEnabled = false;
        this.pinnedCertPem = "";
    }

    public VeyraDnsProfile copy() {
        VeyraDnsProfile p = new VeyraDnsProfile();
        p.id = this.id;
        p.name = this.name;
        p.protocol = this.protocol;
        p.domain = this.domain;
        p.pubkeyHex = this.pubkeyHex;
        p.resolvers = new ArrayList<>();
        if (this.resolvers != null) {
            for (ResolverEntry e : this.resolvers) {
                if (e != null) {
                    p.resolvers.add(e.copy());
                }
            }
        }
        p.socksUsername = this.socksUsername;
        p.socksPassword = this.socksPassword;

        p.transport = this.transport;
        p.dohUrl = this.dohUrl;
        p.dotSni = this.dotSni;
        p.resolverMode = this.resolverMode;
        p.rrSpreadCount = this.rrSpreadCount;
        p.authoritative = this.authoritative;
        p.edns0Size = this.edns0Size;
        p.maxPayload = this.maxPayload;
        p.initPollMs = this.initPollMs;
        p.maxPollMs = this.maxPollMs;
        p.pollLimit = this.pollLimit;

        p.noizZeroPad = this.noizZeroPad;
        p.stealthMode = this.stealthMode;
        p.pollJitter = this.pollJitter;
        p.burstMode = this.burstMode;
        p.coverTraffic = this.coverTraffic;

        p.vaydnsCompat = this.vaydnsCompat;
        p.vaydnsClientIdLen = this.vaydnsClientIdLen;
        p.vaydnsRrType = this.vaydnsRrType;
        p.vaydnsMaxQnameLen = this.vaydnsMaxQnameLen;
        p.vaydnsMaxNumLabels = this.vaydnsMaxNumLabels;
        p.vaydnsRps = this.vaydnsRps;
        p.vaydnsKeepaliveMs = this.vaydnsKeepaliveMs;
        p.vaydnsIdleTimeoutMs = this.vaydnsIdleTimeoutMs;
        p.vaydnsUdpTimeoutMs = this.vaydnsUdpTimeoutMs;

        p.congestionControl = this.congestionControl;
        p.keepAliveMs = this.keepAliveMs;
        p.idlePollMs = this.idlePollMs;
        p.idleTimeoutMs = this.idleTimeoutMs;
        p.gsoEnabled = this.gsoEnabled;
        p.pinnedCertPem = this.pinnedCertPem;
        p.useForCalls = this.useForCalls;
        p.useForBrowser = this.useForBrowser;
        p.lastPingMs = this.lastPingMs;
        return p;
    }

    public boolean requiresPubkey() {
        return !PROTOCOL_SLIPSTREAM.equals(protocol);
    }

    public String getDisplayName() {
        if (name != null && !name.trim().isEmpty()) {
            return name.trim();
        }
        if (domain != null && !domain.trim().isEmpty()) {
            return domain.trim();
        }
        return protocolDisplayName(protocol);
    }

    public String getResolversSummary() {
        if (TRANSPORT_DOH.equals(transport) && !PROTOCOL_SLIPSTREAM.equals(protocol)) {
            return dohUrl != null && !dohUrl.trim().isEmpty() ? dohUrl.trim() : "DoH (not set)";
        }
        if (resolvers == null || resolvers.isEmpty()) {
            return "None";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < resolvers.size(); i++) {
            ResolverEntry e = resolvers.get(i);
            if (e == null || e.address == null || e.address.trim().isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(e.address.trim());
            if (e.authoritative) {
                sb.append(" (auth)");
            }
        }
        return sb.length() == 0 ? "None" : sb.toString();
    }

    public String getResolversEditableText() {
        if (resolvers == null || resolvers.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ResolverEntry e : resolvers) {
            if (e == null || e.address == null || e.address.trim().isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(e.address.trim());
        }
        return sb.toString();
    }

    public void setResolversFromText(String text) {
        List<ResolverEntry> parsed = new ArrayList<>();
        if (text != null) {
            String[] parts = text.split("[,;\\s\\n]+");
            for (String raw : parts) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty()) {
                    parsed.add(new ResolverEntry(trimmed, authoritative));
                }
            }
        }
        this.resolvers = parsed;
    }

    public String validate() {
        String dom = domain != null ? domain.trim() : "";
        while (dom.endsWith(".")) {
            dom = dom.substring(0, dom.length() - 1);
        }
        if (dom.isEmpty()) {
            return "Tunnel domain is required";
        }
        if (dom.length() > 220) {
            return "Tunnel domain is too long";
        }
        if (PROTOCOL_SLIPSTREAM.equals(protocol)) {
            int mtu = ((240 - dom.length()) * 5) / 8;
            if (dom.length() >= 240 || mtu < 129) {
                return "Domain is too long for Slipstream QUIC (max ~33 characters)";
            }
        }
        if (requiresPubkey()) {
            String pk = pubkeyHex != null ? pubkeyHex.trim() : "";
            if (pk.length() != 64 || !isHex(pk)) {
                return "Public key must be 64 hexadecimal characters (32 bytes)";
            }
        }
        boolean useDoh = TRANSPORT_DOH.equals(transport) && !PROTOCOL_SLIPSTREAM.equals(protocol);
        if (useDoh) {
            String url = dohUrl != null ? dohUrl.trim() : "";
            if (url.isEmpty() || (!url.startsWith("https://") && !url.startsWith("http://"))) {
                return "A valid DoH URL (https://...) is required";
            }
        } else {
            boolean hasResolver = false;
            if (resolvers != null) {
                for (ResolverEntry e : resolvers) {
                    if (e != null && e.address != null && !e.address.trim().isEmpty()) {
                        hasResolver = true;
                        break;
                    }
                }
            }
            if (!hasResolver) {
                return "At least one DNS resolver is required";
            }
        }
        return null;
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    public static String protocolDisplayName(String protocol) {
        if (PROTOCOL_NOIZDNS.equals(protocol)) return "NoizDNS";
        if (PROTOCOL_VAYDNS.equals(protocol)) return "VayDNS";
        if (PROTOCOL_SLIPSTREAM.equals(protocol)) return "Slipstream";
        return "DNSTT";
    }

    public static String transportDisplayName(String transport) {
        if (TRANSPORT_TCP.equals(transport)) return "TCP (53)";
        if (TRANSPORT_DOT.equals(transport)) return "DoT (TLS 853)";
        if (TRANSPORT_DOH.equals(transport)) return "DoH (HTTPS)";
        return "UDP";
    }

    /**
     * Serializes the profile into the exact JSON format consumed by Rust `TunnelConfig`.
     */
    public String toNativeConfigJson(int listenPort) throws JSONException {
        JSONObject obj = new JSONObject();
        String effectiveProto = normalizeProtocol(protocol);
        String effectiveTransport = PROTOCOL_SLIPSTREAM.equals(effectiveProto)
                ? TRANSPORT_UDP
                : normalizeTransport(transport);

        obj.put("protocol", effectiveProto);
        obj.put("domain", safeTrim(domain));
        obj.put("pubkey_hex", safeTrim(pubkeyHex));

        JSONArray resArr = new JSONArray();
        if (resolvers != null) {
            for (ResolverEntry e : resolvers) {
                if (e != null && e.address != null && !e.address.trim().isEmpty()) {
                    resArr.put(e.toJson());
                }
            }
        }
        obj.put("resolvers", resArr);
        obj.put("transport", effectiveTransport);
        obj.put("doh_url", safeTrim(dohUrl));
        obj.put("dot_sni", safeTrim(dotSni));
        obj.put("resolver_mode", MODE_FANOUT.equals(resolverMode) ? MODE_FANOUT : MODE_ROUND_ROBIN);
        obj.put("rr_spread_count", Math.max(1, rrSpreadCount));
        obj.put("authoritative", authoritative);
        obj.put("listen_host", "127.0.0.1");
        obj.put("listen_port", listenPort);
        obj.put("edns0_size", edns0Size > 0 ? edns0Size : 1232);
        obj.put("max_payload", Math.max(0, maxPayload));
        obj.put("init_poll_ms", Math.max(10, initPollMs));
        obj.put("max_poll_ms", Math.max(100, maxPollMs));
        obj.put("poll_limit", Math.max(1, pollLimit));

        obj.put("noiz_zero_pad", noizZeroPad);
        obj.put("stealth_mode", stealthMode);
        obj.put("poll_jitter", pollJitter);
        obj.put("burst_mode", burstMode);
        obj.put("cover_traffic", coverTraffic);

        obj.put("vaydns_compat", vaydnsCompat);
        obj.put("vaydns_client_id_len", Math.max(1, Math.min(8, vaydnsClientIdLen)));
        obj.put("vaydns_rr_type", safeTrim(vaydnsRrType).isEmpty() ? "txt" : vaydnsRrType.trim().toLowerCase(Locale.US));
        obj.put("vaydns_max_qname_len", Math.max(0, vaydnsMaxQnameLen));
        obj.put("vaydns_max_num_labels", Math.max(0, vaydnsMaxNumLabels));
        obj.put("vaydns_rps", Math.max(0, vaydnsRps));
        obj.put("vaydns_keepalive_ms", Math.max(1000, vaydnsKeepaliveMs));
        obj.put("vaydns_idle_timeout_ms", Math.max(5000, vaydnsIdleTimeoutMs));
        obj.put("vaydns_udp_timeout_ms", Math.max(1000, vaydnsUdpTimeoutMs));

        obj.put("congestion_control", CC_DCUBIC.equalsIgnoreCase(safeTrim(congestionControl)) ? CC_DCUBIC : CC_BBR);
        obj.put("keep_alive_ms", Math.max(0, keepAliveMs));
        obj.put("idle_poll_ms", Math.max(50, idlePollMs));
        obj.put("idle_timeout_ms", Math.max(5000, idleTimeoutMs));
        obj.put("gso_enabled", gsoEnabled);
        obj.put("pinned_cert_pem", safeTrim(pinnedCertPem));

        return obj.toString();
    }

    public JSONObject toStorageJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", id != null && !id.isEmpty() ? id : UUID.randomUUID().toString());
        obj.put("name", name != null ? name : "");
        obj.put("protocol", normalizeProtocol(protocol));
        obj.put("domain", safeTrim(domain));
        obj.put("pubkeyHex", safeTrim(pubkeyHex));

        JSONArray resArr = new JSONArray();
        if (resolvers != null) {
            for (ResolverEntry e : resolvers) {
                if (e != null && e.address != null && !e.address.trim().isEmpty()) {
                    resArr.put(e.toJson());
                }
            }
        }
        obj.put("resolvers", resArr);
        obj.put("socksUsername", socksUsername != null ? socksUsername : "");
        obj.put("socksPassword", socksPassword != null ? socksPassword : "");

        obj.put("transport", normalizeTransport(transport));
        obj.put("dohUrl", dohUrl != null ? dohUrl : "");
        obj.put("dotSni", dotSni != null ? dotSni : "");
        obj.put("resolverMode", MODE_FANOUT.equals(resolverMode) ? MODE_FANOUT : MODE_ROUND_ROBIN);
        obj.put("rrSpreadCount", rrSpreadCount);
        obj.put("authoritative", authoritative);
        obj.put("edns0Size", edns0Size);
        obj.put("maxPayload", maxPayload);
        obj.put("initPollMs", initPollMs);
        obj.put("maxPollMs", maxPollMs);
        obj.put("pollLimit", pollLimit);

        obj.put("noizZeroPad", noizZeroPad);
        obj.put("stealthMode", stealthMode);
        obj.put("pollJitter", pollJitter);
        obj.put("burstMode", burstMode);
        obj.put("coverTraffic", coverTraffic);

        obj.put("vaydnsCompat", vaydnsCompat);
        obj.put("vaydnsClientIdLen", vaydnsClientIdLen);
        obj.put("vaydnsRrType", vaydnsRrType != null ? vaydnsRrType : "txt");
        obj.put("vaydnsMaxQnameLen", vaydnsMaxQnameLen);
        obj.put("vaydnsMaxNumLabels", vaydnsMaxNumLabels);
        obj.put("vaydnsRps", vaydnsRps);
        obj.put("vaydnsKeepaliveMs", vaydnsKeepaliveMs);
        obj.put("vaydnsIdleTimeoutMs", vaydnsIdleTimeoutMs);
        obj.put("vaydnsUdpTimeoutMs", vaydnsUdpTimeoutMs);

        obj.put("congestionControl", congestionControl != null ? congestionControl : CC_BBR);
        obj.put("keepAliveMs", keepAliveMs);
        obj.put("idlePollMs", idlePollMs);
        obj.put("idleTimeoutMs", idleTimeoutMs);
        obj.put("gsoEnabled", gsoEnabled);
        obj.put("pinnedCertPem", pinnedCertPem != null ? pinnedCertPem : "");
        obj.put("useForCalls", useForCalls);
        obj.put("useForBrowser", useForBrowser);
        obj.put("lastPingMs", lastPingMs);
        return obj;
    }

    public static VeyraDnsProfile fromStorageJson(JSONObject obj) {
        VeyraDnsProfile p = new VeyraDnsProfile();
        if (obj == null) {
            return p;
        }
        String storedId = obj.optString("id", "");
        p.id = storedId.isEmpty() ? UUID.randomUUID().toString() : storedId;
        p.name = obj.optString("name", "");
        p.protocol = normalizeProtocol(obj.optString("protocol", PROTOCOL_DNSTT));
        p.domain = obj.optString("domain", "");
        p.pubkeyHex = obj.optString("pubkeyHex", "");

        List<ResolverEntry> resList = new ArrayList<>();
        JSONArray arr = obj.optJSONArray("resolvers");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null) {
                    ResolverEntry e = ResolverEntry.fromJson(item);
                    if (!e.address.isEmpty()) {
                        resList.add(e);
                    }
                } else {
                    String s = arr.optString(i, "").trim();
                    if (!s.isEmpty()) {
                        resList.add(new ResolverEntry(s, false));
                    }
                }
            }
        }
        p.resolvers = resList.isEmpty() ? defaultResolvers() : resList;

        p.socksUsername = obj.optString("socksUsername", "");
        p.socksPassword = obj.optString("socksPassword", "");

        p.transport = normalizeTransport(obj.optString("transport", TRANSPORT_UDP));
        p.dohUrl = obj.optString("dohUrl", "");
        p.dotSni = obj.optString("dotSni", "");
        p.resolverMode = MODE_FANOUT.equals(obj.optString("resolverMode", MODE_ROUND_ROBIN))
                ? MODE_FANOUT : MODE_ROUND_ROBIN;
        p.rrSpreadCount = obj.optInt("rrSpreadCount", 3);
        p.authoritative = obj.optBoolean("authoritative", false);
        p.edns0Size = obj.optInt("edns0Size", 1232);
        p.maxPayload = obj.optInt("maxPayload", 0);
        p.initPollMs = obj.optInt("initPollMs", 50);
        p.maxPollMs = obj.optInt("maxPollMs", 2000);
        p.pollLimit = obj.optInt("pollLimit", 8);

        p.noizZeroPad = obj.optBoolean("noizZeroPad", true);
        p.stealthMode = obj.optBoolean("stealthMode", true);
        p.pollJitter = obj.optBoolean("pollJitter", true);
        p.burstMode = obj.optBoolean("burstMode", true);
        p.coverTraffic = obj.optBoolean("coverTraffic", false);

        p.vaydnsCompat = obj.optBoolean("vaydnsCompat", false);
        p.vaydnsClientIdLen = obj.optInt("vaydnsClientIdLen", 2);
        p.vaydnsRrType = obj.optString("vaydnsRrType", "txt");
        p.vaydnsMaxQnameLen = obj.optInt("vaydnsMaxQnameLen", 101);
        p.vaydnsMaxNumLabels = obj.optInt("vaydnsMaxNumLabels", 0);
        p.vaydnsRps = obj.optInt("vaydnsRps", 0);
        p.vaydnsKeepaliveMs = obj.optInt("vaydnsKeepaliveMs", 5000);
        p.vaydnsIdleTimeoutMs = obj.optInt("vaydnsIdleTimeoutMs", 45000);
        p.vaydnsUdpTimeoutMs = obj.optInt("vaydnsUdpTimeoutMs", 10000);

        p.congestionControl = obj.optString("congestionControl", CC_BBR);
        p.keepAliveMs = obj.optInt("keepAliveMs", 5000);
        p.idlePollMs = obj.optInt("idlePollMs", 1000);
        p.idleTimeoutMs = obj.optInt("idleTimeoutMs", 60000);
        p.gsoEnabled = obj.optBoolean("gsoEnabled", false);
        p.pinnedCertPem = obj.optString("pinnedCertPem", "");
        p.useForCalls = obj.optBoolean("useForCalls", true);
        p.useForBrowser = obj.optBoolean("useForBrowser", false);
        p.lastPingMs = obj.optInt("lastPingMs", 0);
        return p;
    }

    public static String normalizeProtocol(String raw) {
        if (raw == null) return PROTOCOL_DNSTT;
        String s = raw.trim().toLowerCase(Locale.US);
        if (PROTOCOL_NOIZDNS.equals(s)) return PROTOCOL_NOIZDNS;
        if (PROTOCOL_VAYDNS.equals(s)) return PROTOCOL_VAYDNS;
        if (PROTOCOL_SLIPSTREAM.equals(s)) return PROTOCOL_SLIPSTREAM;
        return PROTOCOL_DNSTT;
    }

    public static String normalizeTransport(String raw) {
        if (raw == null) return TRANSPORT_UDP;
        String s = raw.trim().toLowerCase(Locale.US);
        if (TRANSPORT_TCP.equals(s)) return TRANSPORT_TCP;
        if (TRANSPORT_DOT.equals(s)) return TRANSPORT_DOT;
        if (TRANSPORT_DOH.equals(s)) return TRANSPORT_DOH;
        return TRANSPORT_UDP;
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }
}
