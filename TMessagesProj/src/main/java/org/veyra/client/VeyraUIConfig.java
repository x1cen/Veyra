package org.veyra.client;

import android.content.SharedPreferences;
import org.telegram.messenger.ApplicationLoader;

public class VeyraUIConfig {
    private static SharedPreferences prefs;

    public static final int TITLE_TYPE_TEXT = 0;
    public static final int TITLE_TYPE_ICON = 1;
    public static final int TITLE_TYPE_MIX = 2;

    public static int tabsTitleType = TITLE_TYPE_MIX;
    public static boolean bottomFilterTabs = false;
    public static boolean hideAllTab = false;

    // Chat usability & tweaks
    public static boolean hideKeyboardOnChatScroll = false;
    public static boolean disableVoiceAutoPlay = false;
    public static boolean disableJumpToNextChannel = false;
    // Swiping right closes the in-app browser on web pages (Telegram's behaviour); off in Veyra.
    public static boolean browserSwipeToClose = false;
    public static boolean ignoreBlocked = false;
    public static boolean askBeforeCall = true;
    public static int downloadSpeedBoost = 1; // 0 = off, 1 = average, 2 = extreme
    // Light Mode (VeyraLightMode): on/off, auto (only on slow connections), and what it changes while active.
    public static boolean lightEnabled = false;
    public static boolean lightAuto = false;
    public static boolean lightPauseUpdates = false;
    public static int lightRefreshMinutes = 5;
    public static boolean lightSkipMutedChannels = true;
    public static boolean lightNoAutoDownload = true;
    public static boolean lightNoAutoplay = true;
    public static boolean lightSmallPhotos = true;
    public static boolean lightCallSaving = true;
    public static boolean lightNoAvatars = true;
    public static boolean lightNoStickers = true;
    public static boolean lightNoEmoji = true;
    public static boolean lightNoEffects = true;

    // Media send confirmation
    public static boolean confirmBeforeSending = true;
    public static boolean confirmSendPhotoVideo = true;
    public static boolean confirmSendVoice = true;
    public static boolean confirmSendRoundVideo = true;
    public static boolean confirmSendGif = true;
    public static boolean confirmSendSticker = true;
    public static boolean confirmSendDocument = true;
    public static boolean confirmSendAudio = true;

    // Edit History & Privacy
    public static boolean editHistoryEnabled = true;
    public static boolean antiDeleteEnabled = true;
    public static boolean editHistoryDropOldest = true;
    public static int editHistoryLimit = 20;
    public static boolean reactionHistoryEnabled = true;
    public static boolean reactionHistoryIncludeSelf = true;
    public static int reactionHistoryLimit = 20;
    public static boolean reactionHistoryDropOldest = true;
    public static boolean hidePhoneNumber = false;
    // Small icons after the chat title showing which Veyra features are active in that chat.
    public static boolean showChatFeatureBadges = true;
    // Trash icon next to chats the other person deleted for both sides (kept by anti-delete).
    public static boolean markPeerDeletedChats = true;
    // Action Log of private chats, with a switch per category of events.
    public static volatile boolean actionLogEnabled = true;
    public static volatile boolean actionLogOnline = false;
    public static volatile boolean actionLogMessages = true;  // deleted and edited messages, chat deleted for both
    public static volatile boolean actionLogReactions = true;
    public static volatile boolean actionLogProfile = true;   // name, username, photo, phone, bio, emoji status, birthday, ...
    public static volatile boolean actionLogTyping = true;    // typed or recorded but didn't send
    public static volatile boolean actionLogLastSeen = true;  // last seen hidden / shown again
    public static volatile boolean actionLogStories = true;   // new stories
    // Entries older than this many days are deleted; 0 keeps everything.
    public static volatile int actionLogRetentionDays = 0;
    // "Keep ... For" of the other history data (days, 0 = forever). See VeyraRetention.
    public static volatile int deletedRetentionDays = 0;
    public static volatile int editRetentionDays = 0;
    public static volatile int reactionRetentionDays = 0;
    public static volatile int groupLogRetentionDays = 0;
    // Group Action Log (VeyraGroupLog): off by default, limited by VeyraScope.GROUP_LOG.
    public static volatile boolean groupLogEnabled = false;
    // Groups and channels you were removed or banned from, or that were deleted, stay read-only (VeyraRemovedChats).
    public static volatile boolean keepRemovedChats = true;

    // Link Preview Fixer (VeyraLinkPreview): rewrite only the preview URL (via TL_inputMediaWebPage) while keeping message text unchanged.
    public static final String DEFAULT_LINK_FIX_INSTAGRAM_HOST = "kkclip.com";
    public static final String DEFAULT_LINK_FIX_TWITTER_HOST = "fixupx.com";
    public static final String DEFAULT_LINK_FIX_TIKTOK_HOST = "vxtiktok.com";
    public static final String DEFAULT_LINK_FIX_REDDIT_HOST = "rxddit.com";
    public static volatile boolean linkPreviewFixer = true;
    public static volatile boolean linkFixInstagram = true;
    public static volatile String linkFixInstagramHost = DEFAULT_LINK_FIX_INSTAGRAM_HOST;
    public static volatile boolean linkFixTwitter = true;
    public static volatile String linkFixTwitterHost = DEFAULT_LINK_FIX_TWITTER_HOST;
    public static volatile boolean linkFixTikTok = true;
    public static volatile String linkFixTikTokHost = DEFAULT_LINK_FIX_TIKTOK_HOST;
    public static volatile boolean linkFixReddit = true;
    public static volatile String linkFixRedditHost = DEFAULT_LINK_FIX_REDDIT_HOST;

    // Profile Gifts & Effects (13.5.0 client-side unlocks, see VeyraProfileGifts)
    public static volatile boolean unlockProfileGiftOrbit = true;
    public static volatile boolean unlockProfileClubLight = true;
    public static volatile boolean unlockProfileRedesign = true;
    public static volatile boolean profileOrbitAllUniqueGifts = false;

    static {
        load();
    }

    private static void ensurePrefs() {
        if (prefs == null && ApplicationLoader.applicationContext != null) {
            prefs = ApplicationLoader.applicationContext.getSharedPreferences("veyra_ui_config", 0);
        }
    }

    public static void load() {
        ensurePrefs();
        if (prefs != null) {
            tabsTitleType = prefs.getInt("tabsTitleType", TITLE_TYPE_MIX);
            bottomFilterTabs = prefs.getBoolean("bottomFilterTabs", false);
            hideAllTab = prefs.getBoolean("hideAllTab", false);
            hideKeyboardOnChatScroll = prefs.getBoolean("hideKeyboardOnChatScroll", false);
            disableVoiceAutoPlay = prefs.getBoolean("disableVoiceAutoPlay", false);
            disableJumpToNextChannel = prefs.getBoolean("disableJumpToNextChannel", false);
            browserSwipeToClose = prefs.getBoolean("browserSwipeToClose", false);
            ignoreBlocked = prefs.getBoolean("ignoreBlocked", false);
            askBeforeCall = prefs.getBoolean("askBeforeCall", true);
            confirmBeforeSending = prefs.getBoolean("confirmBeforeSending", true);
            confirmSendPhotoVideo = prefs.getBoolean("confirmSendPhotoVideo", true);
            confirmSendVoice = prefs.getBoolean("confirmSendVoice", true);
            confirmSendRoundVideo = prefs.getBoolean("confirmSendRoundVideo", true);
            confirmSendGif = prefs.getBoolean("confirmSendGif", true);
            confirmSendSticker = prefs.getBoolean("confirmSendSticker", true);
            confirmSendDocument = prefs.getBoolean("confirmSendDocument", true);
            confirmSendAudio = prefs.getBoolean("confirmSendAudio", true);
            downloadSpeedBoost = prefs.getInt("downloadSpeedBoost", 1);
            int oldLightMode = prefs.getInt("lightMode", 0); // before the on/off + auto switches: 0 off, 1 on, 2 auto
            lightEnabled = prefs.getBoolean("lightEnabled", oldLightMode != 0);
            lightAuto = prefs.getBoolean("lightAuto", oldLightMode == 2);
            lightPauseUpdates = prefs.getBoolean("lightPauseUpdates", false);
            lightRefreshMinutes = prefs.getInt("lightRefreshMinutes", 5);
            lightSkipMutedChannels = prefs.getBoolean("lightSkipMutedChannels", true);
            lightNoAutoDownload = prefs.getBoolean("lightNoAutoDownload", true);
            lightNoAutoplay = prefs.getBoolean("lightNoAutoplay", true);
            lightSmallPhotos = prefs.getBoolean("lightSmallPhotos", true);
            lightCallSaving = prefs.getBoolean("lightCallSaving", true);
            lightNoAvatars = prefs.getBoolean("lightNoAvatars", true);
            lightNoStickers = prefs.getBoolean("lightNoStickers", true);
            lightNoEmoji = prefs.getBoolean("lightNoEmoji", true);
            lightNoEffects = prefs.getBoolean("lightNoEffects", true);
            editHistoryEnabled = prefs.getBoolean("editHistoryEnabled", true);
            antiDeleteEnabled = prefs.getBoolean("antiDeleteEnabled", true);
            editHistoryLimit = prefs.getInt("editHistoryLimit", 20);
            reactionHistoryEnabled = prefs.getBoolean("reactionHistoryEnabled", true);
            hidePhoneNumber = prefs.getBoolean("hidePhoneNumber", false);
            showChatFeatureBadges = prefs.getBoolean("showChatFeatureBadges", true);
            markPeerDeletedChats = prefs.getBoolean("markPeerDeletedChats", true);
            actionLogEnabled = prefs.getBoolean("actionLogEnabled", true);
            actionLogOnline = prefs.getBoolean("actionLogOnline", false);
            actionLogMessages = prefs.getBoolean("actionLogMessages", true);
            actionLogReactions = prefs.getBoolean("actionLogReactions", true);
            actionLogProfile = prefs.getBoolean("actionLogProfile", true);
            actionLogTyping = prefs.getBoolean("actionLogTyping", true);
            actionLogLastSeen = prefs.getBoolean("actionLogLastSeen", true);
            actionLogStories = prefs.getBoolean("actionLogStories", true);
            actionLogRetentionDays = prefs.getInt("actionLogRetentionDays", 0);
            deletedRetentionDays = prefs.getInt("deletedRetentionDays", 0);
            editRetentionDays = prefs.getInt("editRetentionDays", 0);
            reactionRetentionDays = prefs.getInt("reactionRetentionDays", 0);
            groupLogRetentionDays = prefs.getInt("groupLogRetentionDays", 0);
            groupLogEnabled = prefs.getBoolean("groupLogEnabled", false);
            keepRemovedChats = prefs.getBoolean("keepRemovedChats", true);
            linkPreviewFixer = prefs.getBoolean("linkPreviewFixer", true);
            linkFixInstagram = prefs.getBoolean("linkFixInstagram", true);
            linkFixInstagramHost = sanitizeHost(prefs.getString("linkFixInstagramHost", DEFAULT_LINK_FIX_INSTAGRAM_HOST), DEFAULT_LINK_FIX_INSTAGRAM_HOST);
            linkFixTwitter = prefs.getBoolean("linkFixTwitter", true);
            linkFixTwitterHost = sanitizeHost(prefs.getString("linkFixTwitterHost", DEFAULT_LINK_FIX_TWITTER_HOST), DEFAULT_LINK_FIX_TWITTER_HOST);
            linkFixTikTok = prefs.getBoolean("linkFixTikTok", true);
            linkFixTikTokHost = sanitizeHost(prefs.getString("linkFixTikTokHost", DEFAULT_LINK_FIX_TIKTOK_HOST), DEFAULT_LINK_FIX_TIKTOK_HOST);
            linkFixReddit = prefs.getBoolean("linkFixReddit", true);
            linkFixRedditHost = sanitizeHost(prefs.getString("linkFixRedditHost", DEFAULT_LINK_FIX_REDDIT_HOST), DEFAULT_LINK_FIX_REDDIT_HOST);
            unlockProfileGiftOrbit = prefs.getBoolean("unlockProfileGiftOrbit", true);
            unlockProfileClubLight = prefs.getBoolean("unlockProfileClubLight", true);
            unlockProfileRedesign = prefs.getBoolean("unlockProfileRedesign", true);
            profileOrbitAllUniqueGifts = prefs.getBoolean("profileOrbitAllUniqueGifts", false);
        }
    }

    public static boolean isChatTypeAllowedForEditHistory(long dialogId) {
        return editHistoryEnabled;
    }

    public static boolean isChatTypeAllowedForReactionHistory(long dialogId) {
        return reactionHistoryEnabled;
    }

    public static void toggleEditHistory() {
        editHistoryEnabled = !editHistoryEnabled;
        save("editHistoryEnabled", editHistoryEnabled);
    }

    public static void toggleShowChatFeatureBadges() {
        showChatFeatureBadges = !showChatFeatureBadges;
        save("showChatFeatureBadges", showChatFeatureBadges);
    }

    public static void toggleActionLog() {
        actionLogEnabled = !actionLogEnabled;
        save("actionLogEnabled", actionLogEnabled);
    }

    public static void toggleActionLogOnline() {
        actionLogOnline = !actionLogOnline;
        save("actionLogOnline", actionLogOnline);
    }

    public static void setActionLogCategory(String key, boolean value) {
        switch (key) {
            case "actionLogMessages": actionLogMessages = value; break;
            case "actionLogReactions": actionLogReactions = value; break;
            case "actionLogProfile": actionLogProfile = value; break;
            case "actionLogTyping": actionLogTyping = value; break;
            case "actionLogLastSeen": actionLogLastSeen = value; break;
            case "actionLogStories": actionLogStories = value; break;
            default: return;
        }
        save(key, value);
    }

    public static void setActionLogRetentionDays(int days) {
        actionLogRetentionDays = Math.max(0, days);
        save("actionLogRetentionDays", actionLogRetentionDays);
    }

    // key: deletedRetentionDays, editRetentionDays, reactionRetentionDays, groupLogRetentionDays,
    // actionLogRetentionDays.
    public static int getRetentionDays(String key) {
        switch (key) {
            case "deletedRetentionDays": return deletedRetentionDays;
            case "editRetentionDays": return editRetentionDays;
            case "reactionRetentionDays": return reactionRetentionDays;
            case "groupLogRetentionDays": return groupLogRetentionDays;
            case "actionLogRetentionDays": return actionLogRetentionDays;
            default: return 0;
        }
    }

    public static void setRetentionDays(String key, int days) {
        days = Math.max(0, days);
        switch (key) {
            case "deletedRetentionDays": deletedRetentionDays = days; break;
            case "editRetentionDays": editRetentionDays = days; break;
            case "reactionRetentionDays": reactionRetentionDays = days; break;
            case "groupLogRetentionDays": groupLogRetentionDays = days; break;
            case "actionLogRetentionDays": actionLogRetentionDays = days; break;
            default: return;
        }
        save(key, days);
    }

    public static void toggleMarkPeerDeletedChats() {
        markPeerDeletedChats = !markPeerDeletedChats;
        save("markPeerDeletedChats", markPeerDeletedChats);
    }

    public static void toggleReactionHistory() {
        reactionHistoryEnabled = !reactionHistoryEnabled;
        save("reactionHistoryEnabled", reactionHistoryEnabled);
    }

    public static void toggleKeepRemovedChats() {
        keepRemovedChats = !keepRemovedChats;
        save("keepRemovedChats", keepRemovedChats);
    }

    public static void setGroupLogEnabled(boolean value) {
        groupLogEnabled = value;
        save("groupLogEnabled", value);
    }

    public static void toggleAntiDelete() {
        antiDeleteEnabled = !antiDeleteEnabled;
        save("antiDeleteEnabled", antiDeleteEnabled);
    }

    public static void toggleHidePhoneNumber() {
        hidePhoneNumber = !hidePhoneNumber;
        save("hidePhoneNumber", hidePhoneNumber);
    }

    public static String maskFormattedPhone(String formatted) {
        if (formatted == null || formatted.isEmpty()) {
            return "";
        }
        int totalDigits = 0;
        for (int i = 0; i < formatted.length(); i++) {
            if (Character.isDigit(formatted.charAt(i))) {
                totalDigits++;
            }
        }
        if (totalDigits <= 4) {
            return formatted;
        }

        int countryCodeDigits = 2;
        try {
            String stripped = org.telegram.PhoneFormat.PhoneFormat.stripExceptNumbers(formatted);
            org.telegram.PhoneFormat.CallingCodeInfo info = org.telegram.PhoneFormat.PhoneFormat.getInstance().findCallingCodeInfo(stripped);
            if (info != null && info.callingCode != null && !info.callingCode.isEmpty()) {
                countryCodeDigits = info.callingCode.length();
            }
        } catch (Throwable ignored) {}

        StringBuilder sb = new StringBuilder(formatted.length());
        int digitIndex = 0;
        for (int i = 0; i < formatted.length(); i++) {
            char c = formatted.charAt(i);
            if (Character.isDigit(c)) {
                digitIndex++;
                if (digitIndex <= countryCodeDigits || digitIndex > totalDigits - 2) {
                    sb.append(c);
                } else {
                    sb.append('•');
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static boolean isAntiDeleteInScope(int account, long dialogId) {
        return antiDeleteEnabled && VeyraScope.ANTI_DELETE.isInScope(account, dialogId, true);
    }

    public static boolean isAntiDeleteInScope(int account, long dialogId, long fromId) {
        return antiDeleteEnabled && VeyraScope.ANTI_DELETE.isMessageInScope(account, dialogId, fromId, true);
    }

    // Scope gate for edit history logging (same model as anti-delete).
    public static boolean isHistoryInScope(int account, long dialogId) {
        return VeyraScope.HISTORY.isInScope(account, dialogId, true);
    }

    public static boolean isHistoryInScope(int account, long dialogId, long fromId) {
        return VeyraScope.HISTORY.isMessageInScope(account, dialogId, fromId, true);
    }

    // Reaction history has its own scope; channels and bots are never covered.
    public static boolean isReactionHistoryInScope(int account, long dialogId) {
        return reactionHistoryEnabled && VeyraScope.REACTIONS.isInScope(account, dialogId, true);
    }

    public static void setTabsTitleType(int val) {
        tabsTitleType = val;
        save("tabsTitleType", val);
    }

    public static void toggleBottomFilterTabs() {
        bottomFilterTabs = !bottomFilterTabs;
        save("bottomFilterTabs", bottomFilterTabs);
    }

    public static void toggleHideAllTab() {
        hideAllTab = !hideAllTab;
        save("hideAllTab", hideAllTab);
    }

    public static void toggleHideKeyboardOnChatScroll() {
        hideKeyboardOnChatScroll = !hideKeyboardOnChatScroll;
        save("hideKeyboardOnChatScroll", hideKeyboardOnChatScroll);
    }

    public static void toggleDisableVoiceAutoPlay() {
        disableVoiceAutoPlay = !disableVoiceAutoPlay;
        save("disableVoiceAutoPlay", disableVoiceAutoPlay);
    }

    public static void toggleBrowserSwipeToClose() {
        browserSwipeToClose = !browserSwipeToClose;
        save("browserSwipeToClose", browserSwipeToClose);
    }

    public static void toggleDisableJumpToNextChannel() {
        disableJumpToNextChannel = !disableJumpToNextChannel;
        save("disableJumpToNextChannel", disableJumpToNextChannel);
    }

    public static void toggleIgnoreBlocked() {
        ignoreBlocked = !ignoreBlocked;
        save("ignoreBlocked", ignoreBlocked);
    }

    public static void toggleAskBeforeCall() {
        askBeforeCall = !askBeforeCall;
        save("askBeforeCall", askBeforeCall);
    }

    public static void toggleConfirmBeforeSending() {
        confirmBeforeSending = !confirmBeforeSending;
        save("confirmBeforeSending", confirmBeforeSending);
    }

    public static void toggleConfirmSendPhotoVideo() {
        confirmSendPhotoVideo = !confirmSendPhotoVideo;
        save("confirmSendPhotoVideo", confirmSendPhotoVideo);
    }

    public static void toggleConfirmSendVoice() {
        confirmSendVoice = !confirmSendVoice;
        save("confirmSendVoice", confirmSendVoice);
    }

    public static void toggleConfirmSendRoundVideo() {
        confirmSendRoundVideo = !confirmSendRoundVideo;
        save("confirmSendRoundVideo", confirmSendRoundVideo);
    }

    public static void toggleConfirmSendGif() {
        confirmSendGif = !confirmSendGif;
        save("confirmSendGif", confirmSendGif);
    }

    public static void toggleConfirmSendSticker() {
        confirmSendSticker = !confirmSendSticker;
        save("confirmSendSticker", confirmSendSticker);
    }

    public static void toggleConfirmSendDocument() {
        confirmSendDocument = !confirmSendDocument;
        save("confirmSendDocument", confirmSendDocument);
    }

    public static void toggleConfirmSendAudio() {
        confirmSendAudio = !confirmSendAudio;
        save("confirmSendAudio", confirmSendAudio);
    }


    public static void setDownloadSpeedBoost(int val) {
        downloadSpeedBoost = val;
        save("downloadSpeedBoost", val);
    }

    public static void setLightEnabled(boolean val) {
        lightEnabled = val;
        save("lightEnabled", val);
        VeyraLightMode.onSettingsChanged();
    }

    public static void setLightAuto(boolean val) {
        lightAuto = val;
        save("lightAuto", val);
        VeyraLightMode.onSettingsChanged();
    }

    public static void setLightPauseUpdates(boolean val) {
        lightPauseUpdates = val;
        save("lightPauseUpdates", val);
        VeyraLightMode.onSettingsChanged();
    }

    public static void setLightRefreshMinutes(int val) {
        lightRefreshMinutes = val;
        save("lightRefreshMinutes", val);
        VeyraLightMode.onSettingsChanged();
    }

    public static void setLightSkipMutedChannels(boolean val) {
        lightSkipMutedChannels = val;
        save("lightSkipMutedChannels", val);
    }

    public static void setLightNoAutoDownload(boolean val) {
        lightNoAutoDownload = val;
        save("lightNoAutoDownload", val);
    }

    public static void setLightNoAutoplay(boolean val) {
        lightNoAutoplay = val;
        save("lightNoAutoplay", val);
    }

    public static void setLightSmallPhotos(boolean val) {
        lightSmallPhotos = val;
        save("lightSmallPhotos", val);
    }

    public static void setLightCallSaving(boolean val) {
        lightCallSaving = val;
        save("lightCallSaving", val);
    }

    public static void setLightNoAvatars(boolean val) {
        lightNoAvatars = val;
        save("lightNoAvatars", val);
    }

    public static void setLightNoStickers(boolean val) {
        lightNoStickers = val;
        save("lightNoStickers", val);
    }

    public static void setLightNoEmoji(boolean val) {
        lightNoEmoji = val;
        save("lightNoEmoji", val);
    }

    public static void setLightNoEffects(boolean val) {
        lightNoEffects = val;
        save("lightNoEffects", val);
    }

    public static void setLinkPreviewFixer(boolean val) {
        linkPreviewFixer = val;
        save("linkPreviewFixer", val);
    }

    public static void setLinkFixInstagram(boolean val) {
        linkFixInstagram = val;
        save("linkFixInstagram", val);
    }

    public static void setLinkFixInstagramHost(String host) {
        linkFixInstagramHost = sanitizeHost(host, DEFAULT_LINK_FIX_INSTAGRAM_HOST);
        save("linkFixInstagramHost", linkFixInstagramHost);
    }

    public static void setLinkFixTwitter(boolean val) {
        linkFixTwitter = val;
        save("linkFixTwitter", val);
    }

    public static void setLinkFixTwitterHost(String host) {
        linkFixTwitterHost = sanitizeHost(host, DEFAULT_LINK_FIX_TWITTER_HOST);
        save("linkFixTwitterHost", linkFixTwitterHost);
    }

    public static void setLinkFixTikTok(boolean val) {
        linkFixTikTok = val;
        save("linkFixTikTok", val);
    }

    public static void setLinkFixTikTokHost(String host) {
        linkFixTikTokHost = sanitizeHost(host, DEFAULT_LINK_FIX_TIKTOK_HOST);
        save("linkFixTikTokHost", linkFixTikTokHost);
    }

    public static void setLinkFixReddit(boolean val) {
        linkFixReddit = val;
        save("linkFixReddit", val);
    }

    public static void setLinkFixRedditHost(String host) {
        linkFixRedditHost = sanitizeHost(host, DEFAULT_LINK_FIX_REDDIT_HOST);
        save("linkFixRedditHost", linkFixRedditHost);
    }

    public static void resetLinkPreviewFixer() {
        setLinkPreviewFixer(true);
        setLinkFixInstagram(true);
        setLinkFixInstagramHost(DEFAULT_LINK_FIX_INSTAGRAM_HOST);
        setLinkFixTwitter(true);
        setLinkFixTwitterHost(DEFAULT_LINK_FIX_TWITTER_HOST);
        setLinkFixTikTok(true);
        setLinkFixTikTokHost(DEFAULT_LINK_FIX_TIKTOK_HOST);
        setLinkFixReddit(true);
        setLinkFixRedditHost(DEFAULT_LINK_FIX_REDDIT_HOST);
    }

    public static String sanitizeHost(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String s = raw.trim().toLowerCase(java.util.Locale.US);
        if (s.startsWith("https://")) {
            s = s.substring(8);
        } else if (s.startsWith("http://")) {
            s = s.substring(7);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty() || !s.contains(".")) {
            return fallback;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-')) {
                return fallback;
            }
        }
        return s;
    }

    public static int getApiId(int account) {
        if (ApplicationLoader.applicationContext == null) return org.telegram.messenger.BuildVars.APP_ID;
        SharedPreferences p = ApplicationLoader.applicationContext.getSharedPreferences("veyra_credentials_" + account, 0);
        int customId = p.getInt("api_id", 0);
        return customId > 0 ? customId : org.telegram.messenger.BuildVars.APP_ID;
    }

    public static String getApiHash(int account) {
        if (ApplicationLoader.applicationContext == null) return org.telegram.messenger.BuildVars.APP_HASH;
        SharedPreferences p = ApplicationLoader.applicationContext.getSharedPreferences("veyra_credentials_" + account, 0);
        String customHash = p.getString("api_hash", null);
        return (customHash != null && customHash.trim().length() == 32) ? customHash.trim() : org.telegram.messenger.BuildVars.APP_HASH;
    }

    public static boolean hasCustomCredentials(int account) {
        if (ApplicationLoader.applicationContext == null) return false;
        SharedPreferences p = ApplicationLoader.applicationContext.getSharedPreferences("veyra_credentials_" + account, 0);
        return p.getInt("api_id", 0) > 0 && p.getString("api_hash", "").trim().length() == 32;
    }

    public static void setCustomCredentials(int account, int apiId, String apiHash) {
        if (ApplicationLoader.applicationContext == null) return;
        SharedPreferences p = ApplicationLoader.applicationContext.getSharedPreferences("veyra_credentials_" + account, 0);
        p.edit().putInt("api_id", apiId).putString("api_hash", apiHash).apply();
    }

    public static void clearCustomCredentials(int account) {
        if (ApplicationLoader.applicationContext == null) return;
        SharedPreferences p = ApplicationLoader.applicationContext.getSharedPreferences("veyra_credentials_" + account, 0);
        p.edit().clear().apply();
    }

    public static void setUnlockProfileGiftOrbit(boolean val) {
        unlockProfileGiftOrbit = val;
        save("unlockProfileGiftOrbit", val);
    }

    public static void setUnlockProfileClubLight(boolean val) {
        unlockProfileClubLight = val;
        save("unlockProfileClubLight", val);
    }

    public static void setUnlockProfileRedesign(boolean val) {
        unlockProfileRedesign = val;
        save("unlockProfileRedesign", val);
    }

    public static void setProfileOrbitAllUniqueGifts(boolean val) {
        profileOrbitAllUniqueGifts = val;
        save("profileOrbitAllUniqueGifts", val);
    }

    private static void save(String key, boolean val) {
        ensurePrefs();
        if (prefs != null) prefs.edit().putBoolean(key, val).apply();
    }

    private static void save(String key, int val) {
        ensurePrefs();
        if (prefs != null) prefs.edit().putInt(key, val).apply();
    }

    private static void save(String key, String val) {
        ensurePrefs();
        if (prefs != null) prefs.edit().putString(key, val).apply();
    }
}
