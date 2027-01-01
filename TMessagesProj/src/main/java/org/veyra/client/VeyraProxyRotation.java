package org.veyra.client;

import android.content.SharedPreferences;
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.ProxyRotationController;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;
import org.veyra.client.dnstunnel.VeyraDnsProxy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Smart proxy auto-switcher replacing Telegram's naive first-responder rotation logic.
 *
 * Improvements over upstream {@link ProxyRotationController}:
 * - Fixes the upstream {@code !isProxyEnabled && !proxyRotationEnabled} guard bug.
 * - Watches both {@code ConnectionStateConnectingToProxy} and {@code ConnectionStateConnecting},
 *   while pausing cleanly on {@code ConnectionStateWaitingForNetwork} and resetting cooldowns
 *   when connectivity returns.
 * - Gives native DNS tunnels (DNSTT / Slipstream / NoizDNS / VayDNS) a minimum startup grace
 *   window so handshakes are not aborted prematurely.
 * - Tracks per-proxy exponential failure cooldowns (30s -> 60s -> 120s -> 240s -> 300s) and
 *   smoothed EMA latency to prevent ping-ponging back to flaky or recently-dead proxies.
 * - Collects parallel candidate checks during a short comparison window (1.5s after the first
 *   working candidate, or until all pending checks finish) and switches to the highest-scoring
 *   proxy instead of blindly picking whichever packet returned first.
 * - Re-arms the watchdog after switching and runs a backoff retry sweep (10s -> 20s -> 30s)
 *   if all proxies transiently fail.
 */
public final class VeyraProxyRotation implements NotificationCenter.NotificationCenterDelegate {

    private static final VeyraProxyRotation INSTANCE = new VeyraProxyRotation();

    private static final long FRESH_CHECK_MS = 20_000L;
    private static final long DNS_MIN_GRACE_MS = 20_000L;
    private static final long CANDIDATE_WAIT_WINDOW_MS = 1_500L;
    private static final long ROUND_MAX_WAIT_MS = 12_000L;
    private static final long BASE_COOLDOWN_MS = 30_000L;
    private static final long MAX_COOLDOWN_MS = 300_000L;
    private static final long STABILITY_BONUS_WINDOW_MS = 30 * 60_000L;
    private static final long FAILURE_PENALTY_MS = 350L;
    private static final long[] RETRY_BACKOFF_MS = {10_000L, 20_000L, 30_000L};

    private static final class ProxyHealth {
        int consecutiveFailures;
        long cooldownUntilMs;
        long emaPingMs;
        long lastConnectedAtMs;
        long lastFailAtMs;
    }

    private final Map<String, ProxyHealth> healthMap = new HashMap<>();

    private boolean initialized;
    private boolean internalSwitchInProgress;
    private boolean timerScheduled;
    private boolean checkingRoundActive;
    private boolean selectionWindowScheduled;
    private boolean wasWaitingForNetwork;
    private int activeRoundId;
    private int pendingChecks;
    private int retryAttempt;

    private final Runnable startCheckRoundRunnable = () -> {
        timerScheduled = false;
        startCheckRound();
    };

    private final Runnable finalizeSelectionRunnable = () -> {
        selectionWindowScheduled = false;
        evaluateAndSwitch(activeRoundId, true);
    };

    private final Runnable roundTimeoutRunnable = () -> {
        selectionWindowScheduled = false;
        evaluateAndSwitch(activeRoundId, true);
    };

    private VeyraProxyRotation() {
    }

    public static VeyraProxyRotation getInstance() {
        return INSTANCE;
    }

    public void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            NotificationCenter.getInstance(i).addObserver(this, NotificationCenter.didUpdateConnectionState);
        }
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxyCheckDone);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxySettingsChanged);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.proxyCheckDone) {
            if (args != null && args.length > 0 && args[0] instanceof SharedConfig.ProxyInfo) {
                onExternalProxyCheckDone((SharedConfig.ProxyInfo) args[0]);
            }
        } else if (id == NotificationCenter.proxySettingsChanged) {
            onProxySettingsChanged();
        } else if (id == NotificationCenter.didUpdateConnectionState && account == UserConfig.selectedAccount) {
            onConnectionStateChanged(account);
        }
    }

    private void onProxySettingsChanged() {
        if (internalSwitchInProgress) {
            return;
        }
        cancelAllPending();
        retryAttempt = 0;
        pruneStaleHealthEntries();

        // User explicitly picked or edited the current proxy: clear its cooldown so it gets a fair attempt.
        SharedConfig.ProxyInfo current = SharedConfig.currentProxy;
        if (current != null) {
            ProxyHealth h = getOrCreateHealth(current);
            h.cooldownUntilMs = 0;
            h.consecutiveFailures = 0;
        }

        // If proxy rotation is active and we are already stuck connecting, arm the watchdog.
        if (canRotate()) {
            int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
            if (isConnectingState(state)) {
                scheduleCheckRound(effectiveGraceDelayMs());
            }
        }
    }

    private void onConnectionStateChanged(int account) {
        if (!canRotate()) {
            cancelAllPending();
            retryAttempt = 0;
            return;
        }

        int state = ConnectionsManager.getInstance(account).getConnectionState();
        if (state == ConnectionsManager.ConnectionStateWaitingForNetwork) {
            wasWaitingForNetwork = true;
            cancelAllPending();
            retryAttempt = 0;
            return;
        }

        if (state == ConnectionsManager.ConnectionStateConnected
                || state == ConnectionsManager.ConnectionStateUpdating) {
            wasWaitingForNetwork = false;
            cancelAllPending();
            retryAttempt = 0;
            SharedConfig.ProxyInfo current = SharedConfig.currentProxy;
            if (current != null) {
                ProxyHealth h = getOrCreateHealth(current);
                h.consecutiveFailures = 0;
                h.cooldownUntilMs = 0;
                h.lastConnectedAtMs = SystemClock.elapsedRealtime();
            }
            return;
        }

        if (isConnectingState(state)) {
            if (wasWaitingForNetwork) {
                wasWaitingForNetwork = false;
                clearAllCooldowns();
            }
            if (!checkingRoundActive && !timerScheduled) {
                scheduleCheckRound(effectiveGraceDelayMs());
            }
        }
    }

    private void onExternalProxyCheckDone(SharedConfig.ProxyInfo info) {
        if (info == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        ProxyHealth h = getOrCreateHealth(info);
        if (info.available && info.ping > 0) {
            updateEmaPing(h, info.ping);
        } else if (!info.available && info.availableCheckTime > 0) {
            // Only penalize if it wasn't just recorded by our own round callback.
            if (now - h.lastFailAtMs > 1_000L) {
                recordFailure(h, now);
            }
        }
    }

    private void startCheckRound() {
        if (!canRotate()) {
            cancelAllPending();
            return;
        }

        int currentAccount = UserConfig.selectedAccount;
        int state = ConnectionsManager.getInstance(currentAccount).getConnectionState();
        if (!isConnectingState(state)) {
            cancelAllPending();
            return;
        }

        long now = SystemClock.elapsedRealtime();
        SharedConfig.ProxyInfo failedCurrent = SharedConfig.currentProxy;
        if (failedCurrent != null) {
            recordFailure(getOrCreateHealth(failedCurrent), now);
        }

        List<SharedConfig.ProxyInfo> candidates = selectCandidates(failedCurrent, now);
        if (candidates.isEmpty()) {
            scheduleRetrySweep();
            return;
        }

        final int roundId = ++activeRoundId;
        checkingRoundActive = true;
        selectionWindowScheduled = false;
        pendingChecks = 0;

        int freshAvailableCount = 0;
        for (int i = 0; i < candidates.size(); i++) {
            final SharedConfig.ProxyInfo proxyInfo = candidates.get(i);
            boolean isFresh = proxyInfo.availableCheckTime > 0
                    && (now - proxyInfo.availableCheckTime) < FRESH_CHECK_MS;

            if (proxyInfo.available && isFresh && !proxyInfo.checking) {
                freshAvailableCount++;
                continue;
            }
            if (proxyInfo.checking) {
                // Already being checked; wait briefly for its result too.
                continue;
            }

            pendingChecks++;
            proxyInfo.checking = true;
            ConnectionsManager.getInstance(currentAccount).checkProxy(proxyInfo.settings, time -> AndroidUtilities.runOnUIThread(() -> {
                long doneNow = SystemClock.elapsedRealtime();
                proxyInfo.availableCheckTime = doneNow;
                proxyInfo.checking = false;
                ProxyHealth h = getOrCreateHealth(proxyInfo);
                if (time == -1) {
                    proxyInfo.available = false;
                    proxyInfo.ping = 0;
                    recordFailure(h, doneNow);
                } else {
                    proxyInfo.ping = time;
                    proxyInfo.available = true;
                    h.consecutiveFailures = 0;
                    h.cooldownUntilMs = 0;
                    updateEmaPing(h, time);
                }
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyCheckDone, proxyInfo);
                onRoundCheckComplete(roundId, proxyInfo);
            }));
        }

        if (pendingChecks == 0) {
            evaluateAndSwitch(roundId, true);
            return;
        }

        AndroidUtilities.cancelRunOnUIThread(roundTimeoutRunnable);
        AndroidUtilities.runOnUIThread(roundTimeoutRunnable, ROUND_MAX_WAIT_MS);

        if (freshAvailableCount > 0) {
            scheduleSelectionWindow();
        }
    }

    private void onRoundCheckComplete(int roundId, SharedConfig.ProxyInfo finished) {
        if (!checkingRoundActive || roundId != activeRoundId) {
            return;
        }
        if (pendingChecks > 0) {
            pendingChecks--;
        }
        if (pendingChecks == 0) {
            evaluateAndSwitch(roundId, true);
        } else if (finished != null && finished.available && !selectionWindowScheduled) {
            // Give other in-flight proxy checks a brief window to return a faster/more stable option.
            scheduleSelectionWindow();
        }
    }

    private void scheduleSelectionWindow() {
        selectionWindowScheduled = true;
        AndroidUtilities.cancelRunOnUIThread(finalizeSelectionRunnable);
        AndroidUtilities.runOnUIThread(finalizeSelectionRunnable, CANDIDATE_WAIT_WINDOW_MS);
    }

    private void evaluateAndSwitch(int roundId, boolean finishRound) {
        if (!checkingRoundActive || roundId != activeRoundId) {
            return;
        }
        if (finishRound) {
            checkingRoundActive = false;
            selectionWindowScheduled = false;
            pendingChecks = 0;
            AndroidUtilities.cancelRunOnUIThread(finalizeSelectionRunnable);
            AndroidUtilities.cancelRunOnUIThread(roundTimeoutRunnable);
        }

        if (!canRotate()) {
            return;
        }
        int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        if (!isConnectingState(state)) {
            return;
        }

        long now = SystemClock.elapsedRealtime();
        SharedConfig.ProxyInfo current = SharedConfig.currentProxy;
        SharedConfig.ProxyInfo best = pickBestCandidate(current, now, false);
        if (best == null) {
            // Fallback: if all available proxies happen to be cooling down, still pick the best available.
            best = pickBestCandidate(current, now, true);
        }

        if (best != null) {
            retryAttempt = 0;
            applySwitch(best);
            // Re-arm watchdog in case connection state stays ConnectingToProxy without re-emitting an event.
            scheduleCheckRound(effectiveGraceDelayMs());
        } else {
            scheduleRetrySweep();
        }
    }

    private List<SharedConfig.ProxyInfo> selectCandidates(SharedConfig.ProxyInfo current, long now) {
        List<SharedConfig.ProxyInfo> ready = new ArrayList<>();
        List<SharedConfig.ProxyInfo> allOthers = new ArrayList<>();
        for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
            SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
            if (info == null || info == current) {
                continue;
            }
            allOthers.add(info);
            ProxyHealth h = getOrCreateHealth(info);
            if (now >= h.cooldownUntilMs) {
                ready.add(info);
            }
        }
        return !ready.isEmpty() ? ready : allOthers;
    }

    private SharedConfig.ProxyInfo pickBestCandidate(
            SharedConfig.ProxyInfo current,
            long now,
            boolean includeCoolingDown
    ) {
        SharedConfig.ProxyInfo best = null;
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
            SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
            if (info == null || info == current || info.checking || !info.available) {
                continue;
            }
            ProxyHealth h = getOrCreateHealth(info);
            if (!includeCoolingDown && now < h.cooldownUntilMs) {
                continue;
            }
            long score = scoreProxy(info, h, now);
            if (score < bestScore) {
                bestScore = score;
                best = info;
            }
        }
        return best;
    }

    private long scoreProxy(SharedConfig.ProxyInfo info, ProxyHealth h, long now) {
        long latency = h.emaPingMs > 0 ? h.emaPingMs : Math.max(1L, info.ping);
        long score = latency + h.consecutiveFailures * FAILURE_PENALTY_MS;
        if (h.lastConnectedAtMs > 0 && (now - h.lastConnectedAtMs) < STABILITY_BONUS_WINDOW_MS) {
            score -= Math.min(120L, latency / 4L);
        }
        if (now < h.cooldownUntilMs) {
            score += (h.cooldownUntilMs - now) / 10L;
        }
        return Math.max(1L, score);
    }

    private void applySwitch(SharedConfig.ProxyInfo target) {
        internalSwitchInProgress = true;
        try {
            SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
            editor.putBoolean("proxy_enabled", true);
            target.settings.toSharedPreferences(editor);
            editor.apply();

            SharedConfig.currentProxy = target;
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyChangedByRotation);
            ConnectionsManager.setProxySettings(true, target.settings);
        } finally {
            internalSwitchInProgress = false;
        }
    }

    private void scheduleCheckRound(long delayMs) {
        AndroidUtilities.cancelRunOnUIThread(startCheckRoundRunnable);
        timerScheduled = true;
        AndroidUtilities.runOnUIThread(startCheckRoundRunnable, Math.max(1_000L, delayMs));
    }

    private void scheduleRetrySweep() {
        if (!canRotate()) {
            return;
        }
        int idx = Math.min(retryAttempt, RETRY_BACKOFF_MS.length - 1);
        long delayMs = RETRY_BACKOFF_MS[idx];
        retryAttempt++;
        scheduleCheckRound(delayMs);
    }

    private void cancelAllPending() {
        activeRoundId++;
        timerScheduled = false;
        checkingRoundActive = false;
        selectionWindowScheduled = false;
        pendingChecks = 0;
        AndroidUtilities.cancelRunOnUIThread(startCheckRoundRunnable);
        AndroidUtilities.cancelRunOnUIThread(finalizeSelectionRunnable);
        AndroidUtilities.cancelRunOnUIThread(roundTimeoutRunnable);
    }

    private long effectiveGraceDelayMs() {
        int idx = SharedConfig.proxyRotationTimeout;
        if (idx < 0 || idx >= ProxyRotationController.ROTATION_TIMEOUTS.size()) {
            idx = ProxyRotationController.DEFAULT_TIMEOUT_INDEX;
        }
        long baseMs = ProxyRotationController.ROTATION_TIMEOUTS.get(idx) * 1000L;
        SharedConfig.ProxyInfo current = SharedConfig.currentProxy;
        if (current != null && current.settings != null && VeyraDnsProxy.isDnsType(current.settings.getType())) {
            return Math.max(baseMs, DNS_MIN_GRACE_MS);
        }
        return baseMs;
    }

    private boolean canRotate() {
        return SharedConfig.isProxyEnabled()
                && SharedConfig.proxyRotationEnabled
                && SharedConfig.proxyList != null
                && SharedConfig.proxyList.size() > 1;
    }

    private static boolean isConnectingState(int state) {
        return state == ConnectionsManager.ConnectionStateConnectingToProxy
                || state == ConnectionsManager.ConnectionStateConnecting;
    }

    private void recordFailure(ProxyHealth h, long now) {
        h.consecutiveFailures = Math.min(h.consecutiveFailures + 1, 8);
        h.lastFailAtMs = now;
        int shift = Math.min(h.consecutiveFailures - 1, 4);
        long cooldown = Math.min(MAX_COOLDOWN_MS, BASE_COOLDOWN_MS << shift);
        h.cooldownUntilMs = now + cooldown;
    }

    private static void updateEmaPing(ProxyHealth h, long pingMs) {
        if (pingMs <= 0) {
            return;
        }
        if (h.emaPingMs <= 0) {
            h.emaPingMs = pingMs;
        } else {
            h.emaPingMs = Math.max(1L, (pingMs * 65L + h.emaPingMs * 35L) / 100L);
        }
    }

    private void clearAllCooldowns() {
        for (ProxyHealth h : healthMap.values()) {
            h.cooldownUntilMs = 0;
            if (h.consecutiveFailures > 1) {
                h.consecutiveFailures = 1;
            }
        }
    }

    private void pruneStaleHealthEntries() {
        Set<String> activeKeys = new HashSet<>();
        if (SharedConfig.proxyList != null) {
            for (int i = 0; i < SharedConfig.proxyList.size(); i++) {
                SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
                if (info != null) {
                    activeKeys.add(proxyKey(info));
                }
            }
        }
        Iterator<String> it = healthMap.keySet().iterator();
        while (it.hasNext()) {
            if (!activeKeys.contains(it.next())) {
                it.remove();
            }
        }
    }

    private ProxyHealth getOrCreateHealth(SharedConfig.ProxyInfo info) {
        String key = proxyKey(info);
        ProxyHealth h = healthMap.get(key);
        if (h == null) {
            h = new ProxyHealth();
            healthMap.put(key, h);
        }
        return h;
    }

    private static String proxyKey(SharedConfig.ProxyInfo info) {
        if (info == null || info.settings == null) {
            return "";
        }
        ProxySettings s = info.settings;
        return ProxySettings.typeToInt(s.getType()) + "|" + s.getAddress() + "|" + s.getPort() + "|" + s.getSecret();
    }
}
