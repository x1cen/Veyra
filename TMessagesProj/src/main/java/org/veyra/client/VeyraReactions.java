package org.veyra.client;

import android.text.TextUtils;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Veyra: the one record of reaction changes, read by every feature that shows them:
//   - Reaction History (a message's history screen, VeyraEditHistoryManager.getReactionHistory),
//   - the Action Log (a person's Reactions tab; VeyraActionLog.load merges these rows in),
//   - the Group Action Log (a group's Reactions tab).
// Each change is one row: who (reactor, 0 = not known), which reaction, added or removed, how many.
// One detector feeds all of them, so they can't disagree, and a row is written once even when several
// features want it. A feature decides what it shows; the record doesn't depend on which feature asked.
//
// Changes are found by comparing two reaction states of a message (MessageReactions): Telegram sends
// them as updateMessageReactions (supergroups, and when reactions are polled) or inside an edited
// message (private chats and basic groups: updateEditMessage with edit_hide). The last state seen per
// message is remembered, so the same change arriving through both paths is recorded once.
//
// recent_reactions only lists the latest reactors (all of them in private chats and small groups). When it
// covers every reaction the reactors are exact; otherwise the change in the count is what happened, and
// reactors are named only as far as recent_reactions shows them (the rest: reactor 0 with a count).
//
// Table veyra_reactions in the account's veyra.db. Older data (Reaction History's reaction_history table
// in the edit-history database, and the Action Log's reaction rows) is moved here on first use.
public final class VeyraReactions {

    public static final int OP_ADDED = 1;
    public static final int OP_REMOVED = 2;

    private static final String PAID = "⭐";
    private static final int PREVIEW_LENGTH = 300;
    private static final int MAX_ROWS_PER_MESSAGE = 200;

    public static final class Entry {
        public long id;
        public long did;
        public int mid;
        public int date;
        public long reactor;  // user (or channel) id; 0 = not known
        public String reaction; // VeyraEditHistoryManager.reactionKey
        public int op;        // OP_ADDED / OP_REMOVED
        public int count;     // how many reactions this row stands for (1 for a known reactor)
        public boolean out;   // the reaction is on your message
        public String preview; // the message, as VeyraActionLog.preview
    }

    private static final DispatchQueue queue = new DispatchQueue("veyraReactions");

    private VeyraReactions() {
    }

    // ---- who wants a change ----

    public static boolean isAnyEnabled() {
        return VeyraUIConfig.reactionHistoryEnabled
                || VeyraUIConfig.actionLogEnabled && VeyraUIConfig.actionLogReactions
                || VeyraUIConfig.groupLogEnabled;
    }

    private static boolean wants(int account, long did, long reactor, long selfId) {
        if (VeyraProtection.isProtected(account, did, reactor)) {
            return false;
        }
        boolean self = reactor != 0 && reactor == selfId;
        if (!self) {
            if (did > 0 && VeyraActionLog.wantsReactions(account, did)) {
                return true;
            }
            if (did < 0 && (reactor != 0 ? VeyraGroupLog.isInScope(account, did, reactor) : VeyraGroupLog.isInScope(account, did))) {
                return true;
            }
        } else if (!VeyraUIConfig.reactionHistoryIncludeSelf) {
            return false;
        }
        if (!VeyraUIConfig.isReactionHistoryInScope(account, did)) {
            return false;
        }
        return reactor == 0 || self || VeyraScope.REACTIONS.isMessageInScope(account, did, reactor, true);
    }

    // ---- detection (storage queue) ----

    // A message's reactions as plain values, so later changes to Telegram's objects can't affect them.
    private static final class State {
        final HashMap<String, Integer> counts = new HashMap<>();
        final HashMap<String, HashSet<Long>> peers = new HashMap<>();
        final HashSet<String> mine = new HashSet<>();
        boolean min;

        static State of(TLGen_MessageReactions r, long selfId) {
            State s = new State();
            if (r == null) {
                return s;
            }
            s.min = r.min;
            if (r.results != null) {
                for (int i = 0; i < r.results.size(); i++) {
                    TLRPC.ReactionCount rc = r.results.get(i);
                    String key = rc != null ? VeyraEditHistoryManager.reactionKey(rc.reaction) : null;
                    if (TextUtils.isEmpty(key) || PAID.equals(key)) {
                        continue;
                    }
                    s.counts.put(key, rc.count);
                    if (rc.chosen) {
                        s.mine.add(key);
                    }
                }
            }
            if (r.recent_reactions != null) {
                for (int i = 0; i < r.recent_reactions.size(); i++) {
                    TLGen_MessagePeerReaction pr = r.recent_reactions.get(i);
                    if (pr == null || pr.peer_id == null) {
                        continue;
                    }
                    String key = VeyraEditHistoryManager.reactionKey(pr.reaction);
                    long peer = MessageObject.getPeerId(pr.peer_id);
                    if (TextUtils.isEmpty(key) || PAID.equals(key) || peer == 0) {
                        continue;
                    }
                    HashSet<Long> set = s.peers.get(key);
                    if (set == null) {
                        s.peers.put(key, set = new HashSet<>());
                    }
                    set.add(peer);
                }
            }
            return s;
        }

        int count(String key) {
            Integer c = counts.get(key);
            return c != null ? c : 0;
        }

        // Who has this reaction, as far as known. "chosen" says whether one of them is you; a min update
        // doesn't carry it, so then the previous state's answer is kept.
        HashSet<Long> reactors(String key, long selfId, State previous) {
            HashSet<Long> set = new HashSet<>();
            HashSet<Long> p = peers.get(key);
            if (p != null) set.addAll(p);
            boolean chosen = min && previous != null ? previous.mine.contains(key) && count(key) > 0 : mine.contains(key);
            if (selfId != 0) {
                if (chosen) {
                    set.add(selfId);
                } else if (!min) {
                    set.remove(selfId);
                }
            }
            return set;
        }

        boolean sameAs(State o) {
            return o != null && counts.equals(o.counts) && peers.equals(o.peers) && (min || o.min || mine.equals(o.mine));
        }
    }

    private static final class Change {
        long reactor;
        String reaction;
        int op;
        int count;
    }

    // The last state seen per message ("account_did_mid"), so a change seen twice is recorded once.
    private static final LinkedHashMap<String, State> lastSeen = new LinkedHashMap<String, State>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, State> eldest) {
            return size() > 500;
        }
    };

    // MessagesStorage.updateMessageReactions (storage queue): the stored state and the new one.
    public static void onReactionsUpdate(int account, long did, int mid, TLGen_MessageReactions before, TLGen_MessageReactions after) {
        if (!isAnyEnabled() || did == 0 || mid <= 0 || DialogObject.isEncryptedDialog(did) || VeyraProtection.isProtectedDialog(account, did)) {
            return;
        }
        TLRPC.Message msg = null;
        if (before == null) {
            // No earlier reactions, or the message isn't stored on this device. Only the first is a change:
            // otherwise every reaction it already had would look new.
            msg = loadStoredMessage(account, did, mid);
            if (msg == null) {
                synchronized (lastSeen) {
                    lastSeen.put(account + "_" + did + "_" + mid, State.of(after, UserConfig.getInstance(account).getClientUserId()));
                }
                return;
            }
        }
        process(account, did, mid, before, after, msg);
    }

    // MessagesController edit path (storage queue, before the edited message is stored): private chats and
    // basic groups get reaction changes as edited messages. The stored copy gives the earlier state.
    // hidden: the edit isn't shown as one (edit_hide), as for a reaction change. A visible edit (new text)
    // without a reactions field says nothing about reactions, so it must not read as "all taken back".
    public static void onMessageEdited(int account, long did, int mid, TLGen_MessageReactions after, boolean hidden) {
        if (!isAnyEnabled() || did == 0 || mid <= 0 || DialogObject.isEncryptedDialog(did) || VeyraProtection.isProtectedDialog(account, did)) {
            return;
        }
        if (after == null && !hidden) {
            return;
        }
        TLRPC.Message stored = loadStoredMessage(account, did, mid);
        if (stored == null) {
            return; // never stored on this device: nothing to compare with
        }
        process(account, did, mid, stored.reactions, after, stored);
    }

    private static void process(int account, long did, int mid, TLGen_MessageReactions beforeObj, TLGen_MessageReactions afterObj, TLRPC.Message msg) {
        try {
            long selfId = UserConfig.getInstance(account).getClientUserId();
            String key = account + "_" + did + "_" + mid;
            State after = State.of(afterObj, selfId);
            State before;
            synchronized (lastSeen) {
                State seen = lastSeen.get(key);
                before = seen != null ? seen : State.of(beforeObj, selfId);
                lastSeen.put(key, after);
            }
            if (after.sameAs(before)) {
                return;
            }
            ArrayList<Change> changes = diff(before, after, selfId);
            for (int i = changes.size() - 1; i >= 0; i--) {
                Change c = changes.get(i);
                if (did > 0 && c.reactor == 0) {
                    c.reactor = did; // in a private chat every reaction that isn't yours is theirs
                }
                if (!wants(account, did, c.reactor, selfId)) {
                    changes.remove(i);
                }
            }
            if (changes.isEmpty()) {
                return;
            }
            if (msg == null) {
                msg = loadStoredMessage(account, did, mid);
            }
            final String preview = msg != null ? VeyraActionLog.preview(msg) : null;
            final boolean out = msg != null && msg.out;
            final int date = now(account);
            queue.postRunnable(() -> write(account, did, mid, date, out, preview, changes));
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static ArrayList<Change> diff(State a, State b, long selfId) {
        ArrayList<Change> out = new ArrayList<>();
        HashSet<String> keys = new HashSet<>(a.counts.keySet());
        keys.addAll(b.counts.keySet());
        for (String key : keys) {
            int oc = a.count(key);
            int nc = b.count(key);
            HashSet<Long> op = a.reactors(key, selfId, null);
            HashSet<Long> np = b.reactors(key, selfId, a);
            ArrayList<Long> knownAdd = new ArrayList<>();
            ArrayList<Long> knownRem = new ArrayList<>();
            for (Long id : np) if (!op.contains(id)) knownAdd.add(id);
            for (Long id : op) if (!np.contains(id)) knownRem.add(id);
            // You first: your own reaction is always known exactly.
            if (knownAdd.remove(selfId)) knownAdd.add(0, selfId);
            if (knownRem.remove(selfId)) knownRem.add(0, selfId);
            boolean complete = op.size() >= oc && np.size() >= nc;
            if (complete) {
                for (Long id : knownAdd) out.add(change(id, key, OP_ADDED, 1));
                for (Long id : knownRem) out.add(change(id, key, OP_REMOVED, 1));
                continue;
            }
            // Only the latest reactors are listed: someone missing from the list may just have been pushed
            // out, so the change in the count decides how many reactions really came or went.
            int delta = nc - oc;
            if (delta > 0) {
                int named = Math.min(delta, knownAdd.size());
                for (int i = 0; i < named; i++) out.add(change(knownAdd.get(i), key, OP_ADDED, 1));
                if (delta > named) out.add(change(0, key, OP_ADDED, delta - named));
            } else if (delta < 0) {
                int gone = -delta;
                int named = Math.min(gone, knownRem.size());
                for (int i = 0; i < named; i++) out.add(change(knownRem.get(i), key, OP_REMOVED, 1));
                if (gone > named) out.add(change(0, key, OP_REMOVED, gone - named));
            }
        }
        return out;
    }

    private static Change change(long reactor, String reaction, int op, int count) {
        Change c = new Change();
        c.reactor = reactor;
        c.reaction = reaction;
        c.op = op;
        c.count = count;
        return c;
    }

    // ---- writing (own queue) ----

    private static void write(int account, long did, int mid, int date, boolean out, String preview, List<Change> changes) {
        run(account, db -> {
            int existing = db.executeInt("SELECT COUNT(*) FROM veyra_reactions WHERE did = ? AND mid = ?", did, mid);
            if (existing + changes.size() > MAX_ROWS_PER_MESSAGE) {
                db.executeFast(String.format(Locale.US,
                        "DELETE FROM veyra_reactions WHERE id IN (SELECT id FROM veyra_reactions WHERE did = %d AND mid = %d ORDER BY id ASC LIMIT %d)",
                        did, mid, existing + changes.size() - MAX_ROWS_PER_MESSAGE)).stepThis().dispose();
            }
            SQLitePreparedStatement st = db.executeFast("INSERT INTO veyra_reactions (did, mid, date, reactor, reaction, op, count, msg_out, preview, logged_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
            try {
                for (int i = 0; i < changes.size(); i++) {
                    Change c = changes.get(i);
                    st.requery();
                    st.bindLong(1, did);
                    st.bindInteger(2, mid);
                    st.bindInteger(3, date);
                    st.bindLong(4, c.reactor);
                    st.bindString(5, c.reaction);
                    st.bindInteger(6, c.op);
                    st.bindInteger(7, Math.max(1, c.count));
                    st.bindInteger(8, out ? 1 : 0);
                    if (preview == null) st.bindNull(9); else st.bindString(9, preview);
                    st.bindInteger(10, (int) (System.currentTimeMillis() / 1000));
                    st.step();
                }
            } finally {
                st.dispose();
            }
            return null;
        });
        boolean removed = false;
        for (int i = 0; i < changes.size(); i++) {
            Change c = changes.get(i);
            if (c.op == OP_REMOVED) {
                removed = true;
            }
            // A watched person's reactions notify like their other Action Log events.
            if (did > 0 && c.reactor == did && VeyraActionWatch.isWatched(account, did)) {
                VeyraActionLog.Entry e = new VeyraActionLog.Entry();
                e.uid = did;
                e.date = date;
                e.type = c.op == OP_ADDED ? VeyraActionLog.TYPE_REACTION_ADDED : VeyraActionLog.TYPE_REACTION_REMOVED;
                e.mid = mid;
                e.oldValue = preview;
                e.newValue = c.reaction;
                VeyraActionWatch.onEvent(account, e);
            }
        }
        if (removed) {
            markRemoved(account, did, mid);
        }
        notifyChanged(account, did);
    }

    private static void notifyChanged(int account, long did) {
        if (did > 0) {
            VeyraActionLog.notifyChanged(account, did);
        } else {
            VeyraGroupLog.notifyChanged(account, did);
        }
    }

    // ---- reading (any thread but the UI thread, unless noted) ----

    private static final String COLUMNS = "id, did, mid, date, reactor, reaction, op, count, msg_out, preview";

    // did 0 = every chat; reactor 0 = everyone; from/to: unix seconds, 0 = open. Newest first.
    public static ArrayList<Entry> load(int account, long did, long reactor, int from, int to, int limit) {
        if (VeyraProtection.isProtected(account, did, reactor)) {
            return new ArrayList<>();
        }
        StringBuilder where = new StringBuilder("1");
        if (did != 0) where.append(" AND did = ").append(did);
        if (reactor != 0) where.append(" AND reactor = ").append(reactor);
        if (from > 0) where.append(" AND date >= ").append(from);
        if (to > 0) where.append(" AND date < ").append(to);
        ArrayList<Entry> out = run(account, db -> query(account, db, "SELECT " + COLUMNS + " FROM veyra_reactions WHERE " + where
                + " ORDER BY date DESC, id DESC" + (limit > 0 ? " LIMIT " + limit : "")));
        return out != null ? out : new ArrayList<>();
    }

    // Reactions in groups (did < 0), for the all-groups view of the Group Action Log.
    public static ArrayList<Entry> loadGroups(int account, int from, int to, int limit) {
        StringBuilder where = new StringBuilder("did < 0");
        if (from > 0) where.append(" AND date >= ").append(from);
        if (to > 0) where.append(" AND date < ").append(to);
        ArrayList<Entry> out = run(account, db -> query(account, db, "SELECT " + COLUMNS + " FROM veyra_reactions WHERE " + where
                + " ORDER BY date DESC, id DESC" + (limit > 0 ? " LIMIT " + limit : "")));
        return out != null ? out : new ArrayList<>();
    }

    // Reactions in private chats made by the other person (the Action Log's rows), did 0 = everyone's.
    public static ArrayList<Entry> loadPersonal(int account, long uid, int limit) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            return new ArrayList<>();
        }
        String where = uid != 0 ? "did = " + uid + " AND reactor = " + uid : "did > 0 AND reactor = did";
        ArrayList<Entry> out = run(account, db -> query(account, db, "SELECT " + COLUMNS + " FROM veyra_reactions WHERE " + where
                + " ORDER BY date DESC, id DESC" + (limit > 0 ? " LIMIT " + limit : "")));
        return out != null ? out : new ArrayList<>();
    }

    // Per person (private chats): {added, removed, first date, last date}.
    public static HashMap<Long, int[]> personalTotals(int account) {
        HashMap<Long, int[]> out = run(account, db -> {
            HashMap<Long, int[]> map = new HashMap<>();
            SQLiteCursor c = null;
            try {
                c = db.queryFinalized(String.format(Locale.US, "SELECT did, SUM(CASE WHEN op = %d THEN 1 ELSE 0 END), SUM(CASE WHEN op = %d THEN 1 ELSE 0 END), MIN(date), MAX(date) "
                        + "FROM veyra_reactions WHERE did > 0 AND reactor = did GROUP BY did", OP_ADDED, OP_REMOVED));
                while (c.next()) {
                    long did = c.longValue(0);
                    if (VeyraProtection.isProtectedUser(account, did)) {
                        continue;
                    }
                    map.put(did, new int[]{c.intValue(1), c.intValue(2), c.intValue(3), c.intValue(4)});
                }
            } finally {
                if (c != null) c.dispose();
            }
            return map;
        });
        return out != null ? out : new HashMap<>();
    }

    public static ArrayList<Entry> loadMessage(int account, long did, int mid) {
        if (VeyraProtection.isProtectedDialog(account, did)) {
            return new ArrayList<>();
        }
        ArrayList<Entry> out = run(account, db -> query(account, db, String.format(Locale.US,
                "SELECT " + COLUMNS + " FROM veyra_reactions WHERE did = %d AND mid = %d ORDER BY date ASC, id ASC", did, mid)));
        return out != null ? out : new ArrayList<>();
    }

    public static int count(int account, long did) {
        Integer n = run(account, db -> db.executeInt(did != 0 ? "SELECT COUNT(*) FROM veyra_reactions WHERE did = " + did : "SELECT COUNT(*) FROM veyra_reactions"));
        return n != null ? n : 0;
    }

    // Storage screen: dialog id -> rows.
    public static HashMap<Long, Integer> countByDialog(int account) {
        HashMap<Long, Integer> out = run(account, db -> {
            HashMap<Long, Integer> map = new HashMap<>();
            SQLiteCursor c = null;
            try {
                c = db.queryFinalized("SELECT did, COUNT(*) FROM veyra_reactions GROUP BY did");
                while (c.next()) {
                    map.put(c.longValue(0), c.intValue(1));
                }
            } finally {
                if (c != null) c.dispose();
            }
            return map;
        });
        return out != null ? out : new HashMap<>();
    }

    private static ArrayList<Entry> query(int account, SQLiteDatabase db, String sql) throws Exception {
        ArrayList<Entry> list = new ArrayList<>();
        SQLiteCursor c = null;
        try {
            c = db.queryFinalized(sql);
            while (c.next()) {
                long did = c.longValue(1);
                long reactor = c.longValue(4);
                if (VeyraProtection.isProtected(account, did, reactor)) {
                    continue;
                }
                Entry e = new Entry();
                e.id = c.longValue(0);
                e.did = did;
                e.mid = c.intValue(2);
                e.date = c.intValue(3);
                e.reactor = reactor;
                e.reaction = c.isNull(5) ? "" : c.stringValue(5);
                e.op = c.intValue(6);
                e.count = Math.max(1, c.intValue(7));
                e.out = c.intValue(8) != 0;
                e.preview = c.isNull(9) ? null : c.stringValue(9);
                list.add(e);
            }
        } finally {
            if (c != null) c.dispose();
        }
        return list;
    }

    // ---- "Reaction History" in the message menu: messages with a reaction taken back ----

    private static final ConcurrentHashMap<Integer, java.util.Set<String>> removedIndex = new ConcurrentHashMap<>();

    // Called from the message menu (UI thread): the index is read once per account, then kept in memory.
    public static boolean hasRemoved(int account, long did, int mid) {
        if (VeyraProtection.isProtectedDialog(account, did)) {
            return false;
        }
        java.util.Set<String> set = removedIndex.get(account);
        if (set == null) {
            final java.util.Set<String> loaded = ConcurrentHashMap.newKeySet();
            run(account, db -> {
                SQLiteCursor c = null;
                try {
                    c = db.queryFinalized("SELECT DISTINCT did, mid FROM veyra_reactions WHERE op = " + OP_REMOVED);
                    while (c.next()) {
                        loaded.add(c.longValue(0) + "_" + c.intValue(1));
                    }
                } finally {
                    if (c != null) c.dispose();
                }
                return null;
            });
            java.util.Set<String> previous = removedIndex.putIfAbsent(account, loaded);
            set = previous != null ? previous : loaded;
        }
        return set.contains(did + "_" + mid);
    }

    private static void markRemoved(int account, long did, int mid) {
        java.util.Set<String> set = removedIndex.get(account);
        if (set != null) {
            set.add(did + "_" + mid);
        }
    }

    // ---- deleting ----

    // did 0 = everything of the account.
    public static void clear(int account, long did) {
        run(account, db -> {
            db.executeFast(did != 0 ? String.format(Locale.US, "DELETE FROM veyra_reactions WHERE did = %d", did)
                    : "DELETE FROM veyra_reactions").stepThis().dispose();
            return null;
        });
        removedIndex.remove(account);
        notifyChanged(account, did);
    }

    // Every group's reactions (all Group Action Logs were cleared).
    public static void clearGroups(int account) {
        run(account, db -> {
            db.executeFast("DELETE FROM veyra_reactions WHERE did < 0").stepThis().dispose();
            return null;
        });
        removedIndex.remove(account);
        notifyChanged(account, 0);
    }

    // Every person's reactions in private chats (all Action Logs were cleared).
    public static void clearPersonal(int account) {
        run(account, db -> {
            db.executeFast("DELETE FROM veyra_reactions WHERE did > 0 AND reactor = did").stepThis().dispose();
            return null;
        });
        removedIndex.remove(account);
    }

    // Rows of these messages (the messages were deleted for good).
    public static void deleteMessages(int account, long did, List<Integer> mids) {
        if (mids == null || mids.isEmpty()) {
            return;
        }
        run(account, db -> {
            for (int i = 0; i < mids.size(); i += 500) {
                String in = TextUtils.join(",", mids.subList(i, Math.min(mids.size(), i + 500)));
                db.executeFast(String.format(Locale.US, "DELETE FROM veyra_reactions WHERE did = %d AND mid IN(%s)", did, in)).stepThis().dispose();
            }
            return null;
        });
        removedIndex.remove(account);
    }

    public static void deleteMessagesUpTo(int account, long did, int maxMid) {
        run(account, db -> {
            db.executeFast(String.format(Locale.US, "DELETE FROM veyra_reactions WHERE did = %d AND mid > 0 AND mid <= %d", did, maxMid)).stepThis().dispose();
            return null;
        });
        removedIndex.remove(account);
    }

    // Message History > Keep Reaction History For: rows recorded more than days ago (0 keeps everything).
    public static void applyRetention(int account, int days) {
        if (days <= 0) {
            return;
        }
        int cutoff = (int) (System.currentTimeMillis() / 1000) - days * 86400;
        run(account, db -> {
            db.executeFast("DELETE FROM veyra_reactions WHERE logged_at < " + cutoff).stepThis().dispose();
            return null;
        });
        removedIndex.remove(account);
    }

    // Runs after every write that is already queued, e.g. before the database file is copied.
    public static void flush(Runnable after) {
        queue.postRunnable(after);
    }

    // The account's veyra.db was replaced or merged (backup import): look for old rows to move again.
    public static void resetCache(int account) {
        if (account >= 0 && account < migrated.length) {
            migrated[account] = false;
        }
        removedIndex.remove(account);
        synchronized (lastSeen) {
            lastSeen.clear();
        }
    }

    // ---- storage ----

    public interface DbTask<T> {
        T run(SQLiteDatabase db) throws Exception;
    }

    public static void ensureTables(SQLiteDatabase db) throws Exception {
        db.executeFast("CREATE TABLE IF NOT EXISTS veyra_reactions (id INTEGER PRIMARY KEY AUTOINCREMENT, did INTEGER, mid INTEGER, date INTEGER, "
                + "reactor INTEGER, reaction TEXT, op INTEGER, count INTEGER, msg_out INTEGER, preview TEXT, logged_at INTEGER)").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS veyra_reactions_did_date ON veyra_reactions (did, date)").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS veyra_reactions_did_mid ON veyra_reactions (did, mid)").stepThis().dispose();
    }

    private static final boolean[] migrated = new boolean[UserConfig.MAX_ACCOUNT_COUNT];

    private static <T> T run(int account, DbTask<T> task) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return null;
        }
        return VeyraDatabase.getInstance(account).runLocked(db -> {
            try {
                ensureTables(db);
                if (!migrated[account]) {
                    migrated[account] = true;
                    migrate(account, db);
                }
                return task.run(db);
            } catch (Throwable t) {
                FileLog.e(t);
                return null;
            }
        });
    }

    // Moves older reaction rows here, so there is one record (idempotent: moved rows are deleted at the source).
    private static void migrate(int account, SQLiteDatabase db) {
        // 1. The Action Log's own reaction rows (private chats; the reactor is the other person).
        try {
            VeyraActionLog.ensureTables(db);
            int n = db.executeInt(String.format(Locale.US, "SELECT COUNT(*) FROM veyra_action_log WHERE type IN (%d, %d)",
                    VeyraActionLog.TYPE_REACTION_ADDED, VeyraActionLog.TYPE_REACTION_REMOVED));
            if (n > 0) {
                db.executeFast(String.format(Locale.US, "INSERT INTO veyra_reactions (did, mid, date, reactor, reaction, op, count, msg_out, preview, logged_at) "
                                + "SELECT uid, mid, date, uid, IFNULL(new_value, ''), CASE type WHEN %d THEN %d ELSE %d END, 1, 0, old_value, date "
                                + "FROM veyra_action_log WHERE type IN (%d, %d)",
                        VeyraActionLog.TYPE_REACTION_ADDED, OP_ADDED, OP_REMOVED,
                        VeyraActionLog.TYPE_REACTION_ADDED, VeyraActionLog.TYPE_REACTION_REMOVED)).stepThis().dispose();
                db.executeFast(String.format(Locale.US, "DELETE FROM veyra_action_log WHERE type IN (%d, %d)",
                        VeyraActionLog.TYPE_REACTION_ADDED, VeyraActionLog.TYPE_REACTION_REMOVED)).stepThis().dispose();
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        // 2. Reaction History's rows in the edit-history database. A removal the Action Log already recorded
        // (same chat, message, reaction, within 5 minutes) isn't added twice.
        try {
            ArrayList<VeyraEditHistoryManager.LegacyReaction> legacy = VeyraEditHistoryManager.readLegacyReactions(account);
            if (legacy.isEmpty()) {
                return;
            }
            long maxId = 0;
            SQLitePreparedStatement st = db.executeFast("INSERT INTO veyra_reactions (did, mid, date, reactor, reaction, op, count, msg_out, preview, logged_at) VALUES (?, ?, ?, ?, ?, ?, ?, 0, NULL, ?)");
            try {
                for (int i = 0; i < legacy.size(); i++) {
                    VeyraEditHistoryManager.LegacyReaction r = legacy.get(i);
                    maxId = Math.max(maxId, r.id);
                    int op = "remove".equals(r.action) ? OP_REMOVED : OP_ADDED;
                    long reactor = r.userId;
                    if (reactor == 0 && r.dialogId > 0) {
                        reactor = r.dialogId;
                    }
                    int dup = db.executeInt(String.format(Locale.US,
                            "SELECT COUNT(*) FROM veyra_reactions WHERE did = %d AND mid = %d AND op = %d AND reaction = ? AND (reactor = %d OR reactor = 0) AND ABS(date - %d) <= 300",
                            r.dialogId, r.messageId, op, reactor, r.date), r.reaction != null ? r.reaction : "");
                    if (dup > 0) {
                        continue;
                    }
                    st.requery();
                    st.bindLong(1, r.dialogId);
                    st.bindInteger(2, r.messageId);
                    st.bindInteger(3, r.date);
                    st.bindLong(4, reactor);
                    st.bindString(5, r.reaction != null ? r.reaction : "");
                    st.bindInteger(6, op);
                    st.bindInteger(7, op == OP_REMOVED ? Math.max(1, r.count) : 1);
                    st.bindInteger(8, r.loggedAt > 0 ? r.loggedAt : r.date);
                    st.step();
                }
            } finally {
                st.dispose();
            }
            VeyraEditHistoryManager.deleteLegacyReactions(account, maxId);
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    // ---- helpers ----

    private static TLRPC.Message loadStoredMessage(int account, long did, int mid) {
        SQLiteCursor c = null;
        try {
            SQLiteDatabase db = MessagesStorage.getInstance(account).getDatabase();
            if (db == null) return null;
            c = db.queryFinalized(String.format(Locale.US, "SELECT data FROM messages_v2 WHERE uid = %d AND mid = %d", did, mid));
            if (!c.next()) return null;
            NativeByteBuffer data = c.byteBufferValue(0);
            if (data == null) return null;
            TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
            data.reuse();
            return m;
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.dispose();
        }
    }

    private static int now(int account) {
        try {
            return org.telegram.tgnet.ConnectionsManager.getInstance(account).getCurrentTime();
        } catch (Throwable ignore) {
            return (int) (System.currentTimeMillis() / 1000);
        }
    }

    // "❤️" or, for a custom emoji, a placeholder the views replace with the emoji.
    public static boolean isCustom(String reaction) {
        return VeyraEditHistoryManager.customEmojiId(reaction) != 0;
    }
}
