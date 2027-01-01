package org.veyra.client;

import android.text.TextUtils;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

// Veyra: Action Log of groups. Off by default (VeyraUIConfig.groupLogEnabled) and limited by its own
// scope (VeyraScope.GROUP_LOG: by default small private groups where you're not an admin; admins
// already have Telegram's own Recent Actions). Records:
//   members: joined (also by link or by request), added, left, removed;
//   group: title changed, photo changed or removed, message pinned;
//   messages: deleted (with sender and text, as far as the message was stored on the device), edited.
// Service messages are read from every message Telegram stores (live updates, getDifference and
// history loads), so they carry the date of the event and are logged once (gid + type + mid + target).
// Deletions and edits are only seen while they happen.
//
// Table veyra_group_log in the account's veyra.db. The actor's name is saved with the entry, so it
// still reads well when the user is no longer loaded. Writes run on an own queue.
public final class VeyraGroupLog {

    public static final int TYPE_JOINED = 1;          // extra: 0 = added themselves, 1 = by link, 2 = by request
    public static final int TYPE_ADDED = 2;           // actor added target
    public static final int TYPE_LEFT = 3;
    public static final int TYPE_REMOVED = 4;         // actor removed target
    public static final int TYPE_TITLE = 5;           // new_value = new title, old_value = previous title (if known)
    public static final int TYPE_PHOTO = 6;           // extra: 1 = removed
    public static final int TYPE_PINNED = 7;          // mid = the service message, extra = pinned message id
    public static final int TYPE_MESSAGE_DELETED = 8; // old_value = preview, extra = 1 if it was your message
    public static final int TYPE_MESSAGES_DELETED = 9;// extra = count, new_value = "count:senders"
    public static final int TYPE_MESSAGE_EDITED = 10; // old_value / new_value = text before / after
    // Not stored here: rows of VeyraReactions (the one reaction record, shared with Reaction History and the
    // Action Log) shown as entries. actor = reactor (0 = unknown), new_value = reaction key, old_value = the
    // message's preview, extra = how many reactions the row stands for.
    public static final int TYPE_REACTION_ADDED = 11;
    public static final int TYPE_REACTION_REMOVED = 12;

    public static final int GROUP_ALL = 0;
    public static final int GROUP_MEMBERS = 1;
    public static final int GROUP_MESSAGES = 2;
    public static final int GROUP_CHAT = 3;
    public static final int GROUP_ACTIVITY = 4; // members and group changes: GROUP_MEMBERS + GROUP_CHAT
    public static final int GROUP_REACTIONS = 5;

    private static final int MAX_SINGLE_DELETIONS = 20;
    private static final int MAX_ENTRIES_PER_GROUP = 10000;
    private static final int PREVIEW_LENGTH = 300;

    public static class Entry {
        public long id;
        public long gid;
        public int date;
        public int type;
        public long actor;
        public String actorName;
        public long target;
        public String targetName;
        public int mid;
        public String oldValue;
        public String newValue;
        public int extra;
        public boolean onMyMessage; // reactions: the message is yours
    }

    public interface Listener {
        void onGroupLogChanged(int account, long gid);
    }

    private static final DispatchQueue queue = new DispatchQueue("veyraGroupLog");
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private VeyraGroupLog() {
    }

    public static boolean isEnabled() {
        return VeyraUIConfig.groupLogEnabled;
    }

    public static void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public static void removeListener(Listener l) {
        listeners.remove(l);
    }

    static void notifyChanged(int account, long gid) {
        if (listeners.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (Listener l : listeners) {
                l.onGroupLogChanged(account, gid);
            }
        });
    }

    private static boolean isGroup(int account, long gid) {
        if (gid >= 0) {
            return false;
        }
        int type = VeyraScope.classify(account, gid);
        return type == VeyraScope.PEER_PRIVATE_GROUP || type == VeyraScope.PEER_PUBLIC_GROUP;
    }

    // A group (basic or supergroup, never a channel) that the scope covers.
    public static boolean isInScope(int account, long gid) {
        return isEnabled() && isGroup(account, gid) && VeyraScope.GROUP_LOG.isInScope(account, gid, false);
    }

    // With the people rules: "Always Include" people are logged in every group, "Never Include" in none.
    static boolean isInScope(int account, long gid, long sender) {
        return isEnabled() && isGroup(account, gid) && VeyraScope.GROUP_LOG.isMessageInScope(account, gid, sender, false);
    }

    // ---- hooks ----

    // MessagesStorage.putMessagesInternal (storage queue): service messages of member changes, title,
    // photo and pins. Every message Telegram stores passes here; only plain values leave this thread.
    public static void onMessagesStored(int account, List<TLRPC.Message> messages) {
        if (!isEnabled() || messages == null || messages.isEmpty()) {
            return;
        }
        ArrayList<Entry> found = null;
        for (int i = 0, n = messages.size(); i < n; i++) {
            TLRPC.Message m = messages.get(i);
            if (m == null || m.action == null || m.id <= 0) {
                continue;
            }
            long gid = MessageObject.getDialogId(m);
            if (gid >= 0) {
                continue;
            }
            long actor = MessageObject.getFromChatId(m);
            TLGen_MessageAction a = m.action;
            if (a instanceof TLGen_MessageAction_messageActionChatAddUser) {
                ArrayList<Long> users = a.users;
                if (users == null || users.isEmpty()) {
                    found = add(found, entry(gid, m, TYPE_JOINED, actor, actor, null, null, 0));
                } else {
                    for (int u = 0; u < users.size(); u++) {
                        long target = users.get(u);
                        boolean self = target == actor;
                        found = add(found, entry(gid, m, self ? TYPE_JOINED : TYPE_ADDED, actor, target, null, null, 0));
                    }
                }
            } else if (a instanceof TLGen_MessageAction_messageActionChatJoinedByLink) {
                found = add(found, entry(gid, m, TYPE_JOINED, actor, actor, null, null, 1));
            } else if (a instanceof TLGen_MessageAction_messageActionChatJoinedByRequest) {
                found = add(found, entry(gid, m, TYPE_JOINED, actor, actor, null, null, 2));
            } else if (a instanceof TLGen_MessageAction_messageActionChatDeleteUser) {
                long target = a.user_id;
                found = add(found, entry(gid, m, target == actor ? TYPE_LEFT : TYPE_REMOVED, actor, target, null, null, 0));
            } else if (a instanceof TLGen_MessageAction_messageActionChatEditTitle) {
                found = add(found, entry(gid, m, TYPE_TITLE, actor, 0, null, a.title, 0));
            } else if (a instanceof TLGen_MessageAction_messageActionChatEditPhoto) {
                found = add(found, entry(gid, m, TYPE_PHOTO, actor, 0, null, null, 0));
            } else if (a instanceof TLGen_MessageAction_messageActionChatDeletePhoto) {
                found = add(found, entry(gid, m, TYPE_PHOTO, actor, 0, null, null, 1));
            } else if (a instanceof TLGen_MessageAction_messageActionPinMessage) {
                int pinned = m.reply_to != null ? m.reply_to.reply_to_msg_id : 0;
                found = add(found, entry(gid, m, TYPE_PINNED, actor, 0, null, null, pinned));
            }
        }
        if (found == null) {
            return;
        }
        final ArrayList<Entry> list = found;
        queue.postRunnable(() -> {
            for (int i = 0; i < list.size(); i++) {
                Entry e = list.get(i);
                if (VeyraProtection.isProtectedUser(account, e.actor) || VeyraProtection.isProtectedUser(account, e.target)) {
                    continue;
                }
                if (isInScope(account, e.gid, e.actor)) {
                    insertUnique(account, e);
                }
            }
        });
    }

    // MessagesController deleted-messages runnable (storage queue), before the messages are marked.
    // dialogId is the supergroup's id, or 0 when Telegram didn't say which chat (private chats and basic groups).
    public static void onMessagesDeleted(int account, long dialogId, List<Integer> ids) {
        if (!isEnabled() || ids == null || ids.isEmpty() || dialogId > 0) {
            return;
        }
        final ArrayList<Entry> found = new ArrayList<>();
        SQLiteCursor cursor = null;
        try {
            SQLiteDatabase db = MessagesStorage.getInstance(account).getDatabase();
            if (db == null) return;
            for (int start = 0; start < ids.size(); start += 500) {
                String list = TextUtils.join(",", ids.subList(start, Math.min(ids.size(), start + 500)));
                String sql = dialogId != 0
                        ? String.format(Locale.US, "SELECT uid, data FROM messages_v2 WHERE mid IN(%s) AND uid = %d", list, dialogId)
                        : String.format(Locale.US, "SELECT uid, data FROM messages_v2 WHERE mid IN(%s) AND is_channel = 0 AND uid < 0", list);
                cursor = db.queryFinalized(sql);
                while (cursor.next()) {
                    long gid = cursor.longValue(0);
                    TLRPC.Message msg = readMessage(cursor, 1);
                    if (msg == null || msg.isDeleted || msg.action != null
                            || VeyraAntiDelete.isSelfDeleted(account, gid, msg.id)
                            || VeyraAntiDelete.isMessageDeleted(account, gid, msg.id)) {
                        continue;
                    }
                    Entry e = new Entry();
                    e.gid = gid;
                    e.type = TYPE_MESSAGE_DELETED;
                    e.actor = MessageObject.getFromChatId(msg);
                    e.mid = msg.id;
                    e.oldValue = VeyraActionLog.preview(msg);
                    e.extra = msg.out ? 1 : 0;
                    found.add(e);
                }
                cursor.dispose();
                cursor = null;
            }
        } catch (Throwable t) {
            FileLog.e(t);
        } finally {
            if (cursor != null) cursor.dispose();
        }
        if (found.isEmpty()) {
            return;
        }
        final int when = now(account);
        queue.postRunnable(() -> {
            // one group per batch in practice; keep it general anyway
            java.util.LinkedHashMap<Long, ArrayList<Entry>> byGroup = new java.util.LinkedHashMap<>();
            for (int i = 0; i < found.size(); i++) {
                Entry e = found.get(i);
                if (VeyraProtection.isProtectedUser(account, e.actor) || !isInScope(account, e.gid, e.actor)) continue;
                ArrayList<Entry> arr = byGroup.get(e.gid);
                if (arr == null) {
                    arr = new ArrayList<>();
                    byGroup.put(e.gid, arr);
                }
                arr.add(e);
            }
            for (java.util.Map.Entry<Long, ArrayList<Entry>> g : byGroup.entrySet()) {
                ArrayList<Entry> arr = g.getValue();
                if (arr.size() > MAX_SINGLE_DELETIONS) {
                    java.util.HashSet<Long> senders = new java.util.HashSet<>();
                    for (int i = 0; i < arr.size(); i++) senders.add(arr.get(i).actor);
                    Entry s = new Entry();
                    s.gid = g.getKey();
                    s.date = when;
                    s.type = TYPE_MESSAGES_DELETED;
                    s.extra = arr.size();
                    s.newValue = arr.size() + ":" + senders.size();
                    insert(account, s);
                } else {
                    for (int i = 0; i < arr.size(); i++) {
                        Entry e = arr.get(i);
                        e.date = when;
                        insertUnique(account, e);
                    }
                }
            }
        });
    }

    // An incoming message's text changed (live edit update or a reload of history). Storage queue.
    public static void onMessageEdited(int account, long dialogId, TLRPC.Message old, String newText) {
        if (!isEnabled() || dialogId >= 0 || old == null || old.out || TextUtils.equals(old.message, newText)) {
            return;
        }
        final long actor = MessageObject.getFromChatId(old);
        if (VeyraProtection.isProtectedUser(account, actor)) {
            return;
        }
        final int mid = old.id;
        final String o = trim(old.message);
        final String n = trim(newText);
        final int when = now(account);
        queue.postRunnable(() -> {
            if (!isInScope(account, dialogId, actor)) {
                return;
            }
            String last = run(account, db -> {
                SQLiteCursor c = null;
                try {
                    c = db.queryFinalized(String.format(Locale.US,
                            "SELECT new_value FROM veyra_group_log WHERE gid = %d AND type = %d AND mid = %d ORDER BY id DESC LIMIT 1",
                            dialogId, TYPE_MESSAGE_EDITED, mid));
                    return c.next() ? c.stringValue(0) : null;
                } finally {
                    if (c != null) c.dispose();
                }
            });
            if (last != null && TextUtils.equals(last, n)) {
                return; // the same edit seen through both paths
            }
            Entry e = new Entry();
            e.gid = dialogId;
            e.date = when;
            e.type = TYPE_MESSAGE_EDITED;
            e.actor = actor;
            e.mid = mid;
            e.oldValue = o;
            e.newValue = n;
            insert(account, e);
        });
    }

    // ---- reading ----

    public static boolean isMemberType(int type) {
        return type == TYPE_JOINED || type == TYPE_ADDED || type == TYPE_LEFT || type == TYPE_REMOVED;
    }

    public static boolean isReactionType(int type) {
        return type == TYPE_REACTION_ADDED || type == TYPE_REACTION_REMOVED;
    }

    // Any thread but the UI thread. The group's reactions (gid 0 = every group's) as entries, newest first.
    public static ArrayList<Entry> loadReactions(int account, long gid, int from, int to, int limit) {
        ArrayList<VeyraReactions.Entry> rows = gid != 0
                ? VeyraReactions.load(account, gid, 0, from, to, limit)
                : VeyraReactions.loadGroups(account, from, to, limit);
        ArrayList<Entry> list = new ArrayList<>(rows.size());
        HashMap<Long, String> names = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            VeyraReactions.Entry r = rows.get(i);
            Entry e = new Entry();
            e.id = -r.id;
            e.gid = r.did;
            e.date = r.date;
            e.type = r.op == VeyraReactions.OP_REMOVED ? TYPE_REACTION_REMOVED : TYPE_REACTION_ADDED;
            e.actor = r.reactor;
            if (r.reactor != 0) {
                if (!names.containsKey(r.reactor)) {
                    names.put(r.reactor, peerName(account, r.reactor));
                }
                e.actorName = names.get(r.reactor);
            }
            e.mid = r.mid;
            e.oldValue = r.preview;
            e.newValue = r.reaction;
            e.extra = Math.max(1, r.count);
            e.onMyMessage = r.out;
            list.add(e);
        }
        return list;
    }

    public static boolean isMessageType(int type) {
        return type == TYPE_MESSAGE_DELETED || type == TYPE_MESSAGES_DELETED || type == TYPE_MESSAGE_EDITED;
    }

    private static String groupFilter(int group) {
        switch (group) {
            case GROUP_MEMBERS:
                return " AND type IN(" + TYPE_JOINED + "," + TYPE_ADDED + "," + TYPE_LEFT + "," + TYPE_REMOVED + ")";
            case GROUP_MESSAGES:
                return " AND type IN(" + TYPE_MESSAGE_DELETED + "," + TYPE_MESSAGES_DELETED + "," + TYPE_MESSAGE_EDITED + ")";
            case GROUP_CHAT:
                return " AND type IN(" + TYPE_TITLE + "," + TYPE_PHOTO + "," + TYPE_PINNED + ")";
            case GROUP_ACTIVITY:
                return " AND type NOT IN(" + TYPE_MESSAGE_DELETED + "," + TYPE_MESSAGES_DELETED + "," + TYPE_MESSAGE_EDITED + ")";
            default:
                return "";
        }
    }

    // Any thread but the UI thread. gid 0 = all groups. from/to: unix seconds, 0 = open.
    public static ArrayList<Entry> load(int account, long gid, int group, int from, int to, int limit) {
        ArrayList<Entry> out = run(account, db -> {
            ArrayList<Entry> list = new ArrayList<>();
            StringBuilder where = new StringBuilder("1");
            if (gid != 0) where.append(" AND gid = ").append(gid);
            where.append(groupFilter(group));
            if (from > 0) where.append(" AND date >= ").append(from);
            if (to > 0) where.append(" AND date < ").append(to);
            SQLiteCursor c = null;
            try {
                c = db.queryFinalized("SELECT id, gid, date, type, actor, actor_name, target, target_name, mid, old_value, new_value, extra FROM veyra_group_log WHERE "
                        + where + " ORDER BY date DESC, id DESC LIMIT " + Math.max(1, limit));
                while (c.next()) {
                    long actor = c.longValue(4);
                    long target = c.longValue(6);
                    if (VeyraProtection.isProtectedUser(account, actor) || VeyraProtection.isProtectedUser(account, target)) {
                        continue;
                    }
                    Entry e = new Entry();
                    e.id = c.longValue(0);
                    e.gid = c.longValue(1);
                    e.date = c.intValue(2);
                    e.type = c.intValue(3);
                    e.actor = actor;
                    e.actorName = c.isNull(5) ? null : c.stringValue(5);
                    e.target = target;
                    e.targetName = c.isNull(7) ? null : c.stringValue(7);
                    e.mid = c.intValue(8);
                    e.oldValue = c.isNull(9) ? null : c.stringValue(9);
                    e.newValue = c.isNull(10) ? null : c.stringValue(10);
                    e.extra = c.intValue(11);
                    list.add(e);
                }
            } finally {
                if (c != null) c.dispose();
            }
            return list;
        });
        return out != null ? out : new ArrayList<>();
    }

    // The General tab's message numbers: messages of the groups stored on this device since `from`.
    public static final class MessageStats {
        public int total;
        public int mine;
        public int first;      // oldest stored message in the period, 0 = none
        public int activeDays; // days with at least one message
        public final ArrayList<int[]> hours = new ArrayList<>(); // {hour start (unix), others, yours}, oldest first
        public final int[] byHourOthers = new int[24];
        public final int[] byHourMine = new int[24];
        public final int[][] heat = new int[7][24]; // everyone's messages: weekday (the locale's first day first) x hour
    }

    // Counted per hour in SQL (small result), then spread to local days and hours here. Read on the storage
    // queue; the result arrives on the UI thread.
    public static void loadStoredMessageStats(int account, java.util.Collection<Long> gids, int from, org.telegram.messenger.Utilities.Callback<MessageStats> callback) {
        loadStoredMessageStats(account, gids, from, 0, callback);
    }

    // to: the last second to count, 0 = up to now.
    public static void loadStoredMessageStats(int account, java.util.Collection<Long> gids, int from, int to, org.telegram.messenger.Utilities.Callback<MessageStats> callback) {
        final ArrayList<Long> ids = new ArrayList<>(gids);
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            MessageStats st = new MessageStats();
            if (!ids.isEmpty()) {
                StringBuilder in = new StringBuilder();
                for (int i = 0; i < ids.size(); i++) {
                    if (i > 0) in.append(',');
                    in.append(ids.get(i));
                }
                SQLiteCursor c = null;
                try {
                    SQLiteDatabase db = storage.getDatabase();
                    if (db != null) {
                        c = db.queryFinalized(String.format(Locale.US,
                                "SELECT date / 3600, out, COUNT(*) FROM messages_v2 WHERE uid IN(%s) AND mid > 0 AND date >= %d AND date <= %d GROUP BY date / 3600, out ORDER BY date / 3600",
                                in, Math.max(0, from), to > 0 ? to : Integer.MAX_VALUE));
                        java.util.Calendar cal = java.util.Calendar.getInstance();
                        int firstDow = cal.getFirstDayOfWeek();
                        java.util.HashSet<Long> days = new java.util.HashSet<>();
                        int[] last = null;
                        while (c.next()) {
                            int hourStart = c.intValue(0) * 3600;
                            boolean out = c.intValue(1) != 0;
                            int n = c.intValue(2);
                            if (last == null || last[0] != hourStart) {
                                last = new int[]{hourStart, 0, 0};
                                st.hours.add(last);
                            }
                            last[out ? 2 : 1] += n;
                            st.total += n;
                            if (out) st.mine += n;
                            if (st.first == 0) st.first = hourStart;
                            cal.setTimeInMillis(hourStart * 1000L);
                            int hour = cal.get(java.util.Calendar.HOUR_OF_DAY);
                            int dow = (cal.get(java.util.Calendar.DAY_OF_WEEK) - firstDow + 7) % 7;
                            if (out) st.byHourMine[hour] += n;
                            else st.byHourOthers[hour] += n;
                            st.heat[dow][hour] += n;
                            days.add(cal.get(java.util.Calendar.YEAR) * 1000L + cal.get(java.util.Calendar.DAY_OF_YEAR));
                        }
                        st.activeDays = days.size();
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    if (c != null) c.dispose();
                }
            }
            AndroidUtilities.runOnUIThread(() -> callback.run(st));
        });
    }

    public static int count(int account, long gid) {
        Integer n = run(account, db -> {
            SQLiteCursor c = null;
            try {
                c = db.queryFinalized(gid != 0
                        ? "SELECT COUNT(*) FROM veyra_group_log WHERE gid = " + gid
                        : "SELECT COUNT(*) FROM veyra_group_log");
                return c.next() ? c.intValue(0) : 0;
            } finally {
                if (c != null) c.dispose();
            }
        });
        return n != null ? n : 0;
    }

    // Deletes a group's log (or every group's with gid 0), then runs done on the UI thread.
    public static void clear(int account, long gid, Runnable done) {
        queue.postRunnable(() -> {
            run(account, db -> {
                db.executeFast(gid != 0 ? "DELETE FROM veyra_group_log WHERE gid = " + gid : "DELETE FROM veyra_group_log").stepThis().dispose();
                return null;
            });
            // The groups' reactions are shown in the logs' Reactions tabs (one record with Reaction History).
            if (gid != 0) {
                VeyraReactions.clear(account, gid);
            } else {
                VeyraReactions.clearGroups(account);
            }
            notifyChanged(account, gid);
            if (done != null) AndroidUtilities.runOnUIThread(done);
        });
    }

    // VeyraRetention (storage queue): entries older than the given number of days; 0 keeps everything.
    public static void applyRetention(int account, int days) {
        if (days <= 0) {
            return;
        }
        final int cutoff = (int) (System.currentTimeMillis() / 1000) - days * 86400;
        queue.postRunnable(() -> {
            run(account, db -> {
                db.executeFast("DELETE FROM veyra_group_log WHERE date < " + cutoff).stepThis().dispose();
                return null;
            });
            notifyChanged(account, 0);
        });
    }

    // Runs after every write that is already queued, e.g. before the database file is copied.
    public static void flush(Runnable after) {
        queue.postRunnable(after);
    }

    // ---- storage ----

    private interface DbTask<T> {
        T run(SQLiteDatabase db) throws Exception;
    }

    public static void ensureTables(SQLiteDatabase db) throws Exception {
        db.executeFast("CREATE TABLE IF NOT EXISTS veyra_group_log (id INTEGER PRIMARY KEY AUTOINCREMENT, gid INTEGER, date INTEGER, type INTEGER, actor INTEGER, actor_name TEXT, target INTEGER, target_name TEXT, mid INTEGER, old_value TEXT, new_value TEXT, extra INTEGER)").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS veyra_group_log_gid_date ON veyra_group_log (gid, date)").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS veyra_group_log_gid_mid ON veyra_group_log (gid, mid)").stepThis().dispose();
    }

    private static <T> T run(int account, DbTask<T> task) {
        return VeyraDatabase.getInstance(account).runLocked(db -> {
            try {
                ensureTables(db);
                return task.run(db);
            } catch (Throwable t) {
                FileLog.e(t);
                return null;
            }
        });
    }

    // Service events and single deletions: once per (gid, type, mid, target).
    private static void insertUnique(int account, Entry e) {
        Boolean exists = run(account, db -> {
            SQLiteCursor c = null;
            try {
                c = db.queryFinalized(String.format(Locale.US,
                        "SELECT 1 FROM veyra_group_log WHERE gid = %d AND mid = %d AND type = %d AND target = %d LIMIT 1",
                        e.gid, e.mid, e.type, e.target));
                return c.next();
            } finally {
                if (c != null) c.dispose();
            }
        });
        if (exists == null || exists) {
            return;
        }
        insert(account, e);
    }

    private static int insertsSincePrune;

    private static void insert(int account, Entry e) {
        if (!isEnabled()) {
            return;
        }
        if (e.actor != 0 && e.actorName == null) e.actorName = peerName(account, e.actor);
        if (e.target != 0 && e.targetName == null) e.targetName = e.target == e.actor ? e.actorName : peerName(account, e.target);
        if (e.type == TYPE_TITLE && e.oldValue == null) {
            e.oldValue = lastTitle(account, e.gid, e.date);
        }
        run(account, db -> {
            SQLitePreparedStatement st = db.executeFast("INSERT INTO veyra_group_log (gid, date, type, actor, actor_name, target, target_name, mid, old_value, new_value, extra) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
            st.bindLong(1, e.gid);
            st.bindInteger(2, e.date);
            st.bindInteger(3, e.type);
            st.bindLong(4, e.actor);
            bind(st, 5, e.actorName);
            st.bindLong(6, e.target);
            bind(st, 7, e.targetName);
            st.bindInteger(8, e.mid);
            bind(st, 9, e.oldValue);
            bind(st, 10, e.newValue);
            st.bindInteger(11, e.extra);
            st.step();
            st.dispose();
            if (++insertsSincePrune >= 200) {
                insertsSincePrune = 0;
                db.executeFast(String.format(Locale.US,
                        "DELETE FROM veyra_group_log WHERE gid = %d AND id NOT IN (SELECT id FROM veyra_group_log WHERE gid = %d ORDER BY date DESC, id DESC LIMIT %d)",
                        e.gid, e.gid, MAX_ENTRIES_PER_GROUP)).stepThis().dispose();
            }
            return null;
        });
        notifyChanged(account, e.gid);
    }

    // The title before a rename: the latest earlier rename in the log.
    private static String lastTitle(int account, long gid, int before) {
        return run(account, db -> {
            SQLiteCursor c = null;
            try {
                c = db.queryFinalized(String.format(Locale.US,
                        "SELECT new_value FROM veyra_group_log WHERE gid = %d AND type = %d AND date <= %d ORDER BY date DESC, id DESC LIMIT 1",
                        gid, TYPE_TITLE, before));
                return c.next() ? c.stringValue(0) : null;
            } finally {
                if (c != null) c.dispose();
            }
        });
    }

    private static void bind(SQLitePreparedStatement st, int index, String value) throws Exception {
        if (value == null) {
            st.bindNull(index);
        } else {
            st.bindString(index, value);
        }
    }

    // ---- helpers ----

    private static Entry entry(long gid, TLRPC.Message m, int type, long actor, long target, String oldValue, String newValue, int extra) {
        Entry e = new Entry();
        e.gid = gid;
        e.date = m.date;
        e.type = type;
        e.actor = actor;
        e.target = target;
        e.mid = m.id;
        e.oldValue = oldValue;
        e.newValue = newValue;
        e.extra = extra;
        return e;
    }

    private static ArrayList<Entry> add(ArrayList<Entry> list, Entry e) {
        if (list == null) list = new ArrayList<>();
        list.add(e);
        return list;
    }

    public static String peerName(int account, long id) {
        try {
            if (id > 0) {
                TLGen_User u = VeyraScope.findUser(account, id);
                if (u != null) {
                    String name = ((u.first_name == null ? "" : u.first_name) + " " + (u.last_name == null ? "" : u.last_name)).trim();
                    if (name.isEmpty() && !TextUtils.isEmpty(u.username)) name = "@" + u.username;
                    return name.isEmpty() ? null : name;
                }
            } else if (id < 0) {
                TLGen_Chat c = VeyraScope.findChat(account, -id);
                return c != null ? c.title : null;
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private static int now(int account) {
        try {
            return org.telegram.tgnet.ConnectionsManager.getInstance(account).getCurrentTime();
        } catch (Throwable ignore) {
            return (int) (System.currentTimeMillis() / 1000);
        }
    }

    private static String trim(String text) {
        if (text == null) return "";
        return text.length() > PREVIEW_LENGTH ? text.substring(0, PREVIEW_LENGTH) + "…" : text;
    }

    private static TLRPC.Message readMessage(SQLiteCursor cursor, int column) {
        try {
            NativeByteBuffer data = cursor.byteBufferValue(column);
            if (data == null) return null;
            TLRPC.Message msg = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
            data.reuse();
            return msg;
        } catch (Throwable t) {
            return null;
        }
    }
}
