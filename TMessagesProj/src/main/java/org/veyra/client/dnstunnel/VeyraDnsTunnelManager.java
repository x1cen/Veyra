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
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.WebProxyTransport;
import org.telegram.ui.Components.ForegroundDetector;
import org.veyra.client.VeyraLightMode;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Central manager for Veyra's native in-app DNS Tunnel.
 * Coordinates profile persistence, native engine lifecycle (port 10800..10850),
 * Telegram `ConnectionsManager` loopback proxy routing, `ForegroundDetector` background
 * poll throttling, network switch rebinding, and Auto Light Mode integration.
 */
public final class VeyraDnsTunnelManager {

    public interface Listener {
        void onDnsTunnelStateChanged();
    }

    private static final String PREFS_NAME = "veyra_dns_tunnel";
    private static final String KEY_PROFILES = "profiles_json";
    private static final String KEY_ACTIVE_ID = "active_profile_id";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_AUTO_LIGHT = "auto_light_mode";
    private static final int PREFERRED_LOCAL_PORT = 10800;

    private static final VeyraDnsTunnelManager INSTANCE = new VeyraDnsTunnelManager();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "veyra-dns-mgr");
        t.setDaemon(true);
        return t;
    });
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private boolean initialized;
    private boolean lifecycleHooked;
    private final List<VeyraDnsProfile> profiles = new ArrayList<>();
    private String activeProfileId = "";
    private volatile boolean enabled;
    private volatile boolean autoLightMode = true;
    private volatile int activeLocalPort;
    private volatile String activeSocksUser = "";
    private volatile String activeSocksPass = "";
    private volatile String lastError = "";
    private volatile int lastNetworkType = -1;
    private volatile boolean lastOnline = true;
    private volatile boolean suppressingProxyStop;

    private VeyraDnsTunnelManager() {
    }

    public static VeyraDnsTunnelManager getInstance() {
        INSTANCE.ensureLoaded();
        return INSTANCE;
    }

    private synchronized void ensureLoaded() {
        if (initialized) {
            return;
        }
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return;
        }
        initialized = true;
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        enabled = prefs.getBoolean(KEY_ENABLED, false);
        autoLightMode = prefs.getBoolean(KEY_AUTO_LIGHT, true);
        activeProfileId = prefs.getString(KEY_ACTIVE_ID, "");
        profiles.clear();
        String rawJson = prefs.getString(KEY_PROFILES, "");
        if (rawJson != null && !rawJson.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(rawJson);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) {
                        profiles.add(VeyraDnsProfile.fromStorageJson(obj));
                    }
                }
            } catch (Throwable t) {
                FileLog.e("VeyraDnsTunnelManager: failed to parse stored profiles", t);
            }
        }
        if ((activeProfileId == null || activeProfileId.isEmpty()) && !profiles.isEmpty()) {
            activeProfileId = profiles.get(0).id;
        }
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

    private synchronized void persist() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return;
        }
        try {
            JSONArray arr = new JSONArray();
            for (VeyraDnsProfile p : profiles) {
                arr.put(p.toStorageJson());
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_PROFILES, arr.toString())
                    .putString(KEY_ACTIVE_ID, activeProfileId != null ? activeProfileId : "")
                    .putBoolean(KEY_ENABLED, enabled)
                    .putBoolean(KEY_AUTO_LIGHT, autoLightMode)
                    .apply();
        } catch (Throwable t) {
            FileLog.e("VeyraDnsTunnelManager: failed to persist profiles", t);
        }
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    private void notifyListeners() {
        AndroidUtilities.runOnUIThread(() -> {
            for (Listener l : listeners) {
                try {
                    l.onDnsTunnelStateChanged();
                } catch (Throwable ignore) {
                }
            }
        });
    }

    public synchronized List<VeyraDnsProfile> getProfiles() {
        ensureLoaded();
        List<VeyraDnsProfile> copy = new ArrayList<>(profiles.size());
        for (VeyraDnsProfile p : profiles) {
            copy.add(p.copy());
        }
        return copy;
    }

    public synchronized VeyraDnsProfile getProfileById(String id) {
        ensureLoaded();
        if (id == null) {
            return null;
        }
        for (VeyraDnsProfile p : profiles) {
            if (id.equals(p.id)) {
                return p.copy();
            }
        }
        return null;
    }

    public synchronized VeyraDnsProfile getActiveProfile() {
        ensureLoaded();
        if (activeProfileId != null && !activeProfileId.isEmpty()) {
            for (VeyraDnsProfile p : profiles) {
                if (activeProfileId.equals(p.id)) {
                    return p.copy();
                }
            }
        }
        if (!profiles.isEmpty()) {
            activeProfileId = profiles.get(0).id;
            return profiles.get(0).copy();
        }
        return null;
    }

    public synchronized void saveProfile(VeyraDnsProfile profile) {
        ensureLoaded();
        if (profile == null) {
            return;
        }
        boolean replaced = false;
        for (int i = 0; i < profiles.size(); i++) {
            if (profile.id.equals(profiles.get(i).id)) {
                profiles.set(i, profile.copy());
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            profiles.add(profile.copy());
        }
        if (activeProfileId == null || activeProfileId.isEmpty()) {
            activeProfileId = profile.id;
        }
        persist();
        boolean restart = enabled && profile.id.equals(activeProfileId);
        notifyListeners();
        if (restart) {
            connect(profile.id);
        }
    }

    public synchronized void deleteProfile(String id) {
        ensureLoaded();
        if (id == null) {
            return;
        }
        boolean wasActive = id.equals(activeProfileId);
        for (int i = profiles.size() - 1; i >= 0; i--) {
            if (id.equals(profiles.get(i).id)) {
                profiles.remove(i);
            }
        }
        if (wasActive) {
            activeProfileId = profiles.isEmpty() ? "" : profiles.get(0).id;
        }
        persist();
        if (wasActive && enabled) {
            disconnect();
        } else {
            notifyListeners();
        }
    }

    public synchronized void selectProfile(String id) {
        ensureLoaded();
        if (id == null || id.equals(activeProfileId)) {
            return;
        }
        activeProfileId = id;
        persist();
        notifyListeners();
        if (enabled) {
            connect(id);
        }
    }

    public boolean isEnabled() {
        ensureLoaded();
        return enabled;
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
        persist();
        VeyraLightMode.onSettingsChanged();
        notifyListeners();
    }

    public int getActiveLocalPort() {
        return activeLocalPort;
    }

    public String getActiveSocksUsername() {
        return activeSocksUser != null ? activeSocksUser : "";
    }

    public String getActiveSocksPassword() {
        return activeSocksPass != null ? activeSocksPass : "";
    }

    public String getLastError() {
        String nativeErr = VeyraDnsBridge.getLastError();
        if (nativeErr != null && !nativeErr.isEmpty()) {
            return nativeErr;
        }
        return lastError != null ? lastError : "";
    }

    public VeyraDnsBridge.Stats getLiveStats() {
        VeyraDnsBridge.Stats stats = VeyraDnsBridge.getStats();
        if ((stats.lastError == null || stats.lastError.isEmpty()) && lastError != null && !lastError.isEmpty()) {
            stats.lastError = lastError;
        }
        return stats;
    }

    public void connect(String profileId) {
        ensureLoaded();
        ensureLifecycleHook();
        final VeyraDnsProfile profile = profileId != null ? getProfileById(profileId) : getActiveProfile();
        if (profile == null) {
            lastError = "Add a DNS Tunnel profile first";
            enabled = false;
            persist();
            notifyListeners();
            return;
        }
        String err = profile.validate();
        if (err != null) {
            lastError = err;
            enabled = false;
            persist();
            notifyListeners();
            return;
        }

        synchronized (this) {
            activeProfileId = profile.id;
            enabled = true;
            lastError = "";
            persist();
        }
        notifyListeners();

        executor.execute(() -> {
            try {
                String json = profile.toNativeConfigJson(PREFERRED_LOCAL_PORT);
                int port = VeyraDnsBridge.start(json);
                if (port <= 0) {
                    String reason = VeyraDnsBridge.getLastError();
                    if (reason == null || reason.isEmpty()) {
                        reason = VeyraDnsBridge.isAvailable()
                                ? "Failed to start native DNS tunnel (code " + port + ")"
                                : VeyraDnsBridge.getLoadError();
                    }
                    lastError = reason;
                    activeLocalPort = 0;
                    enabled = false;
                    persist();
                    VeyraLightMode.onSettingsChanged();
                    notifyListeners();
                    return;
                }

                ForegroundDetector fd = ForegroundDetector.getInstance();
                if (fd != null) {
                    VeyraDnsBridge.setBackground(fd.isBackground());
                }

                activeLocalPort = port;
                activeSocksUser = profile.socksUsername != null ? profile.socksUsername : "";
                activeSocksPass = profile.socksPassword != null ? profile.socksPassword : "";
                lastError = "";

                applyLoopbackProxyToTgnet(port, activeSocksUser, activeSocksPass);
                org.veyra.client.VeyraProxyRouting.syncBrowserProxy();
                VeyraLightMode.onSettingsChanged();
                notifyListeners();
            } catch (Throwable t) {
                FileLog.e("VeyraDnsTunnelManager: connect failed", t);
                lastError = t.getMessage() != null ? t.getMessage() : "Tunnel startup error";
                activeLocalPort = 0;
                enabled = false;
                persist();
                org.veyra.client.VeyraProxyRouting.syncBrowserProxy();
                VeyraLightMode.onSettingsChanged();
                notifyListeners();
            }
        });
    }

    public void disconnect() {
        ensureLoaded();
        synchronized (this) {
            enabled = false;
            activeLocalPort = 0;
            activeSocksUser = "";
            activeSocksPass = "";
            lastError = "";
            persist();
        }
        executor.execute(() -> {
            VeyraDnsBridge.stop();
            clearLoopbackProxyFromTgnet();
            org.veyra.client.VeyraProxyRouting.syncBrowserProxy();
            VeyraLightMode.onSettingsChanged();
            notifyListeners();
        });
        notifyListeners();
    }

    public synchronized void updateActiveRouting(boolean useForCalls, boolean useForBrowser) {
        ensureLoaded();
        for (VeyraDnsProfile p : profiles) {
            if (p.id.equals(activeProfileId)) {
                p.useForCalls = useForCalls;
                p.useForBrowser = useForBrowser;
                persist();
                break;
            }
        }
        org.veyra.client.VeyraProxyRouting.syncBrowserProxy();
        notifyListeners();
    }

    private void applyLoopbackProxyToTgnet(int localPort, String user, String pass) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                // Disable regular Telegram proxy flag so it doesn't override the loopback tunnel.
                Context ctx = ApplicationLoader.applicationContext;
                if (ctx != null) {
                    SharedPreferences mainPrefs = ctx.getSharedPreferences("mainconfig", Activity.MODE_PRIVATE);
                    if (mainPrefs.getBoolean("proxy_enabled", false)) {
                        mainPrefs.edit().putBoolean("proxy_enabled", false).apply();
                    }
                }
                WebProxyTransport.stop();
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    ConnectionsManager.native_setProxySettings(a, "127.0.0.1", localPort, user, pass, "");
                    AccountInstance accountInstance = AccountInstance.getInstance(a);
                    if (accountInstance.getUserConfig().isClientActivated()) {
                        accountInstance.getMessagesController().checkPromoInfo(true);
                    }
                }
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
            } catch (Throwable t) {
                FileLog.e("VeyraDnsTunnelManager: failed to apply loopback proxy", t);
            }
        });
    }

    private void clearLoopbackProxyFromTgnet() {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    ConnectionsManager.native_setProxySettings(a, "", 1080, "", "", "");
                }
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
            } catch (Throwable t) {
                FileLog.e("VeyraDnsTunnelManager: failed to clear loopback proxy", t);
            }
        });
    }

    // --- Static hooks called from ConnectionsManager & VeyraLightMode ---

    /**
     * Called from `ConnectionsManager.init`: if DNS Tunnel was left enabled, applies
     * the loopback proxy (starting the native engine if not already running) and returns true
     * so regular Telegram proxy init is skipped.
     */
    public static boolean applyProxyOnInit(int account) {
        try {
            VeyraDnsTunnelManager mgr = getInstance();
            if (!mgr.enabled) {
                return false;
            }
            int port = mgr.activeLocalPort;
            if (port > 0 && VeyraDnsBridge.isRunning()) {
                ConnectionsManager.native_setProxySettings(
                        account, "127.0.0.1", port, mgr.activeSocksUser, mgr.activeSocksPass, "");
                org.veyra.client.VeyraProxyRouting.syncBrowserProxy();
                return true;
            }
            VeyraDnsProfile active = mgr.getActiveProfile();
            if (active != null && active.validate() == null) {
                mgr.connect(active.id);
                return true;
            }
        } catch (Throwable t) {
            FileLog.e("VeyraDnsTunnelManager.applyProxyOnInit", t);
        }
        return false;
    }

    /**
     * Called from `ConnectionsManager.setProxySettings`: if the user explicitly enabled
     * a normal Telegram proxy (MTProto/SOCKS5/Web), stop the DNS tunnel cleanly.
     */
    public static void onTelegramProxyEnabled() {
        try {
            VeyraDnsTunnelManager mgr = getInstance();
            if (mgr.suppressingProxyStop || !mgr.enabled) {
                return;
            }
            synchronized (mgr) {
                mgr.enabled = false;
                mgr.activeLocalPort = 0;
                mgr.activeSocksUser = "";
                mgr.activeSocksPass = "";
                mgr.persist();
            }
            mgr.executor.execute(() -> {
                VeyraDnsBridge.stop();
                org.veyra.client.VeyraProxyRouting.syncBrowserProxy();
                VeyraLightMode.onSettingsChanged();
                mgr.notifyListeners();
            });
        } catch (Throwable t) {
            FileLog.e("VeyraDnsTunnelManager.onTelegramProxyEnabled", t);
        }
    }

    /**
     * Returns true while DNS Tunnel owns the active loopback proxy in tgnet.
     */
    public static boolean isActive() {
        try {
            VeyraDnsTunnelManager mgr = getInstance();
            return mgr.enabled && mgr.activeLocalPort > 0 && VeyraDnsBridge.isRunning();
        } catch (Throwable ignore) {
            return false;
        }
    }

    /**
     * Called from `ConnectionsManager.checkConnection`: rebinds UDP/TCP sockets when
     * the device switches between Wi-Fi and Mobile Data or regains connectivity.
     */
    public static void onNetworkChanged(boolean online, int networkType) {
        try {
            VeyraDnsTunnelManager mgr = getInstance();
            boolean changed = (!mgr.lastOnline && online)
                    || (online && mgr.lastNetworkType != -1 && mgr.lastNetworkType != networkType);
            mgr.lastOnline = online;
            mgr.lastNetworkType = networkType;
            if (changed && mgr.enabled && VeyraDnsBridge.isRunning()) {
                mgr.executor.execute(VeyraDnsBridge::rebindNetwork);
            }
        } catch (Throwable ignore) {
        }
    }

    /**
     * Hooked by `VeyraLightMode.isActive()`: automatically enables Light Mode while connected
     * over a DNS Tunnel (if Auto Light Mode is enabled, default On).
     */
    public static boolean shouldApplyAutoLightMode() {
        return INSTANCE.initialized && INSTANCE.autoLightMode && INSTANCE.enabled && INSTANCE.activeLocalPort > 0;
    }

    /**
     * Short human-readable status for ProxyListActivity and Veyra Settings rows.
     */
    public static String getShortStatus() {
        try {
            VeyraDnsTunnelManager mgr = getInstance();
            if (!mgr.enabled) {
                return "Off";
            }
            VeyraDnsBridge.Stats st = VeyraDnsBridge.getStats();
            if ("connected".equals(st.state)) {
                return st.lastRttMs > 0 ? "Connected (" + st.lastRttMs + " ms)" : "Connected";
            }
            if ("reconnecting".equals(st.state)) {
                return "Reconnecting...";
            }
            if ("connecting".equals(st.state) || "starting".equals(st.state)) {
                return "Connecting...";
            }
            if ("error".equals(st.state)) {
                return "Error";
            }
            return mgr.activeLocalPort > 0 ? "Connecting..." : "Off";
        } catch (Throwable ignore) {
            return "Off";
        }
    }
}
