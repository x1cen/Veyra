package org.veyra.client.dnstunnel;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestTimeDelegate;
import org.telegram.ui.Components.ForegroundDetector;
import org.telegram.utils.proxy.ProxySettings;
import org.veyra.client.VeyraLightMode;
import org.veyra.client.VeyraProxyRouting;

import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runtime lifecycle manager for Veyra's native in-app DNS Tunnel proxy types
 * (DNSTT, Slipstream, NoizDNS, VayDNS) directly integrated into Telegram's proxy system.
 *
 * Coordinates native loopback engine start/stop (port 10800..10850), {@link ForegroundDetector}
 * background throttling, network-switch socket rebinding, Auto Light Mode, and proxy health checks.
 */
public final class VeyraDnsTunnelManager {

    private static final String PREFS_NAME = "veyra_dns_tunnel";
    private static final String KEY_AUTO_LIGHT = "auto_light_mode";
    private static final String KEY_LEGACY_MIGRATED = "legacy_migrated_to_proxy_list";
    private static final String KEY_LEGACY_PROFILES = "profiles_json";
    private static final String KEY_LEGACY_ACTIVE_ID = "active_profile_id";
    private static final String KEY_LEGACY_ENABLED = "enabled";
    private static final int PREFERRED_LOCAL_PORT = 10800;
    private static final long REBIND_DEBOUNCE_MS = 1_500L;
    private static final long FOREGROUND_REBIND_IDLE_MS = 25_000L;

    private static final VeyraDnsTunnelManager INSTANCE = new VeyraDnsTunnelManager();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "veyra-dns-mgr");
        t.setDaemon(true);
        return t;
    });

    private boolean prefsLoaded;
    private boolean lifecycleHooked;
    private volatile boolean legacyMigrationChecked;
    private volatile boolean autoLightMode = true;
    private volatile boolean enabled;
    private volatile ProxySettings activeSettings;
    private volatile int activeLocalPort;
    private volatile String lastError = "";
    private long startGeneration;
    private volatile int lastNetworkType = -1;
    private volatile boolean lastOnline = true;
    private volatile String lastNetworkFingerprint = "";
    private long lastRebindAtMs;
    private long backgroundedAtMs;

    private VeyraDnsTunnelManager() {
    }

    public static VeyraDnsTunnelManager getInstance() {
        INSTANCE.ensureLoaded();
        return INSTANCE;
    }

    private synchronized void ensureLoaded() {
        if (prefsLoaded) {
            return;
        }
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return;
        }
        prefsLoaded = true;
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        autoLightMode = prefs.getBoolean(KEY_AUTO_LIGHT, true);
        ensureLifecycleHook();
    }

    private void ensureLifecycleHook() {
        if (lifecycleHooked) {
            return;
        }
        ForegroundDetector fd = ForegroundDetector.getInstance();
        if (fd == null) {
            return;
        }
        lifecycleHooked = true;
        fd.addListener(new ForegroundDetector.Listener() {
            @Override
            public void onBecameForeground() {
                final long bgDuration;
                synchronized (VeyraDnsTunnelManager.this) {
                    bgDuration = backgroundedAtMs > 0
                            ? Math.max(0L, SystemClock.elapsedRealtime() - backgroundedAtMs)
                            : 0L;
                    backgroundedAtMs = 0L;
                }
                executor.execute(() -> {
                    VeyraDnsBridge.setBackground(false);
                    if (enabled && VeyraDnsBridge.isRunning()) {
                        VeyraDnsBridge.Stats st = VeyraDnsBridge.getStats();
                        boolean needRebind = !st.isConnected() || bgDuration >= FOREGROUND_REBIND_IDLE_MS;
                        if (needRebind && tryClaimRebindSlot()) {
                            FileLog.d("VeyraDnsTunnel: foreground resume (bgMs=" + bgDuration
                                    + ", state=" + st.state + ", q=" + st.queriesSent
                                    + ", r=" + st.responsesRecv + ", rtt=" + st.lastRttMs
                                    + ", err=" + st.lastError + "), rebinding sockets");
                            VeyraDnsBridge.rebindNetwork();
                        }
                    }
                });
            }

            @Override
            public void onBecameBackground() {
                synchronized (VeyraDnsTunnelManager.this) {
                    backgroundedAtMs = SystemClock.elapsedRealtime();
                }
                executor.execute(() -> VeyraDnsBridge.setBackground(true));
            }
        });
    }

    public boolean isAutoLightMode() {
        ensureLoaded();
        return autoLightMode;
    }

    public void setAutoLightMode(boolean value) {
        ensureLoaded();
        if (autoLightMode == value) {
            return;
        }
        autoLightMode = value;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_LIGHT, value)
                    .apply();
        }
        VeyraLightMode.onSettingsChanged();
    }

    public static boolean isActive() {
        try {
            return INSTANCE.enabled && INSTANCE.activeLocalPort > 0 && VeyraDnsBridge.isRunning();
        } catch (Throwable ignore) {
            return false;
        }
    }

    public static ProxySettings getActiveSettings() {
        return INSTANCE.activeSettings;
    }

    public static int getActiveLocalPort() {
        return INSTANCE.activeLocalPort;
    }

    public static String getStartupErrorFor(ProxySettings settings) {
        if (settings == null || !VeyraDnsProxy.isDnsType(settings.getType())) {
            return "";
        }
        if (INSTANCE.activeLocalPort == 0 && Objects.equals(settings, INSTANCE.activeSettings)) {
            return INSTANCE.lastError != null ? INSTANCE.lastError : "";
        }
        return "";
    }

    public static boolean shouldApplyAutoLightMode() {
        return INSTANCE.autoLightMode && INSTANCE.enabled && INSTANCE.activeLocalPort > 0;
    }

    /**
     * Starts or reuses the native DNS tunnel for the given {@link ProxySettings}.
     * Returns the bound local loopback port immediately if this exact config is already running;
     * otherwise kicks off startup on a background thread and returns {@code 0} so tgnet can hold
     * on closed loopback port 9 until the real loopback port is applied to all accounts.
     */
    public static int startForProxy(ProxySettings settings) {
        return INSTANCE.startInternal(settings);
    }

    private int startInternal(final ProxySettings settings) {
        ensureLoaded();
        ensureLifecycleHook();
        if (settings == null || !VeyraDnsProxy.isDnsType(settings.getType()) || !settings.isValid()) {
            stopInternal();
            return 0;
        }

        final long gen;
        synchronized (this) {
            if (enabled && settings.equals(activeSettings)) {
                if (activeLocalPort > 0 && VeyraDnsBridge.isRunning()) {
                    return activeLocalPort;
                }
                if (activeLocalPort == 0) {
                    // Startup for these exact settings is already in flight (e.g. multi-account init).
                    return 0;
                }
            }
            gen = ++startGeneration;
            activeSettings = settings;
            enabled = true;
            activeLocalPort = 0;
            lastError = "";
        }

        final VeyraDnsProfile profile = VeyraDnsProxy.toProfile(settings);
        executor.execute(() -> {
            synchronized (VeyraDnsTunnelManager.this) {
                if (gen != startGeneration) {
                    return;
                }
            }
            try {
                String validationErr = profile.validate();
                if (validationErr != null) {
                    failStartup(gen, validationErr);
                    return;
                }
                String json = profile.toNativeConfigJson(PREFERRED_LOCAL_PORT);
                int resolverCount = profile.resolvers != null ? profile.resolvers.size() : 0;
                FileLog.d("VeyraDnsTunnel: starting proto=" + profile.protocol
                        + " transport=" + profile.transport
                        + " mode=" + profile.resolverMode
                        + " resolvers=" + resolverCount
                        + " domain=" + profile.domain);
                int port = VeyraDnsBridge.start(json);

                synchronized (VeyraDnsTunnelManager.this) {
                    if (gen != startGeneration) {
                        if (port > 0) {
                            VeyraDnsBridge.stop();
                        }
                        return;
                    }
                    if (port <= 0) {
                        String reason = VeyraDnsBridge.getLastError();
                        if (reason == null || reason.isEmpty()) {
                            reason = VeyraDnsBridge.isAvailable()
                                    ? "Failed to start native DNS tunnel (code " + port + ")"
                                    : VeyraDnsBridge.getLoadError();
                        }
                        lastError = reason != null ? reason : "Tunnel startup error";
                        activeLocalPort = 0;
                        enabled = false;
                        FileLog.e("VeyraDnsTunnel: start failed: " + lastError);
                    } else {
                        activeLocalPort = port;
                        lastError = "";
                        FileLog.d("VeyraDnsTunnel: bound 127.0.0.1:" + port + " proto=" + profile.protocol);
                    }
                }

                if (port <= 0) {
                    VeyraProxyRouting.syncBrowserProxy();
                    VeyraLightMode.onSettingsChanged();
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged));
                    return;
                }

                // Seed the network fingerprint baseline if onNetworkChanged hasn't fired yet, so
                // the very first VPN (tun0) or interface handover after manual start triggers rebind.
                int initialNetType = ApplicationLoader.getCurrentNetworkType();
                boolean initialOnline = ApplicationLoader.isNetworkOnline();
                String initialFp = initialOnline ? computeNetworkFingerprint(initialNetType) : "offline";
                synchronized (VeyraDnsTunnelManager.this) {
                    if (lastNetworkFingerprint.isEmpty()) {
                        lastOnline = initialOnline;
                        lastNetworkType = initialNetType;
                        lastNetworkFingerprint = initialFp;
                    }
                }

                ForegroundDetector fd = ForegroundDetector.getInstance();
                if (fd != null) {
                    VeyraDnsBridge.setBackground(fd.isBackground());
                }

                final String user = settings.getUser();
                final String pass = settings.getPassword();
                AndroidUtilities.runOnUIThread(() -> {
                    synchronized (VeyraDnsTunnelManager.this) {
                        if (gen != startGeneration) {
                            return;
                        }
                    }
                    try {
                        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                            ConnectionsManager.native_setProxySettings(a, "127.0.0.1", port, user, pass, "");
                            AccountInstance accountInstance = AccountInstance.getInstance(a);
                            if (accountInstance.getUserConfig().isClientActivated()) {
                                accountInstance.getMessagesController().checkPromoInfo(true);
                            }
                        }
                        VeyraProxyRouting.syncBrowserProxy();
                        VeyraLightMode.onSettingsChanged();
                    } catch (Throwable t) {
                        FileLog.e("VeyraDnsTunnelManager: failed to apply loopback proxy", t);
                    }
                });
            } catch (Throwable t) {
                FileLog.e("VeyraDnsTunnelManager: startInternal failed", t);
                failStartup(gen, t.getMessage() != null ? t.getMessage() : "Tunnel startup error");
            }
        });

        return 0;
    }

    private void failStartup(long gen, String reason) {
        synchronized (this) {
            if (gen != startGeneration) {
                return;
            }
            lastError = reason != null ? reason : "Tunnel startup error";
            activeLocalPort = 0;
            enabled = false;
        }
        FileLog.e("VeyraDnsTunnel: startup error: " + lastError);
        VeyraProxyRouting.syncBrowserProxy();
        VeyraLightMode.onSettingsChanged();
        AndroidUtilities.runOnUIThread(() ->
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged));
    }

    /** Stops the native DNS tunnel when switching to a standard proxy or disabling proxy mode. */
    public static void stopForProxy() {
        INSTANCE.stopInternal();
    }

    private void stopInternal() {
        boolean needNativeStop;
        synchronized (this) {
            needNativeStop = enabled || activeLocalPort > 0 || activeSettings != null;
            ++startGeneration;
            enabled = false;
            activeSettings = null;
            activeLocalPort = 0;
            lastError = "";
        }
        if (needNativeStop) {
            executor.execute(() -> {
                VeyraDnsBridge.Stats st = VeyraDnsBridge.getStats();
                FileLog.d("VeyraDnsTunnel: stopping (state=" + st.state
                        + ", q=" + st.queriesSent + ", r=" + st.responsesRecv
                        + ", tx=" + st.txBytes + ", rx=" + st.rxBytes
                        + ", rtt=" + st.lastRttMs + ", err=" + st.lastError + ")");
                VeyraDnsBridge.stop();
                VeyraProxyRouting.syncBrowserProxy();
                VeyraLightMode.onSettingsChanged();
            });
        }
    }

    /** Called from {@code ConnectionsManager.init} when the saved enabled proxy is a DNS tunnel. */
    public static void applyProxyOnInit(int account, ProxySettings settings) {
        int port = startForProxy(settings);
        ConnectionsManager.native_setProxySettings(
                account,
                "127.0.0.1",
                port > 0 ? port : 9,
                settings.getUser(),
                settings.getPassword(),
                ""
        );
    }

    /**
     * Called from {@code ConnectionsManager.checkProxy} for DNS tunnel proxy entries.
     * Active running tunnels are tested end-to-end through their loopback SOCKS5 port;
     * inactive entries probe their configured resolvers/endpoint without disrupting the active tunnel.
     */
    public static void checkProxy(int account, ProxySettings settings, RequestTimeDelegate delegate) {
        if (delegate == null) {
            return;
        }
        if (settings == null || !VeyraDnsProxy.isDnsType(settings.getType()) || !settings.isValid()) {
            delegate.run(-1);
            return;
        }

        int readyPort = INSTANCE.getRunningPortFor(settings);
        if (readyPort > 0) {
            ConnectionsManager.native_checkProxy(
                    account, "127.0.0.1", readyPort, settings.getUser(), settings.getPassword(), "", time -> {
                        if (time == -1) {
                            VeyraDnsBridge.Stats st = VeyraDnsBridge.getStats();
                            FileLog.d("VeyraDnsTunnel: active check failed (state=" + st.state
                                    + ", streams=" + st.activeStreams
                                    + ", q=" + st.queriesSent + ", r=" + st.responsesRecv
                                    + ", rtt=" + st.lastRttMs + ", err=" + st.lastError + ")");
                        }
                        delegate.run(time);
                    });
            return;
        }

        Utilities.globalQueue.postRunnable(() -> {
            if (INSTANCE.isStartingSettings(settings)) {
                for (int i = 0; i < 20; i++) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignore) {
                        break;
                    }
                    int port = INSTANCE.getRunningPortFor(settings);
                    if (port > 0) {
                        ConnectionsManager.native_checkProxy(
                                account, "127.0.0.1", port, settings.getUser(), settings.getPassword(), "", delegate);
                        return;
                    }
                    if (!INSTANCE.isStartingSettings(settings)) {
                        break;
                    }
                }
                if (!getStartupErrorFor(settings).isEmpty()) {
                    delegate.run(-1);
                    return;
                }
            }

            long rtt = probeInactiveProxy(settings);
            delegate.run(rtt);
        });
    }

    private synchronized int getRunningPortFor(ProxySettings settings) {
        if (enabled && activeLocalPort > 0 && Objects.equals(settings, activeSettings) && VeyraDnsBridge.isRunning()) {
            return activeLocalPort;
        }
        return 0;
    }

    private synchronized boolean isStartingSettings(ProxySettings settings) {
        return enabled && activeLocalPort == 0 && Objects.equals(settings, activeSettings);
    }

    public static final class DnsDeepProbeResult {
        public final boolean reachable;
        public final boolean verified;
        public final long rttMs;
        public final String reason;

        public DnsDeepProbeResult(boolean reachable, boolean verified, long rttMs, String reason) {
            this.reachable = reachable;
            this.verified = verified;
            this.rttMs = rttMs;
            this.reason = reason != null ? reason : "";
        }
    }

    public static DnsDeepProbeResult deepProbeInactiveProxy(ProxySettings settings) {
        try {
            if (settings == null || !VeyraDnsProxy.isDnsType(settings.getType()) || !settings.isValid()) {
                return new DnsDeepProbeResult(false, false, -1, "Invalid config");
            }
            VeyraDnsProfile p = VeyraDnsProxy.toProfile(settings);
            String domain = (p.domain != null && !p.domain.trim().isEmpty()) ? p.domain.trim() : "example.com";
            boolean isSlipstream = VeyraDnsProfile.PROTOCOL_SLIPSTREAM.equals(p.protocol);

            if (!isSlipstream && VeyraDnsProfile.TRANSPORT_DOH.equals(p.transport)) {
                return probeDohDnsTxt(p.dohUrl, domain);
            }

            List<String> configured = new ArrayList<>();
            if (p.resolvers != null) {
                for (VeyraDnsProfile.ResolverEntry e : p.resolvers) {
                    if (e != null && e.address != null && !e.address.trim().isEmpty()) {
                        configured.add(e.address.trim());
                    }
                }
            }
            if (configured.isEmpty()) {
                return new DnsDeepProbeResult(false, false, -1, "No resolvers");
            }

            if (!isSlipstream && (VeyraDnsProfile.TRANSPORT_TCP.equals(p.transport)
                    || VeyraDnsProfile.TRANSPORT_DOT.equals(p.transport))) {
                boolean isDot = VeyraDnsProfile.TRANSPORT_DOT.equals(p.transport);
                int defaultPort = isDot ? 853 : 53;
                long best = Long.MAX_VALUE;
                int workingCount = 0;
                for (String addr : configured) {
                    long rtt = probeStreamDnsTxt(addr, defaultPort, isDot, p.dotSni, domain, 2500);
                    if (rtt > 0) {
                        workingCount++;
                        if (rtt < best) {
                            best = rtt;
                        }
                    }
                }
                if (workingCount > 0 && best < Long.MAX_VALUE) {
                    return new DnsDeepProbeResult(true, true, best, "");
                }
                return new DnsDeepProbeResult(false, false, -1, isDot ? "DoT failed" : "TCP DNS failed");
            }

            VeyraDnsProber.AutoTuneResult res = VeyraDnsProber.probeAndAutoTune(
                    null, configured, domain, p.protocol, 2500);
            if (res.workingResolvers.isEmpty()) {
                boolean anyReachable = false;
                for (VeyraDnsBridge.ProbeResult r : res.allResults) {
                    if (r.reachable) {
                        anyReachable = true;
                        break;
                    }
                }
                return new DnsDeepProbeResult(false, false, -1, anyReachable ? "TXT blocked" : "Unreachable");
            }

            VeyraDnsBridge.ProbeResult best = res.workingResolvers.get(0);
            int reliability = best.successRatePercent();
            int minQname = isSlipstream ? 120 : 101;
            if (best.maxQnameLen > 0 && best.maxQnameLen < minQname) {
                return new DnsDeepProbeResult(true, false, Math.max(1L, best.rttMs), "QNAME limited");
            }
            if (reliability < 66) {
                return new DnsDeepProbeResult(true, false, Math.max(1L, best.rttMs), "Packet loss");
            }
            return new DnsDeepProbeResult(true, true, Math.max(1L, best.rttMs), "");
        } catch (Throwable ignore) {
            return new DnsDeepProbeResult(false, false, -1, "Probe error");
        }
    }

    private static long probeInactiveProxy(ProxySettings settings) {
        DnsDeepProbeResult res = deepProbeInactiveProxy(settings);
        return res.reachable ? Math.max(1L, res.rttMs) : -1;
    }

    /** Sends two real RFC 8484 DNS TXT queries via POST application/dns-message and verifies DNS responses. */
    private static DnsDeepProbeResult probeDohDnsTxt(String dohUrl, String domain) {
        if (dohUrl == null || dohUrl.trim().isEmpty()) {
            return new DnsDeepProbeResult(false, false, -1, "Invalid DoH URL");
        }
        long[] rtts = new long[2];
        int passed = 0;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                int txId = (int) (Math.random() * 0xFFFF);
                byte[] query = buildDnsTxtQueryWire(txId, "v" + Integer.toHexString(txId) + attempt + "." + domain);
                long startNs = System.nanoTime();
                URL url = java.net.URI.create(dohUrl.trim()).toURL();
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(2500);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("Content-Type", "application/dns-message");
                conn.setRequestProperty("Accept", "application/dns-message");
                try (java.io.OutputStream os = conn.getOutputStream()) {
                    os.write(query);
                    os.flush();
                }
                int code = conn.getResponseCode();
                if (code == 200) {
                    byte[] resp = readBounded(conn.getInputStream(), 2048);
                    if (isValidDnsTxtReply(resp, resp.length, txId)) {
                        rtts[passed++] = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
                    }
                }
            } catch (Throwable ignore) {
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignore) {
                    }
                }
            }
        }
        if (passed == 0) {
            return new DnsDeepProbeResult(false, false, -1, "DoH failed");
        }
        long avg = passed == 2 ? (rtts[0] + rtts[1]) / 2L : rtts[0];
        return new DnsDeepProbeResult(true, passed == 2, Math.max(1L, avg), passed == 2 ? "" : "Unstable");
    }

    /** Sends a real 2-byte length-prefixed DNS TXT query over TCP or DoT (TLS) and verifies the reply. */
    private static long probeStreamDnsTxt(String raw, int defaultPort, boolean useTls, String dotSni, String domain, int timeoutMs) {
        try {
            String host = raw.trim();
            int port = defaultPort;
            if (host.startsWith("[")) {
                int end = host.indexOf(']');
                if (end > 0) {
                    String h = host.substring(1, end);
                    if (end + 2 <= host.length() && host.charAt(end + 1) == ':') {
                        port = Integer.parseInt(host.substring(end + 2));
                    }
                    host = h;
                }
            } else {
                int lastColon = host.lastIndexOf(':');
                if (lastColon > 0 && host.indexOf(':') == lastColon) {
                    port = Integer.parseInt(host.substring(lastColon + 1));
                    host = host.substring(0, lastColon);
                }
            }
            int txId = (int) (Math.random() * 0xFFFF);
            byte[] query = buildDnsTxtQueryWire(txId, "t" + Integer.toHexString(txId) + "." + domain);
            long startNs = System.nanoTime();
            try (Socket rawSock = new Socket()) {
                rawSock.connect(new InetSocketAddress(host, port), timeoutMs);
                rawSock.setSoTimeout(timeoutMs);
                Socket activeSock = rawSock;
                if (useTls) {
                    String sni = (dotSni != null && !dotSni.trim().isEmpty()) ? dotSni.trim() : host;
                    javax.net.ssl.SSLSocketFactory factory = (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
                    javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket)
                            factory.createSocket(rawSock, sni, port, true);
                    ssl.setSoTimeout(timeoutMs);
                    ssl.startHandshake();
                    activeSock = ssl;
                }
                java.io.OutputStream out = activeSock.getOutputStream();
                out.write((query.length >> 8) & 0xFF);
                out.write(query.length & 0xFF);
                out.write(query);
                out.flush();

                java.io.InputStream in = activeSock.getInputStream();
                int hi = in.read();
                int lo = in.read();
                if (hi < 0 || lo < 0) {
                    return -1;
                }
                int len = ((hi & 0xFF) << 8) | (lo & 0xFF);
                if (len < 12 || len > 4096) {
                    return -1;
                }
                byte[] resp = new byte[len];
                int off = 0;
                while (off < len) {
                    int n = in.read(resp, off, len - off);
                    if (n <= 0) {
                        return -1;
                    }
                    off += n;
                }
                if (isValidDnsTxtReply(resp, len, txId)) {
                    return Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
                }
            }
        } catch (Throwable ignore) {
        }
        return -1;
    }

    private static byte[] buildDnsTxtQueryWire(int id, String fqdn) {
        String clean = fqdn.trim();
        while (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        String[] labels = clean.split("\\.");
        int qnameLen = 1;
        for (String l : labels) {
            if (!l.isEmpty()) {
                qnameLen += 1 + Math.min(63, l.length());
            }
        }
        byte[] out = new byte[12 + qnameLen + 4 + 11];
        int p = 0;
        out[p++] = (byte) ((id >> 8) & 0xFF);
        out[p++] = (byte) (id & 0xFF);
        out[p++] = 0x01; // RD=1
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x01; // QDCOUNT=1
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x01; // ARCOUNT=1 (OPT)
        for (String l : labels) {
            if (l.isEmpty()) continue;
            byte[] b = l.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            int take = Math.min(63, b.length);
            out[p++] = (byte) take;
            System.arraycopy(b, 0, out, p, take);
            p += take;
        }
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x10; // QTYPE=TXT
        out[p++] = 0x00;
        out[p++] = 0x01; // QCLASS=IN
        // EDNS0 OPT pseudo-RR (1232 B)
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x29;
        out[p++] = (byte) ((1232 >> 8) & 0xFF);
        out[p++] = (byte) (1232 & 0xFF);
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p] = 0x00;
        return out;
    }

    private static boolean isValidDnsTxtReply(byte[] buf, int len, int expectedId) {
        if (buf == null || len < 12) {
            return false;
        }
        int id = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
        if (id != (expectedId & 0xFFFF)) {
            return false;
        }
        int flags = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
        boolean isResponse = (flags & 0x8000) != 0;
        int rcode = flags & 0x0F;
        return isResponse && (rcode == 0 || rcode == 3);
    }

    private static byte[] readBounded(java.io.InputStream in, int maxBytes) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] tmp = new byte[512];
        int total = 0;
        int n;
        while (total < maxBytes && (n = in.read(tmp, 0, Math.min(tmp.length, maxBytes - total))) > 0) {
            bos.write(tmp, 0, n);
            total += n;
        }
        return bos.toByteArray();
    }

    private synchronized boolean tryClaimRebindSlot() {
        long now = SystemClock.elapsedRealtime();
        if (lastRebindAtMs > 0 && (now - lastRebindAtMs) < REBIND_DEBOUNCE_MS) {
            return false;
        }
        lastRebindAtMs = now;
        return true;
    }

    private static String computeNetworkFingerprint(int networkType) {
        StringBuilder sb = new StringBuilder();
        sb.append("t=").append(networkType);
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network active = cm.getActiveNetwork();
                    if (active != null) {
                        sb.append("|n=").append(active);
                        LinkProperties lp = cm.getLinkProperties(active);
                        if (lp != null) {
                            String iface = lp.getInterfaceName();
                            if (iface != null) {
                                sb.append("|if=").append(iface);
                            }
                            List<LinkAddress> addrs = lp.getLinkAddresses();
                            if (addrs != null) {
                                for (LinkAddress la : addrs) {
                                    if (la != null && la.getAddress() != null && !la.getAddress().isLinkLocalAddress()) {
                                        sb.append("|a=").append(la.getAddress().getHostAddress());
                                    }
                                }
                            }
                            List<InetAddress> dns = lp.getDnsServers();
                            if (dns != null) {
                                for (InetAddress d : dns) {
                                    if (d != null) {
                                        sb.append("|d=").append(d.getHostAddress());
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignore) {
            }
        }
        return sb.toString();
    }

    /** Called from {@code ConnectionsManager.checkConnection}: rebinds sockets on any network/VPN/IP switch. */
    public static void onNetworkChanged(boolean online, int networkType) {
        try {
            final String fp = online ? computeNetworkFingerprint(networkType) : "offline";
            boolean shouldRebind;
            synchronized (INSTANCE) {
                boolean hadBaseline = INSTANCE.lastNetworkType != -1 || !INSTANCE.lastNetworkFingerprint.isEmpty();
                boolean changed = (!INSTANCE.lastOnline && online)
                        || (online && hadBaseline && (INSTANCE.lastNetworkType != networkType
                        || !Objects.equals(INSTANCE.lastNetworkFingerprint, fp)));
                INSTANCE.lastOnline = online;
                INSTANCE.lastNetworkType = networkType;
                INSTANCE.lastNetworkFingerprint = fp;
                shouldRebind = changed && INSTANCE.enabled && INSTANCE.tryClaimRebindSlot();
            }
            if (shouldRebind && VeyraDnsBridge.isRunning()) {
                INSTANCE.executor.execute(() -> {
                    VeyraDnsBridge.Stats st = VeyraDnsBridge.getStats();
                    FileLog.d("VeyraDnsTunnel: network changed (" + fp
                            + ", state=" + st.state + ", q=" + st.queriesSent
                            + ", r=" + st.responsesRecv + ", err=" + st.lastError + "), rebinding sockets");
                    VeyraDnsBridge.rebindNetwork();
                });
            }
        } catch (Throwable ignore) {
        }
    }

    /**
     * One-time migration for profiles previously saved in standalone `veyra_dns_tunnel` prefs
     * into Telegram's unified {@link SharedConfig#proxyList} and {@code mainconfig}.
     */
    public static void migrateLegacyProfilesIfNeeded() {
        if (INSTANCE.legacyMigrationChecked) {
            return;
        }
        synchronized (INSTANCE) {
            if (INSTANCE.legacyMigrationChecked) {
                return;
            }
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) {
                return;
            }
            INSTANCE.legacyMigrationChecked = true;
            SharedPreferences dnsPrefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (dnsPrefs.getBoolean(KEY_LEGACY_MIGRATED, false)) {
                return;
            }
            String rawJson = dnsPrefs.getString(KEY_LEGACY_PROFILES, "");
            if (rawJson == null || rawJson.isEmpty()) {
                dnsPrefs.edit().putBoolean(KEY_LEGACY_MIGRATED, true).apply();
                return;
            }

            try {
                SharedConfig.loadProxyList();
                String legacyActiveId = dnsPrefs.getString(KEY_LEGACY_ACTIVE_ID, "");
                boolean legacyEnabled = dnsPrefs.getBoolean(KEY_LEGACY_ENABLED, false);
                SharedPreferences mainPrefs = ctx.getSharedPreferences("mainconfig", Activity.MODE_PRIVATE);
                boolean mainEnabled = mainPrefs.getBoolean("proxy_enabled", false);

                JSONArray arr = new JSONArray(rawJson);
                SharedConfig.ProxyInfo activeMigrated = null;
                boolean listChanged = false;

                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj == null) {
                        continue;
                    }
                    VeyraDnsProfile p = VeyraDnsProfile.fromStorageJson(obj);
                    ProxySettings ps = VeyraDnsProxy.fromProfile(p);
                    if (!ps.isValid()) {
                        continue;
                    }
                    VeyraProxyRouting.setProxyOptions(ps, p.useForCalls, p.useForBrowser);
                    SharedConfig.ProxyInfo existing = null;
                    for (SharedConfig.ProxyInfo info : SharedConfig.proxyList) {
                        if (Objects.equals(ps, info.settings)) {
                            existing = info;
                            break;
                        }
                    }
                    if (existing == null) {
                        existing = new SharedConfig.ProxyInfo(ps);
                        SharedConfig.proxyList.add(0, existing);
                        listChanged = true;
                    }
                    if (legacyActiveId.equals(p.id) || activeMigrated == null) {
                        activeMigrated = existing;
                    }
                }

                if (legacyEnabled && !mainEnabled && activeMigrated != null) {
                    SharedConfig.currentProxy = activeMigrated;
                    SharedPreferences.Editor editor = mainPrefs.edit();
                    activeMigrated.settings.toSharedPreferences(editor);
                    editor.putBoolean("proxy_enabled", true);
                    editor.commit();
                    listChanged = true;
                }
                if (listChanged) {
                    SharedConfig.saveProxyList();
                }
            } catch (Throwable t) {
                FileLog.e("VeyraDnsTunnelManager: legacy migration failed", t);
            } finally {
                dnsPrefs.edit()
                        .putBoolean(KEY_LEGACY_MIGRATED, true)
                        .putBoolean(KEY_LEGACY_ENABLED, false)
                        .apply();
            }
        }
    }
}
