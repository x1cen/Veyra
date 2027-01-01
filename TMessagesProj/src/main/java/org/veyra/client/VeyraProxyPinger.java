package org.veyra.client;

import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;
import org.veyra.client.dnstunnel.VeyraDnsProxy;
import org.veyra.client.dnstunnel.VeyraDnsTunnelManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Multi-stage deep proxy reachability and stability verifier invoked from
 * {@link org.telegram.ui.ProxyListActivity}'s ActionBar ping button.
 *
 * Unlike Telegram's single-shot cached check, this performs:
 * - Fresh (non-cached) multi-probe Telegram DC handshakes for SOCKS5, MTProto, WEB, and
 *   running DNS tunnels (initial probe + confirmation probe + tie-breaker on transient loss)
 *   to verify the proxy actually sustains traffic instead of dropping right after connect.
 * - Real wire-level DNS TXT/EDNS0/QNAME/DoH/DoT probes for inactive DNS tunnel proxies.
 * - Jitter & stability classification (Verified / Unstable / Failed reason) and quality-first sorting.
 */
public final class VeyraProxyPinger {

    public static final int STATUS_UNKNOWN = 0;
    public static final int STATUS_VERIFIED = 1;
    public static final int STATUS_UNSTABLE = 2;
    public static final int STATUS_FAILED = 3;

    public static final class VerifyRecord {
        public final int status;
        public final long medianPingMs;
        public final long jitterMs;
        public final String label;
        public final long checkedAtMs;

        VerifyRecord(int status, long medianPingMs, long jitterMs, String label) {
            this.status = status;
            this.medianPingMs = medianPingMs;
            this.jitterMs = jitterMs;
            this.label = label != null ? label : "";
            this.checkedAtMs = SystemClock.elapsedRealtime();
        }
    }

    public static final class Summary {
        public final int total;
        public final int verified;
        public final int unstable;
        public final long bestPingMs;

        Summary(int total, int verified, int unstable, long bestPingMs) {
            this.total = total;
            this.verified = verified;
            this.unstable = unstable;
            this.bestPingMs = bestPingMs;
        }
    }

    private static final long CONFIRM_GAP_MS = 220L;
    private static final long RETRY_GAP_MS = 300L;
    private static final long RECORD_TTL_MS = 10 * 60_000L;
    private static final int MAX_CONCURRENT = 4;

    private static final Map<String, VerifyRecord> RECORDS = new ConcurrentHashMap<>();
    private static final AtomicInteger GENERATION = new AtomicInteger(0);
    private static volatile boolean running;

    private VeyraProxyPinger() {
    }

    public static boolean isRunning() {
        return running;
    }

    public static void cancel() {
        GENERATION.incrementAndGet();
        running = false;
    }

    /** Returns a short suffix (e.g. "Verified", "Unstable", "TXT blocked") for TextDetailProxyCell, or empty string. */
    public static String getStatusSuffix(SharedConfig.ProxyInfo info) {
        VerifyRecord r = getFreshRecord(info);
        if (r == null || r.label.isEmpty()) {
            return "";
        }
        return r.label;
    }

    /** Returns a sorting quality tier: 0 = Verified, 1 = Available/Unstable, 2 = Unavailable. */
    public static int getSortTier(SharedConfig.ProxyInfo info) {
        if (info == null || !info.available) {
            return 2;
        }
        VerifyRecord r = getFreshRecord(info);
        if (r == null) {
            return 1;
        }
        if (r.status == STATUS_VERIFIED) {
            return 0;
        }
        if (r.status == STATUS_UNSTABLE) {
            return 1;
        }
        return 2;
    }

    /** Sorts proxies with active proxy pinned first, then Verified -> Unstable -> Unavailable by ping. */
    public static void sortProxies(List<SharedConfig.ProxyInfo> list, boolean keepOriginalOrderWhileChecking) {
        if (list == null || list.size() <= 1) {
            return;
        }
        Collections.sort(list, (o1, o2) -> {
            if (SharedConfig.currentProxy == o1 && SharedConfig.currentProxy != o2) {
                return -1;
            }
            if (SharedConfig.currentProxy == o2 && SharedConfig.currentProxy != o1) {
                return 1;
            }
            if (keepOriginalOrderWhileChecking) {
                return Integer.compare(SharedConfig.proxyList.indexOf(o1), SharedConfig.proxyList.indexOf(o2));
            }
            int t1 = getSortTier(o1);
            int t2 = getSortTier(o2);
            if (t1 != t2) {
                return Integer.compare(t1, t2);
            }
            long p1 = o1.ping > 0 ? o1.ping : Long.MAX_VALUE;
            long p2 = o2.ping > 0 ? o2.ping : Long.MAX_VALUE;
            return Long.compare(p1, p2);
        });
    }

    /**
     * Deep-verifies every proxy in {@code targets}. Runs on UI thread and invokes callbacks on UI thread.
     */
    public static void verifyAll(
            int account,
            List<SharedConfig.ProxyInfo> targets,
            Runnable onProxyUpdated,
            Consumer<Summary> onFinished
    ) {
        if (targets == null || targets.isEmpty()) {
            running = false;
            if (onFinished != null) {
                onFinished.accept(new Summary(0, 0, 0, 0));
            }
            return;
        }

        final int gen = GENERATION.incrementAndGet();
        running = true;

        final List<SharedConfig.ProxyInfo> snapshot = new ArrayList<>(targets);
        final List<SharedConfig.ProxyInfo> standardQueue = new ArrayList<>();
        final List<SharedConfig.ProxyInfo> webQueue = new ArrayList<>();

        for (SharedConfig.ProxyInfo info : snapshot) {
            if (info == null || info.settings == null) {
                continue;
            }
            RECORDS.remove(proxyKey(info));
            info.availableCheckTime = 0;
            info.checking = true;
            if (info.settings.getType() == ProxySettings.Type.WEB) {
                webQueue.add(info);
            } else {
                standardQueue.add(info);
            }
        }
        if (onProxyUpdated != null) {
            onProxyUpdated.run();
        }

        final int total = standardQueue.size() + webQueue.size();
        if (total == 0) {
            running = false;
            if (onFinished != null) {
                onFinished.accept(new Summary(0, 0, 0, 0));
            }
            return;
        }

        final AtomicInteger remaining = new AtomicInteger(total);
        final AtomicInteger verifiedCount = new AtomicInteger(0);
        final AtomicInteger unstableCount = new AtomicInteger(0);
        final long[] bestPing = {Long.MAX_VALUE};
        final AtomicInteger stdIndex = new AtomicInteger(0);

        final Runnable checkDone = () -> {
            if (gen != GENERATION.get()) {
                return;
            }
            if (onProxyUpdated != null) {
                onProxyUpdated.run();
            }
            if (remaining.decrementAndGet() == 0) {
                running = false;
                long best = bestPing[0] < Long.MAX_VALUE ? bestPing[0] : 0;
                if (onFinished != null) {
                    onFinished.accept(new Summary(total, verifiedCount.get(), unstableCount.get(), best));
                }
            }
        };

        final Consumer<SharedConfig.ProxyInfo> finishOne = info -> {
            if (gen != GENERATION.get()) {
                return;
            }
            VerifyRecord r = RECORDS.get(proxyKey(info));
            if (r != null && info.available) {
                if (r.status == STATUS_VERIFIED) {
                    verifiedCount.incrementAndGet();
                } else if (r.status == STATUS_UNSTABLE) {
                    unstableCount.incrementAndGet();
                }
                if (info.ping > 0 && info.ping < bestPing[0]) {
                    bestPing[0] = info.ping;
                }
            }
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyCheckDone, info);
            checkDone.run();
        };

        // Run standard & DNS proxies with bounded concurrency (up to MAX_CONCURRENT).
        final Runnable[] pumpStandard = new Runnable[1];
        pumpStandard[0] = () -> {
            if (gen != GENERATION.get()) {
                return;
            }
            int idx = stdIndex.getAndIncrement();
            if (idx >= standardQueue.size()) {
                return;
            }
            SharedConfig.ProxyInfo info = standardQueue.get(idx);
            verifySingleProxy(account, gen, info, () -> {
                finishOne.accept(info);
                pumpStandard[0].run();
            });
        };

        int workers = Math.min(MAX_CONCURRENT, standardQueue.size());
        for (int w = 0; w < workers; w++) {
            pumpStandard[0].run();
        }

        // Serialize WEB proxy checks so WebProxyConnectionTester's single local bridge never collides.
        if (!webQueue.isEmpty()) {
            final AtomicInteger webIndex = new AtomicInteger(0);
            final Runnable[] pumpWeb = new Runnable[1];
            pumpWeb[0] = () -> {
                if (gen != GENERATION.get()) {
                    return;
                }
                int idx = webIndex.getAndIncrement();
                if (idx >= webQueue.size()) {
                    return;
                }
                SharedConfig.ProxyInfo info = webQueue.get(idx);
                verifySingleProxy(account, gen, info, () -> {
                    finishOne.accept(info);
                    pumpWeb[0].run();
                });
            };
            pumpWeb[0].run();
        }
    }

    private static void verifySingleProxy(
            int account,
            int gen,
            SharedConfig.ProxyInfo info,
            Runnable onComplete
    ) {
        if (gen != GENERATION.get()) {
            return;
        }
        ProxySettings settings = info.settings;
        if (settings == null || !settings.isValid()) {
            applyResult(info, false, 0, new VerifyRecord(STATUS_FAILED, 0, 0, "Invalid"));
            onComplete.run();
            return;
        }

        // Inactive DNS tunnels get a real wire-level DNS TXT/EDNS0/QNAME/DoH/DoT verification.
        if (VeyraDnsProxy.isDnsType(settings.getType()) && !isRunningDnsProxy(settings)) {
            Utilities.globalQueue.postRunnable(() -> {
                VeyraDnsTunnelManager.DnsDeepProbeResult res = VeyraDnsTunnelManager.deepProbeInactiveProxy(settings);
                AndroidUtilities.runOnUIThread(() -> {
                    if (gen != GENERATION.get()) {
                        return;
                    }
                    if (res.reachable && res.verified) {
                        applyResult(info, true, res.rttMs, new VerifyRecord(STATUS_VERIFIED, res.rttMs, 0, "Verified"));
                    } else if (res.reachable) {
                        String lbl = !res.reason.isEmpty() ? res.reason : "Unstable";
                        applyResult(info, true, res.rttMs, new VerifyRecord(STATUS_UNSTABLE, res.rttMs, 0, lbl));
                    } else {
                        String lbl = !res.reason.isEmpty() ? res.reason : "Unreachable";
                        applyResult(info, false, 0, new VerifyRecord(STATUS_FAILED, 0, 0, lbl));
                    }
                    onComplete.run();
                });
            });
            return;
        }

        // SOCKS5, MTProto, WEB, and currently-active DNS tunnel: multi-probe Telegram DC handshake.
        runDcProbe(account, settings, t1 -> {
            if (gen != GENERATION.get()) {
                return;
            }
            if (t1 > 0) {
                // Stage 2: confirmation probe to prove stability & measure jitter.
                AndroidUtilities.runOnUIThread(() -> {
                    if (gen != GENERATION.get()) {
                        return;
                    }
                    runDcProbe(account, settings, t2 -> {
                        if (gen != GENERATION.get()) {
                            return;
                        }
                        if (t2 > 0) {
                            long avg = Math.max(1L, (t1 + t2) / 2L);
                            long jitter = Math.abs(t2 - t1);
                            boolean highJitter = jitter > 1200L && Math.max(t1, t2) > 2500L;
                            if (highJitter) {
                                applyResult(info, true, avg, new VerifyRecord(STATUS_UNSTABLE, avg, jitter, "High jitter"));
                            } else {
                                applyResult(info, true, avg, new VerifyRecord(STATUS_VERIFIED, avg, jitter, "Verified"));
                            }
                            onComplete.run();
                        } else {
                            // Stage 3 tie-breaker: 1 of 2 failed -> re-test once before trusting or rejecting.
                            AndroidUtilities.runOnUIThread(() -> {
                                if (gen != GENERATION.get()) {
                                    return;
                                }
                                runDcProbe(account, settings, t3 -> {
                                    if (gen != GENERATION.get()) {
                                        return;
                                    }
                                    if (t3 > 0) {
                                        long avg = Math.max(1L, (t1 + t3) / 2L);
                                        applyResult(info, true, avg, new VerifyRecord(STATUS_UNSTABLE, avg, Math.abs(t3 - t1), "Unstable"));
                                    } else {
                                        applyResult(info, false, 0, new VerifyRecord(STATUS_FAILED, 0, 0, "Dropped"));
                                    }
                                    onComplete.run();
                                });
                            }, RETRY_GAP_MS);
                        }
                    });
                }, CONFIRM_GAP_MS);
            } else {
                // Stage 1 failed: retry once in case of transient packet loss.
                AndroidUtilities.runOnUIThread(() -> {
                    if (gen != GENERATION.get()) {
                        return;
                    }
                    runDcProbe(account, settings, tRetry -> {
                        if (gen != GENERATION.get()) {
                            return;
                        }
                        if (tRetry > 0) {
                            // Require confirmation after an initial miss so flaky proxies don't masquerade as solid.
                            AndroidUtilities.runOnUIThread(() -> {
                                if (gen != GENERATION.get()) {
                                    return;
                                }
                                runDcProbe(account, settings, tConfirm -> {
                                    if (gen != GENERATION.get()) {
                                        return;
                                    }
                                    if (tConfirm > 0) {
                                        long avg = Math.max(1L, (tRetry + tConfirm) / 2L);
                                        applyResult(info, true, avg, new VerifyRecord(STATUS_UNSTABLE, avg, Math.abs(tConfirm - tRetry), "Unstable"));
                                    } else {
                                        applyResult(info, false, 0, new VerifyRecord(STATUS_FAILED, 0, 0, "Dropped"));
                                    }
                                    onComplete.run();
                                });
                            }, CONFIRM_GAP_MS);
                        } else {
                            applyResult(info, false, 0, new VerifyRecord(STATUS_FAILED, 0, 0, "Unreachable"));
                            onComplete.run();
                        }
                    });
                }, RETRY_GAP_MS);
            }
        });
    }

    private static void runDcProbe(int account, ProxySettings settings, Consumer<Long> callback) {
        ConnectionsManager.getInstance(account).checkProxy(settings, time ->
                AndroidUtilities.runOnUIThread(() -> callback.accept(time)));
    }

    private static boolean isRunningDnsProxy(ProxySettings settings) {
        SharedConfig.ProxyInfo current = SharedConfig.currentProxy;
        return current != null
                && settings.equals(current.settings)
                && SharedConfig.isProxyEnabled()
                && VeyraDnsTunnelManager.isActive();
    }

    private static void applyResult(SharedConfig.ProxyInfo info, boolean available, long ping, VerifyRecord record) {
        info.availableCheckTime = SystemClock.elapsedRealtime();
        info.checking = false;
        info.available = available;
        info.ping = available ? Math.max(1L, ping) : 0;
        RECORDS.put(proxyKey(info), record);
    }

    private static VerifyRecord getFreshRecord(SharedConfig.ProxyInfo info) {
        if (info == null) {
            return null;
        }
        VerifyRecord r = RECORDS.get(proxyKey(info));
        if (r == null) {
            return null;
        }
        if (SystemClock.elapsedRealtime() - r.checkedAtMs > RECORD_TTL_MS) {
            RECORDS.remove(proxyKey(info));
            return null;
        }
        return r;
    }

    private static String proxyKey(SharedConfig.ProxyInfo info) {
        if (info == null || info.settings == null) {
            return "";
        }
        ProxySettings s = info.settings;
        return ProxySettings.typeToInt(s.getType()) + "|" + s.getAddress() + "|" + s.getPort() + "|" + s.getSecret();
    }
}
