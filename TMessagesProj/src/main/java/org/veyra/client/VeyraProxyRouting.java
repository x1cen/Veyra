package org.veyra.client;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.voip.Instance;
import org.telegram.utils.proxy.ProxySettings;
import org.veyra.client.dnstunnel.VeyraDnsProxy;
import org.veyra.client.dnstunnel.VeyraDnsTunnelManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Per-proxy routing options for Telegram voice/video calls and the in-app WebView browser.
 *
 * Supported on SOCKS5 proxies and Veyra's native DNS Tunnel proxy types (DNSTT, Slipstream,
 * NoizDNS, VayDNS), which expose a local SOCKS5 proxy.
 * MTProto and Web proxies only speak MTProto to Telegram DCs and cannot relay general WebView HTTP
 * traffic or tgcalls VoIP media.
 *
 * Defaults: Calls = ON, In-App Browser = OFF.
 */
public final class VeyraProxyRouting {

    private static final String PREFS_NAME = "veyra_proxy_routing";

    private static final Object LOCK = new Object();
    private static String appliedSpec = "";
    private static boolean overrideApplied;
    private static long applyGeneration;
    private static LocalSocksAuthBridge authBridge;

    private VeyraProxyRouting() {
    }

    public static boolean supportsRouting(ProxySettings.Type type) {
        return type == ProxySettings.Type.SOCKS5 || VeyraDnsProxy.isDnsType(type);
    }

    public static boolean supportsRouting(ProxySettings settings) {
        return settings != null && supportsRouting(settings.getType());
    }

    private static SharedPreferences prefs() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return null;
        }
        return ctx.getSharedPreferences(PREFS_NAME, Activity.MODE_PRIVATE);
    }

    private static String keyFor(ProxySettings settings) {
        if (settings == null) {
            return null;
        }
        ProxySettings.Type type = settings.getType();
        String addr = settings.getAddress().trim().toLowerCase(Locale.US);
        if (type == ProxySettings.Type.SOCKS5) {
            if (addr.isEmpty() || settings.getPort() <= 0) {
                return null;
            }
            return "socks5|" + addr + "|" + settings.getPort() + "|" + settings.getUser().trim();
        }
        if (VeyraDnsProxy.isDnsType(type)) {
            if (addr.isEmpty()) {
                return null;
            }
            int secretHash = settings.getSecret().hashCode();
            return "dns|" + type.name().toLowerCase(Locale.US) + "|" + addr + "|" + settings.getUser().trim() + "|" + secretHash;
        }
        return null;
    }

    /** Returns whether Telegram calls should use this proxy (default: true). */
    public static boolean isUseForCalls(ProxySettings settings) {
        if (!supportsRouting(settings)) {
            return false;
        }
        String key = keyFor(settings);
        if (key == null) {
            return true;
        }
        SharedPreferences p = prefs();
        return p == null || p.getBoolean("calls_" + key, true);
    }

    /** Returns whether the in-app WebView browser should use this proxy (default: false). */
    public static boolean isUseForBrowser(ProxySettings settings) {
        if (!supportsRouting(settings)) {
            return false;
        }
        String key = keyFor(settings);
        if (key == null) {
            return false;
        }
        SharedPreferences p = prefs();
        return p != null && p.getBoolean("browser_" + key, false);
    }

    /** Saves per-proxy Calls and In-App Browser options and refreshes WebView proxy state. */
    public static void setProxyOptions(ProxySettings settings, boolean forCalls, boolean forBrowser) {
        String key = keyFor(settings);
        if (key == null) {
            return;
        }
        SharedPreferences p = prefs();
        if (p != null) {
            p.edit()
                    .putBoolean("calls_" + key, forCalls)
                    .putBoolean("browser_" + key, forBrowser)
                    .apply();
        }
        syncBrowserProxy();
    }

    private static ProxySettings getActiveRegularSocks5() {
        try {
            SharedPreferences main = MessagesController.getGlobalMainSettings();
            if (main == null || !main.getBoolean("proxy_enabled", false)) {
                return null;
            }
            ProxySettings settings = SharedConfig.currentProxy != null
                    ? SharedConfig.currentProxy.settings
                    : ProxySettings.fromSharedPreferences(main);
            if (settings != null && settings.getType() == ProxySettings.Type.SOCKS5 && settings.isValid()) {
                return settings;
            }
        } catch (Throwable t) {
            FileLog.e("VeyraProxyRouting.getActiveRegularSocks5", t);
        }
        return null;
    }

    /**
     * Hooked from {@code VoIPService}: returns the active SOCKS5 proxy (from DNS Tunnel or regular
     * SOCKS5 settings) when "Use for Calls" is enabled, or {@code null} for direct connections.
     */
    public static Instance.Proxy getActiveCallProxy() {
        try {
            if (VeyraDnsTunnelManager.isActive()) {
                ProxySettings active = VeyraDnsTunnelManager.getActiveSettings();
                int port = VeyraDnsTunnelManager.getActiveLocalPort();
                if (active != null && isUseForCalls(active) && port > 0) {
                    return new Instance.Proxy(
                            "127.0.0.1",
                            port,
                            active.getUser(),
                            active.getPassword()
                    );
                }
                return null;
            }
            ProxySettings socks = getActiveRegularSocks5();
            if (socks != null && isUseForCalls(socks)) {
                return new Instance.Proxy(
                        socks.getAddress(),
                        socks.getPort(),
                        socks.getUser(),
                        socks.getPassword()
                );
            }
        } catch (Throwable t) {
            FileLog.e("VeyraProxyRouting.getActiveCallProxy", t);
        }
        return null;
    }

    /**
     * Synchronizes Android WebView's {@link ProxyController} override with the active SOCKS5 proxy
     * or DNS Tunnel when "Use for In-App Browser" is enabled, clearing it otherwise.
     */
    public static void syncBrowserProxy() {
        String host = null;
        int port = 0;
        String user = "";
        String pass = "";

        try {
            if (VeyraDnsTunnelManager.isActive()) {
                ProxySettings active = VeyraDnsTunnelManager.getActiveSettings();
                int localPort = VeyraDnsTunnelManager.getActiveLocalPort();
                if (active != null && isUseForBrowser(active) && localPort > 0) {
                    host = "127.0.0.1";
                    port = localPort;
                    user = active.getUser();
                    pass = active.getPassword();
                }
            } else {
                ProxySettings socks = getActiveRegularSocks5();
                if (socks != null && isUseForBrowser(socks)) {
                    host = socks.getAddress();
                    port = socks.getPort();
                    user = socks.getUser();
                    pass = socks.getPassword();
                }
            }
        } catch (Throwable t) {
            FileLog.e("VeyraProxyRouting.syncBrowserProxy", t);
        }

        final String desiredSpec = host != null
                ? (host + "|" + port + "|" + (user != null ? user : "") + "|" + (pass != null ? pass : ""))
                : "";

        final String ruleToApply;
        final boolean needClear;
        final long gen;
        synchronized (LOCK) {
            if (desiredSpec.equals(appliedSpec)) {
                return;
            }
            stopAuthBridgeLocked();
            if (host == null) {
                appliedSpec = "";
                ruleToApply = null;
                needClear = overrideApplied;
                overrideApplied = false;
            } else {
                String rule;
                boolean hasAuth = !TextUtils.isEmpty(user) || !TextUtils.isEmpty(pass);
                if (hasAuth) {
                    LocalSocksAuthBridge bridge = LocalSocksAuthBridge.start(host, port, user, pass);
                    if (bridge == null) {
                        appliedSpec = "";
                        return;
                    }
                    authBridge = bridge;
                    rule = "socks5://127.0.0.1:" + bridge.localPort;
                } else {
                    rule = "socks5://" + formatHostForUri(host) + ":" + port;
                }
                appliedSpec = desiredSpec;
                ruleToApply = rule;
                needClear = false;
                overrideApplied = true;
            }
            gen = ++applyGeneration;
        }

        AndroidUtilities.runOnUIThread(() -> {
            synchronized (LOCK) {
                if (gen != applyGeneration) {
                    return;
                }
            }
            try {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    return;
                }
                if (ruleToApply != null) {
                    ProxyConfig config = new ProxyConfig.Builder()
                            .addProxyRule(ruleToApply)
                            .build();
                    ProxyController.getInstance().setProxyOverride(config, Runnable::run, () -> {});
                } else if (needClear) {
                    ProxyController.getInstance().clearProxyOverride(Runnable::run, () -> {});
                }
            } catch (Throwable t) {
                FileLog.e("VeyraProxyRouting: ProxyController update failed", t);
                synchronized (LOCK) {
                    if (gen == applyGeneration) {
                        appliedSpec = "";
                    }
                }
            }
        });
    }

    private static void stopAuthBridgeLocked() {
        if (authBridge != null) {
            authBridge.close();
            authBridge = null;
        }
    }

    private static String formatHostForUri(String host) {
        String h = host.trim();
        if (h.contains(":") && !h.startsWith("[")) {
            return "[" + h + "]";
        }
        return h;
    }

    /**
     * Lightweight loopback SOCKS5 bridge that accepts Chromium WebView's unauthenticated SOCKS5
     * handshake and authenticates upstream with RFC 1929 username/password credentials.
     */
    private static final class LocalSocksAuthBridge {
        private final ServerSocket server;
        final int localPort;
        private final String upstreamHost;
        private final int upstreamPort;
        private final byte[] userBytes;
        private final byte[] passBytes;
        private volatile boolean closed;

        private LocalSocksAuthBridge(ServerSocket server, String host, int port, String user, String pass) {
            this.server = server;
            this.localPort = server.getLocalPort();
            this.upstreamHost = host;
            this.upstreamPort = port;
            byte[] u = (user != null ? user : "").getBytes(StandardCharsets.UTF_8);
            byte[] p = (pass != null ? pass : "").getBytes(StandardCharsets.UTF_8);
            this.userBytes = u.length > 255 ? java.util.Arrays.copyOf(u, 255) : u;
            this.passBytes = p.length > 255 ? java.util.Arrays.copyOf(p, 255) : p;
        }

        static LocalSocksAuthBridge start(String host, int port, String user, String pass) {
            try {
                ServerSocket ss = new ServerSocket(0, 32, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
                LocalSocksAuthBridge bridge = new LocalSocksAuthBridge(ss, host, port, user, pass);
                Thread acceptThread = new Thread(bridge::acceptLoop, "veyra-web-socks-bridge");
                acceptThread.setDaemon(true);
                acceptThread.start();
                return bridge;
            } catch (Throwable t) {
                FileLog.e("VeyraProxyRouting: failed to start local SOCKS auth bridge", t);
                return null;
            }
        }

        void close() {
            closed = true;
            try {
                server.close();
            } catch (Throwable ignore) {
            }
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket client = server.accept();
                    Thread worker = new Thread(() -> handleClient(client), "veyra-web-socks-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (Throwable t) {
                    if (!closed) {
                        FileLog.e("VeyraProxyRouting: bridge accept failed", t);
                    }
                    break;
                }
            }
        }

        private void handleClient(Socket client) {
            Socket upstream = null;
            try {
                client.setTcpNoDelay(true);
                client.setSoTimeout(30_000);
                InputStream cIn = client.getInputStream();
                OutputStream cOut = client.getOutputStream();

                // 1. Client SOCKS5 greeting: VER=5, NMETHODS, METHODS...
                int ver = cIn.read();
                int nMethods = cIn.read();
                if (ver != 0x05 || nMethods <= 0) {
                    return;
                }
                byte[] methods = new byte[nMethods];
                readFully(cIn, methods);

                // 2. Dial upstream SOCKS5 and perform RFC 1928 + RFC 1929 auth first.
                upstream = new Socket();
                upstream.connect(new InetSocketAddress(upstreamHost, upstreamPort), 15_000);
                upstream.setTcpNoDelay(true);
                upstream.setSoTimeout(30_000);
                InputStream uIn = upstream.getInputStream();
                OutputStream uOut = upstream.getOutputStream();

                uOut.write(new byte[]{0x05, 0x02, 0x00, 0x02});
                uOut.flush();
                byte[] methodResp = new byte[2];
                readFully(uIn, methodResp);
                if (methodResp[0] != 0x05) {
                    cOut.write(new byte[]{0x05, (byte) 0xFF});
                    cOut.flush();
                    return;
                }
                if (methodResp[1] == 0x02) {
                    byte[] auth = new byte[3 + userBytes.length + passBytes.length];
                    auth[0] = 0x01;
                    auth[1] = (byte) userBytes.length;
                    System.arraycopy(userBytes, 0, auth, 2, userBytes.length);
                    auth[2 + userBytes.length] = (byte) passBytes.length;
                    System.arraycopy(passBytes, 0, auth, 3 + userBytes.length, passBytes.length);
                    uOut.write(auth);
                    uOut.flush();
                    byte[] authResp = new byte[2];
                    readFully(uIn, authResp);
                    if (authResp[1] != 0x00) {
                        cOut.write(new byte[]{0x05, (byte) 0xFF});
                        cOut.flush();
                        return;
                    }
                } else if (methodResp[1] != 0x00) {
                    cOut.write(new byte[]{0x05, (byte) 0xFF});
                    cOut.flush();
                    return;
                }

                // Upstream authenticated: accept NO_AUTH (0x00) locally from WebView.
                cOut.write(new byte[]{0x05, 0x00});
                cOut.flush();

                // 3. Clear handshake timeouts and splice CONNECT request + stream bidirectionally.
                client.setSoTimeout(0);
                upstream.setSoTimeout(0);
                final Socket upFinal = upstream;
                Thread tUp = new Thread(() -> copyStream(cIn, uOut, upFinal), "veyra-web-socks-up");
                tUp.setDaemon(true);
                tUp.start();
                copyStream(uIn, cOut, client);
                try {
                    tUp.join(2000);
                } catch (InterruptedException ignore) {
                }
            } catch (Throwable ignore) {
            } finally {
                closeQuietly(upstream);
                closeQuietly(client);
            }
        }

        private static void readFully(InputStream in, byte[] buf) throws IOException {
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) {
                    throw new IOException("EOF");
                }
                off += n;
            }
        }

        private static void copyStream(InputStream in, OutputStream out, Socket targetToShutdown) {
            try {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (Throwable ignore) {
            } finally {
                try {
                    targetToShutdown.shutdownOutput();
                } catch (Throwable ignore) {
                }
            }
        }

        private static void closeQuietly(Socket s) {
            if (s != null) {
                try {
                    s.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }
}
