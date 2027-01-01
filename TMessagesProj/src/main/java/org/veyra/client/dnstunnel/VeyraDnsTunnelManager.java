package org.veyra.client.dnstunnel;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;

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
                executor.execute(() -> VeyraDnsBridge.setBackground(false));
            }

            @Override
            public void onBecameBackground() {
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
                    } else {
                        activeLocalPort = port;
                        lastError = "";
                    }
                }

                if (port <= 0) {
                    VeyraProxyRouting.syncBrowserProxy();
                    VeyraLightMode.onSettingsChanged();
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged));
                    return;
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
                    account, "127.0.0.1", readyPort, settings.getUser(), settings.getPassword(), "", delegate);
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

    private static long probeInactiveProxy(ProxySettings settings) {
        try {
            VeyraDnsProfile p = VeyraDnsProxy.toProfile(settings);
            boolean isSlipstream = VeyraDnsProfile.PROTOCOL_SLIPSTREAM.equals(p.protocol);
            if (!isSlipstream && VeyraDnsProfile.TRANSPORT_DOH.equals(p.transport)) {
                return probeDohEndpoint(p.dohUrl);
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
                return -1;
            }

            if (!isSlipstream && (VeyraDnsProfile.TRANSPORT_TCP.equals(p.transport)
                    || VeyraDnsProfile.TRANSPORT_DOT.equals(p.transport))) {
                int defaultPort = VeyraDnsProfile.TRANSPORT_DOT.equals(p.transport) ? 853 : 53;
                long best = Long.MAX_VALUE;
                for (String addr : configured) {
                    long rtt = probeTcpConnect(addr, defaultPort, 2500);
                    if (rtt > 0 && rtt < best) {
                        best = rtt;
                    }
                }
                return best < Long.MAX_VALUE ? best : -1;
            }

            VeyraDnsProber.AutoTuneResult res = VeyraDnsProber.probeAndAutoTune(
                    configured, p.domain, p.protocol, 2500);
            if (!res.workingResolvers.isEmpty()) {
                return Math.max(1L, res.bestRttMs);
            }
            long bestReachable = Long.MAX_VALUE;
            for (VeyraDnsBridge.ProbeResult r : res.allResults) {
                if (r.reachable && r.rttMs > 0 && r.rttMs < bestReachable) {
                    bestReachable = r.rttMs;
                }
            }
            return bestReachable < Long.MAX_VALUE ? bestReachable : -1;
        } catch (Throwable ignore) {
            return -1;
        }
    }

    private static long probeDohEndpoint(String dohUrl) {
        if (dohUrl == null || dohUrl.trim().isEmpty()) {
            return -1;
        }
        HttpURLConnection conn = null;
        try {
            long startNs = System.nanoTime();
            URL url = java.net.URI.create(dohUrl.trim()).toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            conn.setRequestMethod("HEAD");
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            if (code > 0 && code < 500) {
                return Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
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
        return -1;
    }

    private static long probeTcpConnect(String raw, int defaultPort, int timeoutMs) {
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
            long startNs = System.nanoTime();
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), timeoutMs);
                return Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            }
        } catch (Throwable ignore) {
            return -1;
        }
    }

    /** Called from {@code ConnectionsManager.checkConnection}: rebinds sockets on network switch. */
    public static void onNetworkChanged(boolean online, int networkType) {
        try {
            boolean shouldRebind;
            synchronized (INSTANCE) {
                boolean changed = (!INSTANCE.lastOnline && online)
                        || (online && INSTANCE.lastNetworkType != -1 && INSTANCE.lastNetworkType != networkType);
                INSTANCE.lastOnline = online;
                INSTANCE.lastNetworkType = networkType;
                shouldRebind = changed && INSTANCE.enabled;
            }
            if (shouldRebind && VeyraDnsBridge.isRunning()) {
                INSTANCE.executor.execute(VeyraDnsBridge::rebindNetwork);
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
