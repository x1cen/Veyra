package org.veyra.client;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;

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
        if (parent instanceof TLRPC.TL_availableReaction) {
            TLRPC.TL_availableReaction reaction = (TLRPC.TL_availableReaction) parent;
            TLRPC.Document document = location.document;
            if (document != null && (isSame(document, reaction.center_icon) || isSame(document, reaction.static_icon))) {
                return false; // the small icon on a reaction button
            }
            return VeyraUIConfig.lightNoEffects;
        }
        if (parent instanceof TLRPC.TL_availableEffect) {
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
}
