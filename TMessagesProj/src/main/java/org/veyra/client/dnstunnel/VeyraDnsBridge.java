package org.veyra.client.dnstunnel;

import androidx.annotation.Keep;

import org.json.JSONObject;
import org.telegram.messenger.FileLog;

/**
 * JNI bridge to `libveyra_dnstunnel.so`.
 * Annotated with {@link Keep} so R8 preserves class and native method names.
 */
@Keep
public final class VeyraDnsBridge {

    private static volatile boolean loaded;
    private static volatile boolean loadAttempted;
    private static volatile String loadError = "";

    public static final class Stats {
        public String state = "stopped";
        public int localPort;
        public long txBytes;
        public long rxBytes;
        public long queriesSent;
        public long responsesRecv;
        public int activeStreams;
        public int lastRttMs;
        public int effectiveMtu;
        public String lastError = "";

        public boolean isConnected() {
            return "connected".equals(state);
        }

        public boolean isActiveState() {
            return "starting".equals(state)
                    || "connecting".equals(state)
                    || "connected".equals(state)
                    || "reconnecting".equals(state);
        }

        public static Stats fromJson(String json) {
            Stats s = new Stats();
            if (json == null || json.isEmpty()) {
                return s;
            }
            try {
                JSONObject o = new JSONObject(json);
                s.state = o.optString("state", "stopped");
                s.localPort = o.optInt("local_port", 0);
                s.txBytes = o.optLong("tx_bytes", 0L);
                s.rxBytes = o.optLong("rx_bytes", 0L);
                s.queriesSent = o.optLong("queries_sent", 0L);
                s.responsesRecv = o.optLong("responses_recv", 0L);
                s.activeStreams = o.optInt("active_streams", 0);
                s.lastRttMs = o.optInt("last_rtt_ms", 0);
                s.effectiveMtu = o.optInt("effective_mtu", 0);
                s.lastError = o.optString("last_error", "");
            } catch (Throwable ignore) {
            }
            return s;
        }
    }

    public static final class ProbeResult {
        public String resolver = "";
        public boolean reachable;
        public boolean supportsEdns0;
        public boolean supportsTxt;
        public int rttMs;
        public int maxQnameLen;
        public int probesSent = 1;
        public int successCount;
        public String error = "";

        public int successRatePercent() {
            if (probesSent <= 0) {
                return reachable ? 100 : 0;
            }
            return Math.max(0, Math.min(100, (successCount * 100) / probesSent));
        }

        public static ProbeResult fromJson(String fallbackResolver, String json) {
            ProbeResult r = new ProbeResult();
            r.resolver = fallbackResolver != null ? fallbackResolver : "";
            if (json == null || json.isEmpty()) {
                r.error = "Empty probe response";
                return r;
            }
            try {
                JSONObject o = new JSONObject(json);
                r.resolver = o.optString("resolver", r.resolver);
                r.reachable = o.optBoolean("reachable", false);
                r.supportsEdns0 = o.optBoolean("supports_edns0", false);
                r.supportsTxt = o.optBoolean("supports_txt", false);
                r.rttMs = o.optInt("rtt_ms", 0);
                r.maxQnameLen = o.optInt("max_qname_len", 0);
                r.probesSent = o.optInt("probes_sent", r.reachable ? 1 : 0);
                r.successCount = o.optInt("success_count", r.reachable ? r.probesSent : 0);
                r.error = o.optString("error", "");
            } catch (Throwable t) {
                r.error = t.getMessage() != null ? t.getMessage() : "Parse error";
            }
            return r;
        }
    }

    private VeyraDnsBridge() {
    }

    public static synchronized boolean ensureLoaded() {
        if (loadAttempted) {
            return loaded;
        }
        loadAttempted = true;
        try {
            System.loadLibrary("veyra_dnstunnel");
            loaded = true;
            loadError = "";
        } catch (Throwable t) {
            loaded = false;
            loadError = t.getMessage() != null ? t.getMessage() : "Native library libveyra_dnstunnel.so unavailable";
            FileLog.e("VeyraDnsBridge: failed to load libveyra_dnstunnel.so", t);
        }
        return loaded;
    }

    public static boolean isAvailable() {
        return ensureLoaded();
    }

    public static String getLoadError() {
        return loadError;
    }

    public static int start(String configJson) {
        if (!ensureLoaded()) {
            return -100;
        }
        try {
            return nativeStart(configJson);
        } catch (Throwable t) {
            FileLog.e("VeyraDnsBridge: nativeStart threw", t);
            return -101;
        }
    }

    public static void stop() {
        if (!loaded) {
            return;
        }
        try {
            nativeStop();
        } catch (Throwable t) {
            FileLog.e("VeyraDnsBridge: nativeStop threw", t);
        }
    }

    public static boolean isRunning() {
        if (!loaded) {
            return false;
        }
        try {
            return nativeIsRunning();
        } catch (Throwable t) {
            return false;
        }
    }

    public static Stats getStats() {
        if (!loaded) {
            Stats s = new Stats();
            if (!loadError.isEmpty()) {
                s.lastError = loadError;
            }
            return s;
        }
        try {
            return Stats.fromJson(nativeGetStatsJson());
        } catch (Throwable t) {
            Stats s = new Stats();
            s.state = "error";
            s.lastError = t.getMessage() != null ? t.getMessage() : "JNI error";
            return s;
        }
    }

    public static String getLastError() {
        if (!loaded) {
            return loadError;
        }
        try {
            String e = nativeGetLastError();
            return e != null ? e : "";
        } catch (Throwable t) {
            return loadError;
        }
    }

    public static void setBackground(boolean background) {
        if (!loaded) {
            return;
        }
        try {
            nativeSetBackground(background);
        } catch (Throwable ignore) {
        }
    }

    public static void rebindNetwork() {
        if (!loaded) {
            return;
        }
        try {
            nativeRebindNetwork();
        } catch (Throwable ignore) {
        }
    }

    public static ProbeResult probeResolver(String resolver, String domain, int timeoutMs) {
        if (!ensureLoaded()) {
            ProbeResult r = new ProbeResult();
            r.resolver = resolver != null ? resolver : "";
            r.error = loadError.isEmpty() ? "Native library unavailable" : loadError;
            return r;
        }
        try {
            String json = nativeProbeResolver(
                    resolver != null ? resolver : "",
                    domain != null ? domain : "",
                    Math.max(300, timeoutMs)
            );
            return ProbeResult.fromJson(resolver, json);
        } catch (Throwable t) {
            ProbeResult r = new ProbeResult();
            r.resolver = resolver != null ? resolver : "";
            r.error = t.getMessage() != null ? t.getMessage() : "Probe failed";
            return r;
        }
    }

    private static native int nativeStart(String configJson);
    private static native void nativeStop();
    private static native boolean nativeIsRunning();
    private static native String nativeGetStatsJson();
    private static native String nativeGetLastError();
    private static native void nativeSetBackground(boolean background);
    private static native void nativeRebindNetwork();
    private static native String nativeProbeResolver(String resolver, String domain, int timeoutMs);
}
