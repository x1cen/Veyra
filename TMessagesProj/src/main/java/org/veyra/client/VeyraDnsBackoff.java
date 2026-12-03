package org.veyra.client;

import android.os.SystemClock;

import java.util.HashMap;

// Veyra: back-off for host names that failed to resolve (proxy hosts, resolved through
// ConnectionsManager.getHostByName).
//
// Upstream reports a failed lookup to the native layer right away, and the connection reconnects at once.
// When the lookup itself fails within milliseconds (host blocked or gone, DNS unreachable), that turns
// into a busy loop: a user's network log showed ~4,000 "can't resolve host ... via delegate" failures per
// second for minutes, which burns battery and wrote ~250 MB of logs in 3 hours.
//
// After a failure the host gets a short window (1 s, doubling up to MAX_DELAY_MS) during which new lookups
// are answered "failed" only when the window ends, instead of instantly. A successful lookup clears it.
// Only touched on the UI thread, like the upstream code around it.
public final class VeyraDnsBackoff {

    private static final long FIRST_DELAY_MS = 1000;
    private static final long MAX_DELAY_MS = 5000;

    // host -> {time of the last real failure, current window length}
    private static final HashMap<String, long[]> failures = new HashMap<>();

    private VeyraDnsBackoff() {
    }

    // How long to wait before reporting a failure for this host again; 0 when a real lookup may run.
    public static long remainingDelay(String host) {
        long[] s = failures.get(host);
        if (s == null) {
            return 0;
        }
        long left = s[0] + s[1] - SystemClock.elapsedRealtime();
        return Math.max(0, left);
    }

    public static void onFailed(String host) {
        long now = SystemClock.elapsedRealtime();
        long[] s = failures.get(host);
        if (s == null) {
            failures.put(host, new long[]{now, FIRST_DELAY_MS});
        } else {
            s[0] = now;
            s[1] = Math.min(s[1] * 2, MAX_DELAY_MS);
        }
    }

    public static void onResolved(String host) {
        failures.remove(host);
    }
}
