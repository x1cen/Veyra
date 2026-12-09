package org.veyra.client;

import android.text.TextUtils;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;

// Veyra: numbers for a channel's Observation, built only from what Telegram already gave the device: the
// channel's posts stored in Telegram's own database (messages_v2) with their views, forwards, reactions and
// comments as last loaded. Veyra logs nothing for channels; the numbers grow with the history you've opened.
// Read on the storage queue, handed back on the UI thread.
public final class VeyraChannelStats {

    private VeyraChannelStats() {
    }

    public static final class Post {
        public int mid;
        public int date;
        public int views;
        public int forwards;
        public int reactions;
        public int replies;
        public boolean edited;
        public String preview; // "[Kind] caption" (VeyraActionLog.preview)
        public String kind;
        public TLRPC.Message message;
    }

    public static final class Result {
        public final ArrayList<Post> posts = new ArrayList<>(); // newest first
        public int first;
        public int last;
        public long views;
        public long forwards;
        public long reactions;
        public long replies;
        public int withViews;
        public int edited;
        public int activeDays;
        public int medianViews;
        public int[] byHour = new int[24];
        public int[] byDow = new int[7];
        public int[][] heat = new int[7][24];
        public final HashMap<String, int[]> kinds = new HashMap<>();
        public final HashMap<String, int[]> reactionCounts = new HashMap<>();
        public final HashMap<String, int[]> authors = new HashMap<>();
        public int longestGap; // seconds between two posts
        public int averageGap;
    }

    // from / to: unix seconds, 0 = open on that side.
    public static void load(int account, long dialogId, int from, int to, Utilities.Callback<Result> callback) {
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            Result r = new Result();
            SQLiteCursor c = null;
            try {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    c = db.queryFinalized(String.format(Locale.US,
                            "SELECT data FROM messages_v2 WHERE uid = %d AND mid > 0 AND date >= %d AND date <= %d ORDER BY date DESC LIMIT 20000",
                            dialogId, Math.max(0, from), to > 0 ? to : Integer.MAX_VALUE));
                    while (c.next()) {
                        TLRPC.Message m = read(c);
                        if (m == null || m instanceof TLRPC.TL_messageService || m instanceof TLRPC.TL_messageEmpty) {
                            continue;
                        }
                        Post p = new Post();
                        p.mid = m.id;
                        p.date = m.date;
                        p.views = Math.max(0, m.views);
                        p.forwards = Math.max(0, m.forwards);
                        p.replies = m.replies != null ? Math.max(0, m.replies.replies) : 0;
                        p.edited = m.edit_date > 0 && !m.edit_hide;
                        p.preview = VeyraActionLog.preview(m);
                        p.kind = kindOf(p.preview);
                        p.message = m;
                        if (m.reactions != null && m.reactions.results != null) {
                            for (int i = 0; i < m.reactions.results.size(); i++) {
                                TLRPC.ReactionCount rc = m.reactions.results.get(i);
                                if (rc == null || rc.reaction instanceof TLRPC.TL_reactionPaid) {
                                    continue;
                                }
                                p.reactions += rc.count;
                                String key = rc.reaction instanceof TLRPC.TL_reactionEmoji ? ((TLRPC.TL_reactionEmoji) rc.reaction).emoticon : "Custom";
                                add(r.reactionCounts, key, rc.count);
                            }
                        }
                        if (!TextUtils.isEmpty(m.post_author)) {
                            add(r.authors, m.post_author, 1);
                        }
                        r.posts.add(p);
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                if (c != null) {
                    c.dispose();
                }
            }
            summarize(r);
            AndroidUtilities.runOnUIThread(() -> callback.run(r));
        });
    }

    private static void summarize(Result r) {
        if (r.posts.isEmpty()) {
            return;
        }
        Calendar cal = Calendar.getInstance();
        int firstDow = cal.getFirstDayOfWeek();
        java.util.HashSet<Long> days = new java.util.HashSet<>();
        ArrayList<Integer> views = new ArrayList<>();
        r.last = r.posts.get(0).date;
        r.first = r.posts.get(r.posts.size() - 1).date;
        long gaps = 0;
        int gapCount = 0;
        for (int i = 0; i < r.posts.size(); i++) {
            Post p = r.posts.get(i);
            r.views += p.views;
            r.forwards += p.forwards;
            r.reactions += p.reactions;
            r.replies += p.replies;
            if (p.views > 0) {
                r.withViews++;
                views.add(p.views);
            }
            if (p.edited) {
                r.edited++;
            }
            add(r.kinds, p.kind, 1);
            cal.setTimeInMillis(p.date * 1000L);
            int hour = cal.get(Calendar.HOUR_OF_DAY);
            int dow = (cal.get(Calendar.DAY_OF_WEEK) - firstDow + 7) % 7;
            r.byHour[hour]++;
            r.byDow[dow]++;
            r.heat[dow][hour]++;
            days.add(cal.get(Calendar.YEAR) * 1000L + cal.get(Calendar.DAY_OF_YEAR));
            if (i > 0) {
                int gap = r.posts.get(i - 1).date - p.date;
                if (gap > 0) {
                    gaps += gap;
                    gapCount++;
                    r.longestGap = Math.max(r.longestGap, gap);
                }
            }
        }
        r.activeDays = days.size();
        r.averageGap = gapCount > 0 ? (int) (gaps / gapCount) : 0;
        if (!views.isEmpty()) {
            Collections.sort(views);
            r.medianViews = views.get(views.size() / 2);
        }
    }

    // "[Photo] caption" -> "Photo"; plain text -> "Text".
    public static String kindOf(String preview) {
        if (preview != null && preview.startsWith("[")) {
            int end = preview.indexOf(']');
            if (end > 1) {
                return preview.substring(1, end);
            }
        }
        return "Text";
    }

    private static void add(HashMap<String, int[]> map, String key, int n) {
        int[] c = map.get(key);
        if (c == null) {
            map.put(key, c = new int[1]);
        }
        c[0] += n;
    }

    private static TLRPC.Message read(SQLiteCursor cursor) {
        try {
            NativeByteBuffer data = cursor.byteBufferValue(0);
            if (data == null) {
                return null;
            }
            TLRPC.Message msg = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
            data.reuse();
            return msg;
        } catch (Throwable t) {
            return null;
        }
    }
}
