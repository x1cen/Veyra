package org.veyra.client.dnstunnel;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.text.Spannable;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.URLSpan;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.Components.URLSpanNoUnderline;
import org.telegram.ui.LaunchActivity;
import org.telegram.utils.proxy.ProxySettings;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bridges Veyra's native DNS Tunnel profiles (DNSTT, Slipstream, NoizDNS, VayDNS)
 * with Telegram's native {@link ProxySettings} so DNS tunnels live directly inside
 * Telegram's Proxy Settings and Add Proxy screens.
 *
 * Mapping onto {@link ProxySettings}:
 * - type: {@code DNSTT}, {@code SLIPSTREAM}, {@code NOIZDNS}, or {@code VAYDNS}
 * - address: normalized tunnel domain (e.g. {@code t.example.com})
 * - port: {@code 0} (local loopback port is managed dynamically by {@link VeyraDnsTunnelManager})
 * - user / password: optional SOCKS5 credentials
 * - secret: deterministic compact JSON carrying public key, resolvers, and non-default options
 */
public final class VeyraDnsProxy {

    public static final ProxySettings.Type[] ALL_DNS_TYPES = {
            ProxySettings.Type.DNSTT,
            ProxySettings.Type.SLIPSTREAM,
            ProxySettings.Type.NOIZDNS,
            ProxySettings.Type.VAYDNS
    };

    private VeyraDnsProxy() {
    }

    public static boolean isDnsType(ProxySettings.Type type) {
        return type == ProxySettings.Type.DNSTT
                || type == ProxySettings.Type.SLIPSTREAM
                || type == ProxySettings.Type.NOIZDNS
                || type == ProxySettings.Type.VAYDNS;
    }

    public static String protocolForType(ProxySettings.Type type) {
        if (type == ProxySettings.Type.SLIPSTREAM) {
            return VeyraDnsProfile.PROTOCOL_SLIPSTREAM;
        }
        if (type == ProxySettings.Type.NOIZDNS) {
            return VeyraDnsProfile.PROTOCOL_NOIZDNS;
        }
        if (type == ProxySettings.Type.VAYDNS) {
            return VeyraDnsProfile.PROTOCOL_VAYDNS;
        }
        return VeyraDnsProfile.PROTOCOL_DNSTT;
    }

    public static ProxySettings.Type typeForProtocol(String protocol) {
        String p = VeyraDnsProfile.normalizeProtocol(protocol);
        if (VeyraDnsProfile.PROTOCOL_SLIPSTREAM.equals(p)) {
            return ProxySettings.Type.SLIPSTREAM;
        }
        if (VeyraDnsProfile.PROTOCOL_NOIZDNS.equals(p)) {
            return ProxySettings.Type.NOIZDNS;
        }
        if (VeyraDnsProfile.PROTOCOL_VAYDNS.equals(p)) {
            return ProxySettings.Type.VAYDNS;
        }
        return ProxySettings.Type.DNSTT;
    }

    public static boolean requiresPubkey(ProxySettings.Type type) {
        return type == ProxySettings.Type.DNSTT
                || type == ProxySettings.Type.NOIZDNS
                || type == ProxySettings.Type.VAYDNS;
    }

    /** Label shown in ProxySettingsActivity's protocol radio list (matches "SOCKS5 Proxy", "MTProto Proxy", "WEB Proxy"). */
    public static String radioLabel(ProxySettings.Type type) {
        if (type == ProxySettings.Type.SLIPSTREAM) {
            return "Slipstream Proxy";
        }
        if (type == ProxySettings.Type.NOIZDNS) {
            return "NoizDNS Proxy";
        }
        if (type == ProxySettings.Type.VAYDNS) {
            return "VayDNS Proxy";
        }
        return "DNSTT Proxy";
    }

    /** Short protocol tag shown in ProxyListActivity (matches "example.com (WEB)"). */
    public static String shortTag(ProxySettings.Type type) {
        if (type == ProxySettings.Type.SLIPSTREAM) {
            return "Slipstream";
        }
        if (type == ProxySettings.Type.NOIZDNS) {
            return "NoizDNS";
        }
        if (type == ProxySettings.Type.VAYDNS) {
            return "VayDNS";
        }
        return "DNSTT";
    }

    public static String formatListTitle(ProxySettings settings) {
        if (settings == null) {
            return "";
        }
        String addr = settings.getAddress().trim();
        if (addr.isEmpty()) {
            return shortTag(settings.getType());
        }
        return addr + " (" + shortTag(settings.getType()) + ")";
    }

    /** Concise Telegram-style footer description for ProxySettingsActivity. */
    public static String infoText(ProxySettings.Type type, boolean isDoh) {
        if (type == ProxySettings.Type.SLIPSTREAM) {
            return "Slipstream proxy tunnels Telegram traffic over QUIC and DNS. Enter a short tunnel domain (up to 33 characters) and comma-separated DNS resolvers (e.g. 8.8.8.8:53). Username and password are optional.";
        }
        String resolverHint = isDoh
                ? "DoH URL (e.g. https://dns.google/dns-query)"
                : "comma-separated DNS resolvers (e.g. 8.8.8.8:53)";
        if (type == ProxySettings.Type.NOIZDNS) {
            return "NoizDNS proxy uses anti-DPI DNS tunneling with variable labels and poll jitter. Enter your tunnel domain, 64-character hex public key, and " + resolverHint + ". Username and password are optional.";
        }
        if (type == ProxySettings.Type.VAYDNS) {
            return "VayDNS proxy uses compact-header multi-record DNS tunneling. Enter your tunnel domain, 64-character hex public key, and " + resolverHint + ". Username and password are optional.";
        }
        return "DNSTT proxy tunnels Telegram traffic over DNS. Enter your tunnel domain, 64-character hex public key, and " + resolverHint + ". Username and password are optional.";
    }

    public static String normalizeDomain(String raw) {
        if (raw == null) {
            return "";
        }
        String dom = raw.trim();
        while (dom.endsWith(".")) {
            dom = dom.substring(0, dom.length() - 1);
        }
        return dom;
    }

    public static ProxySettings fromProfile(VeyraDnsProfile profile) {
        if (profile == null) {
            return ProxySettings.EMPTY;
        }
        ProxySettings.Type type = typeForProtocol(profile.protocol);
        return ProxySettings.builder()
                .setType(type)
                .setAddress(normalizeDomain(profile.domain))
                .setPort(0)
                .setUser(profile.socksUsername != null ? profile.socksUsername.trim() : "")
                .setPassword(profile.socksPassword != null ? profile.socksPassword : "")
                .setSecret(encodeConfigSecret(profile, type))
                .build();
    }

    public static VeyraDnsProfile toProfile(ProxySettings settings) {
        VeyraDnsProfile p = new VeyraDnsProfile();
        if (settings == null || !isDnsType(settings.getType())) {
            return p;
        }
        ProxySettings.Type type = settings.getType();
        p.protocol = protocolForType(type);
        p.domain = normalizeDomain(settings.getAddress());
        p.socksUsername = settings.getUser() != null ? settings.getUser() : "";
        p.socksPassword = settings.getPassword() != null ? settings.getPassword() : "";

        String secret = settings.getSecret();
        if (secret != null && !secret.trim().isEmpty()) {
            String trimmed = secret.trim();
            if (trimmed.startsWith("{")) {
                decodeConfigSecret(p, type, trimmed);
            } else if (requiresPubkey(type)) {
                p.pubkeyHex = trimmed;
            }
        }
        if (type == ProxySettings.Type.SLIPSTREAM) {
            p.transport = VeyraDnsProfile.TRANSPORT_UDP;
            p.pubkeyHex = "";
        }
        return p;
    }

    public static boolean isValid(ProxySettings settings) {
        if (settings == null || !isDnsType(settings.getType())) {
            return false;
        }
        if (TextUtils.isEmpty(settings.getAddress())) {
            return false;
        }
        return toProfile(settings).validate() == null;
    }

    public static String toShareLink(ProxySettings settings) {
        if (settings == null || !isDnsType(settings.getType())) {
            return "";
        }
        return VeyraSlipnetImporter.exportSlipnetUri(toProfile(settings));
    }

    public static ProxySettings fromUri(Uri uri) {
        if (uri == null) {
            return null;
        }
        return fromRawLink(uri.toString());
    }

    private static final Pattern VEYRANET_LINK_PATTERN =
            Pattern.compile("(?i)veyranet://[A-Za-z0-9+/=_\\-]+");

    public static boolean isProxyLink(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        String trimmed = url.trim().toLowerCase(Locale.US);
        return trimmed.startsWith("veyranet://")
                || trimmed.startsWith("slipnet://")
                || trimmed.startsWith("dnst://");
    }

    /**
     * Turns plain-text {@code veyranet://...} proxy links inside Telegram messages and captions
     * into clickable {@link URLSpanNoUnderline} spans without overriding existing URL spans.
     */
    public static boolean addClickableLinks(CharSequence text) {
        if (!(text instanceof Spannable) || text.length() < 12) {
            return false;
        }
        String str = text.toString();
        if (!str.toLowerCase(Locale.US).contains("veyranet://")) {
            return false;
        }
        Spannable spannable = (Spannable) text;
        Matcher matcher = VEYRANET_LINK_PATTERN.matcher(str);
        boolean added = false;
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            URLSpan[] existing = spannable.getSpans(start, end, URLSpan.class);
            if (existing != null && existing.length > 0) {
                continue;
            }
            String url = str.substring(start, end);
            spannable.setSpan(new URLSpanNoUnderline(url), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            added = true;
        }
        return added;
    }

    /**
     * Opens Telegram's native Connect Proxy sheet directly when a {@code veyranet://},
     * {@code slipnet://}, or {@code dnst://} link is tapped anywhere in the app.
     */
    public static boolean handleProxyUrl(Context context, Uri uri) {
        if (uri == null || !isProxyLink(uri.toString())) {
            return false;
        }
        ProxySettings settings = fromUri(uri);
        if (settings == null || !settings.isValid()) {
            return false;
        }
        Activity activity = context != null ? AndroidUtilities.findActivity(context) : null;
        if (activity == null) {
            activity = LaunchActivity.instance;
        }
        if (activity == null) {
            return false;
        }
        final Activity targetActivity = activity;
        AndroidUtilities.runOnUIThread(() -> AndroidUtilities.showProxyAlert(targetActivity, settings));
        return true;
    }

    public static ProxySettings fromRawLink(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String lower = raw.toLowerCase(Locale.US);
        if (!lower.contains("veyranet://") && !lower.contains("slipnet://") && !lower.contains("dnst://")) {
            return null;
        }
        VeyraSlipnetImporter.ImportResult res = VeyraSlipnetImporter.parseUri(raw);
        if (!res.isSuccess() || res.profile == null) {
            return null;
        }
        ProxySettings settings = fromProfile(res.profile);
        return settings.isValid() ? settings : null;
    }

    /** Returns any non-fatal import note (e.g. stripped SSH chaining) for a clipboard DNS tunnel link. */
    public static String getImportWarning(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String lower = raw.toLowerCase(Locale.US);
        if (!lower.contains("veyranet://") && !lower.contains("slipnet://") && !lower.contains("dnst://")) {
            return null;
        }
        VeyraSlipnetImporter.ImportResult res = VeyraSlipnetImporter.parseUri(raw);
        return (res.isSuccess() && res.warning != null && !res.warning.isEmpty()) ? res.warning : null;
    }

    /**
     * Compact, deterministic JSON stored inside {@link ProxySettings#getSecret()}.
     * Emits only non-default advanced fields so serialized proxy entries stay tiny and
     * identical configurations produce identical strings for deduplication.
     */
    private static String encodeConfigSecret(VeyraDnsProfile p, ProxySettings.Type type) {
        VeyraDnsProfile def = new VeyraDnsProfile();
        boolean isSlipstream = type == ProxySettings.Type.SLIPSTREAM;
        boolean isNoiz = type == ProxySettings.Type.NOIZDNS;
        boolean isVay = type == ProxySettings.Type.VAYDNS;
        String effTransport = isSlipstream
                ? VeyraDnsProfile.TRANSPORT_UDP
                : VeyraDnsProfile.normalizeTransport(p.transport);

        try {
            JSONObject o = new JSONObject();
            if (!isSlipstream) {
                String pk = p.pubkeyHex != null ? p.pubkeyHex.trim().toLowerCase(Locale.US) : "";
                if (!pk.isEmpty()) {
                    o.put("k", pk);
                }
            }

            JSONArray resArr = new JSONArray();
            if (p.resolvers != null) {
                for (VeyraDnsProfile.ResolverEntry e : p.resolvers) {
                    if (e != null && e.address != null && !e.address.trim().isEmpty()) {
                        String addr = e.address.trim();
                        if (e.authoritative != p.authoritative) {
                            JSONObject item = new JSONObject();
                            item.put("a", addr);
                            item.put("au", e.authoritative);
                            resArr.put(item);
                        } else {
                            resArr.put(addr);
                        }
                    }
                }
            }
            o.put("r", resArr);

            String name = p.name != null ? p.name.trim() : "";
            String dom = normalizeDomain(p.domain);
            if (!name.isEmpty() && !name.equalsIgnoreCase(dom)) {
                o.put("n", name);
            }

            if (!isSlipstream) {
                if (!def.transport.equals(effTransport)) {
                    o.put("tr", effTransport);
                }
                String doh = p.dohUrl != null ? p.dohUrl.trim() : "";
                if (!doh.isEmpty()) {
                    o.put("doh", doh);
                }
                String sni = p.dotSni != null ? p.dotSni.trim() : "";
                if (!sni.isEmpty()) {
                    o.put("sni", sni);
                }
                String mode = VeyraDnsProfile.MODE_FANOUT.equals(p.resolverMode)
                        ? VeyraDnsProfile.MODE_FANOUT
                        : VeyraDnsProfile.MODE_ROUND_ROBIN;
                if (!def.resolverMode.equals(mode)) {
                    o.put("rm", mode);
                }
                if (p.rrSpreadCount != def.rrSpreadCount) {
                    o.put("rr", p.rrSpreadCount);
                }
                if (p.authoritative != def.authoritative) {
                    o.put("au", p.authoritative);
                }
                if (p.edns0Size != def.edns0Size) {
                    o.put("ed", p.edns0Size);
                }
                if (p.maxPayload != def.maxPayload) {
                    o.put("mp", p.maxPayload);
                }
                if (p.initPollMs != def.initPollMs) {
                    o.put("ip", p.initPollMs);
                }
                if (p.maxPollMs != def.maxPollMs) {
                    o.put("xp", p.maxPollMs);
                }
                if (p.pollLimit != def.pollLimit) {
                    o.put("pl", p.pollLimit);
                }
            }

            if (isNoiz) {
                if (p.noizZeroPad != def.noizZeroPad) o.put("nz", p.noizZeroPad);
                if (p.stealthMode != def.stealthMode) o.put("st", p.stealthMode);
                if (p.pollJitter != def.pollJitter) o.put("pj", p.pollJitter);
                if (p.burstMode != def.burstMode) o.put("bm", p.burstMode);
                if (p.coverTraffic != def.coverTraffic) o.put("ct", p.coverTraffic);
            }

            if (isVay) {
                if (p.vaydnsCompat != def.vaydnsCompat) o.put("vc", p.vaydnsCompat);
                if (p.vaydnsClientIdLen != def.vaydnsClientIdLen) o.put("vi", p.vaydnsClientIdLen);
                String rr = p.vaydnsRrType != null ? p.vaydnsRrType.trim().toLowerCase(Locale.US) : "txt";
                if (!def.vaydnsRrType.equals(rr)) o.put("vr", rr);
                if (p.vaydnsMaxQnameLen != def.vaydnsMaxQnameLen) o.put("vq", p.vaydnsMaxQnameLen);
                if (p.vaydnsMaxNumLabels != def.vaydnsMaxNumLabels) o.put("vl", p.vaydnsMaxNumLabels);
                if (p.vaydnsRps != def.vaydnsRps) o.put("vp", p.vaydnsRps);
                if (p.vaydnsKeepaliveMs != def.vaydnsKeepaliveMs) o.put("vk", p.vaydnsKeepaliveMs);
                if (p.vaydnsIdleTimeoutMs != def.vaydnsIdleTimeoutMs) o.put("vt", p.vaydnsIdleTimeoutMs);
                if (p.vaydnsUdpTimeoutMs != def.vaydnsUdpTimeoutMs) o.put("vu", p.vaydnsUdpTimeoutMs);
            }

            if (isSlipstream) {
                String cc = VeyraDnsProfile.CC_DCUBIC.equalsIgnoreCase(p.congestionControl)
                        ? VeyraDnsProfile.CC_DCUBIC
                        : VeyraDnsProfile.CC_BBR;
                if (!def.congestionControl.equals(cc)) o.put("cc", cc);
                if (p.authoritative != def.authoritative) o.put("au", p.authoritative);
                if (p.keepAliveMs != def.keepAliveMs) o.put("ka", p.keepAliveMs);
                if (p.idlePollMs != def.idlePollMs) o.put("si", p.idlePollMs);
                if (p.idleTimeoutMs != def.idleTimeoutMs) o.put("so", p.idleTimeoutMs);
                if (p.gsoEnabled != def.gsoEnabled) o.put("gs", p.gsoEnabled);
                String cert = p.pinnedCertPem != null ? p.pinnedCertPem.trim() : "";
                if (!cert.isEmpty()) o.put("pc", cert);
            }

            return o.toString();
        } catch (JSONException ignore) {
            return "{}";
        }
    }

    private static void decodeConfigSecret(VeyraDnsProfile p, ProxySettings.Type type, String json) {
        try {
            JSONObject o = new JSONObject(json);
            p.pubkeyHex = o.optString("k", "");
            p.name = o.optString("n", "");
            p.authoritative = o.optBoolean("au", p.authoritative);

            if (o.has("r")) {
                JSONArray arr = o.optJSONArray("r");
                List<VeyraDnsProfile.ResolverEntry> list = new ArrayList<>();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item != null) {
                            String a = item.optString("a", "").trim();
                            if (!a.isEmpty()) {
                                list.add(new VeyraDnsProfile.ResolverEntry(a, item.optBoolean("au", p.authoritative)));
                            }
                        } else {
                            String s = arr.optString(i, "").trim();
                            if (!s.isEmpty()) {
                                list.add(new VeyraDnsProfile.ResolverEntry(s, p.authoritative));
                            }
                        }
                    }
                }
                p.resolvers = list;
            }

            if (type != ProxySettings.Type.SLIPSTREAM) {
                p.transport = VeyraDnsProfile.normalizeTransport(o.optString("tr", p.transport));
                p.dohUrl = o.optString("doh", p.dohUrl);
                p.dotSni = o.optString("sni", p.dotSni);
                p.resolverMode = VeyraDnsProfile.MODE_FANOUT.equals(o.optString("rm", p.resolverMode))
                        ? VeyraDnsProfile.MODE_FANOUT
                        : VeyraDnsProfile.MODE_ROUND_ROBIN;
                p.rrSpreadCount = o.optInt("rr", p.rrSpreadCount);
                p.edns0Size = o.optInt("ed", p.edns0Size);
                p.maxPayload = o.optInt("mp", p.maxPayload);
                p.initPollMs = o.optInt("ip", p.initPollMs);
                p.maxPollMs = o.optInt("xp", p.maxPollMs);
                p.pollLimit = o.optInt("pl", p.pollLimit);
            }

            if (type == ProxySettings.Type.NOIZDNS) {
                p.noizZeroPad = o.optBoolean("nz", p.noizZeroPad);
                p.stealthMode = o.optBoolean("st", p.stealthMode);
                p.pollJitter = o.optBoolean("pj", p.pollJitter);
                p.burstMode = o.optBoolean("bm", p.burstMode);
                p.coverTraffic = o.optBoolean("ct", p.coverTraffic);
            }

            if (type == ProxySettings.Type.VAYDNS) {
                p.vaydnsCompat = o.optBoolean("vc", p.vaydnsCompat);
                p.vaydnsClientIdLen = o.optInt("vi", p.vaydnsClientIdLen);
                p.vaydnsRrType = o.optString("vr", p.vaydnsRrType);
                p.vaydnsMaxQnameLen = o.optInt("vq", p.vaydnsMaxQnameLen);
                p.vaydnsMaxNumLabels = o.optInt("vl", p.vaydnsMaxNumLabels);
                p.vaydnsRps = o.optInt("vp", p.vaydnsRps);
                p.vaydnsKeepaliveMs = o.optInt("vk", p.vaydnsKeepaliveMs);
                p.vaydnsIdleTimeoutMs = o.optInt("vt", p.vaydnsIdleTimeoutMs);
                p.vaydnsUdpTimeoutMs = o.optInt("vu", p.vaydnsUdpTimeoutMs);
            }

            if (type == ProxySettings.Type.SLIPSTREAM) {
                p.congestionControl = o.optString("cc", p.congestionControl);
                p.keepAliveMs = o.optInt("ka", p.keepAliveMs);
                p.idlePollMs = o.optInt("si", p.idlePollMs);
                p.idleTimeoutMs = o.optInt("so", p.idleTimeoutMs);
                p.gsoEnabled = o.optBoolean("gs", p.gsoEnabled);
                p.pinnedCertPem = o.optString("pc", p.pinnedCertPem);
            }
        } catch (Throwable ignore) {
        }
    }
}
