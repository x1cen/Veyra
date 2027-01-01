package org.veyra.client.dnstunnel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Parallel UDP DNS resolver prober and Auto-Tune recommender.
 * Measures real multi-packet reliability, median RTT, EDNS0/TXT support, and safe QNAME length
 * across active network/ISP DNS servers, user resolvers, and public candidates, then recommends
 * optimal resolvers, maxQnameLen, maxPayload, and RPS.
 */
public final class VeyraDnsProber {

    public static final List<String> DEFAULT_CANDIDATES = Collections.unmodifiableList(Arrays.asList(
            "8.8.8.8:53",
            "1.1.1.1:53",
            "9.9.9.9:53",
            "208.67.222.222:53",
            "8.8.4.4:53",
            "1.0.0.1:53",
            "4.2.2.4:53",
            "77.88.8.8:53"
    ));

    public static final class AutoTuneResult {
        public final List<VeyraDnsBridge.ProbeResult> allResults;
        public final List<VeyraDnsBridge.ProbeResult> workingResolvers;
        public final int recommendedMaxQnameLen;
        public final int recommendedMaxPayload;
        public final int recommendedRps;
        public final int bestRttMs;

        public AutoTuneResult(
                List<VeyraDnsBridge.ProbeResult> allResults,
                List<VeyraDnsBridge.ProbeResult> workingResolvers,
                int recommendedMaxQnameLen,
                int recommendedMaxPayload,
                int recommendedRps,
                int bestRttMs) {
            this.allResults = allResults;
            this.workingResolvers = workingResolvers;
            this.recommendedMaxQnameLen = recommendedMaxQnameLen;
            this.recommendedMaxPayload = recommendedMaxPayload;
            this.recommendedRps = recommendedRps;
            this.bestRttMs = bestRttMs;
        }
    }

    private VeyraDnsProber() {
    }

    /**
     * Discovers the active Android network's DNS servers (Wi-Fi / cellular ISP resolvers),
     * which are often the fastest and least restricted UDP DNS path on censored networks.
     */
    public static List<String> getSystemDnsResolvers(Context context) {
        List<String> out = new ArrayList<>();
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return out;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return out;
            }
            Network active = cm.getActiveNetwork();
            if (active == null) {
                return out;
            }
            LinkProperties lp = cm.getLinkProperties(active);
            if (lp == null) {
                return out;
            }
            List<InetAddress> servers = lp.getDnsServers();
            if (servers == null) {
                return out;
            }
            for (InetAddress addr : servers) {
                if (addr == null || addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
                    continue;
                }
                String host = addr.getHostAddress();
                if (host == null || host.isEmpty()) {
                    continue;
                }
                int pct = host.indexOf('%');
                if (pct > 0) {
                    host = host.substring(0, pct);
                }
                if (addr instanceof Inet6Address) {
                    out.add("[" + host + "]:53");
                } else {
                    out.add(host + ":53");
                }
            }
        } catch (Throwable ignore) {
        }
        return out;
    }

    public static AutoTuneResult probeAndAutoTune(
            List<String> candidates,
            String domain,
            String protocol,
            int timeoutMs) {
        return probeAndAutoTune(null, candidates, domain, protocol, timeoutMs);
    }

    public static AutoTuneResult probeAndAutoTune(
            Context context,
            List<String> candidates,
            String domain,
            String protocol,
            int timeoutMs) {
        Set<String> unique = new LinkedHashSet<>();
        for (String sys : getSystemDnsResolvers(context)) {
            if (sys != null && !sys.trim().isEmpty()) {
                unique.add(normalizeResolver(sys.trim()));
            }
        }
        if (candidates != null) {
            for (String c : candidates) {
                if (c != null && !c.trim().isEmpty()) {
                    unique.add(normalizeResolver(c.trim()));
                }
            }
        }
        if (unique.isEmpty()) {
            unique.addAll(DEFAULT_CANDIDATES);
        }

        final String probeDomain = (domain != null && !domain.trim().isEmpty())
                ? domain.trim() : "example.com";
        final int effectiveTimeout = Math.max(500, Math.min(8000, timeoutMs));
        final boolean useNative = VeyraDnsBridge.isAvailable();

        int poolSize = Math.min(8, Math.max(1, unique.size()));
        ExecutorService exec = Executors.newFixedThreadPool(poolSize);
        List<VeyraDnsBridge.ProbeResult> results = new ArrayList<>();
        try {
            List<Future<VeyraDnsBridge.ProbeResult>> futures = new ArrayList<>();
            for (final String res : unique) {
                futures.add(exec.submit((Callable<VeyraDnsBridge.ProbeResult>) () ->
                        useNative
                                ? VeyraDnsBridge.probeResolver(res, probeDomain, effectiveTimeout)
                                : probeResolverJavaFallback(res, probeDomain, effectiveTimeout)
                ));
            }
            for (Future<VeyraDnsBridge.ProbeResult> f : futures) {
                try {
                    VeyraDnsBridge.ProbeResult r = f.get();
                    if (r != null) {
                        results.add(r);
                    }
                } catch (Throwable ignore) {
                }
            }
        } finally {
            exec.shutdownNow();
        }

        Collections.sort(results, new Comparator<VeyraDnsBridge.ProbeResult>() {
            @Override
            public int compare(VeyraDnsBridge.ProbeResult a, VeyraDnsBridge.ProbeResult b) {
                int sa = score(a);
                int sb = score(b);
                if (sa != sb) {
                    return Integer.compare(sb, sa);
                }
                return Integer.compare(a.rttMs, b.rttMs);
            }

            private int score(VeyraDnsBridge.ProbeResult r) {
                if (!r.reachable) return 0;
                int s = 10;
                if (r.supportsTxt) s += 40;
                // Strongly reward zero-loss resolvers over lossy ones.
                int rate = r.successRatePercent();
                s += (rate / 5); // 0..20
                if (rate == 100) s += 10;
                if (r.supportsEdns0) s += 8;
                if (r.maxQnameLen >= 220) {
                    s += 8;
                } else if (r.maxQnameLen >= 160) {
                    s += 5;
                } else if (r.maxQnameLen >= 120) {
                    s += 2;
                }
                return s;
            }
        });

        List<VeyraDnsBridge.ProbeResult> working = new ArrayList<>();
        for (VeyraDnsBridge.ProbeResult r : results) {
            if (r.reachable && r.supportsTxt) {
                working.add(r);
            }
        }

        int bestRtt = working.isEmpty() ? 0 : working.get(0).rttMs;
        int minSafeQname = 101;
        if (!working.isEmpty()) {
            int topCount = Math.min(3, working.size());
            minSafeQname = 220;
            for (int i = 0; i < topCount; i++) {
                int q = working.get(i).maxQnameLen;
                if (q >= 63 && q < minSafeQname) {
                    minSafeQname = q;
                }
            }
            minSafeQname = Math.max(101, Math.min(220, minSafeQname));
        }

        int recPayload = estimateSafePayload(probeDomain, protocol, minSafeQname);
        int recRps = 0;
        if (bestRtt > 220) {
            recRps = 40;
        } else if (bestRtt > 100) {
            recRps = 80;
        }

        return new AutoTuneResult(results, working, minSafeQname, recPayload, recRps, bestRtt);
    }

    private static int estimateSafePayload(String domain, String protocol, int maxQnameLen) {
        String dom = domain.trim();
        while (dom.endsWith(".")) {
            dom = dom.substring(0, dom.length() - 1);
        }
        if (VeyraDnsProfile.PROTOCOL_SLIPSTREAM.equals(protocol)) {
            int mtu = ((240 - dom.length()) * 5) / 8;
            return Math.max(129, Math.min(145, mtu));
        }
        int domainWire = dom.length() + 2;
        int avail = Math.max(0, maxQnameLen - domainWire);
        int b32Cap = (avail * 63) / 64;
        int rawCap = (b32Cap * 5) / 8;
        int overhead = VeyraDnsProfile.PROTOCOL_VAYDNS.equals(protocol) ? 3 : 13;
        return Math.max(0, rawCap - overhead);
    }

    private static String normalizeResolver(String raw) {
        if (raw.startsWith("[")) {
            return raw.contains("]:") ? raw : raw + ":53";
        }
        if (raw.indexOf(':') < 0) {
            return raw + ":53";
        }
        return raw;
    }

    /**
     * Pure-Java multi-probe UDP TXT+EDNS0 fallback prober used if native library is not loaded.
     */
    private static VeyraDnsBridge.ProbeResult probeResolverJavaFallback(
            String resolver, String domain, int timeoutMs) {
        VeyraDnsBridge.ProbeResult res = new VeyraDnsBridge.ProbeResult();
        res.resolver = resolver;
        res.probesSent = 0;
        res.successCount = 0;
        try {
            String host = resolver;
            int port = 53;
            int lastColon = resolver.lastIndexOf(':');
            if (resolver.startsWith("[")) {
                int endBracket = resolver.indexOf(']');
                host = resolver.substring(1, endBracket);
                if (endBracket + 2 <= resolver.length() && resolver.charAt(endBracket + 1) == ':') {
                    port = Integer.parseInt(resolver.substring(endBracket + 2));
                }
            } else if (lastColon > 0 && resolver.indexOf(':') == lastColon) {
                host = resolver.substring(0, lastColon);
                port = Integer.parseInt(resolver.substring(lastColon + 1));
            }

            InetAddress addr = InetAddress.getByName(host);
            Random rnd = new Random();
            int perProbeTimeout = Math.max(400, Math.min(1200, timeoutMs));
            List<Integer> rtts = new ArrayList<>(3);

            try (DatagramSocket sock = new DatagramSocket()) {
                sock.setSoTimeout(perProbeTimeout);
                byte[] buf = new byte[2048];
                for (int attempt = 0; attempt < 3; attempt++) {
                    if (attempt > 0) {
                        try {
                            Thread.sleep(35L);
                        } catch (InterruptedException ignore) {
                        }
                    }
                    int txId = rnd.nextInt(0xFFFF);
                    String qname = "p" + Integer.toHexString(txId) + attempt + "." + domain;
                    byte[] packet = buildTxtEdns0Query(txId, qname, 1232);
                    res.probesSent++;
                    long startNs = System.nanoTime();
                    try {
                        sock.send(new DatagramPacket(packet, packet.length, addr, port));
                        DatagramPacket resp = new DatagramPacket(buf, buf.length);
                        sock.receive(resp);
                        long elapsedMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
                        if (resp.getLength() >= 12) {
                            int respId = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
                            if (respId == txId) {
                                int flags = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                                int rcode = flags & 0x0F;
                                boolean ok = (rcode == 0 || rcode == 3);
                                res.reachable = true;
                                if (ok) {
                                    res.supportsTxt = true;
                                    res.supportsEdns0 = true;
                                }
                                res.successCount++;
                                rtts.add((int) Math.min(60000L, elapsedMs));
                            }
                        }
                    } catch (Throwable ignore) {
                        if (attempt == 1 && res.successCount == 0) {
                            break;
                        }
                    }
                }
            }

            if (!rtts.isEmpty()) {
                Collections.sort(rtts);
                res.rttMs = rtts.get(rtts.size() / 2);
                res.maxQnameLen = res.supportsTxt ? 160 : 101;
            } else {
                res.reachable = false;
                res.error = "Timeout";
            }
        } catch (Throwable t) {
            res.reachable = false;
            res.error = t.getMessage() != null ? t.getMessage() : "Timeout";
        }
        return res;
    }

    private static byte[] buildTxtEdns0Query(int id, String fqdn, int edns0) {
        String clean = fqdn.trim();
        while (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        String[] labels = clean.split("\\.");
        int qnameLen = 1;
        for (String l : labels) {
            qnameLen += 1 + l.length();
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
        out[p++] = 0x00; // ANCOUNT=0
        out[p++] = 0x00;
        out[p++] = 0x00; // NSCOUNT=0
        out[p++] = 0x00;
        out[p++] = 0x01; // ARCOUNT=1 (OPT)

        for (String l : labels) {
            byte[] b = l.getBytes(StandardCharsets.US_ASCII);
            out[p++] = (byte) b.length;
            System.arraycopy(b, 0, out, p, b.length);
            p += b.length;
        }
        out[p++] = 0x00;

        out[p++] = 0x00;
        out[p++] = 0x10; // QTYPE=TXT (16)
        out[p++] = 0x00;
        out[p++] = 0x01; // QCLASS=IN

        // OPT pseudo-RR
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x29; // TYPE=OPT (41)
        out[p++] = (byte) ((edns0 >> 8) & 0xFF);
        out[p++] = (byte) (edns0 & 0xFF);
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p++] = 0x00;
        out[p] = 0x00;
        return out;
    }
}
