package org.veyra.client;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesStorage;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Locale;

// Veyra: statistics of one private chat for the Action Log's Stats tab.
// Messages come from Telegram's local storage (messages_v2: only dates and direction are read), so they
// cover what is stored on this device. Deletions, edits, reactions and online time come from the log.
public final class VeyraActionStats {

    // A gap longer than this ends a conversation: replies after it don't count as reply time, and the
    // next message "starts" a new conversation.
    private static final int CONVERSATION_GAP = 6 * 3600;
    // An online session without its "offline" is cut here.
    private static final int MAX_SESSION = 6 * 3600;

    public static final String[] REPLY_RANGES = {"Under 1 min", "1–5 min", "5–15 min", "15–60 min", "1–3 h", "3–6 h"};
    private static final int[] REPLY_LIMITS = {60, 300, 900, 3600, 3 * 3600, Integer.MAX_VALUE};

    public static final int BUCKET_DAY = 0;
    public static final int BUCKET_WEEK = 1;
    public static final int BUCKET_MONTH = 2;

    public static final class Result {
        public int from;
        public int to;

        public int myMessages;
        public int theirMessages;
        public int activeDays;
        public int totalDays;
        public int startedByMe;
        public int startedByThem;

        public int deletedTheirs; // they deleted their own messages
        public int deletedMine;   // they deleted messages you sent
        // Incoming messages already present in the message list above that are marked deleted (to avoid double-counting in ratios).
        public int keptDeletedTheirs;
        // Earliest cached or kept message date (seconds, unfiltered by period), so the calendar doesn't clip before the first log entry.
        public int earliestMessageDate;
        public int edits;
        public int reactionsAdded;
        public int reactionsRemoved;
        public int profileChanges;

        public int theirReplyMedian = -1;
        public int theirReplyAverage = -1;
        public int myReplyMedian = -1;
        public int myReplyAverage = -1;

        public int onlineSeconds;
        public int onlineSessions;

        public int typedNotSent;
        public int storiesPosted;
        // How fast they read your messages: all time, filled in by the screen (VeyraActionLog.readDelay).
        public int readCount;
        public int readAverage = -1;

        public final int[] theirByHour = new int[24];
        public final int[] myByHour = new int[24];
        // [day of week, 0 = first day of the week in this locale][hour]
        public final int[][] theirHeat = new int[7][24];

        // Reply speed: replies per range of REPLY_RANGES, for each side; p90 = 9 of 10 replies are faster.
        public final int[] theirReplyDist = new int[REPLY_RANGES.length];
        public final int[] myReplyDist = new int[REPLY_RANGES.length];
        public int theirReplyP90 = -1;
        public int myReplyP90 = -1;
        public int theirReplies;
        public int myReplies;

        // Conversations (messages with less than CONVERSATION_GAP between them).
        public int conversations;
        public float conversationAvgMessages;
        public int conversationAvgSeconds;
        public int longestConversationMessages;
        public int longestConversationSeconds;
        public int longestConversationDate;

        // Days in a row with messages: the longest run in the period and the one going on now.
        public int longestStreak;
        public int longestStreakEnd;
        public int currentStreak;
        // The day with the most messages.
        public int busiestDay;
        public int busiestDayCount;
        public int firstMessage;
        public int lastMessage;
        public int lastTheirs;

        // [day of week, 0 = first day of the week in this locale]
        public final int[] theirByDow = new int[7];
        public final int[] myByDow = new int[7];
        // 00:00–05:59
        public int theirNight;
        public int myNight;
        // Messages in a row before the other side answers, on average.
        public float theirBurst;
        public float myBurst;
        // Messages in the first and the second half of the period, for the trend.
        public int firstHalf;
        public int secondHalf;

        public int longestSession;
        public int longestSessionDate;
        public final int[] onlineByHour = new int[24]; // minutes

        // Their reactions, emoji -> count (custom emoji together as "Custom").
        public final java.util.HashMap<String, Integer> reactions = new java.util.HashMap<>();
        public int[] bucketReactions = new int[0];
        public int[] bucketProfile = new int[0];

        public int bucketType;
        public String[] bucketLabels = new String[0];
        public int[] bucketMine = new int[0];
        public int[] bucketTheirs = new int[0];
        public int[] bucketDeleted = new int[0];
        public int[] bucketEdits = new int[0];
        public int[] bucketOnlineMinutes = new int[0];

        public boolean hasData() {
            return myMessages + theirMessages + deletedTheirs + deletedMine + edits + reactionsAdded + reactionsRemoved + profileChanges + onlineSessions
                    + typedNotSent + storiesPosted > 0;
        }
    }

    public interface Callback {
        void run(Result result);
    }

    private VeyraActionStats() {
    }

    // from/to in unix seconds; 0 = open. `entries` is the person's Action Log (any order). Result on the UI thread.
    public static void compute(int account, long uid, int from, int to, ArrayList<VeyraActionLog.Entry> entries, Callback callback) {
        final ArrayList<VeyraActionLog.Entry> log = new ArrayList<>(entries);
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            Result r = new Result();
            ArrayList<int[]> messages = new ArrayList<>(); // {date, out, mid}
            java.util.HashSet<Integer> seenMids = new java.util.HashSet<>();
            boolean encrypted = org.telegram.messenger.DialogObject.isEncryptedDialog(uid);
            String midFilter = encrypted ? "mid != 0" : "mid > 0";
            SQLiteCursor c = null;
            try {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    c = db.queryFinalized(String.format(Locale.US,
                            "SELECT mid, date, out FROM messages_v2 WHERE uid = %d AND %s AND date >= %d AND date <= %d ORDER BY date ASC, mid ASC",
                            uid, midFilter, from > 0 ? from : 0, to > 0 ? to : Integer.MAX_VALUE));
                    while (c.next()) {
                        int mid = c.intValue(0);
                        int date = c.intValue(1);
                        int out = c.intValue(2);
                        seenMids.add(mid);
                        messages.add(new int[]{date, out, mid});
                        if (out == 0 && VeyraAntiDelete.isMessageDeleted(account, uid, mid)) {
                            r.keptDeletedTheirs++;
                        }
                    }
                    c.dispose();
                    c = null;

                    c = db.queryFinalized(String.format(Locale.US,
                            "SELECT MIN(date) FROM messages_v2 WHERE uid = %d AND %s AND date > 0", uid, midFilter));
                    if (c.next() && !c.isNull(0)) {
                        r.earliestMessageDate = c.intValue(0);
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (c != null) c.dispose();
            }

            // Merge kept deleted messages from VeyraDatabase so stats survive even if Telegram cleared messages_v2.
            try {
                VeyraDatabase vdb = VeyraDatabase.getInstance(account);
                ArrayList<int[]> kept = vdb.loadDeletedMessageMeta(uid, from, to);
                boolean addedFromBackup = false;
                for (int i = 0; i < kept.size(); i++) {
                    int[] row = kept.get(i); // {mid, date, out}
                    if (seenMids.add(row[0])) {
                        messages.add(new int[]{row[1], row[2], row[0]});
                        if (row[2] == 0) {
                            r.keptDeletedTheirs++;
                        }
                        addedFromBackup = true;
                    }
                }
                if (addedFromBackup) {
                    Collections.sort(messages, (a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[2], b[2]));
                }
                int earliestKept = vdb.getEarliestDeletedMessageDate(uid);
                if (earliestKept > 0 && (r.earliestMessageDate == 0 || earliestKept < r.earliestMessageDate)) {
                    r.earliestMessageDate = earliestKept;
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }

            try {
                build(r, messages, log, from, to);
            } catch (Throwable t) {
                FileLog.e(t);
            }
            AndroidUtilities.runOnUIThread(() -> callback.run(r));
        });
    }

    private static void build(Result r, ArrayList<int[]> messages, ArrayList<VeyraActionLog.Entry> all, int from, int to) {
        int now = (int) (System.currentTimeMillis() / 1000);
        ArrayList<VeyraActionLog.Entry> log = new ArrayList<>();
        for (VeyraActionLog.Entry e : all) {
            if ((from <= 0 || e.date >= from) && (to <= 0 || e.date <= to)) {
                log.add(e);
            }
        }
        Collections.sort(log, (a, b) -> a.date != b.date ? Integer.compare(a.date, b.date) : Long.compare(a.id, b.id));

        int start = from;
        if (start <= 0) {
            start = now;
            if (!messages.isEmpty()) start = Math.min(start, messages.get(0)[0]);
            if (!log.isEmpty()) start = Math.min(start, log.get(0).date);
        }
        int end = to > 0 ? Math.min(to, now) : now;
        if (end < start) end = start;
        r.from = start;
        r.to = end;

        long firstDay = dayStart(start);
        r.totalDays = Math.max(1, (int) ((dayStart(end) - firstDay + 7200) / 86400) + 1);
        r.bucketType = r.totalDays <= 45 ? BUCKET_DAY : r.totalDays <= 210 ? BUCKET_WEEK : BUCKET_MONTH;
        int buckets = bucketIndex(r.bucketType, firstDay, start, end) + 1;
        r.bucketLabels = new String[buckets];
        r.bucketMine = new int[buckets];
        r.bucketTheirs = new int[buckets];
        r.bucketDeleted = new int[buckets];
        r.bucketEdits = new int[buckets];
        r.bucketOnlineMinutes = new int[buckets];
        r.bucketReactions = new int[buckets];
        r.bucketProfile = new int[buckets];
        for (int i = 0; i < buckets; i++) {
            r.bucketLabels[i] = bucketLabel(r.bucketType, start, i);
        }

        // Messages: counts, hours, heatmap, reply times, who starts conversations.
        Calendar cal = Calendar.getInstance();
        int firstDow = cal.getFirstDayOfWeek();
        ArrayList<Integer> theirReplies = new ArrayList<>();
        ArrayList<Integer> myReplies = new ArrayList<>();
        java.util.HashMap<Long, int[]> days = new java.util.HashMap<>();
        int prevDate = 0;
        int prevOut = -1;
        int mid = start + (end - start) / 2;
        int convStart = 0, convMessages = 0, convCount = 0;
        long convMessagesSum = 0, convSecondsSum = 0;
        int runLength = 0;
        long theirRuns = 0, theirRunCount = 0, myRuns = 0, myRunCount = 0;
        for (int[] m : messages) {
            int date = m[0];
            boolean out = m[1] != 0;
            cal.setTimeInMillis(date * 1000L);
            int hour = cal.get(Calendar.HOUR_OF_DAY);
            int dow = (cal.get(Calendar.DAY_OF_WEEK) - firstDow + 7) % 7;
            int b = clamp(bucketIndex(r.bucketType, firstDay, start, date), buckets);
            long day = dayStart(date);
            int[] dayCount = days.get(day);
            if (dayCount == null) days.put(day, dayCount = new int[1]);
            dayCount[0]++;
            if (r.firstMessage == 0) r.firstMessage = date;
            r.lastMessage = date;
            if (date < mid) r.firstHalf++;
            else r.secondHalf++;
            if (out) {
                r.myMessages++;
                r.myByHour[hour]++;
                r.myByDow[dow]++;
                r.bucketMine[b]++;
                if (hour < 6) r.myNight++;
            } else {
                r.theirMessages++;
                r.theirByHour[hour]++;
                r.theirByDow[dow]++;
                r.theirHeat[dow][hour]++;
                r.bucketTheirs[b]++;
                r.lastTheirs = date;
                if (hour < 6) r.theirNight++;
            }
            boolean newConversation = prevOut < 0 || date - prevDate > CONVERSATION_GAP;
            boolean sideChanged = !newConversation && (out ? 1 : 0) != prevOut;
            // A run of messages from one side ends when the other side writes or the conversation ends.
            if (prevOut >= 0 && (newConversation || sideChanged)) {
                if (prevOut == 1) {
                    myRuns += runLength;
                    myRunCount++;
                } else {
                    theirRuns += runLength;
                    theirRunCount++;
                }
                runLength = 0;
            }
            runLength++;
            if (newConversation) {
                if (convMessages > 0) {
                    convCount++;
                    convMessagesSum += convMessages;
                    convSecondsSum += prevDate - convStart;
                    noteConversation(r, convMessages, prevDate - convStart, convStart);
                }
                convStart = date;
                convMessages = 0;
                if (out) r.startedByMe++;
                else r.startedByThem++;
            } else if (sideChanged) {
                int delay = Math.max(0, date - prevDate);
                (out ? myReplies : theirReplies).add(delay);
                int[] dist = out ? r.myReplyDist : r.theirReplyDist;
                for (int i = 0; i < REPLY_LIMITS.length; i++) {
                    if (delay < REPLY_LIMITS[i]) {
                        dist[i]++;
                        break;
                    }
                }
            }
            convMessages++;
            prevDate = date;
            prevOut = out ? 1 : 0;
        }
        if (prevOut >= 0) {
            if (prevOut == 1) {
                myRuns += runLength;
                myRunCount++;
            } else {
                theirRuns += runLength;
                theirRunCount++;
            }
        }
        if (convMessages > 0) {
            convCount++;
            convMessagesSum += convMessages;
            convSecondsSum += prevDate - convStart;
            noteConversation(r, convMessages, prevDate - convStart, convStart);
        }
        r.conversations = convCount;
        if (convCount > 0) {
            r.conversationAvgMessages = convMessagesSum / (float) convCount;
            r.conversationAvgSeconds = (int) (convSecondsSum / convCount);
        }
        r.theirBurst = theirRunCount > 0 ? theirRuns / (float) theirRunCount : 0;
        r.myBurst = myRunCount > 0 ? myRuns / (float) myRunCount : 0;
        r.activeDays = days.size();
        r.theirReplies = theirReplies.size();
        r.myReplies = myReplies.size();
        r.theirReplyMedian = median(theirReplies);
        r.theirReplyAverage = average(theirReplies);
        r.theirReplyP90 = percentile(theirReplies, 0.9f);
        r.myReplyMedian = median(myReplies);
        r.myReplyAverage = average(myReplies);
        r.myReplyP90 = percentile(myReplies, 0.9f);

        // Busiest day and streaks of days in a row with messages.
        ArrayList<Long> sortedDays = new ArrayList<>(days.keySet());
        Collections.sort(sortedDays);
        int run = 0;
        long prevDay = 0;
        for (long d : sortedDays) {
            int count = days.get(d)[0];
            if (count > r.busiestDayCount) {
                r.busiestDayCount = count;
                r.busiestDay = (int) d;
            }
            run = prevDay != 0 && (d - prevDay + 7200) / 86400 == 1 ? run + 1 : 1;
            if (run > r.longestStreak) {
                r.longestStreak = run;
                r.longestStreakEnd = (int) d;
            }
            prevDay = d;
        }
        long today = dayStart(end);
        if (prevDay != 0 && (today - prevDay + 7200) / 86400 <= 1) {
            r.currentStreak = run;
        }

        // Log: deletions, edits, reactions, profile, online sessions.
        int onlineSince = 0;
        for (VeyraActionLog.Entry e : log) {
            int b = clamp(bucketIndex(r.bucketType, firstDay, start, e.date), buckets);
            switch (e.type) {
                case VeyraActionLog.TYPE_MESSAGE_DELETED:
                    if (e.extra == 1) r.deletedMine++;
                    else r.deletedTheirs++;
                    r.bucketDeleted[b]++;
                    break;
                case VeyraActionLog.TYPE_MESSAGES_DELETED: {
                    int mine = deletedMine(e);
                    r.deletedMine += mine;
                    r.deletedTheirs += Math.max(0, e.extra - mine);
                    r.bucketDeleted[b] += Math.max(1, e.extra);
                    break;
                }
                case VeyraActionLog.TYPE_MESSAGE_EDITED:
                    r.edits++;
                    r.bucketEdits[b]++;
                    break;
                case VeyraActionLog.TYPE_REACTION_ADDED: {
                    r.reactionsAdded++;
                    r.bucketReactions[b]++;
                    String key = e.newValue == null ? null : VeyraEditHistoryManager.customEmojiId(e.newValue) != 0 ? "Custom" : e.newValue;
                    if (key != null && !key.isEmpty()) {
                        Integer c = r.reactions.get(key);
                        r.reactions.put(key, c == null ? 1 : c + 1);
                    }
                    break;
                }
                case VeyraActionLog.TYPE_REACTION_REMOVED:
                    r.reactionsRemoved++;
                    break;
                case VeyraActionLog.TYPE_TYPED_NOT_SENT:
                    r.typedNotSent++;
                    break;
                case VeyraActionLog.TYPE_STORY:
                    r.storiesPosted += storyCount(e);
                    break;
                case VeyraActionLog.TYPE_ONLINE:
                    if ("1".equals(e.newValue)) {
                        onlineSince = e.date;
                    } else if (onlineSince > 0) {
                        int length = Math.min(MAX_SESSION, Math.max(0, e.date - onlineSince));
                        r.onlineSeconds += length;
                        r.onlineSessions++;
                        int sb = clamp(bucketIndex(r.bucketType, firstDay, start, onlineSince), buckets);
                        r.bucketOnlineMinutes[sb] += length / 60;
                        if (length > r.longestSession) {
                            r.longestSession = length;
                            r.longestSessionDate = onlineSince;
                        }
                        spreadOverHours(r.onlineByHour, onlineSince, length);
                        onlineSince = 0;
                    }
                    break;
                default:
                    if (VeyraActionLog.groupOf(e.type) == VeyraActionLog.GROUP_PROFILE) {
                        r.profileChanges++;
                        r.bucketProfile[b]++;
                    }
                    break;
            }
        }
    }

    private static void noteConversation(Result r, int messages, int seconds, int date) {
        if (messages > r.longestConversationMessages) {
            r.longestConversationMessages = messages;
            r.longestConversationSeconds = seconds;
            r.longestConversationDate = date;
        }
    }

    // Adds the minutes of a session to the hours of the day it covers.
    private static void spreadOverHours(int[] minutesByHour, int start, int seconds) {
        Calendar c = Calendar.getInstance();
        int t = start;
        int left = seconds;
        while (left > 0) {
            c.setTimeInMillis(t * 1000L);
            int intoHour = c.get(Calendar.MINUTE) * 60 + c.get(Calendar.SECOND);
            int chunk = Math.min(left, 3600 - intoHour);
            minutesByHour[c.get(Calendar.HOUR_OF_DAY)] += Math.max(chunk / 60, chunk > 0 ? 1 : 0);
            t += chunk;
            left -= chunk;
        }
    }

    private static int percentile(ArrayList<Integer> values, float p) {
        if (values.isEmpty()) {
            return -1;
        }
        ArrayList<Integer> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int index = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(p * sorted.size()) - 1));
        return sorted.get(index);
    }

    // Story ids grow by one per story: new - old stories were posted.
    public static int storyCount(VeyraActionLog.Entry e) {
        try {
            return Math.max(1, Integer.parseInt(e.newValue) - Integer.parseInt(e.oldValue));
        } catch (Exception ignore) {
            return 1;
        }
    }

    public static int deletedMine(VeyraActionLog.Entry e) {
        if (e.newValue == null) {
            return 0;
        }
        int i = e.newValue.indexOf(':');
        try {
            return i >= 0 ? Integer.parseInt(e.newValue.substring(i + 1)) : 0;
        } catch (NumberFormatException ignore) {
            return 0;
        }
    }

    private static int clamp(int index, int size) {
        return Math.max(0, Math.min(size - 1, index));
    }

    private static int median(ArrayList<Integer> values) {
        if (values.isEmpty()) {
            return -1;
        }
        ArrayList<Integer> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static int average(ArrayList<Integer> values) {
        if (values.isEmpty()) {
            return -1;
        }
        long sum = 0;
        for (int v : values) sum += v;
        return (int) (sum / values.size());
    }

    // Start of the local day, in unix seconds.
    public static long dayStart(int date) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(date * 1000L);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis() / 1000;
    }

    private static int bucketIndex(int type, long firstDay, int start, int date) {
        if (type == BUCKET_MONTH) {
            Calendar a = Calendar.getInstance();
            a.setTimeInMillis(start * 1000L);
            Calendar b = Calendar.getInstance();
            b.setTimeInMillis(date * 1000L);
            return (b.get(Calendar.YEAR) - a.get(Calendar.YEAR)) * 12 + b.get(Calendar.MONTH) - a.get(Calendar.MONTH);
        }
        // +2h absorbs a daylight saving shift between the two midnights
        int day = (int) ((dayStart(date) - firstDay + 7200) / 86400);
        return type == BUCKET_WEEK ? day / 7 : day;
    }

    private static String bucketLabel(int type, int start, int index) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(start * 1000L);
        if (type == BUCKET_MONTH) {
            c.set(Calendar.DAY_OF_MONTH, 1);
            c.add(Calendar.MONTH, index);
            return LocaleController.getInstance().getFormatterMonthYear().format(c.getTimeInMillis());
        }
        c.add(Calendar.DAY_OF_YEAR, type == BUCKET_WEEK ? index * 7 : index);
        return LocaleController.getInstance().getFormatterDayMonth().format(c.getTimeInMillis());
    }

    // "under a minute", "12 min", "3 h 5 min", "2 d 4 h".
    public static String formatDuration(int seconds) {
        if (seconds < 60) {
            return "under a minute";
        }
        int minutes = seconds / 60;
        if (minutes < 60) {
            return minutes + " min";
        }
        int hours = minutes / 60;
        if (hours < 48) {
            int m = minutes % 60;
            return hours + " h" + (m > 0 ? " " + m + " min" : "");
        }
        int d = hours / 24;
        int h = hours % 24;
        return d + " d" + (h > 0 ? " " + h + " h" : "");
    }
}
