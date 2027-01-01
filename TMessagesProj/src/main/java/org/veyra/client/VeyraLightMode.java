package org.veyra.client;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

/**
 * Light Mode: spends as little bandwidth as possible on very slow connections.
 *
 * The server can't be asked to send fewer updates (they are tiny anyway); what costs bandwidth is
 * media and what the app fetches ahead of time. While active, Light Mode:
 * - stops automatic downloads and story preloading,
 * - stops autoplay of videos and GIFs,
 * - loads no new small profile photos or video avatars, stickers, custom emoji, premium effects
 *   or reaction animations: what is already cached still shows ({@link #skipImageDownload}),
 * - loads and sends photos at 800 px instead of 1280 px (HD sending is left to the user),
 * - downloads files in small parts with few parallel requests (Download Speed Boost is paused),
 * - turns on data saving in calls.
 *
 * Two kinds of updates can be held back as well (MTProto has no "only these chats" filter):
 * - Pause Live Updates ({@link #pauseUpdatesActive}): the network sleeps 10 s after the last request,
 *   as tgnet does in the background, so the server pushes nothing (typing, online status, new
 *   messages) until the app asks: any request wakes it ({@link #onRequest}), and
 *   {@code updates.getDifference} runs every few minutes and when the app comes to the front;
 * - Skip Muted Channels ({@link #skipChannelDifference}): muted or archived channels and supergroups
 *   aren't caught up (getChannelDifference) until they are opened.
 *
 * On/off plus Auto (only on 2G, with Android's Data Saver, or an estimated link under
 * {@link #AUTO_KBPS}). The hooks run while lists draw, so {@link #isActive()} only reads fields;
 * the auto check runs at most every {@link #AUTO_CHECK_MS}.
 */
public final class VeyraLightMode {

    /** Auto: Android's estimate of the downstream bandwidth below which the connection counts as slow. */
    public static final int AUTO_KBPS = 500;
    /** Photo size (longest side) loaded and sent while active, instead of Telegram's 1280. */
    public static final int PHOTO_SIZE = 800;

    private static final long AUTO_CHECK_MS = 5000;

    private static volatile boolean autoSlow;
    private static volatile long autoCheckedAt;
    private static volatile String autoReason;

    private VeyraLightMode() {
    }

    public static boolean isActive() {
        if (org.veyra.client.dnstunnel.VeyraDnsTunnelManager.shouldApplyAutoLightMode()) {
            return true;
        }
        if (!VeyraUIConfig.lightEnabled) {
            return false;
        }
        if (!VeyraUIConfig.lightAuto) {
            return true;
        }
        long now = SystemClock.elapsedRealtime();
        if (autoCheckedAt == 0 || now - autoCheckedAt > AUTO_CHECK_MS) {
            autoCheckedAt = now;
            autoSlow = detectSlow();
        }
        return autoSlow;
    }

    /** Re-checks the connection on the next {@link #isActive()} (after the mode changed). */
    public static void invalidate() {
        autoCheckedAt = 0;
    }

    /** Why auto mode is on right now, or null. Only meaningful after {@link #isActive()}. */
    public static String autoReason() {
        if (org.veyra.client.dnstunnel.VeyraDnsTunnelManager.shouldApplyAutoLightMode()) {
            return "DNS Tunnel";
        }
        return VeyraUIConfig.lightEnabled && VeyraUIConfig.lightAuto && autoSlow ? autoReason : null;
    }

    private static boolean detectSlow() {
        try {
            if (ApplicationLoader.isConnectionSlow()) {
                autoReason = "2G connection";
                return true;
            }
            Context context = ApplicationLoader.applicationContext;
            ConnectivityManager cm = context == null ? null : (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                    && cm.getRestrictBackgroundStatus() == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) {
                autoReason = "Data Saver is on";
                return true;
            }
            Network network = cm.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
            if (caps != null) {
                int kbps = caps.getLinkDownstreamBandwidthKbps();
                if (kbps > 0 && kbps < AUTO_KBPS) {
                    autoReason = "about " + kbps + " kbps";
                    return true;
                }
            }
        } catch (Throwable ignore) {
        }
        autoReason = null;
        return false;
    }

    // --- hooks ---

    /** DownloadController: no automatic download of this message's media. Stickers follow their own switch. */
    public static boolean blockAutoDownload(TLRPC.Message message) {
        if (!VeyraUIConfig.lightNoAutoDownload || !isActive()) {
            return false;
        }
        if (message == null) {
            return true;
        }
        if (MessageObject.isStickerMessage(message) || MessageObject.isAnimatedStickerMessage(message)) {
            return VeyraUIConfig.lightNoStickers;
        }
        return true;
    }

    /** DownloadController.canDownloadMedia(type, size): media outside messages (link previews, pages). */
    public static boolean blockAutoDownloadType() {
        return VeyraUIConfig.lightNoAutoDownload && isActive();
    }

    /** DownloadController.canPreloadStories. */
    public static boolean blockStoryPreload() {
        return isActive();
    }

    /** SharedConfig.isAutoplayVideo / isAutoplayGifs. */
    public static boolean blockAutoplay() {
        return VeyraUIConfig.lightNoAutoplay && isActive();
    }

    /** AndroidUtilities.getPhotoSize(false): the size loaded and sent, or 0 to keep Telegram's. */
    public static int photoSize() {
        return VeyraUIConfig.lightSmallPhotos && isActive() ? PHOTO_SIZE : 0;
    }

    /**
     * ImageLoader: whether this image may only come from the cache (no download). Anything already
     * saved still shows; the rest keeps its placeholder (initials, blurred preview or outline) and
     * loads once Light Mode is off and the view is drawn again.
     */
    public static boolean skipImageDownload(ImageLocation location, Object parent, String filter) {
        if (location == null || !isActive()) {
            return false;
        }
        if (VeyraUIConfig.lightNoAvatars) {
            // Small peer photos are every avatar in lists and chats; the big one is what an opened profile shows.
            if (location.photoPeer != null && location.photoPeerType != ImageLocation.TYPE_BIG) {
                return true;
            }
            if (filter != null && filter.endsWith("avatar")) {
                return true; // video avatar
            }
        }
        if (parent instanceof TLGen_AvailableReaction) {
            TLGen_AvailableReaction reaction = (TLGen_AvailableReaction) parent;
            TLRPC.Document document = location.document;
            if (document != null && (isSame(document, reaction.center_icon) || isSame(document, reaction.static_icon))) {
                return false; // the small icon on a reaction button
            }
            return VeyraUIConfig.lightNoEffects;
        }
        if (parent instanceof TLGen_AvailableEffect) {
            return VeyraUIConfig.lightNoEffects;
        }
        TLRPC.Document document = location.document;
        if (document == null && location.documentId != 0 && location.photoPeer == null) {
            if (location.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {
                return VeyraUIConfig.lightNoEffects; // a premium sticker's effect
            }
            if (parent instanceof TLRPC.Document) {
                document = (TLRPC.Document) parent; // a thumbnail of this document
            }
        }
        if (document == null) {
            return location.stickerSet != null && VeyraUIConfig.lightNoStickers; // a sticker set's thumbnail
        }
        if (MessageObject.isAnimatedEmoji(document)) {
            return VeyraUIConfig.lightNoEmoji;
        }
        return VeyraUIConfig.lightNoStickers && MessageObject.isAnyKindOfStickerOrEmoji(document);
    }

    /** MediaDataController.preloadImage: no preloading (reaction animations) while active. */
    public static boolean blockPreload() {
        return VeyraUIConfig.lightNoEffects && isActive();
    }

    private static boolean isSame(TLRPC.Document a, TLRPC.Document b) {
        return b != null && (a == b || a.id == b.id);
    }

    /** VoIPService.convertDataSavingMode: always save data in calls. */
    public static boolean callDataSaving() {
        return VeyraUIConfig.lightCallSaving && isActive();
    }

    /**
     * FileLoadOperation.updateParams: small parts and few parallel requests. On a very slow link,
     * large parts in parallel time out and get requested again; small ones arrive and show progress.
     * Returns {chunk size, requests, requests for big files}, or null to keep the current values.
     */
    public static int[] downloadParams() {
        if (!isActive()) {
            return null;
        }
        return new int[]{64 * 1024, 2, 2};
    }

    // --- live updates ---

    /** How long after the last request the network may sleep (tgnet's CONNECTION_BACKGROUND_KEEP_TIME is 10 s). */
    private static final long AWAKE_MS = 15000;
    private static final long TICK_MS = 15000;

    private static final boolean[] paused = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    private static final long[] lastWake = new long[UserConfig.MAX_ACCOUNT_COUNT];
    private static final int[] rawState = new int[UserConfig.MAX_ACCOUNT_COUNT];
    private static final boolean[] masked = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    private static long lastRefresh;
    private static boolean tickerScheduled;

    public static boolean pauseUpdatesActive() {
        return VeyraUIConfig.lightPauseUpdates && isActive();
    }

    /** Settings changed: apply or lift the pause at once (UI thread). */
    public static void onSettingsChanged() {
        invalidate();
        AndroidUtilities.runOnUIThread(VeyraLightMode::tick);
    }

    /**
     * ConnectionsManager.setAppPaused, after the network was resumed for the foreground: pause it
     * again (it sleeps once nothing was requested for 10 s) and catch up once.
     */
    public static void onNetworkResumed(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            if (!pauseUpdatesActive() || !isAccount(account)) {
                scheduleTicker();
                return;
            }
            ConnectionsManager.native_pauseNetwork(account);
            paused[account] = true;
            lastWake[account] = SystemClock.elapsedRealtime();
            refresh(account);
            scheduleTicker();
        });
    }

    /** ConnectionsManager.sendRequestInternal: a request wakes the paused network, as resumeNetworkMaybe does in the background. */
    public static void onRequest(int account) {
        if (account < 0 || account >= paused.length || !paused[account]) {
            return;
        }
        lastWake[account] = SystemClock.elapsedRealtime();
        ConnectionsManager.native_resumeNetwork(account, true);
        if (masked[account]) {
            // The shown state was "connected" while it slept; if it still isn't connected in a few seconds, show that.
            AndroidUtilities.runOnUIThread(() -> {
                int state = rawState[account];
                if (masked[account] && (state == ConnectionsManager.ConnectionStateConnecting || state == ConnectionsManager.ConnectionStateConnectingToProxy)) {
                    ConnectionsManager.onConnectionStateChanged(state, account);
                }
            }, 3000);
        }
    }

    /**
     * ConnectionsManager.onConnectionStateChanged: while the network sleeps on purpose its connection
     * closes, which tgnet reports as "Connecting…". Shown as connected unless something was requested
     * in the last seconds, so a real connection problem still shows as soon as the app needs the network.
     */
    public static int shownConnectionState(int account, int state) {
        if (account < 0 || account >= paused.length) {
            return state;
        }
        rawState[account] = state;
        boolean connecting = state == ConnectionsManager.ConnectionStateConnecting || state == ConnectionsManager.ConnectionStateConnectingToProxy;
        masked[account] = connecting && paused[account] && pauseUpdatesActive() && SystemClock.elapsedRealtime() - lastWake[account] > AWAKE_MS;
        return masked[account] ? ConnectionsManager.ConnectionStateConnected : state;
    }

    /** Ask the server for everything that changed (it also wakes the network). */
    public static void refreshNow() {
        lastRefresh = SystemClock.elapsedRealtime();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (isAccount(a)) {
                refresh(a);
            }
        }
    }

    private static void refresh(int account) {
        Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(account).getDifference());
    }

    private static boolean isAccount(int account) {
        return account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT && UserConfig.getInstance(account).isClientActivated();
    }

    private static void scheduleTicker() {
        if (tickerScheduled) {
            return;
        }
        boolean wanted = VeyraUIConfig.lightEnabled && VeyraUIConfig.lightPauseUpdates;
        boolean anyPaused = false;
        for (boolean p : paused) {
            anyPaused |= p;
        }
        if (wanted || anyPaused) {
            tickerScheduled = true;
            AndroidUtilities.runOnUIThread(() -> {
                tickerScheduled = false;
                tick();
            }, TICK_MS);
        }
    }

    /** UI thread: keeps the pause in step with the settings and Auto, and catches up every few minutes. */
    private static void tick() {
        boolean pause = pauseUpdatesActive();
        boolean refreshed = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!isAccount(a)) {
                paused[a] = false;
                continue;
            }
            if (pause) {
                if (!paused[a]) {
                    lastWake[a] = SystemClock.elapsedRealtime();
                }
                ConnectionsManager.native_pauseNetwork(a); // a no-op while it already counts as paused
                paused[a] = true;
            } else if (paused[a]) {
                paused[a] = false;
                if (masked[a]) {
                    masked[a] = false;
                    ConnectionsManager.onConnectionStateChanged(rawState[a], a);
                }
                // Back to what the app's state asks for: resumed in the foreground, paused in the background.
                ConnectionsManager.getInstance(a).setAppPaused(false, true);
                refresh(a);
                refreshed = true;
            }
        }
        long interval = Math.max(1, VeyraUIConfig.lightRefreshMinutes) * 60000L;
        if (pause && !refreshed && SystemClock.elapsedRealtime() - lastRefresh >= interval) {
            refreshNow();
        }
        scheduleTicker();
    }

    // --- channels ---

    /**
     * MessagesController.getChannelDifference (normal catch-up only): a muted or archived channel or
     * supergroup isn't caught up while Light Mode is active, unless it is open. It catches up when
     * opened (the open chat's short poll asks for its difference). Stage queue.
     */
    public static boolean skipChannelDifference(MessagesController controller, long channelId, boolean open) {
        if (open || !VeyraUIConfig.lightSkipMutedChannels || !isActive()) {
            return false;
        }
        try {
            if (controller.isDialogMuted(-channelId, 0)) {
                return true;
            }
            TLGen_Dialog dialog = controller.dialogs_dict.get(-channelId);
            return dialog != null && dialog.folder_id == 1;
        } catch (Throwable ignore) {
            return false;
        }
    }
}
