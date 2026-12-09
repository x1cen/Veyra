package org.veyra.client;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;

/**
 * Light Mode: spends as little bandwidth as possible on very slow connections.
 *
 * The server can't be asked to send fewer updates (they are tiny anyway); what costs bandwidth is
 * media and what the app fetches ahead of time. While active, Light Mode:
 * - stops automatic downloads (stickers still load) and story preloading,
 * - stops autoplay of videos and GIFs,
 * - loads and sends photos at 800 px instead of 1280 px (HD sending is left to the user),
 * - downloads files in small parts with few parallel requests (Download Speed Boost is paused),
 * - turns on data saving in calls.
 *
 * Modes: off, on, or auto (2G, Android's Data Saver, or an estimated link under {@link #AUTO_KBPS}).
 * The hooks run while lists draw, so {@link #isActive()} only reads fields; the auto check runs at
 * most every {@link #AUTO_CHECK_MS}.
 */
public final class VeyraLightMode {

    public static final int MODE_OFF = 0;
    public static final int MODE_ON = 1;
    public static final int MODE_AUTO = 2;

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
        int mode = VeyraUIConfig.lightMode;
        if (mode == MODE_ON) {
            return true;
        }
        if (mode != MODE_AUTO) {
            return false;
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
        return VeyraUIConfig.lightMode == MODE_AUTO && autoSlow ? autoReason : null;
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

    /** DownloadController: no automatic download of this message's media. Stickers still load. */
    public static boolean blockAutoDownload(TLRPC.Message message) {
        if (!VeyraUIConfig.lightNoAutoDownload || !isActive()) {
            return false;
        }
        if (message == null) {
            return true;
        }
        return !MessageObject.isStickerMessage(message) && !MessageObject.isAnimatedStickerMessage(message);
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
}
