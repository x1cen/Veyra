package org.veyra.client;

import android.os.Build;

import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;

/**
 * Client-side unlocks for Telegram 13.5.0 profile gift display and profile music pulse effects.
 * All gates unlocked here are purely local presentation/device-tier checks with no server enforcement.
 */
public final class VeyraProfileGifts {

    /** Matches GiftLightShader's LIGHT_DROPS uniform array limit. */
    public static final int MAX_ORBIT_GIFTS = 16;

    private VeyraProfileGifts() {
    }

    /**
     * Unlocks 3D orbiting gift bubbles and physics across all device performance classes and on
     * Android < 13 (which uses ProfileGiftsView's built-in radial gradient + particle fallback
     * while keeping all AGSL shader calls guarded by SDK_INT >= TIRAMISU).
     */
    public static boolean isBubblesSupported() {
        if (VeyraUIConfig.unlockProfileGiftOrbit) {
            return true;
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && SharedConfig.getDevicePerformanceClass() >= SharedConfig.PERFORMANCE_CLASS_HIGH;
    }

    /** Whether bubbles mode should be active for a profile given its redesign flag. */
    public static boolean isBubblesEnabled(boolean newDesign) {
        return VeyraUIConfig.unlockProfileGiftOrbit || newDesign;
    }

    /** Unlocks Telegram 13.5.0 profile glass tabs/buttons & header blur on all performance tiers. */
    public static boolean isProfileRedesignEnabled() {
        if (VeyraUIConfig.unlockProfileRedesign) {
            return true;
        }
        return SharedConfig.getDevicePerformanceClass() >= SharedConfig.PERFORMANCE_CLASS_HIGH;
    }

    /** Allows showing gifts around the avatar even if the remote config kill-switch is off. */
    public static boolean areGiftsEnabledInProfile(boolean serverFlag) {
        return serverFlag || VeyraUIConfig.unlockProfileGiftOrbit;
    }

    /** Locally fills up to {@link #MAX_ORBIT_GIFTS} saved unique gifts into the 3D orbit. */
    public static boolean shouldOrbitAllUniqueGifts() {
        return VeyraUIConfig.unlockProfileGiftOrbit && VeyraUIConfig.profileOrbitAllUniqueGifts;
    }

    /**
     * Resolves the club lighting tint for a profile. Upstream returns 0 for non-Premium profiles
     * (no custom profile color), disabling the night-club shader completely. When unlocked, falls
     * back to the peer's avatar color so non-Premium profiles also receive music club lighting.
     */
    public static int resolveClubColor(boolean hasColorById, int profileColor, long dialogId, Theme.ResourcesProvider resourcesProvider) {
        if (hasColorById && profileColor != 0) {
            return profileColor;
        }
        if (!VeyraUIConfig.unlockProfileClubLight) {
            return 0;
        }
        int fallback = Theme.getColor(Theme.keys_avatar_background[AvatarDrawable.getColorIndex(dialogId)], resourcesProvider);
        if (fallback == 0) {
            fallback = Theme.getColor(Theme.key_actionBarDefault, resourcesProvider);
        }
        return fallback;
    }

    /**
     * Whether profile music club lighting / avatar beat pulse should keep stepping even when the
     * profile has zero pinned gifts.
     */
    public static boolean shouldRunClubWithoutGifts(int account, long dialogId, boolean pulseAnalysed, boolean pulseNeedsFrames, double club, double clubVelocity) {
        if (!VeyraUIConfig.unlockProfileClubLight) {
            return false;
        }
        if (pulseAnalysed || pulseNeedsFrames || club > 0.001 || Math.abs(clubVelocity) > 0.001) {
            return true;
        }
        return isPlayingProfileMusic(account, dialogId);
    }

    public static boolean isPlayingProfileMusic(int account, long dialogId) {
        try {
            final MediaController controller = MediaController.getInstance();
            final MessagesController.SavedMusicList list = controller.currentSavedMusicList;
            final MessageObject playing = controller.getPlayingMessageObject();
            return list != null && list.currentAccount == account && list.dialogId == dialogId
                    && playing != null && !controller.isMessagePaused();
        } catch (Throwable ignore) {
            return false;
        }
    }
}
