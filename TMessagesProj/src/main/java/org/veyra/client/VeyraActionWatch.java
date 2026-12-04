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

// Veyra: "watched" people of the Action Log. Every new entry of a watched person (except going offline,
// which would come right after every "came online") shows a local notification; tapping it opens the chat.
// Stored in SharedPreferences "veyra_action_watch" (key "<account>_<uid>"), kept in memory because the
// check runs for every logged event.
public final class VeyraActionWatch {

    private static final String PREFS = "veyra_action_watch";
    private static final String CHANNEL = "veyra_action_watch";

    private static final ConcurrentHashMap<String, Boolean> watched = new ConcurrentHashMap<>();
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
                    if (Boolean.TRUE.equals(e.getValue())) {
                        watched.put(e.getKey(), Boolean.TRUE);
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
            loaded = true;
        }
    }

    public static boolean isWatched(int account, long uid) {
        ensureLoaded();
        return watched.containsKey(key(account, uid));
    }

    public static void setWatched(int account, long uid, boolean value) {
        ensureLoaded();
        String k = key(account, uid);
        if (value) {
            watched.put(k, Boolean.TRUE);
            prefs().edit().putBoolean(k, true).apply();
        } else if (watched.remove(k) != null) {
            prefs().edit().remove(k).apply();
        }
    }

    public static int count(int account) {
        ensureLoaded();
        String prefix = account + "_";
        int n = 0;
        for (String k : watched.keySet()) {
            if (k.startsWith(prefix)) n++;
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
        if (e.type == VeyraActionLog.TYPE_ONLINE && !"1".equals(e.newValue)) {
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
