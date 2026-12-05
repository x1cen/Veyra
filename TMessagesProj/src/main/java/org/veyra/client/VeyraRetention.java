package org.veyra.client;

import android.os.SystemClock;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;

import java.util.ArrayList;

import androidx.collection.LongSparseArray;

// Veyra: "Keep ... For" of the history data. Each kind has its own period in VeyraUIConfig
// (0 = forever, the default: nothing is ever deleted automatically):
//   deletedRetentionDays  kept deleted messages (counted from when they were deleted)
//   editRetentionDays     earlier versions of edited messages (from when they were saved)
//   reactionRetentionDays taken-back reactions (from when they were saved)
//   groupLogRetentionDays the Group Action Log
// The private-chat Action Log has its own (actionLogRetentionDays, VeyraActionLog).
// Runs on the account's storage queue: shortly after start-up, at most every 6 hours while messages
// are being kept, and right after a period is changed.
public final class VeyraRetention {

    private static final long INTERVAL = 6 * 60 * 60 * 1000L;
    private static final long STARTUP_DELAY = 20_000L;

    private static final long[] lastRun = new long[UserConfig.MAX_ACCOUNT_COUNT];

    private VeyraRetention() {
    }

    private static boolean nothingToDo() {
        return VeyraUIConfig.deletedRetentionDays <= 0 && VeyraUIConfig.editRetentionDays <= 0
                && VeyraUIConfig.reactionRetentionDays <= 0 && VeyraUIConfig.groupLogRetentionDays <= 0;
    }

    static void scheduleStartup(int account) {
        if (account < 0 || account >= lastRun.length || nothingToDo()) {
            return;
        }
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> run(account), STARTUP_DELAY);
    }

    static void maybeRun(int account) {
        if (account < 0 || account >= lastRun.length || nothingToDo()) {
            return;
        }
        long uptime = SystemClock.elapsedRealtime();
        if (lastRun[account] != 0 && uptime - lastRun[account] < INTERVAL) {
            return;
        }
        lastRun[account] = uptime;
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> run(account));
    }

    // A period changed: apply it now to every logged-in account.
    public static void applyNow() {
        for (int a = 0; a < lastRun.length; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                lastRun[a] = 0;
                maybeRun(a);
            }
        }
    }

    private static void run(int account) {
        lastRun[account] = SystemClock.elapsedRealtime();
        int now = (int) (System.currentTimeMillis() / 1000L);
        try {
            int days = VeyraUIConfig.deletedRetentionDays;
            if (days > 0) {
                LongSparseArray<ArrayList<Integer>> old = VeyraDatabase.getInstance(account).getDeletedBefore(now - days * 86400);
                if (old.size() > 0) {
                    VeyraDatabase.purgeKeptMessages(account, old, null);
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        try {
            VeyraEditHistoryManager.applyRetention(account, VeyraUIConfig.editRetentionDays, VeyraUIConfig.reactionRetentionDays);
        } catch (Throwable t) {
            FileLog.e(t);
        }
        try {
            VeyraGroupLog.applyRetention(account, VeyraUIConfig.groupLogRetentionDays);
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }
}
