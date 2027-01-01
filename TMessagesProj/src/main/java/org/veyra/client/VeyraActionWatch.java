package org.veyra.client;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.os.Build;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tlgen.*;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.VeyraActionLogActivity;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

// Veyra: "watched" people of the Action Log.
// Tracks per-person rules (event mask, alert priority, cooldown, tap destination, snooze, note)
// plus global pause and quiet hours. Stored in SharedPreferences "veyra_action_watch":
// - "<account>_<uid>" (int mask, or legacy boolean true = WATCH_ALL): active rule mask (absent = off)
// - "saved_<account>_<uid>" (int): remembered custom mask when toggled off, restored on re-enable
// - "mode_<account>_<uid>" (int): ALERT_DEFAULT / ALERT_URGENT / ALERT_SILENT
// - "cd_<account>_<uid>" (int): cooldown seconds between notifications per person
// - "tap_<account>_<uid>" (int): TAP_OBSERVATION (default) / TAP_CHAT
// - "snooze_<account>_<uid>" (long): unix ms until temporary mute ends
// - "note_<account>_<uid>" (String): short custom label shown in Watchlist and alerts
// - "global_pause_until", "quiet_enabled", "quiet_start", "quiet_end", "quiet_silent"
public final class VeyraActionWatch {

    private static final String PREFS = "veyra_action_watch";
    private static final String CHANNEL_DEFAULT = "veyra_action_watch";
    private static final String CHANNEL_URGENT = "veyra_action_watch_urgent";
    private static final String CHANNEL_SILENT = "veyra_action_watch_silent";

    private static final String KEY_SAVED = "saved_";
    private static final String KEY_MODE = "mode_";
    private static final String KEY_COOLDOWN = "cd_";
    private static final String KEY_TAP = "tap_";
    private static final String KEY_SNOOZE = "snooze_";
    private static final String KEY_NOTE = "note_";

    private static final String KEY_GLOBAL_PAUSE = "global_pause_until";
    private static final String KEY_QUIET_ENABLED = "quiet_enabled";
    private static final String KEY_QUIET_START = "quiet_start";
    private static final String KEY_QUIET_END = "quiet_end";
    private static final String KEY_QUIET_SILENT = "quiet_silent";

    // What a watched person notifies about (bits of the mask).
    public static final int WATCH_MESSAGES = 1;        // deleted / edited messages, chat deleted for both
    public static final int WATCH_REACTIONS = 2;
    public static final int WATCH_PROFILE = 4;         // name, username, photo, phone, bio, Premium, contact, emoji status, birthday
    public static final int WATCH_ONLINE = 8;          // came online
    public static final int WATCH_TYPING = 16;         // typed without sending
    public static final int WATCH_LAST_SEEN = 32;
    public static final int WATCH_STORIES = 64;
    public static final int WATCH_ACCOUNT_DELETED = 128;
    public static final int WATCH_OFFLINE = 256;       // went offline
    public static final int WATCH_TYPING_LIVE = 512;   // instant alert when typing/recording starts

    // Default 8-bit mask preserved for backward compatibility.
    public static final int WATCH_ALL = 255;
    public static final int WATCH_ALL_EXTENDED = 1023;

    // Legacy 8-item arrays kept intact for compatibility.
    public static final int[] CATEGORIES = {WATCH_MESSAGES, WATCH_REACTIONS, WATCH_PROFILE, WATCH_ONLINE, WATCH_TYPING, WATCH_LAST_SEEN, WATCH_STORIES, WATCH_ACCOUNT_DELETED};
    public static final String[] CATEGORY_TITLES = {"Deleted & Edited Messages", "Reactions", "Profile Changes", "Coming Online",
            "Typing Without Sending", "Last Seen Hidden or Shown", "New Stories", "Account Deleted"};

    // Full 10-category set used by VeyraWatchSheet and summaries.
    public static final int[] ALL_CATEGORIES = {
            WATCH_MESSAGES, WATCH_REACTIONS, WATCH_PROFILE, WATCH_ONLINE, WATCH_OFFLINE,
            WATCH_TYPING_LIVE, WATCH_TYPING, WATCH_LAST_SEEN, WATCH_STORIES, WATCH_ACCOUNT_DELETED
    };
    public static final String[] ALL_CATEGORY_TITLES = {
            "Messages & Deletes", "Reactions", "Profile Changes", "Coming Online", "Going Offline",
            "Live Typing Started", "Typed, Didn't Send", "Last Seen Privacy", "New Stories", "Account Deleted"
    };
    public static final String[] ALL_CATEGORY_SUBTITLES = {
            "Deleted, edited messages or cleared chat",
            "Reactions added or taken back",
            "Name, photo, username, bio, phone & status",
            "Alert when they appear online",
            "Alert when they go offline",
            "Instant alert as soon as typing/recording starts",
            "Typed or recorded and cancelled without sending",
            "When they hide or reveal their last seen",
            "When they post a new story",
            "If their Telegram account is deleted"
    };

    // Quick rule presets.
    public static final int PRESET_STANDARD = WATCH_ALL;
    public static final int PRESET_STEALTH = WATCH_MESSAGES | WATCH_REACTIONS | WATCH_ACCOUNT_DELETED;
    public static final int PRESET_PRESENCE = WATCH_ONLINE | WATCH_OFFLINE | WATCH_TYPING_LIVE | WATCH_TYPING | WATCH_LAST_SEEN;
    public static final int PRESET_PROFILE = WATCH_PROFILE | WATCH_STORIES | WATCH_LAST_SEEN | WATCH_ACCOUNT_DELETED;
    public static final int PRESET_EVERYTHING = WATCH_ALL_EXTENDED;

    public static final int[] PRESET_MASKS = {PRESET_STANDARD, PRESET_STEALTH, PRESET_PRESENCE, PRESET_PROFILE, PRESET_EVERYTHING};
    public static final String[] PRESET_NAMES = {"Standard", "Deletes & Edits", "Live Presence", "Profile & Stories", "Everything"};

    // Per-person alert delivery modes.
    public static final int ALERT_DEFAULT = 0;
    public static final int ALERT_URGENT = 1;
    public static final int ALERT_SILENT = 2;

    // Per-person cooldown options (seconds).
    public static final int[] COOLDOWN_OPTIONS = {0, 60, 300, 900, 3600};
    public static final String[] COOLDOWN_LABELS = {"Instant", "1 min", "5 min", "15 min", "1 hour"};

    // Tap destination when clicking a Watcher notification.
    public static final int TAP_OBSERVATION = 0;
    public static final int TAP_CHAT = 1;

    private static final int MAX_STACK_LINES = 6;
    private static final long LIVE_TYPING_MIN_INTERVAL_MS = 45_000L;

    public interface Listener {
        void onWatchChanged(int account, long uid);
    }

    private static final ConcurrentHashMap<String, Integer> watched = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> lastAlertAtMs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> lastLiveTypingAtMs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ArrayDeque<String>> alertStacks = new ConcurrentHashMap<>();
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private static volatile boolean loaded;
    private static boolean channelsCreated;

    private VeyraActionWatch() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(int account, long uid) {
        return account + "_" + uid;
    }

    private static boolean isBaseWatchKey(String k) {
        if (k == null || k.isEmpty()) return false;
        char c = k.charAt(0);
        return c >= '0' && c <= '9' && k.indexOf('_') > 0;
    }

    private static void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (VeyraActionWatch.class) {
            if (loaded) {
                return;
            }
            loadFromPrefsLocked();
            loaded = true;
        }
    }

    private static void loadFromPrefsLocked() {
        watched.clear();
        try {
            for (Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
                String k = e.getKey();
                if (!isBaseWatchKey(k)) {
                    continue;
                }
                Object v = e.getValue();
                if (Boolean.TRUE.equals(v)) {
                    watched.put(k, WATCH_ALL);
                } else if (v instanceof Integer && (Integer) v != 0) {
                    watched.put(k, (Integer) v);
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    public static void reload() {
        synchronized (VeyraActionWatch.class) {
            loadFromPrefsLocked();
            loaded = true;
        }
        notifyChanged(-1, 0);
    }

    public static void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public static void removeListener(Listener l) {
        if (l != null) {
            listeners.remove(l);
        }
    }

    private static void notifyChanged(int account, long uid) {
        if (listeners.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (Listener l : listeners) {
                try {
                    l.onWatchChanged(account, uid);
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        });
    }

    // ---- per-person watch state & rules ----

    public static boolean isWatched(int account, long uid) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            return false;
        }
        ensureLoaded();
        return watched.containsKey(key(account, uid));
    }

    // Toggling on restores any previously customized mask; toggling off remembers it.
    public static void setWatched(int account, long uid, boolean value) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            return;
        }
        if (value) {
            int saved = getSavedMask(account, uid);
            setMask(account, uid, saved != 0 ? saved : WATCH_ALL);
        } else {
            int current = getMask(account, uid);
            if (current != 0) {
                prefs().edit().putInt(KEY_SAVED + key(account, uid), current).apply();
            }
            setMask(account, uid, 0);
        }
    }

    public static int getSavedMask(int account, long uid) {
        ensureLoaded();
        String k = key(account, uid);
        Integer active = watched.get(k);
        if (active != null && active != 0) {
            return active;
        }
        int saved = prefs().getInt(KEY_SAVED + k, 0);
        return saved != 0 ? saved : WATCH_ALL;
    }

    // The active categories a person is watched for; 0 = not watched.
    public static int getMask(int account, long uid) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            return 0;
        }
        ensureLoaded();
        Integer m = watched.get(key(account, uid));
        return m != null ? m : 0;
    }

    public static void setMask(int account, long uid, int mask) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            return;
        }
        ensureLoaded();
        String k = key(account, uid);
        int clean = mask & WATCH_ALL_EXTENDED;
        if (clean != 0) {
            watched.put(k, clean);
            prefs().edit().remove(k).putInt(k, clean).putInt(KEY_SAVED + k, clean).apply();
        } else {
            watched.remove(k);
            prefs().edit().remove(k).apply();
            clearAlertStack(account, uid);
        }
        notifyChanged(account, uid);
    }

    public static int getAlertMode(int account, long uid) {
        return prefs().getInt(KEY_MODE + key(account, uid), ALERT_DEFAULT);
    }

    public static void setAlertMode(int account, long uid, int mode) {
        int m = mode == ALERT_URGENT || mode == ALERT_SILENT ? mode : ALERT_DEFAULT;
        prefs().edit().putInt(KEY_MODE + key(account, uid), m).apply();
        notifyChanged(account, uid);
    }

    public static int getCooldownSec(int account, long uid) {
        return Math.max(0, prefs().getInt(KEY_COOLDOWN + key(account, uid), 0));
    }

    public static void setCooldownSec(int account, long uid, int seconds) {
        prefs().edit().putInt(KEY_COOLDOWN + key(account, uid), Math.max(0, seconds)).apply();
        notifyChanged(account, uid);
    }

    public static int getTapTarget(int account, long uid) {
        return prefs().getInt(KEY_TAP + key(account, uid), TAP_OBSERVATION);
    }

    public static void setTapTarget(int account, long uid, int target) {
        prefs().edit().putInt(KEY_TAP + key(account, uid), target == TAP_CHAT ? TAP_CHAT : TAP_OBSERVATION).apply();
        notifyChanged(account, uid);
    }

    public static long getSnoozeUntilMs(int account, long uid) {
        long until = prefs().getLong(KEY_SNOOZE + key(account, uid), 0L);
        if (until > 0 && until <= System.currentTimeMillis()) {
            prefs().edit().remove(KEY_SNOOZE + key(account, uid)).apply();
            return 0L;
        }
        return until;
    }

    public static boolean isSnoozed(int account, long uid) {
        return getSnoozeUntilMs(account, uid) > System.currentTimeMillis();
    }

    public static void setSnoozeUntilMs(int account, long uid, long untilMs) {
        String k = KEY_SNOOZE + key(account, uid);
        if (untilMs > System.currentTimeMillis()) {
            prefs().edit().putLong(k, untilMs).apply();
        } else {
            prefs().edit().remove(k).apply();
        }
        notifyChanged(account, uid);
    }

    public static String getNote(int account, long uid) {
        String n = prefs().getString(KEY_NOTE + key(account, uid), null);
        return n != null ? n.trim() : "";
    }

    public static void setNote(int account, long uid, String note) {
        String k = KEY_NOTE + key(account, uid);
        String clean = note != null ? note.trim() : "";
        if (clean.length() > 40) {
            clean = clean.substring(0, 40);
        }
        if (clean.isEmpty()) {
            prefs().edit().remove(k).apply();
        } else {
            prefs().edit().putString(k, clean).apply();
        }
        notifyChanged(account, uid);
    }

    // ---- global pause & quiet hours ----

    public static long getGlobalPauseUntilMs() {
        long until = prefs().getLong(KEY_GLOBAL_PAUSE, 0L);
        if (until > 0 && until != Long.MAX_VALUE && until <= System.currentTimeMillis()) {
            prefs().edit().remove(KEY_GLOBAL_PAUSE).apply();
            return 0L;
        }
        return until;
    }

    public static boolean isGloballyPaused() {
        long until = getGlobalPauseUntilMs();
        return until == Long.MAX_VALUE || until > System.currentTimeMillis();
    }

    public static void setGlobalPauseUntilMs(long untilMs) {
        if (untilMs == Long.MAX_VALUE || untilMs > System.currentTimeMillis()) {
            prefs().edit().putLong(KEY_GLOBAL_PAUSE, untilMs).apply();
        } else {
            prefs().edit().remove(KEY_GLOBAL_PAUSE).apply();
        }
        notifyChanged(-1, 0);
    }

    public static boolean isQuietHoursEnabled() {
        return prefs().getBoolean(KEY_QUIET_ENABLED, false);
    }

    public static int getQuietStartMinutes() {
        return prefs().getInt(KEY_QUIET_START, 23 * 60);
    }

    public static int getQuietEndMinutes() {
        return prefs().getInt(KEY_QUIET_END, 7 * 60);
    }

    // true = downgrade to silent during quiet hours; false = suppress completely.
    public static boolean isQuietDowngradeToSilent() {
        return prefs().getBoolean(KEY_QUIET_SILENT, true);
    }

    public static void setQuietHours(boolean enabled, int startMinutes, int endMinutes, boolean downgradeToSilent) {
        prefs().edit()
                .putBoolean(KEY_QUIET_ENABLED, enabled)
                .putInt(KEY_QUIET_START, ((startMinutes % 1440) + 1440) % 1440)
                .putInt(KEY_QUIET_END, ((endMinutes % 1440) + 1440) % 1440)
                .putBoolean(KEY_QUIET_SILENT, downgradeToSilent)
                .apply();
        notifyChanged(-1, 0);
    }

    public static boolean isInQuietHoursNow() {
        if (!isQuietHoursEnabled()) {
            return false;
        }
        int start = getQuietStartMinutes();
        int end = getQuietEndMinutes();
        if (start == end) {
            return false;
        }
        Calendar c = Calendar.getInstance();
        int now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        return start < end ? (now >= start && now < end) : (now >= start || now < end);
    }

    public static String formatMinutes(int minutes) {
        int m = ((minutes % 1440) + 1440) % 1440;
        return String.format(Locale.US, "%02d:%02d", m / 60, m % 60);
    }

    public static String formatCooldown(int seconds) {
        if (seconds <= 0) return "Instant";
        if (seconds < 3600) return (seconds / 60) + "m";
        return (seconds / 3600) + "h";
    }

    public static String alertModeLabel(int mode) {
        switch (mode) {
            case ALERT_URGENT: return "Urgent";
            case ALERT_SILENT: return "Silent";
            default: return "Default";
        }
    }

    public static String presetName(int mask) {
        int clean = mask & WATCH_ALL_EXTENDED;
        for (int i = 0; i < PRESET_MASKS.length; i++) {
            if (PRESET_MASKS[i] == clean) {
                return PRESET_NAMES[i];
            }
        }
        return "Custom";
    }

    public static String formatUntilTime(long untilMs) {
        if (untilMs == Long.MAX_VALUE) {
            return "until resumed";
        }
        long diffMin = Math.max(1, (untilMs - System.currentTimeMillis() + 59_999L) / 60_000L);
        if (diffMin < 60) {
            return diffMin + "m left";
        }
        if (diffMin < 24 * 60) {
            return "until " + LocaleController.getInstance().getFormatterDay().format(untilMs);
        }
        return "until " + LocaleController.getInstance().getChatFullDate().format(untilMs);
    }

    public static String summary(int account, long uid) {
        int mask = getMask(account, uid);
        if (mask == 0) {
            return "Off";
        }
        if (isGloballyPaused()) {
            return "Paused globally (" + formatUntilTime(getGlobalPauseUntilMs()) + ")";
        }
        long snooze = getSnoozeUntilMs(account, uid);
        if (snooze > 0) {
            return "Snoozed (" + formatUntilTime(snooze) + ")";
        }
        int n = Integer.bitCount(mask & WATCH_ALL_EXTENDED);
        StringBuilder sb = new StringBuilder();
        sb.append(n == ALL_CATEGORIES.length ? "All events" : n + (n == 1 ? " rule" : " rules"));
        int mode = getAlertMode(account, uid);
        if (mode != ALERT_DEFAULT) {
            sb.append(" · ").append(alertModeLabel(mode));
        }
        int cd = getCooldownSec(account, uid);
        if (cd > 0) {
            sb.append(" · ").append(formatCooldown(cd)).append(" cooldown");
        }
        return sb.toString();
    }

    public static boolean areNotificationsEnabled() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= 33) {
                return ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
            }
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    // ---- watched-only smart tracking helpers (used by VeyraActionLog) ----

    public static boolean wantsOnlineTracking(int account, long uid) {
        return (getMask(account, uid) & (WATCH_ONLINE | WATCH_OFFLINE)) != 0;
    }

    public static boolean wantsTypingTracking(int account, long uid) {
        return (getMask(account, uid) & WATCH_TYPING) != 0;
    }

    public static boolean wantsLiveTyping(int account, long uid) {
        return (getMask(account, uid) & WATCH_TYPING_LIVE) != 0;
    }

    // ---- listing & cleanup ----

    public static ArrayList<Long> watchedUsers(int account) {
        ensureLoaded();
        String prefix = account + "_";
        ArrayList<Long> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : watched.entrySet()) {
            String k = e.getKey();
            if (!k.startsWith(prefix) || e.getValue() == null || e.getValue() == 0) {
                continue;
            }
            try {
                long uid = Long.parseLong(k.substring(prefix.length()));
                if (uid > 0 && !VeyraProtection.isProtectedUser(account, uid)) {
                    out.add(uid);
                }
            } catch (Exception ignore) {
            }
        }
        Collections.sort(out);
        return out;
    }

    public static int count(int account) {
        return watchedUsers(account).size();
    }

    // Clears the stacked notification inbox when the user inspects this person's Observation.
    public static void clearAlertStack(int account, long uid) {
        String k = key(account, uid);
        alertStacks.remove(k);
        try {
            NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel("veyra_watch_" + k, 1);
        } catch (Throwable ignore) {
        }
    }

    // Logout.
    public static void clearAccount(int account) {
        ensureLoaded();
        String prefix = account + "_";
        SharedPreferences.Editor editor = prefs().edit();
        for (String k : new ArrayList<>(watched.keySet())) {
            if (k.startsWith(prefix)) {
                watched.remove(k);
                alertStacks.remove(k);
                lastAlertAtMs.remove(k);
                lastLiveTypingAtMs.remove(k);
            }
        }
        for (String k : prefs().getAll().keySet()) {
            if (k.startsWith(prefix)
                    || k.startsWith(KEY_SAVED + prefix)
                    || k.startsWith(KEY_MODE + prefix)
                    || k.startsWith(KEY_COOLDOWN + prefix)
                    || k.startsWith(KEY_TAP + prefix)
                    || k.startsWith(KEY_SNOOZE + prefix)
                    || k.startsWith(KEY_NOTE + prefix)) {
                editor.remove(k);
            }
        }
        editor.apply();
        notifyChanged(account, 0);
    }

    // ---- event delivery ----

    private static int categoryOf(VeyraActionLog.Entry e) {
        switch (e.type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
            case VeyraActionLog.TYPE_CHAT_WIPED:
                return WATCH_MESSAGES;
            case VeyraActionLog.TYPE_REACTION_ADDED:
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return WATCH_REACTIONS;
            case VeyraActionLog.TYPE_ONLINE:
                return "1".equals(e.newValue) ? WATCH_ONLINE : WATCH_OFFLINE;
            case VeyraActionLog.TYPE_TYPED_NOT_SENT:
                return WATCH_TYPING;
            case VeyraActionLog.TYPE_LAST_SEEN:
                return WATCH_LAST_SEEN;
            case VeyraActionLog.TYPE_STORY:
                return WATCH_STORIES;
            case VeyraActionLog.TYPE_ACCOUNT_DELETED:
                return WATCH_ACCOUNT_DELETED;
            default:
                return WATCH_PROFILE;
        }
    }

    private static boolean isCriticalEvent(int type) {
        return type == VeyraActionLog.TYPE_CHAT_WIPED || type == VeyraActionLog.TYPE_ACCOUNT_DELETED;
    }

    // Called from VeyraActionLog when a watched user starts typing / recording live.
    static void onLiveTyping(int account, long uid, String kind) {
        if (TextUtils.isEmpty(kind) || VeyraProtection.isProtectedUser(account, uid)) {
            return;
        }
        if ((getMask(account, uid) & WATCH_TYPING_LIVE) == 0) {
            return;
        }
        String k = key(account, uid);
        long now = System.currentTimeMillis();
        Long prev = lastLiveTypingAtMs.get(k);
        if (prev != null && now - prev < LIVE_TYPING_MIN_INTERVAL_MS) {
            return;
        }
        lastLiveTypingAtMs.put(k, now);
        String line;
        if (VeyraActionLog.TYPING_VOICE.equals(kind)) {
            line = "Recording a voice message…";
        } else if (VeyraActionLog.TYPING_ROUND.equals(kind)) {
            line = "Recording a video message…";
        } else {
            line = "Started typing…";
        }
        deliver(account, uid, (int) (now / 1000L), 0, line, false);
    }

    // Log queue, right after the entry was written.
    static void onEvent(int account, VeyraActionLog.Entry e) {
        if (e == null || VeyraProtection.isProtectedUser(account, e.uid)) {
            return;
        }
        int cat = categoryOf(e);
        if ((getMask(account, e.uid) & cat) == 0) {
            return;
        }
        String text = VeyraActionLogActivity.title(e);
        String detail = VeyraActionLogActivity.detail(e);
        if (!TextUtils.isEmpty(detail)) {
            text = text + ": " + detail.replace('\n', ' ');
        }
        deliver(account, e.uid, e.date, e.mid, text, isCriticalEvent(e.type));
    }

    private static void deliver(int account, long uid, int dateSec, int mid, String text, boolean critical) {
        if (isGloballyPaused() || isSnoozed(account, uid)) {
            return;
        }
        boolean quietNow = isInQuietHoursNow();
        if (quietNow && !isQuietDowngradeToSilent() && !critical) {
            return;
        }
        String k = key(account, uid);
        long now = System.currentTimeMillis();
        int cooldownSec = getCooldownSec(account, uid);
        if (!critical && cooldownSec > 0) {
            Long last = lastAlertAtMs.get(k);
            if (last != null && now - last < cooldownSec * 1000L) {
                return;
            }
        }
        lastAlertAtMs.put(k, now);

        try {
            Context context = ApplicationLoader.applicationContext;
            createChannels(context);
            TLGen_User user = MessagesController.getInstance(account).getUser(uid);
            if (user == null) {
                user = VeyraScope.findUser(account, uid);
            }
            String name = user != null ? UserObject.getUserName(user) : "User " + uid;
            String note = getNote(account, uid);
            String subText = TextUtils.isEmpty(note) ? "Veyra Watcher" : "Veyra Watcher · " + note;

            int mode = getAlertMode(account, uid);
            if (quietNow && mode != ALERT_SILENT) {
                mode = ALERT_SILENT;
            }
            String channel = mode == ALERT_URGENT ? CHANNEL_URGENT : mode == ALERT_SILENT ? CHANNEL_SILENT : CHANNEL_DEFAULT;
            int priority = mode == ALERT_URGENT ? NotificationCompat.PRIORITY_HIGH
                    : mode == ALERT_SILENT ? NotificationCompat.PRIORITY_LOW : NotificationCompat.PRIORITY_DEFAULT;

            // Stack recent lines cleanly so rapid events don't overwrite each other.
            ArrayDeque<String> stack = alertStacks.computeIfAbsent(k, ignored -> new ArrayDeque<>());
            ArrayList<String> snapshot;
            synchronized (stack) {
                stack.addFirst(text);
                while (stack.size() > MAX_STACK_LINES) {
                    stack.removeLast();
                }
                snapshot = new ArrayList<>(stack);
            }

            Intent intent = new Intent(context, LaunchActivity.class);
            intent.setAction("com.tmessages.openchat" + Math.random() + Integer.MAX_VALUE);
            intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            intent.putExtra("currentAccount", account);
            if (getTapTarget(account, uid) == TAP_CHAT) {
                intent.putExtra("userId", uid);
                if (mid > 0) {
                    intent.putExtra("message_id", mid);
                }
            } else {
                intent.putExtra("veyra_open_observation_uid", uid);
            }
            PendingIntent pending = PendingIntent.getActivity(context, (int) (uid ^ (uid >>> 32)), intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(name)
                    .setContentText(text)
                    .setSubText(subText)
                    .setWhen(dateSec > 0 ? dateSec * 1000L : now)
                    .setShowWhen(true)
                    .setAutoCancel(true)
                    .setContentIntent(pending)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setPriority(priority);
            if (mode == ALERT_SILENT) {
                builder.setSilent(true);
            }
            if (snapshot.size() > 1) {
                NotificationCompat.InboxStyle inbox = new NotificationCompat.InboxStyle()
                        .setBigContentTitle(name)
                        .setSummaryText(snapshot.size() + " recent events");
                for (int i = 0; i < snapshot.size(); i++) {
                    inbox.addLine(snapshot.get(i));
                }
                builder.setStyle(inbox);
                builder.setNumber(snapshot.size());
            } else {
                builder.setStyle(new NotificationCompat.BigTextStyle().bigText(text));
            }
            Bitmap avatar = loadCircularAvatar(account, uid, user);
            if (avatar != null) {
                builder.setLargeIcon(avatar);
            }
            NotificationManagerCompat.from(context).notify("veyra_watch_" + k, 1, builder.build());
        } catch (SecurityException ignore) {
            // notifications not allowed
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static Bitmap loadCircularAvatar(int account, long uid, TLGen_User user) {
        try {
            File file = null;
            if (user != null && user.photo != null && user.photo.photo_small != null) {
                File f = FileLoader.getInstance(account).getPathToAttach(user.photo.photo_small, true);
                if (f != null && f.exists()) {
                    file = f;
                }
            }
            if (file == null && user != null && user.photo != null && user.photo.photo_id != 0) {
                File f = VeyraActionLog.photoFile(account, uid, user.photo.photo_id);
                if (f != null && f.exists()) {
                    file = f;
                }
            }
            if (file == null) {
                return null;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
            int target = AndroidUtilities.dp(48);
            int sample = 1;
            while (opts.outWidth / (sample * 2) >= target && opts.outHeight / (sample * 2) >= target) {
                sample *= 2;
            }
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            Bitmap raw = BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
            if (raw == null) {
                return null;
            }
            int size = Math.min(raw.getWidth(), raw.getHeight());
            if (size <= 0) {
                return raw;
            }
            Bitmap out = Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            float r = target / 2f;
            canvas.drawCircle(r, r, r, paint);
            paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
            int sx = (raw.getWidth() - size) / 2;
            int sy = (raw.getHeight() - size) / 2;
            canvas.drawBitmap(raw, new Rect(sx, sy, sx + size, sy + size), new Rect(0, 0, target, target), paint);
            raw.recycle();
            return out;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static synchronized void createChannels(Context context) {
        if (channelsCreated || Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            if (manager.getNotificationChannel(CHANNEL_DEFAULT) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_DEFAULT, "Veyra: Watched People", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("Action Log events of the people you watch");
                manager.createNotificationChannel(ch);
            }
            if (manager.getNotificationChannel(CHANNEL_URGENT) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_URGENT, "Veyra: Urgent Watch Alerts", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("High-priority heads-up alerts for watched people");
                ch.enableVibration(true);
                manager.createNotificationChannel(ch);
            }
            if (manager.getNotificationChannel(CHANNEL_SILENT) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_SILENT, "Veyra: Silent Watch Alerts", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Quiet alerts without sound or vibration");
                ch.setSound(null, null);
                ch.enableVibration(false);
                manager.createNotificationChannel(ch);
            }
        }
        channelsCreated = true;
    }
}
