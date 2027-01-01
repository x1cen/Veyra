/* Veyra Project — Dedicated Anti-Delete Database
 * Completely separate from Telegram's cache4.db to ensure data is never lost
 * during Reset Chats (forceResetDialogs) or Telegram cache wipes.
 */
package org.veyra.client;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;
import androidx.collection.LongSparseArray;

import android.text.TextUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class VeyraDatabase {

    private static final ConcurrentHashMap<Integer, VeyraDatabase> instances = new ConcurrentHashMap<>();

    private final int currentAccount;
    private SQLiteDatabase database;
    private final Object lock = new Object();

    public static VeyraDatabase getInstance(int account) {
        VeyraDatabase instance = instances.get(account);
        if (instance == null) {
            instance = new VeyraDatabase(account);
            VeyraDatabase old = instances.putIfAbsent(account, instance);
            if (old != null) {
                instance = old;
            }
        }
        return instance;
    }

    private VeyraDatabase(int account) {
        this.currentAccount = account;
    }

    public static File peekDbFile(int account) {
        File filesDir = ApplicationLoader.getFilesDirFixed();
        if (account != 0) {
            filesDir = new File(filesDir, "account" + account + "/");
        }
        return new File(filesDir, "veyra.db");
    }

    public static File getDbFile(int account) {
        File dbFile = peekDbFile(account);
        File parent = dbFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        return dbFile;
    }

    private void ensureDbIfExistsLocked() {
        if (database == null && peekDbFile(currentAccount).exists()) {
            try {
                init(null);
            } catch (Throwable ignored) {}
        }
    }

    public void init(SQLiteDatabase telegramDb) {
        synchronized (lock) {
            if (database != null) {
                return;
            }
            try {
                File dbFile = getDbFile(currentAccount);
                database = new SQLiteDatabase(dbFile.getPath());
                database.executeFast("PRAGMA secure_delete = ON").stepThis().dispose();
                database.executeFast("PRAGMA temp_store = MEMORY").stepThis().dispose();
                database.executeFast("PRAGMA journal_mode = WAL").stepThis().dispose();
                database.executeFast("PRAGMA journal_size_limit = 10485760").stepThis().dispose();

                // Create independent tables
                database.executeFast("CREATE TABLE IF NOT EXISTS veyra_deleted_index (mid INTEGER, uid INTEGER, isdel INTEGER, PRIMARY KEY (mid, uid));").stepThis().dispose();
                database.executeFast("CREATE TABLE IF NOT EXISTS veyra_deleted_messages (mid INTEGER, uid INTEGER, date INTEGER, data BLOB, PRIMARY KEY (mid, uid));").stepThis().dispose();
                database.executeFast("CREATE TABLE IF NOT EXISTS veyra_deleted_chats (uid INTEGER PRIMARY KEY, deleted_at INTEGER);").stepThis().dispose();
                // When each kept message was deleted (for "Keep Deleted Messages For" and the All Deleted
                // Messages screen). A table of its own: veyra_deleted_index keeps its columns, so backups
                // made by older versions still import with SELECT *. Rows without a time get one the first
                // time retention runs (see fillMissingDeletionTimes).
                database.executeFast("CREATE TABLE IF NOT EXISTS veyra_deleted_times (mid INTEGER, uid INTEGER, deleted_at INTEGER, PRIMARY KEY (mid, uid));").stepThis().dispose();

                // Migrate legacy entries from Telegram's cache4.db if any exist
                if (telegramDb != null) {
                    SQLiteCursor cursor = null;
                    boolean inTx = false;
                    try {
                        telegramDb.executeFast("CREATE TABLE IF NOT EXISTS veyra_message_deletions (mid INTEGER, uid INTEGER, isdel INTEGER, PRIMARY KEY (mid, uid));").stepThis().dispose();
                        cursor = telegramDb.queryFinalized("SELECT mid, uid FROM veyra_message_deletions");
                        if (cursor.next()) {
                            database.beginTransaction();
                            inTx = true;
                            do {
                                int mid = cursor.intValue(0);
                                long uid = cursor.longValue(1);
                                saveDeletedIndex(uid, mid);
                            } while (cursor.next());
                            database.commitTransaction();
                            inTx = false;
                            cursor.dispose();
                            cursor = null;
                            // Legacy rows are only dropped after the copy committed.
                            telegramDb.executeFast("DELETE FROM veyra_message_deletions").stepThis().dispose();
                        }
                    } catch (Throwable t) {
                        FileLog.e(t);
                    } finally {
                        if (inTx) {
                            try {
                                database.executeFast("ROLLBACK").stepThis().dispose();
                            } catch (Throwable t) {
                                FileLog.e(t);
                            }
                            // Resets the wrapper's transaction flag; the native COMMIT is a no-op after ROLLBACK.
                            database.commitTransaction();
                        }
                        if (cursor != null) {
                            cursor.dispose();
                        }
                    }
                }

                loadAllIntoMemory();
                if (telegramDb != null) {
                    restoreDialogDeletedMessagesToStorage(currentAccount, telegramDb, 0);
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
        }
        VeyraRetention.scheduleStartup(currentAccount);
    }

    public void loadAllIntoMemory() {
        synchronized (lock) {
            if (database == null) return;
            try {
                SQLiteCursor cursor = database.queryFinalized("SELECT mid, uid FROM veyra_deleted_index");
                while (cursor.next()) {
                    int mid = cursor.intValue(0);
                    long uid = cursor.longValue(1);
                    if (VeyraProtection.isProtectedDialog(currentAccount, uid)) continue;
                    VeyraAntiDelete.addDeletedMessage(currentAccount, uid, mid);
                }
                cursor.dispose();
            } catch (Throwable t) {
                FileLog.e(t);
            }
            try {
                SQLiteCursor chatCursor = database.queryFinalized("SELECT uid FROM veyra_deleted_chats");
                while (chatCursor.next()) {
                    long chatUid = chatCursor.longValue(0);
                    if (VeyraProtection.isProtectedDialog(currentAccount, chatUid)) continue;
                    VeyraAntiDelete.markChatDeleted(currentAccount, chatUid);
                }
                chatCursor.dispose();
            } catch (Throwable t) {
                FileLog.e(t);
            }
        }
    }

    public void saveDeletedChat(long uid) {
        if (uid == 0 || VeyraProtection.isProtectedDialog(currentAccount, uid)) return;
        synchronized (lock) {
            if (database == null) {
                try {
                    init(null);
                } catch (Throwable ignored) {}
            }
            if (database != null) {
                try {
                    long now = System.currentTimeMillis() / 1000L;
                    database.executeFast(String.format(Locale.US, "INSERT OR REPLACE INTO veyra_deleted_chats (uid, deleted_at) VALUES (%d, %d);", uid, now)).stepThis().dispose();
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        }
        VeyraAntiDelete.markChatDeleted(currentAccount, uid);
    }

    public void deleteDeletedChat(long uid) {
        if (uid == 0) return;
        synchronized (lock) {
            if (database != null) {
                try {
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_chats WHERE uid = %d OR uid = %d", uid, -uid)).stepThis().dispose();
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        }
        VeyraAntiDelete.removeChatDeleted(currentAccount, uid);
    }

    public boolean isPeerDeletedChatInDb(long uid) {
        if (uid == 0 || VeyraProtection.isProtectedDialog(currentAccount, uid)) return false;
        synchronized (lock) {
            if (database == null) {
                File dbFile = getDbFile(currentAccount);
                if (!dbFile.exists()) return false;
                try {
                    init(null);
                } catch (Throwable ignored) {}
            }
            if (database == null) return false;
            SQLiteCursor cursor = null;
            try {
                cursor = database.queryFinalized(String.format(Locale.US, "SELECT 1 FROM veyra_deleted_chats WHERE uid = %d OR uid = %d LIMIT 1", uid, -uid));
                return cursor.next();
            } catch (Throwable ignored) {
                return false;
            } finally {
                if (cursor != null) cursor.dispose();
            }
        }
    }

    /**
     * Marks all existing messages in mainDb for {@code did} (except self-deleted ones) as
     * anti-deleted, persists their payloads into veyra.db, and records {@code did} in veyra_deleted_chats.
     */
    public ArrayList<Integer> markAllDialogMessagesAsDeleted(int account, SQLiteDatabase mainDb, long did) {
        ArrayList<Integer> markedMids = new ArrayList<>();
        if (mainDb == null || did == 0 || VeyraProtection.isProtectedDialog(account, did)) return markedMids;
        saveDeletedChat(did);
        SQLiteCursor cursor = null;
        try {
            cursor = mainDb.queryFinalized(String.format(Locale.US, "SELECT mid, date, data FROM messages_v2 WHERE uid = %d", did));
            while (cursor.next()) {
                int mid = cursor.intValue(0);
                if (mid == 0) continue;
                if (VeyraAntiDelete.isSelfDeleted(account, did, mid)) continue;
                int msgDate = cursor.intValue(1);
                byte[] dataBytes = null;
                try {
                    NativeByteBuffer data = cursor.byteBufferValue(2);
                    if (data != null) {
                        dataBytes = new byte[data.limit()];
                        data.readBytes(dataBytes, false);
                        data.reuse();
                    }
                } catch (Throwable ignored) {}
                if (dataBytes != null && dataBytes.length > 0) {
                    saveDeletedMessage(did, mid, msgDate, dataBytes);
                } else {
                    saveDeletedIndex(did, mid);
                }
                VeyraAntiDelete.addDeletedMessage(account, did, mid);
                markedMids.add(mid);
            }
        } catch (Throwable t) {
            FileLog.e(t);
        } finally {
            if (cursor != null) cursor.dispose();
        }
        return markedMids;
    }

    /**
     * If every cached message in a private or secret chat has been deleted by the peer (retained
     * by anti-delete) and none remain live, persist the chat as peer-deleted so dialog resets keep it.
     */
    public void markChatAsPeerDeletedIfAllDeleted(int account, SQLiteDatabase mainDb, long did) {
        if (mainDb == null || did == 0 || VeyraProtection.isProtectedDialog(account, did)) return;
        if (!org.telegram.messenger.DialogObject.isUserDialog(did) && !org.telegram.messenger.DialogObject.isEncryptedDialog(did)) {
            return;
        }
        SQLiteCursor cursor = null;
        boolean hasLiveMessage = false;
        int totalChecked = 0;
        try {
            String filter = org.telegram.messenger.DialogObject.isEncryptedDialog(did) ? "mid != 0" : "mid > 0";
            cursor = mainDb.queryFinalized(String.format(Locale.US, "SELECT mid FROM messages_v2 WHERE uid = %d AND %s", did, filter));
            while (cursor.next()) {
                totalChecked++;
                int mid = cursor.intValue(0);
                if (!VeyraAntiDelete.isMessageDeleted(account, did, mid)) {
                    hasLiveMessage = true;
                    break;
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
            return;
        } finally {
            if (cursor != null) cursor.dispose();
        }
        if (totalChecked > 0 && !hasLiveMessage) {
            boolean known = isPeerDeletedChatInDb(did);
            saveDeletedChat(did);
            if (!known && org.telegram.messenger.DialogObject.isUserDialog(did)) {
                VeyraActionLog.onChatWiped(account, did);
            }
        }
    }

    /**
     * Returns whether Veyra holds any kept deleted messages (index or full payload) for {@code uid}.
     */
    public boolean hasDeletedMessages(long uid) {
        if (uid == 0 || VeyraProtection.isProtectedDialog(currentAccount, uid)) return false;
        synchronized (lock) {
            if (database == null) {
                File dbFile = getDbFile(currentAccount);
                if (!dbFile.exists()) return false;
                try {
                    init(null);
                } catch (Throwable ignored) {}
            }
            if (database == null) return false;
            SQLiteCursor cursor = null;
            try {
                cursor = database.queryFinalized(String.format(Locale.US, "SELECT 1 FROM veyra_deleted_messages WHERE uid = %d LIMIT 1", uid));
                if (cursor.next()) return true;
                cursor.dispose();
                cursor = database.queryFinalized(String.format(Locale.US, "SELECT 1 FROM veyra_deleted_index WHERE uid = %d LIMIT 1", uid));
                return cursor.next();
            } catch (Throwable ignored) {
                return false;
            } finally {
                if (cursor != null) cursor.dispose();
            }
        }
    }

    /**
     * Loads {mid, date, out} metadata for all kept deleted messages of {@code uid} in [from, to].
     * Used by Observation stats so metrics survive even if Telegram clears messages_v2.
     */
    public ArrayList<int[]> loadDeletedMessageMeta(long uid, int from, int to) {
        ArrayList<int[]> out = new ArrayList<>();
        if (uid == 0 || VeyraProtection.isProtectedDialog(currentAccount, uid)) return out;
        synchronized (lock) {
            if (database == null) {
                File dbFile = getDbFile(currentAccount);
                if (!dbFile.exists()) return out;
                try {
                    init(null);
                } catch (Throwable ignored) {}
            }
            if (database == null) return out;
            SQLiteCursor cursor = null;
            try {
                String midFilter = org.telegram.messenger.DialogObject.isEncryptedDialog(uid) ? "mid != 0" : "mid > 0";
                cursor = database.queryFinalized(String.format(Locale.US,
                        "SELECT mid, date, data FROM veyra_deleted_messages WHERE uid = %d AND %s AND date >= %d AND date <= %d ORDER BY date ASC, mid ASC",
                        uid, midFilter, from > 0 ? from : 0, to > 0 ? to : Integer.MAX_VALUE));
                while (cursor.next()) {
                    int mid = cursor.intValue(0);
                    int date = cursor.intValue(1);
                    int outFlag = 0;
                    boolean skip = false;
                    NativeByteBuffer data = null;
                    try {
                        data = cursor.byteBufferValue(2);
                        if (data != null) {
                            org.telegram.tgnet.TLRPC.Message parsed = org.telegram.tgnet.TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                            if (parsed != null) {
                                if (VeyraProtection.isProtectedUser(currentAccount, org.telegram.messenger.MessageObject.getFromChatId(parsed))) {
                                    skip = true;
                                }
                                outFlag = (org.telegram.messenger.MessageObject.isOut(parsed) || parsed.from_scheduled) ? 1 : 0;
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (data != null) data.reuse();
                    }
                    if (!skip && date > 0) {
                        out.add(new int[]{mid, date, outFlag});
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (cursor != null) cursor.dispose();
            }
        }
        return out;
    }

    /**
     * Earliest unix timestamp (seconds) of any kept deleted message for {@code uid}, or 0 if none.
     */
    public int getEarliestDeletedMessageDate(long uid) {
        if (uid == 0 || VeyraProtection.isProtectedDialog(currentAccount, uid)) return 0;
        synchronized (lock) {
            if (database == null) {
                File dbFile = getDbFile(currentAccount);
                if (!dbFile.exists()) return 0;
                try {
                    init(null);
                } catch (Throwable ignored) {}
            }
            if (database == null) return 0;
            SQLiteCursor cursor = null;
            try {
                cursor = database.queryFinalized(String.format(Locale.US,
                        "SELECT MIN(date) FROM veyra_deleted_messages WHERE uid = %d AND date > 0", uid));
                if (cursor.next() && !cursor.isNull(0)) {
                    return cursor.intValue(0);
                }
            } catch (Throwable ignored) {
            } finally {
                if (cursor != null) cursor.dispose();
            }
        }
        return 0;
    }

    public void saveDeletedIndex(long uid, int mid) {
        if (VeyraProtection.isProtectedDialog(currentAccount, uid)) return;
        synchronized (lock) {
            if (database == null) return;
            try {
                database.executeFast(String.format(Locale.US, "INSERT OR REPLACE INTO veyra_deleted_index (mid, uid, isdel) VALUES (%d, %d, 1);", mid, uid)).stepThis().dispose();
                database.executeFast(String.format(Locale.US, "INSERT OR IGNORE INTO veyra_deleted_times (mid, uid, deleted_at) VALUES (%d, %d, %d);", mid, uid, (int) (System.currentTimeMillis() / 1000L))).stepThis().dispose();
            } catch (Throwable t) {
                FileLog.e(t);
            }
        }
        VeyraAntiDelete.addDeletedMessage(currentAccount, uid, mid);
        VeyraRetention.maybeRun(currentAccount);
    }

    public void saveDeletedMessage(long uid, int mid, int date, byte[] dataBytes) {
        if (VeyraProtection.isProtectedDialog(currentAccount, uid)) return;
        saveDeletedIndex(uid, mid);
        if (dataBytes == null || dataBytes.length == 0) return;
        synchronized (lock) {
            if (database == null) return;
            NativeByteBuffer buffer = null;
            SQLitePreparedStatement state = null;
            try {
                buffer = new NativeByteBuffer(dataBytes.length);
                buffer.writeBytes(dataBytes);
                buffer.position(0);
                state = database.executeFast("INSERT OR REPLACE INTO veyra_deleted_messages VALUES(?, ?, ?, ?)");
                state.bindInteger(1, mid);
                state.bindLong(2, uid);
                state.bindInteger(3, date);
                state.bindByteBuffer(4, buffer);
                state.step();
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (state != null) {
                    state.dispose();
                }
                if (buffer != null) {
                    buffer.reuse();
                }
            }
        }
    }

    /**
     * Snapshots any kept deleted messages that exist in Telegram's messages_v2 (indexed in veyra_deleted_index)
     * but do not yet have their serialized payload in veyra_deleted_messages. Called BEFORE resetDialogs or
     * overwriteChannel wipes messages_v2 so older index-only kept messages are never lost.
     */
    public void backupMissingDeletedMessagesFromStorage(int account, SQLiteDatabase telegramDb, long onlyDialogId) {
        if (telegramDb == null) return;
        synchronized (lock) {
            if (database == null) return;
            SQLiteCursor idxCursor = null;
            SQLiteCursor msgCursor = null;
            SQLitePreparedStatement insertMsg = null;
            boolean inTx = false;
            try {
                String sql = onlyDialogId != 0
                        ? String.format(Locale.US,
                        "SELECT i.mid, i.uid FROM veyra_deleted_index i LEFT JOIN veyra_deleted_messages m ON m.mid = i.mid AND m.uid = i.uid "
                                + "WHERE (i.uid = %d OR i.uid = %d) AND m.data IS NULL", onlyDialogId, -onlyDialogId)
                        : "SELECT i.mid, i.uid FROM veyra_deleted_index i LEFT JOIN veyra_deleted_messages m ON m.mid = i.mid AND m.uid = i.uid WHERE m.data IS NULL";
                idxCursor = database.queryFinalized(sql);
                java.util.HashMap<Long, ArrayList<Integer>> missingByUid = new java.util.HashMap<>();
                while (idxCursor.next()) {
                    int mid = idxCursor.intValue(0);
                    long uid = idxCursor.longValue(1);
                    if (mid <= 0 || VeyraProtection.isProtectedDialog(account, uid)) continue;
                    ArrayList<Integer> list = missingByUid.get(uid);
                    if (list == null) {
                        missingByUid.put(uid, list = new ArrayList<>());
                    }
                    list.add(mid);
                }
                idxCursor.dispose();
                idxCursor = null;
                if (missingByUid.isEmpty()) return;

                database.beginTransaction();
                inTx = true;
                insertMsg = database.executeFast("INSERT OR REPLACE INTO veyra_deleted_messages (mid, uid, date, data) VALUES (?, ?, ?, ?)");
                for (java.util.Map.Entry<Long, ArrayList<Integer>> entry : missingByUid.entrySet()) {
                    long uid = entry.getKey();
                    ArrayList<Integer> mids = entry.getValue();
                    for (int start = 0; start < mids.size(); start += 400) {
                        String ids = android.text.TextUtils.join(",", mids.subList(start, Math.min(mids.size(), start + 400)));
                        msgCursor = telegramDb.queryFinalized(String.format(Locale.US,
                                "SELECT mid, uid, date, data FROM messages_v2 WHERE mid IN (%s) AND (uid = %d OR uid = %d)", ids, uid, -uid));
                        while (msgCursor.next()) {
                            int mid = msgCursor.intValue(0);
                            long realUid = msgCursor.longValue(1);
                            int msgDate = msgCursor.intValue(2);
                            NativeByteBuffer data = msgCursor.byteBufferValue(3);
                            if (data != null) {
                                try {
                                    if (data.limit() > 0 && !VeyraProtection.isProtectedDialog(account, realUid)) {
                                        insertMsg.requery();
                                        insertMsg.bindInteger(1, mid);
                                        insertMsg.bindLong(2, realUid);
                                        insertMsg.bindInteger(3, msgDate);
                                        insertMsg.bindByteBuffer(4, data);
                                        insertMsg.step();
                                    }
                                } catch (Throwable t) {
                                    FileLog.e(t);
                                } finally {
                                    data.reuse();
                                }
                            }
                        }
                        msgCursor.dispose();
                        msgCursor = null;
                    }
                }
                database.commitTransaction();
                inTx = false;
            } catch (Throwable t) {
                FileLog.e(t);
                if (inTx) {
                    try {
                        database.executeFast("ROLLBACK").stepThis().dispose();
                    } catch (Throwable ignored) {}
                    try {
                        database.commitTransaction();
                    } catch (Throwable ignored) {}
                }
            } finally {
                if (idxCursor != null) idxCursor.dispose();
                if (msgCursor != null) msgCursor.dispose();
                if (insertMsg != null) insertMsg.dispose();
            }
        }
    }

    public void restoreDeletedMessagesToStorage(int account, SQLiteDatabase telegramDb) {
        restoreDialogDeletedMessagesToStorage(account, telegramDb, 0);
    }

    public void restoreDialogDeletedMessagesToStorage(int account, SQLiteDatabase telegramDb, long onlyDialogId) {
        if (telegramDb == null) return;
        synchronized (lock) {
            if (database == null) return;
            SQLiteCursor cursor = null;
            SQLiteCursor msgCursor = null;
            SQLitePreparedStatement insertState = null;
            SQLitePreparedStatement insertTopicState = null;
            boolean inTx = false;
            try {
                // 1. Ensure in-memory deleted index contains all entries for this scope
                String idxSql = onlyDialogId != 0
                        ? (onlyDialogId < 0
                            ? String.format(Locale.US, "SELECT mid, uid FROM veyra_deleted_index WHERE uid = %d OR uid = %d", onlyDialogId, -onlyDialogId)
                            : String.format(Locale.US, "SELECT mid, uid FROM veyra_deleted_index WHERE uid = %d", onlyDialogId))
                        : "SELECT mid, uid FROM veyra_deleted_index";
                cursor = database.queryFinalized(idxSql);
                while (cursor.next()) {
                    int mid = cursor.intValue(0);
                    long uid = cursor.longValue(1);
                    if (VeyraProtection.isProtectedDialog(account, uid)) continue;
                    VeyraAntiDelete.addDeletedMessage(account, uid, mid);
                }
                cursor.dispose();
                cursor = null;

                // 2. Restore kept deleted messages into messages_v2 (and messages_topics for forums) if missing
                String msgSql = onlyDialogId != 0
                        ? (onlyDialogId < 0
                            ? String.format(Locale.US, "SELECT mid, uid, date, data FROM veyra_deleted_messages WHERE data IS NOT NULL AND (uid = %d OR uid = %d)", onlyDialogId, -onlyDialogId)
                            : String.format(Locale.US, "SELECT mid, uid, date, data FROM veyra_deleted_messages WHERE data IS NOT NULL AND uid = %d", onlyDialogId))
                        : "SELECT mid, uid, date, data FROM veyra_deleted_messages WHERE data IS NOT NULL";
                msgCursor = database.queryFinalized(msgSql);
                if (!msgCursor.next()) {
                    return;
                }
                telegramDb.beginTransaction();
                inTx = true;
                insertState = telegramDb.executeFast(
                        "INSERT OR IGNORE INTO messages_v2 (mid, uid, read_state, send_state, date, data, out, ttl, media, replydata, imp, mention, forwards, replies_data, thread_reply_id, is_channel, reply_to_message_id, custom_params, group_id, reply_to_story_id) "
                                + "VALUES (?, ?, 0, 0, ?, ?, ?, 0, ?, NULL, 0, 0, 0, NULL, ?, ?, 0, NULL, ?, ?)");
                try {
                    insertTopicState = telegramDb.executeFast(
                            "INSERT OR IGNORE INTO messages_topics (mid, uid, topic_id, read_state, send_state, date, data, out, ttl, media, replydata, imp, mention, forwards, replies_data, thread_reply_id, is_channel, reply_to_message_id, custom_params, reply_to_story_id) "
                                    + "VALUES (?, ?, ?, 0, 0, ?, ?, ?, 0, ?, NULL, 0, 0, 0, NULL, ?, ?, 0, NULL, ?)");
                } catch (Throwable ignored) {
                    insertTopicState = null;
                }
                do {
                    int mid = msgCursor.intValue(0);
                    long uid = msgCursor.longValue(1);
                    int date = msgCursor.intValue(2);
                    NativeByteBuffer data = msgCursor.byteBufferValue(3);
                    if (data != null) {
                        try {
                            restoreRowToTelegramDb(account, onlyDialogId, mid, uid, date, data, insertState, insertTopicState);
                        } catch (Throwable t) {
                            FileLog.e(t);
                        } finally {
                            data.reuse();
                        }
                    }
                } while (msgCursor.next());
                telegramDb.commitTransaction();
                inTx = false;
            } catch (Throwable t) {
                FileLog.e(t);
                if (inTx) {
                    try {
                        telegramDb.executeFast("ROLLBACK").stepThis().dispose();
                    } catch (Throwable ignored) {}
                    try {
                        telegramDb.commitTransaction();
                    } catch (Throwable ignored) {}
                }
            } finally {
                if (cursor != null) cursor.dispose();
                if (msgCursor != null) msgCursor.dispose();
                if (insertState != null) insertState.dispose();
                if (insertTopicState != null) insertTopicState.dispose();
            }
        }
    }

    /**
     * Self-heals a single kept deleted message back into Telegram's messages_v2 (and messages_topics)
     * when opening it from Deleted & Edited Messages or Observation. Returns true if the message now exists in messages_v2.
     */
    public boolean restoreSingleDeletedMessageToStorage(int account, SQLiteDatabase telegramDb, long dialogId, int mid) {
        if (telegramDb == null || mid <= 0 || VeyraProtection.isProtectedDialog(account, dialogId)) return false;
        SQLiteCursor check = null;
        try {
            String checkSql = dialogId < 0
                    ? String.format(Locale.US, "SELECT 1 FROM messages_v2 WHERE mid = %d AND (uid = %d OR uid = %d) LIMIT 1", mid, dialogId, -dialogId)
                    : String.format(Locale.US, "SELECT 1 FROM messages_v2 WHERE mid = %d AND uid = %d LIMIT 1", mid, dialogId);
            check = telegramDb.queryFinalized(checkSql);
            if (check.next()) {
                return true;
            }
        } catch (Throwable ignored) {
        } finally {
            if (check != null) check.dispose();
        }
        synchronized (lock) {
            if (database == null) return false;
            SQLiteCursor c = null;
            SQLitePreparedStatement insertState = null;
            SQLitePreparedStatement insertTopicState = null;
            try {
                String querySql = dialogId < 0
                        ? String.format(Locale.US, "SELECT uid, date, data FROM veyra_deleted_messages WHERE mid = %d AND (uid = %d OR uid = %d) AND data IS NOT NULL LIMIT 1", mid, dialogId, -dialogId)
                        : String.format(Locale.US, "SELECT uid, date, data FROM veyra_deleted_messages WHERE mid = %d AND uid = %d AND data IS NOT NULL LIMIT 1", mid, dialogId);
                c = database.queryFinalized(querySql);
                if (!c.next()) {
                    return false;
                }
                long uid = c.longValue(0);
                int date = c.intValue(1);
                NativeByteBuffer data = c.byteBufferValue(2);
                if (data == null) {
                    return false;
                }
                try {
                    insertState = telegramDb.executeFast(
                            "INSERT OR IGNORE INTO messages_v2 (mid, uid, read_state, send_state, date, data, out, ttl, media, replydata, imp, mention, forwards, replies_data, thread_reply_id, is_channel, reply_to_message_id, custom_params, group_id, reply_to_story_id) "
                                    + "VALUES (?, ?, 0, 0, ?, ?, ?, 0, ?, NULL, 0, 0, 0, NULL, ?, ?, 0, NULL, ?, ?)");
                    try {
                        insertTopicState = telegramDb.executeFast(
                                "INSERT OR IGNORE INTO messages_topics (mid, uid, topic_id, read_state, send_state, date, data, out, ttl, media, replydata, imp, mention, forwards, replies_data, thread_reply_id, is_channel, reply_to_message_id, custom_params, reply_to_story_id) "
                                        + "VALUES (?, ?, ?, 0, 0, ?, ?, ?, 0, ?, NULL, 0, 0, 0, NULL, ?, ?, 0, NULL, ?)");
                    } catch (Throwable ignored) {}
                    return restoreRowToTelegramDb(account, dialogId, mid, dialogId != 0 ? dialogId : uid, date, data, insertState, insertTopicState);
                } finally {
                    data.reuse();
                }
            } catch (Throwable t) {
                FileLog.e(t);
                return false;
            } finally {
                if (c != null) c.dispose();
                if (insertState != null) insertState.dispose();
                if (insertTopicState != null) insertTopicState.dispose();
            }
        }
    }

    private boolean restoreRowToTelegramDb(int account, long expectedDialogId, int mid, long uid, int date, NativeByteBuffer data,
                                           SQLitePreparedStatement insertState, SQLitePreparedStatement insertTopicState) throws Exception {
        long targetUid = uid;
        int outFlag = 0;
        long channelId = 0;
        int threadReplyId = 0;
        int mediaCol = 0;
        boolean hasGroup = false;
        long groupId = 0;
        int replyStoryId = 0;
        long topicId = 0;
        try {
            TLRPC.Message parsed = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
            if (parsed != null) {
                long parsedDid = MessageObject.getDialogId(parsed);
                if (parsedDid != 0) {
                    if (expectedDialogId != 0 && parsedDid != expectedDialogId) {
                        return false;
                    }
                    targetUid = parsedDid;
                }
                if (VeyraProtection.isProtectedDialog(account, targetUid)
                        || VeyraProtection.isProtectedUser(account, MessageObject.getFromChatId(parsed))) {
                    return false;
                }
                if (date == 0 && parsed.date > 0) {
                    date = parsed.date;
                }
                outFlag = (MessageObject.isOut(parsed) || parsed.from_scheduled) ? 1 : 0;
                channelId = MessageObject.getChannelId(parsed);
                if ((parsed.flags & TLRPC.MESSAGE_FLAG_HAS_VIEWS) != 0) {
                    mediaCol = parsed.views;
                }
                if (parsed.reply_to != null) {
                    threadReplyId = parsed.reply_to.reply_to_top_id != 0 ? parsed.reply_to.reply_to_top_id : parsed.reply_to.reply_to_msg_id;
                    replyStoryId = parsed.reply_to.story_id;
                }
                if ((parsed.flags & 131072) != 0) {
                    hasGroup = true;
                    groupId = parsed.grouped_id;
                }
                if (parsed.reply_to != null && parsed.reply_to.forum_topic) {
                    topicId = parsed.reply_to.reply_to_top_id != 0 ? parsed.reply_to.reply_to_top_id : parsed.reply_to.reply_to_msg_id;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            data.position(0);
        }
        if (VeyraProtection.isProtectedDialog(account, targetUid)) {
            return false;
        }
        insertState.requery();
        insertState.bindInteger(1, mid);
        insertState.bindLong(2, targetUid);
        insertState.bindInteger(3, date);
        insertState.bindByteBuffer(4, data);
        insertState.bindInteger(5, outFlag);
        insertState.bindInteger(6, mediaCol);
        insertState.bindInteger(7, threadReplyId);
        insertState.bindLong(8, channelId);
        if (hasGroup) {
            insertState.bindLong(9, groupId);
        } else {
            insertState.bindNull(9);
        }
        insertState.bindInteger(10, replyStoryId);
        insertState.step();
        if (topicId > 0 && insertTopicState != null) {
            try {
                data.position(0);
                insertTopicState.requery();
                insertTopicState.bindInteger(1, mid);
                insertTopicState.bindLong(2, targetUid);
                insertTopicState.bindLong(3, topicId);
                insertTopicState.bindInteger(4, date);
                insertTopicState.bindByteBuffer(5, data);
                insertTopicState.bindInteger(6, outFlag);
                insertTopicState.bindInteger(7, mediaCol);
                insertTopicState.bindInteger(8, threadReplyId);
                insertTopicState.bindLong(9, channelId);
                insertTopicState.bindInteger(10, replyStoryId);
                insertTopicState.step();
            } catch (Throwable ignored) {}
        }
        VeyraAntiDelete.addDeletedMessage(account, targetUid, mid);
        return true;
    }

    /**
     * Merges kept deleted messages from veyra_deleted_messages into MessageObjects built for a server-loaded
     * history page (MessagesController.processLoadedMessages), without mutating messagesRes.messages (avoiding
     * races with putMessages and keeping server hole boundaries intact). Also ensures any merged messages exist
     * in Telegram's messages_v2 on the storage queue.
     */
    public void mergeDeletedMessagesIntoObjects(int account, long dialogId, long threadMessageId, int loadType, int maxId, boolean isEnd,
                                                ArrayList<TLRPC.Message> serverMessages, ArrayList<MessageObject> objects,
                                                LongSparseArray<TLGen_User> usersDict, LongSparseArray<TLGen_Chat> chatsDict) {
        if (objects == null || dialogId == 0 || VeyraProtection.isProtectedDialog(account, dialogId)) return;
        int minRange;
        int maxRange;
        if (serverMessages == null || serverMessages.isEmpty()) {
            if (loadType == 0) {
                minRange = 1;
                maxRange = maxId > 0 ? (maxId - 1) : Integer.MAX_VALUE;
            } else if (loadType == 1) {
                minRange = maxId > 0 ? (maxId + 1) : 1;
                maxRange = Integer.MAX_VALUE;
            } else if (loadType == 2 || loadType == 3 || loadType == 4) {
                minRange = 1;
                maxRange = Integer.MAX_VALUE;
            } else {
                return;
            }
            if (minRange > maxRange) return;
        } else {
            int hi = Integer.MIN_VALUE;
            int lo = Integer.MAX_VALUE;
            for (int i = 0; i < serverMessages.size(); i++) {
                int id = serverMessages.get(i).id;
                if (id > 0) {
                    if (id > hi) hi = id;
                    if (id < lo) lo = id;
                }
            }
            if (hi == Integer.MIN_VALUE) return;
            if (loadType == 0) { // LOAD_BACKWARD
                minRange = isEnd ? 1 : lo;
                maxRange = maxId > 0 ? (maxId - 1) : Integer.MAX_VALUE;
            } else if (loadType == 1) { // LOAD_FORWARD
                minRange = maxId > 0 ? (maxId + 1) : lo;
                maxRange = isEnd ? Integer.MAX_VALUE : hi;
            } else if (loadType == 3) { // LOAD_AROUND_MESSAGE
                minRange = isEnd ? 1 : (maxId > 0 ? Math.min(lo, maxId) : lo);
                maxRange = maxId > 0 ? Math.max(hi, maxId) : Integer.MAX_VALUE;
            } else { // LOAD_FROM_UNREAD / LOAD_AROUND_DATE
                minRange = isEnd ? 1 : lo;
                maxRange = (maxId == 0 && loadType != 4) ? Integer.MAX_VALUE : hi;
            }
            if (minRange > maxRange) return;
        }

        java.util.HashSet<Integer> existing = new java.util.HashSet<>(Math.max(16, objects.size() * 2));
        for (int i = 0; i < objects.size(); i++) {
            existing.add(objects.get(i).getId());
        }

        ArrayList<TLRPC.Message> added = null;
        synchronized (lock) {
            if (database == null) return;
            SQLiteCursor c = null;
            try {
                String sql = dialogId < 0
                        ? String.format(Locale.US,
                        "SELECT mid, data FROM veyra_deleted_messages WHERE (uid = %d OR uid = %d) AND mid >= %d AND mid <= %d AND data IS NOT NULL ORDER BY mid DESC LIMIT 200",
                        dialogId, -dialogId, minRange, maxRange)
                        : String.format(Locale.US,
                        "SELECT mid, data FROM veyra_deleted_messages WHERE uid = %d AND mid >= %d AND mid <= %d AND data IS NOT NULL ORDER BY mid DESC LIMIT 200",
                        dialogId, minRange, maxRange);
                c = database.queryFinalized(sql);
                while (c.next()) {
                    int mid = c.intValue(0);
                    if (mid <= 0 || existing.contains(mid)) continue;
                    NativeByteBuffer data = c.byteBufferValue(1);
                    if (data == null) continue;
                    try {
                        TLRPC.Message parsed = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                        if (parsed == null) continue;
                        long parsedDid = MessageObject.getDialogId(parsed);
                        if (parsedDid != 0 && parsedDid != dialogId) continue;
                        if (VeyraProtection.isProtectedUser(account, MessageObject.getFromChatId(parsed))) continue;
                        if (threadMessageId != 0) {
                            long msgTopic = parsed.reply_to != null && parsed.reply_to.forum_topic
                                    ? (parsed.reply_to.reply_to_top_id != 0 ? parsed.reply_to.reply_to_top_id : parsed.reply_to.reply_to_msg_id)
                                    : (parsed.reply_to != null ? parsed.reply_to.reply_to_top_id : 0);
                            if (msgTopic != threadMessageId && parsed.id != threadMessageId) {
                                continue;
                            }
                        }
                        parsed.dialog_id = dialogId;
                        parsed.isDeleted = true;
                        if (added == null) added = new ArrayList<>();
                        added.add(parsed);
                        existing.add(mid);
                        VeyraAntiDelete.addDeletedMessage(account, dialogId, mid);
                    } catch (Throwable ignored) {
                    } finally {
                        data.reuse();
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (c != null) c.dispose();
            }
        }
        if (added != null && !added.isEmpty()) {
            for (int i = 0; i < added.size(); i++) {
                MessageObject obj = new MessageObject(account, added.get(i), usersDict, chatsDict, true, false, false);
                objects.add(obj);
            }
            Collections.sort(objects, (a, b) -> {
                int idA = a.getId();
                int idB = b.getId();
                if (idA < 0 && idB >= 0) return -1;
                if (idB < 0 && idA >= 0) return 1;
                if (idA < 0 && idB < 0) return Integer.compare(idA, idB);
                return Integer.compare(idB, idA);
            });
            MessagesStorage storage = MessagesStorage.getInstance(account);
            if (storage != null) {
                storage.getStorageQueue().postRunnable(() -> {
                    SQLiteDatabase db = storage.getDatabase();
                    if (db != null) {
                        restoreDialogDeletedMessagesToStorage(account, db, dialogId);
                    }
                });
            }
        }
    }

    /** Loads all serialized deleted message payloads for one dialog (mid -> raw TL bytes). */
    public java.util.HashMap<Integer, byte[]> loadDeletedMessageBlobs(long dialogId) {
        java.util.HashMap<Integer, byte[]> out = new java.util.HashMap<>();
        if (dialogId == 0 || VeyraProtection.isProtectedDialog(currentAccount, dialogId)) return out;
        synchronized (lock) {
            if (database == null) return out;
            SQLiteCursor c = null;
            try {
                String sql = dialogId < 0
                        ? String.format(Locale.US, "SELECT mid, uid, data FROM veyra_deleted_messages WHERE (uid = %d OR uid = %d) AND data IS NOT NULL", dialogId, -dialogId)
                        : String.format(Locale.US, "SELECT mid, uid, data FROM veyra_deleted_messages WHERE uid = %d AND data IS NOT NULL", dialogId);
                c = database.queryFinalized(sql);
                while (c.next()) {
                    int mid = c.intValue(0);
                    long rowUid = c.longValue(1);
                    NativeByteBuffer data = c.byteBufferValue(2);
                    if (data != null) {
                        try {
                            if (data.limit() > 0) {
                                byte[] bytes = new byte[data.limit()];
                                data.readBytes(bytes, false);
                                if (rowUid == dialogId || !out.containsKey(mid)) {
                                    out.put(mid, bytes);
                                }
                            }
                        } finally {
                            data.reuse();
                        }
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (c != null) c.dispose();
            }
        }
        return out;
    }

    /** Loads the serialized deleted message payload for a single message (or null if not kept). */
    public byte[] loadDeletedMessageBlob(long dialogId, int mid) {
        if (dialogId == 0 || mid <= 0 || VeyraProtection.isProtectedDialog(currentAccount, dialogId)) return null;
        synchronized (lock) {
            if (database == null) return null;
            SQLiteCursor c = null;
            byte[] fallback = null;
            try {
                String sql = dialogId < 0
                        ? String.format(Locale.US, "SELECT uid, data FROM veyra_deleted_messages WHERE (uid = %d OR uid = %d) AND mid = %d AND data IS NOT NULL", dialogId, -dialogId, mid)
                        : String.format(Locale.US, "SELECT uid, data FROM veyra_deleted_messages WHERE uid = %d AND mid = %d AND data IS NOT NULL", dialogId, mid);
                c = database.queryFinalized(sql);
                while (c.next()) {
                    long rowUid = c.longValue(0);
                    NativeByteBuffer data = c.byteBufferValue(1);
                    if (data != null) {
                        try {
                            if (data.limit() > 0) {
                                byte[] bytes = new byte[data.limit()];
                                data.readBytes(bytes, false);
                                if (rowUid == dialogId) {
                                    return bytes;
                                }
                                if (fallback == null) {
                                    fallback = bytes;
                                }
                            }
                        } finally {
                            data.reuse();
                        }
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (c != null) c.dispose();
            }
            return fallback;
        }
    }

    private static boolean isAppOwnedMediaFile(File file) {
        if (file == null) return false;
        String path;
        try {
            path = file.getCanonicalPath();
        } catch (Throwable t) {
            path = file.getAbsolutePath();
        }
        try {
            File filesDir = ApplicationLoader.getFilesDirFixed();
            if (filesDir != null && path.startsWith(filesDir.getCanonicalPath())) {
                return true;
            }
            if (ApplicationLoader.applicationContext != null) {
                File cacheDir = ApplicationLoader.applicationContext.getCacheDir();
                if (cacheDir != null && path.startsWith(cacheDir.getCanonicalPath())) {
                    return true;
                }
                File extCache = ApplicationLoader.applicationContext.getExternalCacheDir();
                if (extCache != null && path.startsWith(extCache.getCanonicalPath())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void collectMediaFilesFromMessage(TLRPC.Message message, long currentUser, ArrayList<File> filesToDelete) {
        if (message == null || filesToDelete == null) return;
        FileLoader loader = FileLoader.getInstance(currentAccount);
        if (message.media != null) {
            if (message.media.document != null) {
                File f = loader.getPathToAttach(message.media.document);
                if (f != null && f.exists()) filesToDelete.add(f);
                File fc = loader.getPathToAttach(message.media.document, true);
                if (fc != null && fc.exists()) filesToDelete.add(fc);
            }
            if (message.media.photo != null && message.media.photo.sizes != null) {
                for (TLRPC.PhotoSize size : message.media.photo.sizes) {
                    File f = loader.getPathToAttach(size);
                    if (f != null && f.exists()) filesToDelete.add(f);
                    File fc = loader.getPathToAttach(size, true);
                    if (fc != null && fc.exists()) filesToDelete.add(fc);
                }
            }
            if (message.media.webpage != null) {
                if (message.media.webpage.document != null) {
                    File f = loader.getPathToAttach(message.media.webpage.document);
                    if (f != null && f.exists()) filesToDelete.add(f);
                    File fc = loader.getPathToAttach(message.media.webpage.document, true);
                    if (fc != null && fc.exists()) filesToDelete.add(fc);
                }
                if (message.media.webpage.photo != null && message.media.webpage.photo.sizes != null) {
                    for (TLRPC.PhotoSize size : message.media.webpage.photo.sizes) {
                        File f = loader.getPathToAttach(size);
                        if (f != null && f.exists()) filesToDelete.add(f);
                        File fc = loader.getPathToAttach(size, true);
                        if (fc != null && fc.exists()) filesToDelete.add(fc);
                    }
                }
            }
        }
        if (!TextUtils.isEmpty(message.attachPath)) {
            File f = new File(message.attachPath);
            if (f.exists() && isAppOwnedMediaFile(f)) {
                filesToDelete.add(f);
            }
        }
    }

    private void collectMediaFilesFromDbQuery(SQLiteDatabase sourceDb, String sql, ArrayList<File> filesToDelete) {
        if (sourceDb == null || sql == null) return;
        long currentUser = UserConfig.getInstance(currentAccount).getClientUserId();
        SQLiteCursor cursor = null;
        try {
            cursor = sourceDb.queryFinalized(sql);
            while (cursor.next()) {
                NativeByteBuffer data = cursor.byteBufferValue(0);
                if (data != null) {
                    try {
                        TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                        if (message != null) {
                            message.readAttachPath(data, currentUser);
                            collectMediaFilesFromMessage(message, currentUser, filesToDelete);
                        }
                    } catch (Throwable ignored) {}
                    data.reuse();
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        } finally {
            if (cursor != null) cursor.dispose();
        }
    }

    private static void deleteCollectedFiles(ArrayList<File> filesToDelete) {
        if (filesToDelete == null || filesToDelete.isEmpty()) return;
        for (File f : filesToDelete) {
            try {
                if (f != null && f.exists()) {
                    f.delete();
                }
            } catch (Throwable ignored) {}
        }
    }

    public void deleteForDialog(long uid) {
        ArrayList<File> filesToDelete = new ArrayList<>();
        synchronized (lock) {
            ensureDbIfExistsLocked();
            if (database != null) {
                try {
                    collectMediaFilesFromDbQuery(database, String.format(Locale.US, "SELECT data FROM veyra_deleted_messages WHERE data IS NOT NULL AND (uid = %d OR uid = %d)", uid, -uid), filesToDelete);
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_index WHERE uid = %d OR uid = %d", uid, -uid)).stepThis().dispose();
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_times WHERE uid = %d OR uid = %d", uid, -uid)).stepThis().dispose();
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_messages WHERE uid = %d OR uid = %d", uid, -uid)).stepThis().dispose();
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_chats WHERE uid = %d OR uid = %d", uid, -uid)).stepThis().dispose();
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        }
        deleteCollectedFiles(filesToDelete);
        VeyraAntiDelete.removeChatDeleted(currentAccount, uid);
    }

    public void deleteMessage(long uid, int mid) {
        ArrayList<Integer> single = new ArrayList<>(1);
        single.add(mid);
        deleteMessages(uid, single);
    }

    public void deleteMessages(long uid, List<Integer> mids) {
        if (mids == null || mids.isEmpty()) return;
        ArrayList<File> filesToDelete = new ArrayList<>();
        synchronized (lock) {
            ensureDbIfExistsLocked();
            if (database != null) {
                try {
                    String ids = TextUtils.join(",", mids);
                    collectMediaFilesFromDbQuery(database, String.format(Locale.US, "SELECT data FROM veyra_deleted_messages WHERE data IS NOT NULL AND mid IN(%s) AND (uid = %d OR uid = %d)", ids, uid, -uid), filesToDelete);
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_index WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, uid, -uid)).stepThis().dispose();
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_times WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, uid, -uid)).stepThis().dispose();
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_messages WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, uid, -uid)).stepThis().dispose();
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        }
        deleteCollectedFiles(filesToDelete);
        for (int i = 0; i < mids.size(); i++) {
            VeyraAntiDelete.removeDeletedMessage(currentAccount, uid, mids.get(i));
        }
    }

    public void deleteMessagesUpTo(long uid, int maxMid) {
        if (maxMid <= 0) return;
        ArrayList<Integer> removedMids = new ArrayList<>();
        ArrayList<File> filesToDelete = new ArrayList<>();
        synchronized (lock) {
            ensureDbIfExistsLocked();
            if (database != null) {
                SQLiteCursor cursor = null;
                try {
                    cursor = database.queryFinalized(String.format(Locale.US, "SELECT mid FROM veyra_deleted_index WHERE mid > 0 AND mid <= %d AND (uid = %d OR uid = %d)", maxMid, uid, -uid));
                    while (cursor.next()) {
                        removedMids.add(cursor.intValue(0));
                    }
                    cursor.dispose();
                    cursor = null;
                    collectMediaFilesFromDbQuery(database, String.format(Locale.US, "SELECT data FROM veyra_deleted_messages WHERE data IS NOT NULL AND mid > 0 AND mid <= %d AND (uid = %d OR uid = %d)", maxMid, uid, -uid), filesToDelete);
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_index WHERE mid > 0 AND mid <= %d AND (uid = %d OR uid = %d)", maxMid, uid, -uid)).stepThis().dispose();
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_times WHERE mid > 0 AND mid <= %d AND (uid = %d OR uid = %d)", maxMid, uid, -uid)).stepThis().dispose();
                    database.executeFast(String.format(Locale.US, "DELETE FROM veyra_deleted_messages WHERE mid > 0 AND mid <= %d AND (uid = %d OR uid = %d)", maxMid, uid, -uid)).stepThis().dispose();
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    if (cursor != null) cursor.dispose();
                }
            }
        }
        deleteCollectedFiles(filesToDelete);
        for (int i = 0; i < removedMids.size(); i++) {
            VeyraAntiDelete.removeDeletedMessage(currentAccount, uid, removedMids.get(i));
        }
    }

    public boolean hasEntries() {
        synchronized (lock) {
            ensureDbIfExistsLocked();
            if (database == null) return false;
            String[] checks = new String[]{
                "SELECT 1 FROM veyra_deleted_index LIMIT 1",
                "SELECT 1 FROM veyra_deleted_messages LIMIT 1",
                "SELECT 1 FROM veyra_deleted_chats LIMIT 1"
            };
            for (String sql : checks) {
                SQLiteCursor cursor = null;
                try {
                    cursor = database.queryFinalized(sql);
                    if (cursor.next()) {
                        return true;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (cursor != null) cursor.dispose();
                }
            }
            return false;
        }
    }

    public androidx.collection.LongSparseArray<ArrayList<Integer>> getAllDeletedMessages() {
        androidx.collection.LongSparseArray<ArrayList<Integer>> result = new androidx.collection.LongSparseArray<>();
        synchronized (lock) {
            if (database == null) {
                File dbFile = getDbFile(currentAccount);
                if (!dbFile.exists()) {
                    return result;
                }
                try {
                    init(null);
                } catch (Throwable ignored) {}
            }
            if (database == null) return result;
            SQLiteCursor cursor = null;
            try {
                cursor = database.queryFinalized("SELECT uid, mid FROM veyra_deleted_index");
                while (cursor.next()) {
                    long uid = cursor.longValue(0);
                    int mid = cursor.intValue(1);
                    ArrayList<Integer> list = result.get(uid);
                    if (list == null) {
                        list = new ArrayList<>();
                        result.put(uid, list);
                    }
                    list.add(mid);
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (cursor != null) cursor.dispose();
            }
        }
        return result;
    }

    public SQLiteDatabase getDatabase() {
        return database;
    }

    // Gives every kept message without a deletion time the current time (rows from before the times
    // table existed, or imported from a backup). Must run under the lock.
    private void fillMissingDeletionTimesLocked() {
        if (database == null) return;
        try {
            database.executeFast(String.format(Locale.US,
                    "INSERT OR IGNORE INTO veyra_deleted_times (mid, uid, deleted_at) SELECT mid, uid, %d FROM veyra_deleted_index",
                    (int) (System.currentTimeMillis() / 1000L))).stepThis().dispose();
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    // Kept messages deleted before cutoff (unix seconds), by dialog. For "Keep Deleted Messages For".
    public LongSparseArray<ArrayList<Integer>> getDeletedBefore(int cutoff) {
        LongSparseArray<ArrayList<Integer>> result = new LongSparseArray<>();
        synchronized (lock) {
            ensureDbIfExistsLocked();
            if (database == null) return result;
            fillMissingDeletionTimesLocked();
            SQLiteCursor cursor = null;
            try {
                cursor = database.queryFinalized(String.format(Locale.US,
                        "SELECT i.uid, i.mid FROM veyra_deleted_index i JOIN veyra_deleted_times t ON t.mid = i.mid AND t.uid = i.uid WHERE t.deleted_at < %d", cutoff));
                while (cursor.next()) {
                    long uid = cursor.longValue(0);
                    ArrayList<Integer> list = result.get(uid);
                    if (list == null) {
                        list = new ArrayList<>();
                        result.put(uid, list);
                    }
                    list.add(cursor.intValue(1));
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (cursor != null) cursor.dispose();
            }
        }
        return result;
    }

    // A kept message for the All Deleted Messages screen. data is the stored message, or null when only
    // Telegram's own storage has it (the caller reads it from messages_v2).
    public static final class KeptMessage {
        public final long dialogId;
        public final int mid;
        public final int deletedAt;
        public final int date;
        public byte[] data;

        KeptMessage(long dialogId, int mid, int deletedAt, int date, byte[] data) {
            this.dialogId = dialogId;
            this.mid = mid;
            this.deletedAt = deletedAt;
            this.date = date;
            this.data = data;
        }
    }

    // Every kept message, newest deletion first.
    public ArrayList<KeptMessage> loadKeptMessages() {
        ArrayList<KeptMessage> result = new ArrayList<>();
        synchronized (lock) {
            ensureDbIfExistsLocked();
            if (database == null) return result;
            fillMissingDeletionTimesLocked();
            SQLiteCursor cursor = null;
            try {
                cursor = database.queryFinalized("SELECT i.uid, i.mid, IFNULL(t.deleted_at, 0), IFNULL(m.date, 0), m.data FROM veyra_deleted_index i "
                        + "LEFT JOIN veyra_deleted_times t ON t.mid = i.mid AND t.uid = i.uid "
                        + "LEFT JOIN veyra_deleted_messages m ON m.mid = i.mid AND m.uid = i.uid "
                        + "ORDER BY 3 DESC, i.mid DESC");
                while (cursor.next()) {
                    byte[] data = null;
                    if (!cursor.isNull(4)) {
                        NativeByteBuffer buffer = cursor.byteBufferValue(4);
                        if (buffer != null) {
                            data = new byte[buffer.limit()];
                            buffer.readBytes(data, false);
                            buffer.reuse();
                        }
                    }
                    result.add(new KeptMessage(cursor.longValue(0), cursor.intValue(1), cursor.intValue(2), cursor.intValue(3), data));
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (cursor != null) cursor.dispose();
            }
        }
        return result;
    }

    // Runs task with the open database under the lock, creating the file if needed (action log).
    public <T> T runLocked(java.util.function.Function<SQLiteDatabase, T> task) {
        synchronized (lock) {
            if (database == null) {
                try {
                    init(null);
                } catch (Throwable ignored) {}
            }
            if (database == null) {
                return null;
            }
            return task.apply(database);
        }
    }

    public ArrayList<Integer> getDeletedMessagesForDialog(long uid) {
        ArrayList<Integer> result = new ArrayList<>();
        synchronized (lock) {
            if (database == null) {
                File dbFile = getDbFile(currentAccount);
                if (!dbFile.exists()) {
                    return result;
                }
                try {
                    init(null);
                } catch (Throwable ignored) {}
            }
            if (database == null) return result;
            SQLiteCursor cursor = null;
            try {
                cursor = database.queryFinalized(String.format(Locale.US, "SELECT mid FROM veyra_deleted_index WHERE uid = %d OR uid = %d", uid, -uid));
                while (cursor.next()) {
                    result.add(cursor.intValue(0));
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (cursor != null) cursor.dispose();
            }
        }
        return result;
    }

    public static void purgeAntiDeletedMessages(final int account, final long specificDialogId, final Runnable onComplete) {
        purgeAntiDeletedMessages(account, specificDialogId, true, onComplete);
    }

    // alsoHistory = false keeps the edit and reaction history (Storage screen clears those separately).
    public static void purgeAntiDeletedMessages(final int account, final long specificDialogId, final boolean alsoHistory, final Runnable onComplete) {
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            SQLiteDatabase db = storage.getDatabase();
            if (db == null) {
                if (onComplete != null) AndroidUtilities.runOnUIThread(onComplete);
                return;
            }

            VeyraDatabase vDb = VeyraDatabase.getInstance(account);
            LongSparseArray<ArrayList<Integer>> deletedByDialog = new LongSparseArray<>();
            if (specificDialogId != 0) {
                ArrayList<Integer> mids = vDb.getDeletedMessagesForDialog(specificDialogId);
                if (!mids.isEmpty()) {
                    deletedByDialog.put(specificDialogId, mids);
                }
            } else {
                deletedByDialog = vDb.getAllDeletedMessages();
            }

            ArrayList<File> filesToDelete = new ArrayList<>();
            long currentUser = UserConfig.getInstance(account).getClientUserId();
            ArrayList<Long> clearedPeerChats = new ArrayList<>();
            SQLiteDatabase vSqliteDb = vDb.getDatabase();
            if (vSqliteDb != null) {
                SQLiteCursor chatCursor = null;
                try {
                    if (specificDialogId != 0) {
                        chatCursor = vSqliteDb.queryFinalized(String.format(Locale.US, "SELECT uid FROM veyra_deleted_chats WHERE uid = %d OR uid = %d", specificDialogId, -specificDialogId));
                    } else {
                        chatCursor = vSqliteDb.queryFinalized("SELECT uid FROM veyra_deleted_chats");
                    }
                    while (chatCursor.next()) {
                        clearedPeerChats.add(chatCursor.longValue(0));
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (chatCursor != null) chatCursor.dispose();
                }
            }

            if (deletedByDialog != null && deletedByDialog.size() > 0) {
                for (int a = 0; a < deletedByDialog.size(); a++) {
                    long did = deletedByDialog.keyAt(a);
                    ArrayList<Integer> mids = deletedByDialog.valueAt(a);
                    if (mids == null || mids.isEmpty()) continue;

                    String ids = TextUtils.join(",", mids);
                    vDb.collectMediaFilesFromDbQuery(db, String.format(Locale.US, "SELECT data FROM messages_v2 WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did), filesToDelete);
                    if (vSqliteDb != null) {
                        vDb.collectMediaFilesFromDbQuery(vSqliteDb, String.format(Locale.US, "SELECT data FROM veyra_deleted_messages WHERE data IS NOT NULL AND mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did), filesToDelete);
                    }

                    try {
                        db.executeFast(String.format(Locale.US, "DELETE FROM messages_v2 WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did)).stepThis().dispose();
                    } catch (Throwable t) {
                        FileLog.e(t);
                    }
                    String[] extraTables = new String[]{
                        "messages_topics", "media_v4", "media_topics",
                        "chat_pinned_v2", "polls_v2", "widget_state",
                        "widget_heights", "bot_keyboard", "bot_keyboard_topics"
                    };
                    for (String table : extraTables) {
                        try {
                            db.executeFast(String.format(Locale.US, "DELETE FROM %s WHERE mid IN(%s) AND (uid = %d OR uid = %d)", table, ids, did, -did)).stepThis().dispose();
                        } catch (Throwable t) {
                            FileLog.e(t);
                        }
                    }
                }
            }

            deleteCollectedFiles(filesToDelete);

            // Resolve channel IDs on storage queue before clearing Veyra state or posting to UI thread
            final LongSparseArray<Long> resolvedChannelIds = new LongSparseArray<>();
            if (deletedByDialog != null && deletedByDialog.size() > 0) {
                for (int a = 0; a < deletedByDialog.size(); a++) {
                    long did = deletedByDialog.keyAt(a);
                    if (did < 0) {
                        TLGen_Chat chat = VeyraScope.findChat(account, -did);
                        if (chat != null && org.telegram.messenger.ChatObject.isChannel(chat)) {
                            resolvedChannelIds.put(did, chat.id);
                        }
                    }
                }
            }

            if (specificDialogId != 0) {
                vDb.deleteForDialog(specificDialogId);
                if (alsoHistory) {
                    VeyraEditHistoryManager.clearDialog(account, specificDialogId);
                    VeyraReactions.clear(account, specificDialogId);
                }
            } else {
                VeyraAntiDelete.clearAll(account);
                if (alsoHistory) {
                    VeyraEditHistoryManager.clearAll(account);
                }
            }

            // When clearing the whole Veyra database from Settings, also clean any peer-deleted dialogs
            // whose messages were completely purged so no dead empty dialogs remain orphaned.
            final ArrayList<Long> removedEmptyDialogs = new ArrayList<>();
            if (specificDialogId == 0 && !clearedPeerChats.isEmpty()) {
                for (int i = 0; i < clearedPeerChats.size(); i++) {
                    long did = clearedPeerChats.get(i);
                    SQLiteCursor checkCursor = null;
                    boolean hasRemaining = false;
                    try {
                        checkCursor = db.queryFinalized(String.format(Locale.US, "SELECT 1 FROM messages_v2 WHERE uid = %d LIMIT 1", did));
                        hasRemaining = checkCursor.next();
                    } catch (Throwable ignored) {
                    } finally {
                        if (checkCursor != null) checkCursor.dispose();
                    }
                    if (!hasRemaining) {
                        try {
                            db.executeFast("DELETE FROM dialogs WHERE did = " + did).stepThis().dispose();
                            removedEmptyDialogs.add(did);
                        } catch (Throwable ignored) {}
                    }
                }
            }

            // Mark all purged messages as self-deleted AFTER clearAll so ChatActivity removes them immediately
            if (deletedByDialog != null && deletedByDialog.size() > 0) {
                for (int a = 0; a < deletedByDialog.size(); a++) {
                    long did = deletedByDialog.keyAt(a);
                    if (removedEmptyDialogs.contains(did)) {
                        continue;
                    }
                    ArrayList<Integer> mids = deletedByDialog.valueAt(a);
                    if (mids != null && !mids.isEmpty()) {
                        VeyraAntiDelete.addSelfDeletedMessages(account, did, mids);
                        if (did != 0) {
                            VeyraAntiDelete.addSelfDeletedMessages(account, -did, mids);
                        }
                        Long resolvedCid = resolvedChannelIds.get(did);
                        long channelId = resolvedCid != null ? resolvedCid : 0;
                        storage.updateDialogsWithDeletedMessages(did, channelId, mids, null);
                    }
                }
            }

            try {
                SQLiteDatabase vSqlite = vDb.getDatabase();
                if (vSqlite != null) {
                    try {
                        vSqlite.executeFast("PRAGMA wal_checkpoint(TRUNCATE);").stepThis().dispose();
                        vSqlite.executeFast("VACUUM;").stepThis().dispose();
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}

            final LongSparseArray<ArrayList<Integer>> finalDeletedByDialog = deletedByDialog;
            AndroidUtilities.runOnUIThread(() -> {
                if (!removedEmptyDialogs.isEmpty()) {
                    MessagesController mc = MessagesController.getInstance(account);
                    for (int i = 0; i < removedEmptyDialogs.size(); i++) {
                        long did = removedEmptyDialogs.get(i);
                        mc.removeDialogFromMemory(did);
                        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogDeleted, did, 0);
                    }
                }
                if (finalDeletedByDialog != null && finalDeletedByDialog.size() > 0) {
                    for (int a = 0; a < finalDeletedByDialog.size(); a++) {
                        long did = finalDeletedByDialog.keyAt(a);
                        if (removedEmptyDialogs.contains(did)) {
                            continue;
                        }
                        ArrayList<Integer> mids = finalDeletedByDialog.valueAt(a);
                        if (mids != null && !mids.isEmpty()) {
                            Long resolvedCid = resolvedChannelIds.get(did);
                            long channelId = resolvedCid != null ? resolvedCid : 0;
                            NotificationCenter.getInstance(account).postNotificationName(
                                NotificationCenter.messagesDeleted,
                                mids,
                                channelId,
                                false,
                                false,
                                false,
                                0
                            );
                        }
                    }
                }
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
                if (onComplete != null) onComplete.run();
            });
        });
    }

    // Removes some kept messages for good (retention, or deleted from the All Deleted Messages screen):
    // from Telegram's storage, from veyra.db and from open chats. A chat deleted for both sides that is
    // left without any message is removed from the chat list, as when everything is cleared.
    public static void purgeKeptMessages(final int account, final LongSparseArray<ArrayList<Integer>> subset, final Runnable onComplete) {
        if (subset == null || subset.size() == 0) {
            if (onComplete != null) AndroidUtilities.runOnUIThread(onComplete);
            return;
        }
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            SQLiteDatabase db = storage.getDatabase();
            if (db == null) {
                if (onComplete != null) AndroidUtilities.runOnUIThread(onComplete);
                return;
            }
            VeyraDatabase vDb = VeyraDatabase.getInstance(account);
            SQLiteDatabase vSqliteDb = vDb.getDatabase();
            ArrayList<File> filesToDelete = new ArrayList<>();
            final LongSparseArray<Long> resolvedChannelIds = new LongSparseArray<>();
            final ArrayList<Long> removedEmptyDialogs = new ArrayList<>();
            String[] extraTables = new String[]{
                "messages_topics", "media_v4", "media_topics",
                "chat_pinned_v2", "polls_v2", "widget_state",
                "widget_heights", "bot_keyboard", "bot_keyboard_topics"
            };
            for (int a = 0; a < subset.size(); a++) {
                long did = subset.keyAt(a);
                ArrayList<Integer> mids = subset.valueAt(a);
                if (mids == null || mids.isEmpty()) continue;
                for (int start = 0; start < mids.size(); start += 500) {
                    String ids = TextUtils.join(",", mids.subList(start, Math.min(mids.size(), start + 500)));
                    vDb.collectMediaFilesFromDbQuery(db, String.format(Locale.US, "SELECT data FROM messages_v2 WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did), filesToDelete);
                    if (vSqliteDb != null) {
                        vDb.collectMediaFilesFromDbQuery(vSqliteDb, String.format(Locale.US, "SELECT data FROM veyra_deleted_messages WHERE data IS NOT NULL AND mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did), filesToDelete);
                    }
                    try {
                        db.executeFast(String.format(Locale.US, "DELETE FROM messages_v2 WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did)).stepThis().dispose();
                    } catch (Throwable t) {
                        FileLog.e(t);
                    }
                    for (String table : extraTables) {
                        try {
                            db.executeFast(String.format(Locale.US, "DELETE FROM %s WHERE mid IN(%s) AND (uid = %d OR uid = %d)", table, ids, did, -did)).stepThis().dispose();
                        } catch (Throwable ignore) {
                        }
                    }
                }
                vDb.deleteMessages(did, mids);
                if (did < 0) {
                    TLGen_Chat chat = VeyraScope.findChat(account, -did);
                    if (chat != null && org.telegram.messenger.ChatObject.isChannel(chat)) {
                        resolvedChannelIds.put(did, chat.id);
                    }
                }
                if (vDb.isPeerDeletedChatInDb(did)) {
                    SQLiteCursor checkCursor = null;
                    boolean hasRemaining = false;
                    try {
                        checkCursor = db.queryFinalized(String.format(Locale.US, "SELECT 1 FROM messages_v2 WHERE uid = %d LIMIT 1", did));
                        hasRemaining = checkCursor.next();
                    } catch (Throwable ignored) {
                    } finally {
                        if (checkCursor != null) checkCursor.dispose();
                    }
                    if (!hasRemaining) {
                        try {
                            db.executeFast("DELETE FROM dialogs WHERE did = " + did).stepThis().dispose();
                            vDb.deleteDeletedChat(did);
                            removedEmptyDialogs.add(did);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            deleteCollectedFiles(filesToDelete);
            for (int a = 0; a < subset.size(); a++) {
                long did = subset.keyAt(a);
                ArrayList<Integer> mids = subset.valueAt(a);
                if (mids == null || mids.isEmpty() || removedEmptyDialogs.contains(did)) continue;
                VeyraAntiDelete.addSelfDeletedMessages(account, did, mids);
                if (did != 0) {
                    VeyraAntiDelete.addSelfDeletedMessages(account, -did, mids);
                }
                Long cid = resolvedChannelIds.get(did);
                storage.updateDialogsWithDeletedMessages(did, cid != null ? cid : 0, mids, null);
            }
            AndroidUtilities.runOnUIThread(() -> {
                MessagesController mc = MessagesController.getInstance(account);
                for (int i = 0; i < removedEmptyDialogs.size(); i++) {
                    long did = removedEmptyDialogs.get(i);
                    mc.removeDialogFromMemory(did);
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogDeleted, did, 0);
                }
                for (int a = 0; a < subset.size(); a++) {
                    long did = subset.keyAt(a);
                    ArrayList<Integer> mids = subset.valueAt(a);
                    if (mids == null || mids.isEmpty() || removedEmptyDialogs.contains(did)) continue;
                    Long cid = resolvedChannelIds.get(did);
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.messagesDeleted, mids, cid != null ? cid : 0L, false, false, false, 0);
                }
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
                if (onComplete != null) onComplete.run();
            });
        });
    }

    public void clearAll() {
        ArrayList<File> filesToDelete = new ArrayList<>();
        synchronized (lock) {
            if (database != null) {
                try {
                    collectMediaFilesFromDbQuery(database, "SELECT data FROM veyra_deleted_messages WHERE data IS NOT NULL", filesToDelete);
                    database.executeFast("DELETE FROM veyra_deleted_index").stepThis().dispose();
                    database.executeFast("DELETE FROM veyra_deleted_messages").stepThis().dispose();
                    database.executeFast("DELETE FROM veyra_deleted_chats").stepThis().dispose();
                    try {
                        database.executeFast("DELETE FROM veyra_deleted_times").stepThis().dispose();
                    } catch (Throwable ignore) {
                    }
                    try {
                        database.executeFast("DELETE FROM veyra_action_log").stepThis().dispose();
                        database.executeFast("DELETE FROM veyra_action_profile").stepThis().dispose();
                    } catch (Throwable ignore) {
                        // action log tables not created yet
                    }
                    try {
                        database.executeFast("DELETE FROM veyra_group_log").stepThis().dispose();
                    } catch (Throwable ignore) {
                        // group log table not created yet
                    }
                    database.executeFast("PRAGMA journal_size_limit = 0").stepThis().dispose();
                    database.executeFast("VACUUM").stepThis().dispose();
                    database.executeFast("PRAGMA wal_checkpoint(TRUNCATE)").stepThis().dispose();
                    database.executeFast("PRAGMA journal_size_limit = 10485760").stepThis().dispose();
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            } else {
                try {
                    File dbFile = peekDbFile(currentAccount);
                    if (dbFile.exists()) dbFile.delete();
                    new File(dbFile.getPath() + "-wal").delete();
                    new File(dbFile.getPath() + "-shm").delete();
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        }
        deleteCollectedFiles(filesToDelete);
        VeyraActionLog.resetCache(currentAccount);
    }

    public static final class StorageStats {
        public final int account;
        public final long antiDeleteDbBytes;
        public final long editHistoryDbBytes;
        public final long mediaBytes;
        public final long totalBytes;
        public final Set<String> mediaPaths;

        public StorageStats(int account, long antiDeleteDbBytes, long editHistoryDbBytes, long mediaBytes, Set<String> mediaPaths) {
            this.account = account;
            this.antiDeleteDbBytes = antiDeleteDbBytes;
            this.editHistoryDbBytes = editHistoryDbBytes;
            this.mediaBytes = mediaBytes;
            this.totalBytes = antiDeleteDbBytes + editHistoryDbBytes + mediaBytes;
            this.mediaPaths = mediaPaths != null ? Collections.unmodifiableSet(mediaPaths) : Collections.emptySet();
        }
    }

    public static final class AllAccountsStorageStats {
        public final StorageStats[] perAccount;
        public final long totalBytes;

        public AllAccountsStorageStats(StorageStats[] perAccount, long totalBytes) {
            this.perAccount = perAccount;
            this.totalBytes = totalBytes;
        }
    }

    private long querySqlitePragmaLong(String pragma) {
        if (database == null) return 0L;
        SQLiteCursor c = null;
        try {
            c = database.queryFinalized("PRAGMA " + pragma);
            if (c.next()) {
                return c.longValue(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.dispose();
        }
        return 0L;
    }

    private long getActiveAntiDeleteDbBytes() {
        File dbFile = peekDbFile(currentAccount);
        if (!dbFile.exists() || !hasEntries()) {
            return 0L;
        }
        synchronized (lock) {
            ensureDbIfExistsLocked();
            if (database == null) {
                return dbFile.length();
            }
            try {
                database.executeFast("PRAGMA wal_checkpoint(PASSIVE)").stepThis().dispose();
            } catch (Throwable ignored) {}
            long pageCount = querySqlitePragmaLong("page_count");
            long freelist = querySqlitePragmaLong("freelist_count");
            long pageSize = querySqlitePragmaLong("page_size");
            long size = (pageSize > 0 && pageCount >= freelist)
                    ? (pageCount - freelist) * pageSize
                    : dbFile.length();
            File wal = new File(dbFile.getPath() + "-wal");
            if (wal.exists()) size += wal.length();
            return Math.max(0L, size);
        }
    }

    // Media files that belong to messages kept by anti-delete (deduplicated, existing files only).
    // onlyDialogId == 0 collects every dialog. Runs on the account's storage queue.
    private static ArrayList<File> collectKeptMediaFiles(int account, long onlyDialogId) {
        return collectKeptMediaFiles(account, onlyDialogId, null);
    }

    private static ArrayList<File> collectKeptMediaFiles(int account, long onlyDialogId, LongSparseArray<ArrayList<Integer>> preloaded) {
        VeyraDatabase vDb = getInstance(account);
        ArrayList<File> collected = new ArrayList<>();
        LongSparseArray<ArrayList<Integer>> deletedByDialog = preloaded != null ? preloaded : vDb.getAllDeletedMessages();
        SQLiteDatabase mainDb = MessagesStorage.getInstance(account).getDatabase();
        SQLiteDatabase vSqliteDb = vDb.getDatabase();
        if (deletedByDialog != null && mainDb != null) {
            for (int a = 0; a < deletedByDialog.size(); a++) {
                long did = deletedByDialog.keyAt(a);
                if (onlyDialogId != 0 && did != onlyDialogId && did != -onlyDialogId) continue;
                ArrayList<Integer> mids = deletedByDialog.valueAt(a);
                if (mids == null || mids.isEmpty()) continue;
                for (int start = 0; start < mids.size(); start += 500) {
                    int end = Math.min(mids.size(), start + 500);
                    String ids = TextUtils.join(",", mids.subList(start, end));
                    vDb.collectMediaFilesFromDbQuery(mainDb, String.format(Locale.US, "SELECT data FROM messages_v2 WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did), collected);
                }
            }
        }
        if (vSqliteDb != null) {
            String sql = onlyDialogId != 0
                    ? String.format(Locale.US, "SELECT data FROM veyra_deleted_messages WHERE data IS NOT NULL AND (uid = %d OR uid = %d)", onlyDialogId, -onlyDialogId)
                    : "SELECT data FROM veyra_deleted_messages WHERE data IS NOT NULL";
            vDb.collectMediaFilesFromDbQuery(vSqliteDb, sql, collected);
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        ArrayList<File> result = new ArrayList<>();
        for (int i = 0; i < collected.size(); i++) {
            File f = collected.get(i);
            if (f == null || !f.exists() || !f.isFile()) continue;
            String key;
            try {
                key = f.getCanonicalPath();
            } catch (Throwable t) {
                key = f.getAbsolutePath();
            }
            if (seen.add(key)) {
                result.add(f);
            }
        }
        return result;
    }

    // Deletes only the media files of messages kept by anti-delete; the messages themselves stay.
    public static void deleteKeptMedia(final int account, final long onlyDialogId, final Runnable onComplete) {
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
            try {
                deleteCollectedFiles(collectKeptMediaFiles(account, onlyDialogId));
            } catch (Throwable t) {
                FileLog.e(t);
            }
            AndroidUtilities.runOnUIThread(() -> {
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
                if (onComplete != null) onComplete.run();
            });
        });
    }

    // Per-chat usage for the Storage screen. Keys are the dialog ids as stored (sign not normalized).
    public static final class DialogUsage {
        public final long dialogId;
        public int deletedCount;
        public int mediaFiles;
        public long mediaBytes;
        public long deletedDbBytes;
        public int editCount;
        public long editBytes;
        public int reactionCount;

        public DialogUsage(long dialogId) {
            this.dialogId = dialogId;
        }

        public long totalBytes() {
            return mediaBytes + deletedDbBytes + editBytes;
        }
    }

    public static final class DetailedStats {
        public final StorageStats totals;
        public final ArrayList<DialogUsage> dialogs;
        public final int deletedCount;
        public final int mediaFiles;
        public final int editCount;
        public final long editBytes;
        public final int reactionCount;

        DetailedStats(StorageStats totals, ArrayList<DialogUsage> dialogs) {
            this.totals = totals;
            this.dialogs = dialogs;
            int d = 0, m = 0, e = 0, r = 0;
            long eb = 0;
            for (int i = 0; i < dialogs.size(); i++) {
                DialogUsage u = dialogs.get(i);
                d += u.deletedCount;
                m += u.mediaFiles;
                e += u.editCount;
                eb += u.editBytes;
                r += u.reactionCount;
            }
            deletedCount = d;
            mediaFiles = m;
            editCount = e;
            editBytes = eb;
            reactionCount = r;
        }
    }

    public static DetailedStats calculateDetailedStatsSync(int account) {
        StorageStats totals = calculateStorageStatsSync(account);
        java.util.HashMap<Long, DialogUsage> map = new java.util.HashMap<>();
        try {
            VeyraDatabase vDb = getInstance(account);
            LongSparseArray<ArrayList<Integer>> deletedByDialog = vDb.getAllDeletedMessages();
            if (deletedByDialog != null) {
                for (int a = 0; a < deletedByDialog.size(); a++) {
                    long did = deletedByDialog.keyAt(a);
                    ArrayList<Integer> mids = deletedByDialog.valueAt(a);
                    if (mids == null || mids.isEmpty()) continue;
                    DialogUsage u = usage(map, did);
                    u.deletedCount += mids.size();
                    for (File f : collectKeptMediaFiles(account, did, deletedByDialog)) {
                        u.mediaFiles++;
                        u.mediaBytes += f.length();
                    }
                }
            }
            SQLiteDatabase vSqliteDb = vDb.getDatabase();
            if (vSqliteDb != null) {
                SQLiteCursor c = null;
                try {
                    c = vSqliteDb.queryFinalized("SELECT uid, SUM(LENGTH(data)) FROM veyra_deleted_messages GROUP BY uid");
                    while (c.next()) {
                        DialogUsage u = map.get(c.longValue(0));
                        if (u != null) {
                            u.deletedDbBytes += c.longValue(1);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) c.dispose();
                }
            }
            java.util.HashMap<Long, long[]> history = VeyraEditHistoryManager.getDialogUsage(account);
            for (java.util.Map.Entry<Long, long[]> entry : history.entrySet()) {
                long did = entry.getKey();
                DialogUsage u = map.containsKey(did) ? map.get(did) : map.containsKey(-did) ? map.get(-did) : usage(map, did);
                long[] v = entry.getValue();
                u.editCount += (int) v[0];
                u.editBytes += v[1];
                u.reactionCount += (int) v[2];
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        ArrayList<DialogUsage> list = new ArrayList<>(map.values());
        Collections.sort(list, (x, y) -> {
            int cmp = Long.compare(y.totalBytes(), x.totalBytes());
            if (cmp != 0) return cmp;
            return Integer.compare(y.deletedCount + y.editCount + y.reactionCount, x.deletedCount + x.editCount + x.reactionCount);
        });
        return new DetailedStats(totals, list);
    }

    private static DialogUsage usage(java.util.HashMap<Long, DialogUsage> map, long did) {
        DialogUsage u = map.get(did);
        if (u == null) {
            u = new DialogUsage(did);
            map.put(did, u);
        }
        return u;
    }

    public static void calculateDetailedStats(int account, org.telegram.messenger.Utilities.Callback<DetailedStats> callback) {
        if (callback == null) return;
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
            DetailedStats stats = calculateDetailedStatsSync(account);
            AndroidUtilities.runOnUIThread(() -> callback.run(stats));
        });
    }

    public static StorageStats calculateStorageStatsSync(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return new StorageStats(account, 0L, 0L, 0L, null);
        }
        VeyraDatabase vDb = getInstance(account);
        long antiDeleteDbBytes = vDb.getActiveAntiDeleteDbBytes();
        long editHistoryDbBytes = VeyraEditHistoryManager.getAccountDatabaseSizeBytes(account);

        LinkedHashSet<String> uniqueMediaPaths = new LinkedHashSet<>();
        long mediaBytes = 0L;
        try {
            for (File f : collectKeptMediaFiles(account, 0)) {
                String key;
                try {
                    key = f.getCanonicalPath();
                } catch (Throwable t) {
                    key = f.getAbsolutePath();
                }
                if (uniqueMediaPaths.add(key)) {
                    mediaBytes += f.length();
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return new StorageStats(account, antiDeleteDbBytes, editHistoryDbBytes, mediaBytes, uniqueMediaPaths);
    }

    public static void calculateStorageStats(int account, org.telegram.messenger.Utilities.Callback<StorageStats> callback) {
        if (callback == null) return;
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
            StorageStats stats = calculateStorageStatsSync(account);
            AndroidUtilities.runOnUIThread(() -> callback.run(stats));
        });
    }

    public static void calculateAllAccountsStorageStats(org.telegram.messenger.Utilities.Callback<AllAccountsStorageStats> callback) {
        if (callback == null) return;
        ArrayList<Integer> activeAccounts = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                activeAccounts.add(a);
            }
        }
        final StorageStats[] results = new StorageStats[UserConfig.MAX_ACCOUNT_COUNT];
        if (activeAccounts.isEmpty()) {
            AndroidUtilities.runOnUIThread(() -> callback.run(new AllAccountsStorageStats(results, 0L)));
            return;
        }
        final AtomicInteger remaining = new AtomicInteger(activeAccounts.size());
        for (int i = 0; i < activeAccounts.size(); i++) {
            final int acc = activeAccounts.get(i);
            MessagesStorage.getInstance(acc).getStorageQueue().postRunnable(() -> {
                results[acc] = calculateStorageStatsSync(acc);
                if (remaining.decrementAndGet() == 0) {
                    long total = 0L;
                    LinkedHashSet<String> globalMedia = new LinkedHashSet<>();
                    for (int a = 0; a < results.length; a++) {
                        StorageStats st = results[a];
                        if (st == null) continue;
                        total += st.antiDeleteDbBytes + st.editHistoryDbBytes;
                        for (String p : st.mediaPaths) {
                            if (globalMedia.add(p)) {
                                total += new File(p).length();
                            }
                        }
                    }
                    final long finalTotal = total;
                    AndroidUtilities.runOnUIThread(() -> callback.run(new AllAccountsStorageStats(results, finalTotal)));
                }
            });
        }
    }
}
