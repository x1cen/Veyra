package org.veyra.client;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.VeyraActionLogActivity;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Veyra: "watched" people of the Action Log. Every new entry of a watched person in the categories chosen
// for them (except going offline, which would come right after every "came online") shows a local
// notification; tapping it opens the chat.
// Stored in SharedPreferences "veyra_action_watch" (key "<account>_<uid>"): an int mask of WATCH_* bits,
// or boolean true from older versions (= every category). Kept in memory because the check runs for
// every logged event.
public final class VeyraActionWatch {

    private static final String PREFS = "veyra_action_watch";
    private static final String CHANNEL = "veyra_action_watch";

    // What a watched person notifies about (bits of the mask).
    public static final int WATCH_MESSAGES = 1;        // deleted / edited messages, chat deleted for both
    public static final int WATCH_REACTIONS = 2;
    public static final int WATCH_PROFILE = 4;         // name, username, photo, phone, bio, Premium, contact, emoji status, birthday
    public static final int WATCH_ONLINE = 8;          // came online
    public static final int WATCH_TYPING = 16;         // typed without sending
    public static final int WATCH_LAST_SEEN = 32;
    public static final int WATCH_STORIES = 64;
    public static final int WATCH_ACCOUNT_DELETED = 128;
    public static final int WATCH_ALL = 255;
    public static final int[] CATEGORIES = {WATCH_MESSAGES, WATCH_REACTIONS, WATCH_PROFILE, WATCH_ONLINE, WATCH_TYPING, WATCH_LAST_SEEN, WATCH_STORIES, WATCH_ACCOUNT_DELETED};
    public static final String[] CATEGORY_TITLES = {"Deleted & Edited Messages", "Reactions", "Profile Changes", "Coming Online",
            "Typing Without Sending", "Last Seen Hidden or Shown", "New Stories", "Account Deleted"};

    private static final ConcurrentHashMap<String, Integer> watched = new ConcurrentHashMap<>();
    private static volatile boolean loaded;
    private static boolean channelCreated;

    private VeyraActionWatch() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(int account, long uid) {
        return account + "_" + uid;
    }

    private static void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (VeyraActionWatch.class) {
            if (loaded) {
                return;
            }
            try {
                for (Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
                    Object v = e.getValue();
                    if (Boolean.TRUE.equals(v)) {
                        watched.put(e.getKey(), WATCH_ALL);
                    } else if (v instanceof Integer && (Integer) v != 0) {
                        watched.put(e.getKey(), (Integer) v);
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
            loaded = true;
        }
    }

    public static boolean isWatched(int account, long uid) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            return false;
        }
        ensureLoaded();
        return watched.containsKey(key(account, uid));
    }

    public static void setWatched(int account, long uid, boolean value) {
        setMask(account, uid, value ? WATCH_ALL : 0);
    }

    // The categories a person is watched for; 0 = not watched.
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
        if (mask != 0) {
            watched.put(k, mask);
            prefs().edit().remove(k).putInt(k, mask).apply();
        } else if (watched.remove(k) != null) {
            prefs().edit().remove(k).apply();
        }
    }

    private static int categoryOf(int type) {
        switch (type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
            case VeyraActionLog.TYPE_CHAT_WIPED:
                return WATCH_MESSAGES;
            case VeyraActionLog.TYPE_REACTION_ADDED:
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return WATCH_REACTIONS;
            case VeyraActionLog.TYPE_ONLINE:
                return WATCH_ONLINE;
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

    public static int count(int account) {
        ensureLoaded();
        String prefix = account + "_";
        String skipKey = !VeyraProtection.isSelfExempt(account) && org.telegram.messenger.BuildVars.DEVELOPER_USER_ID > 0
                ? key(account, org.telegram.messenger.BuildVars.DEVELOPER_USER_ID)
                : null;
        int n = 0;
        for (String k : watched.keySet()) {
            if (k.startsWith(prefix) && !k.equals(skipKey)) n++;
        }
        return n;
    }

    // Logout.
    public static void clearAccount(int account) {
        ensureLoaded();
        String prefix = account + "_";
        SharedPreferences.Editor editor = prefs().edit();
        for (String k : watched.keySet()) {
            if (k.startsWith(prefix)) {
                watched.remove(k);
                editor.remove(k);
            }
        }
        editor.apply();
    }

    // Log queue, right after the entry was written.
    static void onEvent(int account, VeyraActionLog.Entry e) {
        if (e == null || VeyraProtection.isProtectedUser(account, e.uid)) {
            return;
        }
        if (e.type == VeyraActionLog.TYPE_ONLINE && !"1".equals(e.newValue)) {
            return;
        }
        if ((getMask(account, e.uid) & categoryOf(e.type)) == 0) {
            return;
        }
        try {
            Context context = ApplicationLoader.applicationContext;
            createChannel(context);
            TLRPC.User user = MessagesController.getInstance(account).getUser(e.uid);
            String name = user != null ? UserObject.getUserName(user) : "Action Log";
            String text = VeyraActionLogActivity.title(e);
            String detail = VeyraActionLogActivity.detail(e);
            if (!TextUtils.isEmpty(detail)) {
                text = text + ": " + detail.replace('\n', ' ');
            }

            Intent intent = new Intent(context, LaunchActivity.class);
            intent.setAction("com.tmessages.openchat" + Math.random() + Integer.MAX_VALUE);
            intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            intent.putExtra("userId", e.uid);
            intent.putExtra("currentAccount", account);
            PendingIntent pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);

            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(name)
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setSubText("Veyra Action Log")
                    .setWhen(e.date * 1000L)
                    .setShowWhen(true)
                    .setAutoCancel(true)
                    .setContentIntent(pending)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT);
            // One notification per person, replaced by the newest event.
            NotificationManagerCompat.from(context).notify("veyra_watch_" + key(account, e.uid), 1, builder.build());
        } catch (SecurityException ignore) {
            // notifications not allowed
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static synchronized void createChannel(Context context) {
        if (channelCreated || Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "Veyra: Watched People", NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription("Action Log events of the people you watch");
            manager.createNotificationChannel(channel);
        }
        channelCreated = true;
    }
}
