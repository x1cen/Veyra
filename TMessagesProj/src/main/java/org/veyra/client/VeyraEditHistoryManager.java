/* Veyra Project */

package org.veyra.client;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;

import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class VeyraEditHistoryManager {

    private static final String DB_NAME = "veyra_edit_history.db";
    private static final int DB_VERSION = 6;
    private static final String TABLE_NAME = "edit_history";
    private static final String REACTION_TABLE_NAME = "reaction_history";
    // Account-less read/clear overloads keep the pre-v5 behaviour and match rows of every account.
    private static final int ACCOUNT_ANY = -1;

    public static String getDatabaseName(int account) {
        return account == 0 ? DB_NAME : ("veyra_edit_history_" + account + ".db");
    }

    public static java.io.File getDatabaseFile(int account) {
        if (ApplicationLoader.applicationContext == null) return null;
        return ApplicationLoader.applicationContext.getDatabasePath(getDatabaseName(account));
    }

    public static class EditEntry {
        public final long dialogId;
        public final int messageId;
        public final int date;
        public final String text;
        public final byte[] data;

        public EditEntry(long dialogId, int messageId, int date, String text) {
            this(dialogId, messageId, date, text, null);
        }

        public EditEntry(long dialogId, int messageId, int date, String text, byte[] data) {
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.date = date;
            this.text = text;
            this.data = data;
        }

        public MessageObject toMessageObject(int currentAccount) {
            if (data != null && data.length > 0) {
                try {
                    NativeByteBuffer byteBuffer = new NativeByteBuffer(data.length);
                    byteBuffer.writeBytes(data);
                    byteBuffer.position(0);
                    int constructor = byteBuffer.readInt32(false);
                    TLRPC.Message message = TLRPC.Message.TLdeserialize(byteBuffer, constructor, false);
                    byteBuffer.reuse();
                    if (message != null) {
                        return new MessageObject(currentAccount, message, false, false);
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
            TLRPC.TL_message fallback = new TLRPC.TL_message();
            fallback.id = messageId;
            fallback.dialog_id = dialogId;
            fallback.date = date;
            fallback.message = text != null ? text : "";
            return new MessageObject(currentAccount, fallback, false, false);
        }
    }

    public static class ReactionEntry {
        public final long dialogId;
        public final int messageId;
        public final int date;
        public final String reaction;
        public final int count;
        public final long userId;
        public final String action; // "add" or "remove"

        public ReactionEntry(long dialogId, int messageId, int date, String reaction, int count, long userId, String action) {
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.date = date;
            this.reaction = reaction;
            this.count = count;
            this.userId = userId;
            this.action = action;
        }
    }

    private static class DBHelper extends SQLiteOpenHelper {
        DBHelper(String dbName) {
            super(ApplicationLoader.applicationContext, dbName, null, DB_VERSION);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "account INTEGER NOT NULL DEFAULT 0, " +
                    "dialog_id INTEGER, " +
                    "message_id INTEGER, " +
                    "date INTEGER, " +
                    "text TEXT, " +
                    "data BLOB, " +
                    "logged_at INTEGER NOT NULL DEFAULT 0);");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg ON " + TABLE_NAME + " (dialog_id, message_id);");
            db.execSQL("CREATE TABLE IF NOT EXISTS " + REACTION_TABLE_NAME + " (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "account INTEGER NOT NULL DEFAULT 0, " +
                    "dialog_id INTEGER, " +
                    "message_id INTEGER, " +
                    "date INTEGER, " +
                    "reaction TEXT, " +
                    "count INTEGER, " +
                    "user_id INTEGER, " +
                    "action TEXT DEFAULT 'add', " +
                    "logged_at INTEGER NOT NULL DEFAULT 0);");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_react_msg ON " + REACTION_TABLE_NAME + " (dialog_id, message_id);");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            if (oldVersion < 2) {
                db.execSQL("CREATE TABLE IF NOT EXISTS " + REACTION_TABLE_NAME + " (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "dialog_id INTEGER, " +
                        "message_id INTEGER, " +
                        "date INTEGER, " +
                        "reaction TEXT, " +
                        "count INTEGER, " +
                        "user_id INTEGER);");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_react_msg ON " + REACTION_TABLE_NAME + " (dialog_id, message_id);");
            }
            if (oldVersion < 3) {
                try {
                    db.execSQL("ALTER TABLE " + REACTION_TABLE_NAME + " ADD COLUMN action TEXT DEFAULT 'add';");
                } catch (Exception ignored) {}
            }
            if (oldVersion < 4) {
                try {
                    db.execSQL("ALTER TABLE " + TABLE_NAME + " ADD COLUMN data BLOB;");
                } catch (Exception ignored) {}
            }
            if (oldVersion < 5) {
                // Rows recorded before per-account separation are kept and assigned to account 0.
                try {
                    db.execSQL("ALTER TABLE " + TABLE_NAME + " ADD COLUMN account INTEGER NOT NULL DEFAULT 0;");
                } catch (Exception e) {
                    FileLog.e(e);
                }
                try {
                    db.execSQL("ALTER TABLE " + REACTION_TABLE_NAME + " ADD COLUMN account INTEGER NOT NULL DEFAULT 0;");
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            if (oldVersion < 6) {
                // When a row was recorded, for "Keep History For". Older rows (0) count from the first
                // retention run, see applyRetention.
                try {
                    db.execSQL("ALTER TABLE " + TABLE_NAME + " ADD COLUMN logged_at INTEGER NOT NULL DEFAULT 0;");
                } catch (Exception e) {
                    FileLog.e(e);
                }
                try {
                    db.execSQL("ALTER TABLE " + REACTION_TABLE_NAME + " ADD COLUMN logged_at INTEGER NOT NULL DEFAULT 0;");
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        }
    }

    private static final ConcurrentHashMap<Integer, DBHelper> dbHelpers = new ConcurrentHashMap<>();

    private static synchronized DBHelper getHelper(int account) {
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        DBHelper helper = dbHelpers.get(acc);
        if (helper == null) {
            String dbName = getDatabaseName(acc);
            helper = new DBHelper(dbName);
            dbHelpers.put(acc, helper);
            migrateLegacyAccountRows(acc, helper);
        }
        return helper;
    }

    // Database backup (VeyraDatabaseBackup) reads and merges rows through this connection.
    public static SQLiteDatabase getWritableDatabase(int account) {
        return getHelper(account).getWritableDatabase();
    }

    public static String editTableName() {
        return TABLE_NAME;
    }

    public static String reactionTableName() {
        return REACTION_TABLE_NAME;
    }

    private static synchronized DBHelper getHelper() {
        return getHelper(legacyAccount());
    }

    private static void migrateLegacyAccountRows(int targetAccount, DBHelper targetHelper) {
        if (targetAccount == 0 || ApplicationLoader.applicationContext == null) {
            return;
        }
        java.io.File legacyFile = ApplicationLoader.applicationContext.getDatabasePath(DB_NAME);
        if (legacyFile == null || !legacyFile.exists()) {
            return;
        }
        try {
            SQLiteDatabase targetDb = targetHelper.getWritableDatabase();
            Cursor countCheck = targetDb.rawQuery("SELECT 1 FROM " + TABLE_NAME + " LIMIT 1", null);
            boolean targetHasRows = (countCheck != null && countCheck.moveToFirst());
            if (countCheck != null) countCheck.close();
            if (targetHasRows) {
                return;
            }

            // Access the shared account-0 DB through its helper instead of opening a second
            // raw SQLiteDatabase handle that would race with account 0 or close it prematurely.
            SQLiteDatabase legacyDb = getHelper(0).getWritableDatabase();
            if (legacyDb != null) {
                Cursor c = legacyDb.rawQuery("SELECT dialog_id, message_id, date, text, data FROM " + TABLE_NAME + " WHERE account = ?", new String[]{String.valueOf(targetAccount)});
                if (c != null) {
                    targetDb.beginTransaction();
                    try {
                        while (c.moveToNext()) {
                            ContentValues v = new ContentValues();
                            v.put("account", targetAccount);
                            v.put("dialog_id", c.getLong(0));
                            v.put("message_id", c.getInt(1));
                            v.put("date", c.getInt(2));
                            v.put("text", c.getString(3));
                            if (!c.isNull(4)) v.put("data", c.getBlob(4));
                            targetDb.insert(TABLE_NAME, null, v);
                        }
                        targetDb.setTransactionSuccessful();
                    } finally {
                        targetDb.endTransaction();
                        c.close();
                    }
                    legacyDb.delete(TABLE_NAME, "account = ?", new String[]{String.valueOf(targetAccount)});
                }

                Cursor c2 = legacyDb.rawQuery("SELECT dialog_id, message_id, date, reaction, count, user_id, action FROM " + REACTION_TABLE_NAME + " WHERE account = ?", new String[]{String.valueOf(targetAccount)});
                if (c2 != null) {
                    targetDb.beginTransaction();
                    try {
                        while (c2.moveToNext()) {
                            ContentValues v = new ContentValues();
                            v.put("account", targetAccount);
                            v.put("dialog_id", c2.getLong(0));
                            v.put("message_id", c2.getInt(1));
                            v.put("date", c2.getInt(2));
                            v.put("reaction", c2.getString(3));
                            v.put("count", c2.getInt(4));
                            v.put("user_id", c2.getLong(5));
                            v.put("action", c2.getString(6));
                            targetDb.insert(REACTION_TABLE_NAME, null, v);
                        }
                        targetDb.setTransactionSuccessful();
                    } finally {
                        targetDb.endTransaction();
                        c2.close();
                    }
                    legacyDb.delete(REACTION_TABLE_NAME, "account = ?", new String[]{String.valueOf(targetAccount)});
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static boolean hasRowsForAccount(SQLiteDatabase db, int account) {
        if (db == null) return false;
        String[] args = new String[]{String.valueOf(account)};
        Cursor c1 = db.rawQuery("SELECT 1 FROM " + TABLE_NAME + " WHERE account = ? LIMIT 1", args);
        boolean has = (c1 != null && c1.moveToFirst());
        if (c1 != null) c1.close();
        if (has) return true;

        Cursor c2 = db.rawQuery("SELECT 1 FROM " + REACTION_TABLE_NAME + " WHERE account = ? LIMIT 1", args);
        has = (c2 != null && c2.moveToFirst());
        if (c2 != null) c2.close();
        return has;
    }

    public static boolean hasAnyHistory(int account) {
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        try {
            java.io.File f = getDatabaseFile(acc);
            if (f != null && f.exists()) {
                return hasRowsForAccount(getHelper(acc).getReadableDatabase(), acc);
            }
            if (acc != 0 && ApplicationLoader.applicationContext != null) {
                java.io.File legacyFile = ApplicationLoader.applicationContext.getDatabasePath(DB_NAME);
                if (legacyFile != null && legacyFile.exists()) {
                    if (hasRowsForAccount(getHelper(0).getReadableDatabase(), acc)) {
                        return hasRowsForAccount(getHelper(acc).getReadableDatabase(), acc);
                    }
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long queryPragmaLong(SQLiteDatabase db, String pragma) {
        if (db == null) return 0L;
        Cursor c = null;
        try {
            c = db.rawQuery("PRAGMA " + pragma, null);
            if (c != null && c.moveToFirst()) {
                return c.getLong(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return 0L;
    }

    public static long getAccountDatabaseSizeBytes(int account) {
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        try {
            if (!hasAnyHistory(acc)) {
                return 0L;
            }
            java.io.File dbFile = getDatabaseFile(acc);
            if (dbFile == null || !dbFile.exists()) {
                return 0L;
            }
            SQLiteDatabase db = getHelper(acc).getReadableDatabase();
            long pageCount = queryPragmaLong(db, "page_count");
            long freelist = queryPragmaLong(db, "freelist_count");
            long pageSize = queryPragmaLong(db, "page_size");
            long size = (pageSize > 0 && pageCount >= freelist)
                    ? (pageCount - freelist) * pageSize
                    : dbFile.length();
            java.io.File wal = new java.io.File(dbFile.getPath() + "-wal");
            if (wal.exists()) size += wal.length();
            java.io.File journal = new java.io.File(dbFile.getPath() + "-journal");
            if (journal.exists()) size += journal.length();
            return Math.max(0L, size);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    // Writes through account-less overloads have no event account; use the selected one.
    private static int legacyAccount() {
        return org.telegram.messenger.UserConfig.selectedAccount;
    }

    private static String accountClause(int account) {
        return account == ACCOUNT_ANY ? "" : " AND account = ?";
    }

    private static String[] withAccount(int account, String... args) {
        if (account == ACCOUNT_ANY) {
            return args;
        }
        String[] out = new String[args.length + 1];
        System.arraycopy(args, 0, out, 0, args.length);
        out[args.length] = String.valueOf(account);
        return out;
    }

    private static String accountWhere(int account) {
        return account == ACCOUNT_ANY ? null : "account = ?";
    }

    private static String[] accountArgs(int account) {
        return account == ACCOUNT_ANY ? null : new String[]{String.valueOf(account)};
    }

    public static void logEdit(long dialogId, int messageId, int date, String text) {
        logEdit(legacyAccount(), dialogId, messageId, date, text, null);
    }

    public static void logEdit(long dialogId, int messageId, int date, String text, TLRPC.Message messageOwner) {
        logEdit(legacyAccount(), dialogId, messageId, date, text, messageOwner);
    }

    public static void logEdit(int account, long dialogId, int messageId, int date, String text, TLRPC.Message messageOwner) {
        long fromId = messageOwner != null && messageOwner.from_id != null ? org.telegram.messenger.MessageObject.getPeerId(messageOwner.from_id) : (dialogId > 0 ? dialogId : 0);
        if (!VeyraUIConfig.isChatTypeAllowedForEditHistory(dialogId) || !VeyraUIConfig.isHistoryInScope(account, dialogId, fromId) || (TextUtils.isEmpty(text) && messageOwner == null)) {
            return;
        }
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();

            // Store text
            String encryptedText = text != null ? text : "";

            Cursor checkCursor = db.rawQuery("SELECT text FROM " + TABLE_NAME + " WHERE dialog_id = ? AND message_id = ? AND account = ? ORDER BY id DESC LIMIT 1",
                    new String[]{String.valueOf(dialogId), String.valueOf(messageId), String.valueOf(account)});
            if (checkCursor != null) {
                if (checkCursor.moveToFirst()) {
                    String lastRaw = checkCursor.getString(0);
                    checkCursor.close();
                    if (text != null && text.equals(lastRaw)) {
                        return; // no change
                    }
                } else {
                    checkCursor.close();
                }
            }

            // Check edit limit per message
            boolean dropOldest = VeyraUIConfig.editHistoryDropOldest;
            int maxEdits = Math.max(1, Math.min(50, VeyraUIConfig.editHistoryLimit));
            Cursor countCursor = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_NAME + " WHERE dialog_id = ? AND message_id = ? AND account = ?",
                    new String[]{String.valueOf(dialogId), String.valueOf(messageId), String.valueOf(account)});
            int total = 0;
            if (countCursor != null) {
                if (countCursor.moveToFirst()) total = countCursor.getInt(0);
                countCursor.close();
            }
            if (total >= maxEdits) {
                if (dropOldest) {
                    int toDelete = total - maxEdits + 1;
                    db.execSQL("DELETE FROM " + TABLE_NAME + " WHERE id IN (SELECT id FROM " + TABLE_NAME +
                            " WHERE dialog_id = ? AND message_id = ? AND account = ? ORDER BY id ASC LIMIT ?)",
                            new Object[]{dialogId, messageId, account, toDelete});
                } else {
                    return; // limit reached and we don't drop oldest
                }
            }

            byte[] serializedData = null;
            if (messageOwner != null) {
                try {
                    NativeByteBuffer buf = new NativeByteBuffer(messageOwner.getObjectSize());
                    messageOwner.serializeToStream(buf);
                    serializedData = new byte[buf.length()];
                    buf.buffer.position(0);
                    buf.buffer.get(serializedData);
                    buf.reuse();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }

            ContentValues values = new ContentValues();
            values.put("account", account);
            values.put("dialog_id", dialogId);
            values.put("message_id", messageId);
            values.put("date", date);
            values.put("text", encryptedText);
            if (serializedData != null) {
                values.put("data", serializedData);
            }
            values.put("logged_at", (int) (System.currentTimeMillis() / 1000L));
            db.insert(TABLE_NAME, null, values);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static List<EditEntry> getHistory(long dialogId, int messageId) {
        return getHistory(ACCOUNT_ANY, dialogId, messageId);
    }

    public static List<EditEntry> getHistory(int account, long dialogId, int messageId) {
        List<EditEntry> list = new ArrayList<>();
        if (!VeyraUIConfig.editHistoryEnabled) {
            return list;
        }
        try {
            SQLiteDatabase db = getHelper(account).getReadableDatabase();
            Cursor cursor = db.rawQuery("SELECT date, text, data FROM " + TABLE_NAME + " WHERE (dialog_id = ? OR dialog_id = ?) AND message_id = ?" + accountClause(account) + " ORDER BY id ASC",
                    withAccount(account, String.valueOf(dialogId), String.valueOf(-dialogId), String.valueOf(messageId)));
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    int date = cursor.getInt(0);
                    String text = cursor.getString(1);
                    byte[] data = cursor.isNull(2) ? null : cursor.getBlob(2);
                    list.add(new EditEntry(dialogId, messageId, date, text, data));
                }
                cursor.close();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return list;
    }

    public static boolean hasHistory(long dialogId, int messageId) {
        return hasHistory(ACCOUNT_ANY, dialogId, messageId);
    }

    public static boolean hasHistory(int account, long dialogId, int messageId) {
        if (!VeyraUIConfig.editHistoryEnabled) {
            return false;
        }
        try {
            SQLiteDatabase db = getHelper(account).getReadableDatabase();
            Cursor cursor = db.rawQuery("SELECT 1 FROM " + TABLE_NAME + " WHERE (dialog_id = ? OR dialog_id = ?) AND message_id = ?" + accountClause(account) + " LIMIT 1",
                    withAccount(account, String.valueOf(dialogId), String.valueOf(-dialogId), String.valueOf(messageId)));
            boolean exists = cursor != null && cursor.moveToFirst();
            if (cursor != null) cursor.close();
            return exists;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    public static void deleteHistory(long dialogId, int messageId) {
        deleteHistory(ACCOUNT_ANY, dialogId, messageId);
    }

    public static void deleteHistory(int account, long dialogId, int messageId) {
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();
            String[] args = withAccount(account, String.valueOf(dialogId), String.valueOf(-dialogId), String.valueOf(messageId));
            db.delete(TABLE_NAME, "(dialog_id = ? OR dialog_id = ?) AND message_id = ?" + accountClause(account), args);
            db.delete(REACTION_TABLE_NAME, "(dialog_id = ? OR dialog_id = ?) AND message_id = ?" + accountClause(account), args);
            unmarkReactionRemoved(account, dialogId, messageId);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void deleteHistoryBatch(long dialogId, List<Integer> messageIds) {
        deleteHistoryBatch(ACCOUNT_ANY, dialogId, messageIds);
    }

    public static void deleteHistoryBatch(int account, long dialogId, List<Integer> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return;
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();
            db.beginTransaction();
            try {
                for (int msgId : messageIds) {
                    String[] args = withAccount(account, String.valueOf(dialogId), String.valueOf(-dialogId), String.valueOf(msgId));
                    db.delete(TABLE_NAME, "(dialog_id = ? OR dialog_id = ?) AND message_id = ?" + accountClause(account), args);
                    db.delete(REACTION_TABLE_NAME, "(dialog_id = ? OR dialog_id = ?) AND message_id = ?" + accountClause(account), args);
                    unmarkReactionRemoved(account, dialogId, msgId);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void deleteHistoryUpTo(int account, long dialogId, int maxMessageId) {
        if (maxMessageId <= 0) return;
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();
            String[] args = withAccount(account, String.valueOf(dialogId), String.valueOf(-dialogId), String.valueOf(maxMessageId));
            db.delete(TABLE_NAME, "(dialog_id = ? OR dialog_id = ?) AND message_id > 0 AND message_id <= ?" + accountClause(account), args);
            db.delete(REACTION_TABLE_NAME, "(dialog_id = ? OR dialog_id = ?) AND message_id > 0 AND message_id <= ?" + accountClause(account), args);
            unmarkReactionRemovedUpTo(account, dialogId, maxMessageId);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Clear all edit+reaction history for all dialogs. */
    public static void clearAll() {
        clearAll(ACCOUNT_ANY);
    }

    public static void clearAll(int account) {
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        try {
            clearRemovedReactions(acc);
            java.io.File f = getDatabaseFile(acc);
            if ((f == null || !f.exists()) && !dbHelpers.containsKey(acc)) {
                if (acc != 0 && ApplicationLoader.applicationContext != null) {
                    java.io.File legacyFile = ApplicationLoader.applicationContext.getDatabasePath(DB_NAME);
                    if (legacyFile != null && legacyFile.exists()) {
                        SQLiteDatabase legacyDb = getHelper(0).getWritableDatabase();
                        String[] args = new String[]{String.valueOf(acc)};
                        legacyDb.delete(TABLE_NAME, "account = ?", args);
                        legacyDb.delete(REACTION_TABLE_NAME, "account = ?", args);
                    }
                }
                return;
            }
            SQLiteDatabase db = getHelper(acc).getWritableDatabase();
            boolean hasOtherAccounts = false;
            if (acc == 0) {
                String[] args = new String[]{"0"};
                Cursor c1 = db.rawQuery("SELECT 1 FROM " + TABLE_NAME + " WHERE account != ? LIMIT 1", args);
                hasOtherAccounts = (c1 != null && c1.moveToFirst());
                if (c1 != null) c1.close();
                if (!hasOtherAccounts) {
                    Cursor c2 = db.rawQuery("SELECT 1 FROM " + REACTION_TABLE_NAME + " WHERE account != ? LIMIT 1", args);
                    hasOtherAccounts = (c2 != null && c2.moveToFirst());
                    if (c2 != null) c2.close();
                }
            }
            if (hasOtherAccounts) {
                String[] args = new String[]{"0"};
                db.delete(TABLE_NAME, "account = ?", args);
                db.delete(REACTION_TABLE_NAME, "account = ?", args);
            } else {
                db.delete(TABLE_NAME, null, null);
                db.delete(REACTION_TABLE_NAME, null, null);
            }
            try {
                Cursor c = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                if (c != null) c.close();
            } catch (Throwable ignored) {}
            db.execSQL("VACUUM");
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // Deletes edit versions / taken-back reactions recorded more than editDays / reactionDays ago
    // (0 = keep forever). Rows without a record time (from before it was stored, or imported) get the
    // current time first, so they are kept for the full period from now on.
    public static void applyRetention(int account, int editDays, int reactionDays) {
        if (editDays <= 0 && reactionDays <= 0) {
            return;
        }
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        try {
            java.io.File f = getDatabaseFile(acc);
            if (f == null || !f.exists()) {
                return;
            }
            SQLiteDatabase db = getHelper(acc).getWritableDatabase();
            String now = String.valueOf((int) (System.currentTimeMillis() / 1000L));
            String accArg = String.valueOf(acc);
            int removed = 0;
            if (editDays > 0) {
                db.execSQL("UPDATE " + TABLE_NAME + " SET logged_at = ? WHERE logged_at = 0 AND account = ?", new Object[]{now, accArg});
                String cutoff = String.valueOf((int) (System.currentTimeMillis() / 1000L) - editDays * 86400);
                removed += db.delete(TABLE_NAME, "account = ? AND logged_at < ?", new String[]{accArg, cutoff});
            }
            if (reactionDays > 0) {
                db.execSQL("UPDATE " + REACTION_TABLE_NAME + " SET logged_at = ? WHERE logged_at = 0 AND account = ?", new Object[]{now, accArg});
                String cutoff = String.valueOf((int) (System.currentTimeMillis() / 1000L) - reactionDays * 86400);
                int r = db.delete(REACTION_TABLE_NAME, "account = ? AND logged_at < ?", new String[]{accArg, cutoff});
                if (r > 0) {
                    clearRemovedReactions(acc);
                }
                removed += r;
            }
            if (removed > 0) {
                try {
                    Cursor c = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                    if (c != null) c.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // Per-dialog usage for the Storage screen: dialogId -> {edit count, edit bytes, reaction count}.
    public static java.util.HashMap<Long, long[]> getDialogUsage(int account) {
        java.util.HashMap<Long, long[]> result = new java.util.HashMap<>();
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        if (!hasAnyHistory(acc)) {
            return result;
        }
        String[] args = new String[]{String.valueOf(acc)};
        Cursor c = null;
        try {
            SQLiteDatabase db = getHelper(acc).getReadableDatabase();
            c = db.rawQuery("SELECT dialog_id, COUNT(*), SUM(IFNULL(LENGTH(text), 0) + IFNULL(LENGTH(data), 0)) FROM " + TABLE_NAME + " WHERE account = ? GROUP BY dialog_id", args);
            while (c != null && c.moveToNext()) {
                long[] v = result.get(c.getLong(0));
                if (v == null) result.put(c.getLong(0), v = new long[3]);
                v[0] += c.getLong(1);
                v[1] += c.getLong(2);
            }
            if (c != null) c.close();
            c = db.rawQuery("SELECT dialog_id, COUNT(*) FROM " + REACTION_TABLE_NAME + " WHERE account = ? GROUP BY dialog_id", args);
            while (c != null && c.moveToNext()) {
                long[] v = result.get(c.getLong(0));
                if (v == null) result.put(c.getLong(0), v = new long[3]);
                v[2] += c.getLong(1);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (c != null) c.close();
        }
        return result;
    }

    // Returns freed pages to the file system after per-dialog deletes.
    public static void compact(int account) {
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        try {
            java.io.File f = getDatabaseFile(acc);
            if (f == null || !f.exists()) return;
            SQLiteDatabase db = getHelper(acc).getWritableDatabase();
            try {
                Cursor c = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                if (c != null) c.close();
            } catch (Throwable ignored) {}
            db.execSQL("VACUUM");
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Clear only edit history (message edits). */
    public static void clearAllEdits() {
        clearAllEdits(ACCOUNT_ANY);
    }

    public static void clearAllEdits(int account) {
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        try {
            SQLiteDatabase db = getHelper(acc).getWritableDatabase();
            db.delete(TABLE_NAME, null, null);
            try {
                Cursor c = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                if (c != null) c.close();
            } catch (Throwable ignored) {}
            db.execSQL("VACUUM");
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Clear only reaction history. */
    public static void clearAllReactions() {
        clearAllReactions(ACCOUNT_ANY);
    }

    public static void clearAllReactions(int account) {
        int acc = (account >= 0 && account < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) ? account : legacyAccount();
        try {
            SQLiteDatabase db = getHelper(acc).getWritableDatabase();
            db.delete(REACTION_TABLE_NAME, null, null);
            clearRemovedReactions(acc);
            try {
                Cursor c = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                if (c != null) c.close();
            } catch (Throwable ignored) {}
            db.execSQL("VACUUM");
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Clear all edit history entries for a single dialog. */
    public static void clearDialog(long dialogId) {
        clearDialog(ACCOUNT_ANY, dialogId);
    }

    public static void clearDialog(int account, long dialogId) {
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();
            db.delete(TABLE_NAME, "(dialog_id = ? OR dialog_id = ?)" + accountClause(account), withAccount(account, String.valueOf(dialogId), String.valueOf(-dialogId)));
            db.delete(REACTION_TABLE_NAME, "(dialog_id = ? OR dialog_id = ?)" + accountClause(account), withAccount(account, String.valueOf(dialogId), String.valueOf(-dialogId)));
            clearRemovedReactions(account, dialogId);
            if (dialogId != 0) {
                clearRemovedReactions(account, -dialogId);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void clearDialogEdits(long dialogId) {
        clearDialogEdits(ACCOUNT_ANY, dialogId);
    }

    public static void clearDialogEdits(int account, long dialogId) {
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();
            db.delete(TABLE_NAME, "dialog_id = ?" + accountClause(account), withAccount(account, String.valueOf(dialogId)));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void clearDialogReactions(long dialogId) {
        clearDialogReactions(ACCOUNT_ANY, dialogId);
    }

    public static void clearDialogReactions(int account, long dialogId) {
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();
            db.delete(REACTION_TABLE_NAME, "dialog_id = ?" + accountClause(account), withAccount(account, String.valueOf(dialogId)));
            clearRemovedReactions(account, dialogId);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /**
     * Log a reaction change event. Only logs reactions from OTHER users (not self).
     * Determines if this is an "add" or "remove" by comparing to previous state.
     *
     * @param dialogId   the dialog
     * @param messageId  the message
     * @param date       timestamp
     * @param reaction   emoji string
     * @param newCount   current total count for this reaction
     * @param userId     peer who reacted (0 if unknown)
     * @param selfUserId current user id — reactions from self are ignored
     */
    public static void logReaction(long dialogId, int messageId, int date, String reaction,
                                   int newCount, long userId, long selfUserId) {
        logReaction(legacyAccount(), dialogId, messageId, date, reaction, newCount, userId, selfUserId);
    }

    public static void logReaction(int account, long dialogId, int messageId, int date, String reaction,
                                   int newCount, long userId, long selfUserId) {
        if (!VeyraUIConfig.isChatTypeAllowedForReactionHistory(dialogId) || !VeyraScope.REACTIONS.isMessageInScope(account, dialogId, userId, true) || TextUtils.isEmpty(reaction)) {
            return;
        }
        // Ignore own reactions unless enabled in settings
        long currentSelfId = org.telegram.messenger.UserConfig.getInstance(account).getClientUserId();
        if (!VeyraUIConfig.reactionHistoryIncludeSelf) {
            if (selfUserId != 0 && userId == selfUserId) {
                return;
            }
            if (currentSelfId != 0 && userId == currentSelfId) {
                return;
            }
        }
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();
            String acc = String.valueOf(account);

            // Determine action: compare newCount to last logged count for this reaction
            String action = "add";
            Cursor lastCursor = db.rawQuery(
                    "SELECT count FROM " + REACTION_TABLE_NAME +
                            " WHERE dialog_id = ? AND message_id = ? AND reaction = ? AND account = ? ORDER BY id DESC LIMIT 1",
                    new String[]{String.valueOf(dialogId), String.valueOf(messageId), reaction, acc});
            if (lastCursor != null) {
                if (lastCursor.moveToFirst()) {
                    int lastCount = lastCursor.getInt(0);
                    if (newCount < lastCount) {
                        action = "remove";
                    }
                }
                lastCursor.close();
            }

            // Only log reactions when removed (user requirement)
            if (!"remove".equals(action)) {
                return;
            }

            // For user-specific reactions: avoid duplicate user+reaction entry for same action
            if (userId != 0) {
                Cursor c = db.rawQuery(
                        "SELECT COALESCE(action, 'add') FROM " + REACTION_TABLE_NAME +
                                " WHERE dialog_id = ? AND message_id = ? AND user_id = ? AND reaction = ? AND account = ? ORDER BY id DESC LIMIT 1",
                        new String[]{String.valueOf(dialogId), String.valueOf(messageId),
                                String.valueOf(userId), reaction, acc});
                if (c != null) {
                    if (c.moveToFirst()) {
                        String lastAction = c.getString(0);
                        c.close();
                        if (action.equals(lastAction)) {
                            return; // same action repeated by this user — skip
                        }
                    } else {
                        c.close();
                    }
                }
            }

            if (!trimReactions(db, account, dialogId, messageId)) {
                return;
            }

            ContentValues values = new ContentValues();
            values.put("account", account);
            values.put("dialog_id", dialogId);
            values.put("message_id", messageId);
            values.put("date", date);
            values.put("reaction", reaction);
            values.put("count", newCount);
            values.put("user_id", userId);
            values.put("action", action);
            values.put("logged_at", (int) (System.currentTimeMillis() / 1000L));
            db.insert(REACTION_TABLE_NAME, null, values);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void logReactionRemoved(long dialogId, int messageId, int date, String reaction,
                                          long userId, long selfUserId) {
        logReactionRemoved(legacyAccount(), dialogId, messageId, date, reaction, userId, selfUserId);
    }

    public static void logReactionRemoved(int account, long dialogId, int messageId, int date, String reaction,
                                          long userId, long selfUserId) {
        if (!VeyraUIConfig.isChatTypeAllowedForReactionHistory(dialogId) || !VeyraScope.REACTIONS.isMessageInScope(account, dialogId, userId, true) || TextUtils.isEmpty(reaction)) {
            return;
        }
        long currentSelfId = org.telegram.messenger.UserConfig.getInstance(account).getClientUserId();
        if (!VeyraUIConfig.reactionHistoryIncludeSelf) {
            if (selfUserId != 0 && userId == selfUserId) {
                return;
            }
            if (currentSelfId != 0 && userId == currentSelfId) {
                return;
            }
        }
        try {
            SQLiteDatabase db = getHelper(account).getWritableDatabase();
            if (!trimReactions(db, account, dialogId, messageId)) {
                return;
            }

            ContentValues values = new ContentValues();
            values.put("account", account);
            values.put("dialog_id", dialogId);
            values.put("message_id", messageId);
            values.put("date", date);
            values.put("reaction", reaction);
            values.put("count", 0);
            values.put("user_id", userId);
            values.put("action", "remove");
            values.put("logged_at", (int) (System.currentTimeMillis() / 1000L));
            db.insert(REACTION_TABLE_NAME, null, values);
            markReactionRemoved(account, dialogId, messageId);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // Stable text key for a reaction: the emoji itself, "d:<document id>" for custom emoji, a star for paid.
    public static String reactionKey(TLRPC.Reaction reaction) {
        if (reaction instanceof TLRPC.TL_reactionEmoji) {
            return ((TLRPC.TL_reactionEmoji) reaction).emoticon;
        } else if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            return "d:" + ((TLRPC.TL_reactionCustomEmoji) reaction).document_id;
        } else if (reaction instanceof TLRPC.TL_reactionPaid) {
            return "\u2B50";
        }
        return null;
    }

    // Returns the custom emoji document id of a key made by reactionKey, or 0.
    public static long customEmojiId(String key) {
        if (key != null && key.startsWith("d:")) {
            try {
                return Long.parseLong(key.substring(2));
            } catch (NumberFormatException ignore) {
            }
        }
        return 0;
    }

    private static boolean samePeerReaction(TLRPC.MessagePeerReaction a, TLRPC.MessagePeerReaction b) {
        return a != null && b != null && a.peer_id != null && b.peer_id != null
                && MessageObject.getPeerId(a.peer_id) == MessageObject.getPeerId(b.peer_id)
                && org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble.equalsTLReaction(a.reaction, b.reaction);
    }

    /**
     * Logs reactions that disappeared between two reaction states of a message. Called from
     * MessagesStorage.updateMessageReactions (storage queue) with the stored and the new state.
     * The reactor is known when they're in recent_reactions (small chats, or our own reaction);
     * otherwise one row records how many of that reaction were removed (user_id 0).
     */
    public static void logReactionsChange(int account, long dialogId, int messageId,
                                          TLRPC.MessageReactions old, TLRPC.MessageReactions neu) {
        if (old == null || neu == null || dialogId == 0 || messageId <= 0 || old.results == null || old.results.isEmpty()) {
            return;
        }
        if (!VeyraUIConfig.isReactionHistoryInScope(account, dialogId)) {
            return;
        }
        long selfId = org.telegram.messenger.UserConfig.getInstance(account).getClientUserId();
        int date = org.telegram.tgnet.ConnectionsManager.getInstance(account).getCurrentTime();
        try {
            for (int a = 0; a < old.results.size(); a++) {
                TLRPC.ReactionCount was = old.results.get(a);
                if (was == null || was.reaction == null) {
                    continue;
                }
                TLRPC.ReactionCount now = null;
                for (int b = 0; b < neu.results.size(); b++) {
                    TLRPC.ReactionCount rc = neu.results.get(b);
                    if (rc != null && org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble.equalsTLReaction(was.reaction, rc.reaction)) {
                        now = rc;
                        break;
                    }
                }
                int dropped = was.count - (now != null ? now.count : 0);
                if (dropped <= 0) {
                    continue;
                }
                String key = reactionKey(was.reaction);
                if (TextUtils.isEmpty(key)) {
                    continue;
                }
                ArrayList<Long> removedBy = new ArrayList<>();
                if (old.recent_reactions != null) {
                    for (int b = 0; b < old.recent_reactions.size(); b++) {
                        TLRPC.MessagePeerReaction pr = old.recent_reactions.get(b);
                        if (pr == null || pr.peer_id == null
                                || !org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble.equalsTLReaction(was.reaction, pr.reaction)) {
                            continue;
                        }
                        boolean stillThere = false;
                        if (neu.recent_reactions != null) {
                            for (int c = 0; c < neu.recent_reactions.size(); c++) {
                                if (samePeerReaction(pr, neu.recent_reactions.get(c))) {
                                    stillThere = true;
                                    break;
                                }
                            }
                        }
                        long peerId = MessageObject.getPeerId(pr.peer_id);
                        if (!stillThere && peerId != 0 && !removedBy.contains(peerId)) {
                            removedBy.add(peerId);
                        }
                    }
                }
                // Our own reaction: chosen before, not chosen now (min updates don't carry "chosen").
                if (!neu.min && was.chosen && (now == null || !now.chosen) && selfId != 0 && !removedBy.contains(selfId)) {
                    removedBy.add(0, selfId);
                }
                // A peer that dropped out of recent_reactions only counts while the total really fell.
                int logged = 0;
                for (int b = 0; b < removedBy.size() && logged < dropped; b++) {
                    long peerId = removedBy.get(b);
                    if (peerId == selfId && !VeyraUIConfig.reactionHistoryIncludeSelf) {
                        logged++;
                        continue;
                    }
                    insertRemovedReaction(account, dialogId, messageId, date, key, 1, peerId);
                    logged++;
                }
                if (logged < dropped) {
                    insertRemovedReaction(account, dialogId, messageId, date, key, dropped - logged, 0);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void insertRemovedReaction(int account, long dialogId, int messageId, int date, String reaction, int count, long userId) {
        if (userId > 0 && !VeyraScope.REACTIONS.isMessageInScope(account, dialogId, userId, true)) {
            return; // bots are never logged
        }
        SQLiteDatabase db = getHelper(account).getWritableDatabase();
        if (!trimReactions(db, account, dialogId, messageId)) {
            return;
        }
        ContentValues values = new ContentValues();
        values.put("account", account);
        values.put("dialog_id", dialogId);
        values.put("message_id", messageId);
        values.put("date", date);
        values.put("reaction", reaction);
        values.put("count", count);
        values.put("user_id", userId);
        values.put("action", "remove");
        values.put("logged_at", (int) (System.currentTimeMillis() / 1000L));
        db.insert(REACTION_TABLE_NAME, null, values);
        markReactionRemoved(account, dialogId, messageId);
    }

    // Context-menu label for a message's Veyra history screen, or null when there's nothing to show.
    public static String getHistoryMenuLabel(int account, MessageObject msg) {
        if (msg == null || msg.getId() <= 0) {
            return null;
        }
        long did = msg.getDialogId();
        int mid = msg.getId();
        // Only when an earlier version was actually saved and differs from the message as it is now: an
        // "edited" mark alone (edit made before Veyra saw the message, or out of scope) has nothing to show.
        if (hasVisibleHistory(account, msg)) {
            return "Edit History";
        }
        if (hasReactionHistory(account, did, mid)) {
            return "Reaction History";
        }
        return null;
    }

    // True when a saved earlier version differs from the current message in text or media.
    public static boolean hasVisibleHistory(int account, MessageObject msg) {
        if (!VeyraUIConfig.editHistoryEnabled || msg == null || msg.messageOwner == null) {
            return false;
        }
        long dialogId = msg.getDialogId();
        String currentText = msg.messageOwner.message != null ? msg.messageOwner.message : "";
        long currentMedia = mediaKey(msg.messageOwner);
        try {
            SQLiteDatabase db = getHelper(account).getReadableDatabase();
            Cursor cursor = db.rawQuery("SELECT text, data FROM " + TABLE_NAME + " WHERE (dialog_id = ? OR dialog_id = ?) AND message_id = ?" + accountClause(account),
                    withAccount(account, String.valueOf(dialogId), String.valueOf(-dialogId), String.valueOf(msg.getId())));
            if (cursor == null) {
                return false;
            }
            try {
                while (cursor.moveToNext()) {
                    String text = cursor.getString(0);
                    if (!currentText.equals(text != null ? text : "")) {
                        return true;
                    }
                    byte[] data = cursor.isNull(1) ? null : cursor.getBlob(1);
                    if (data != null && data.length > 0) {
                        TLRPC.Message old = deserialize(data);
                        if (old != null && mediaKey(old) != currentMedia) {
                            return true;
                        }
                    }
                }
            } finally {
                cursor.close();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    private static TLRPC.Message deserialize(byte[] data) {
        try {
            NativeByteBuffer buffer = new NativeByteBuffer(data.length);
            buffer.writeBytes(data);
            buffer.position(0);
            TLRPC.Message message = TLRPC.Message.TLdeserialize(buffer, buffer.readInt32(false), false);
            buffer.reuse();
            return message;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    // Identifies a message's attachment: the photo or document id, 0 for none (or a kind without one).
    private static long mediaKey(TLRPC.Message message) {
        TLRPC.MessageMedia media = message.media;
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty) {
            return 0;
        }
        if (media.photo != null) {
            return media.photo.id;
        }
        if (media.document != null) {
            return media.document.id;
        }
        if (media instanceof TLRPC.TL_messageMediaWebPage) {
            return 0; // a link preview isn't part of what was edited
        }
        return media.getClass().getName().hashCode();
    }

    // Applies the per-message reaction limit. Returns false when the limit is reached and oldest rows are kept.
    private static boolean trimReactions(SQLiteDatabase db, int account, long dialogId, int messageId) {
        Cursor countCursor = db.rawQuery("SELECT COUNT(*) FROM " + REACTION_TABLE_NAME +
                " WHERE dialog_id = ? AND message_id = ? AND account = ?",
                new String[]{String.valueOf(dialogId), String.valueOf(messageId), String.valueOf(account)});
        int total = 0;
        if (countCursor != null) {
            if (countCursor.moveToFirst()) total = countCursor.getInt(0);
            countCursor.close();
        }
        int limit = Math.max(5, Math.min(100, VeyraUIConfig.reactionHistoryLimit));
        boolean dropOldest = VeyraUIConfig.reactionHistoryDropOldest;
        if (total >= limit) {
            if (dropOldest) {
                db.execSQL("DELETE FROM " + REACTION_TABLE_NAME +
                        " WHERE id IN (SELECT id FROM " + REACTION_TABLE_NAME +
                        " WHERE dialog_id = ? AND message_id = ? AND account = ? ORDER BY id ASC LIMIT ?)",
                        new Object[]{dialogId, messageId, account, total - limit + 1});
            } else {
                return false;
            }
        }
        return true;
    }

    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Set<Integer>>> removedReactionMessages = new ConcurrentHashMap<>();

    private static ConcurrentHashMap<Long, Set<Integer>> getRemovedReactions(int account) {
        ConcurrentHashMap<Long, Set<Integer>> map = removedReactionMessages.get(account);
        if (map == null) {
            map = new ConcurrentHashMap<>();
            ConcurrentHashMap<Long, Set<Integer>> old = removedReactionMessages.putIfAbsent(account, map);
            if (old != null) {
                map = old;
            }
        }
        return map;
    }

    private static void clearRemovedReactions(int account) {
        if (account == ACCOUNT_ANY) {
            removedReactionMessages.clear();
        } else {
            removedReactionMessages.remove(account);
        }
    }

    private static void clearRemovedReactions(int account, long dialogId) {
        if (account == ACCOUNT_ANY) {
            for (ConcurrentHashMap<Long, Set<Integer>> map : removedReactionMessages.values()) {
                map.remove(dialogId);
            }
        } else {
            getRemovedReactions(account).remove(dialogId);
        }
    }

    private static void unmarkReactionRemovedForMap(ConcurrentHashMap<Long, Set<Integer>> map, long dialogId, int messageId) {
        if (map == null) return;
        Set<Integer> s1 = map.get(dialogId);
        if (s1 != null) s1.remove(messageId);
        if (dialogId != 0) {
            Set<Integer> s2 = map.get(-dialogId);
            if (s2 != null) s2.remove(messageId);
        }
    }

    private static void unmarkReactionRemoved(int account, long dialogId, int messageId) {
        if (account == ACCOUNT_ANY) {
            for (ConcurrentHashMap<Long, Set<Integer>> map : removedReactionMessages.values()) {
                unmarkReactionRemovedForMap(map, dialogId, messageId);
            }
        } else {
            unmarkReactionRemovedForMap(getRemovedReactions(account), dialogId, messageId);
        }
    }

    private static void unmarkReactionRemovedUpToForSet(Set<Integer> set, int maxMessageId) {
        if (set == null) return;
        synchronized (set) {
            java.util.Iterator<Integer> it = set.iterator();
            while (it.hasNext()) {
                Integer mid = it.next();
                if (mid != null && mid > 0 && mid <= maxMessageId) {
                    it.remove();
                }
            }
        }
    }

    private static void unmarkReactionRemovedUpTo(int account, long dialogId, int maxMessageId) {
        if (account == ACCOUNT_ANY) {
            for (ConcurrentHashMap<Long, Set<Integer>> map : removedReactionMessages.values()) {
                unmarkReactionRemovedUpToForSet(map.get(dialogId), maxMessageId);
                if (dialogId != 0) unmarkReactionRemovedUpToForSet(map.get(-dialogId), maxMessageId);
            }
        } else {
            ConcurrentHashMap<Long, Set<Integer>> map = getRemovedReactions(account);
            unmarkReactionRemovedUpToForSet(map.get(dialogId), maxMessageId);
            if (dialogId != 0) unmarkReactionRemovedUpToForSet(map.get(-dialogId), maxMessageId);
        }
    }

    public static void markReactionRemoved(long dialogId, int messageId) {
        markReactionRemoved(legacyAccount(), dialogId, messageId);
    }

    public static void markReactionRemoved(int account, long dialogId, int messageId) {
        ConcurrentHashMap<Long, Set<Integer>> map = getRemovedReactions(account);
        Set<Integer> set = map.get(dialogId);
        if (set == null) {
            set = java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());
            Set<Integer> old = map.putIfAbsent(dialogId, set);
            if (old != null) {
                set = old;
            }
        }
        set.add(messageId);
    }

    private static boolean isReactionRemovedCached(int account, long dialogId, int messageId) {
        if (account == ACCOUNT_ANY) {
            for (ConcurrentHashMap<Long, Set<Integer>> map : removedReactionMessages.values()) {
                Set<Integer> set = map.get(dialogId);
                if (set != null && set.contains(messageId)) {
                    return true;
                }
            }
            return false;
        }
        ConcurrentHashMap<Long, Set<Integer>> map = removedReactionMessages.get(account);
        Set<Integer> set = map != null ? map.get(dialogId) : null;
        return set != null && set.contains(messageId);
    }

    public static List<ReactionEntry> getReactionHistory(long dialogId, int messageId) {
        return getReactionHistory(ACCOUNT_ANY, dialogId, messageId);
    }

    public static List<ReactionEntry> getReactionHistory(int account, long dialogId, int messageId) {
        List<ReactionEntry> list = new ArrayList<>();
        if (!VeyraUIConfig.reactionHistoryEnabled) {
            return list;
        }
        try {
            SQLiteDatabase db = getHelper(account).getReadableDatabase();
            Cursor cursor = db.rawQuery("SELECT date, reaction, count, user_id, COALESCE(action,'add') FROM " +
                    REACTION_TABLE_NAME + " WHERE dialog_id = ? AND message_id = ?" + accountClause(account) + " ORDER BY id ASC",
                    withAccount(account, String.valueOf(dialogId), String.valueOf(messageId)));
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    int date = cursor.getInt(0);
                    String reaction = cursor.getString(1);
                    int count = cursor.getInt(2);
                    long userId = cursor.getLong(3);
                    String action = cursor.getString(4);
                    list.add(new ReactionEntry(dialogId, messageId, date, reaction, count, userId, action));
                }
                cursor.close();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return list;
    }

    public static boolean hasReactionHistory(long dialogId, int messageId) {
        return hasReactionHistory(ACCOUNT_ANY, dialogId, messageId);
    }

    public static boolean hasReactionHistory(int account, long dialogId, int messageId) {
        if (!VeyraUIConfig.reactionHistoryEnabled) {
            return false;
        }
        if (isReactionRemovedCached(account, dialogId, messageId)) {
            return true;
        }
        try {
            SQLiteDatabase db = getHelper(account).getReadableDatabase();
            Cursor cursor = db.rawQuery("SELECT 1 FROM " + REACTION_TABLE_NAME +
                    " WHERE dialog_id = ? AND message_id = ? AND action = 'remove'" + accountClause(account) + " LIMIT 1",
                    withAccount(account, String.valueOf(dialogId), String.valueOf(messageId)));
            boolean exists = cursor != null && cursor.moveToFirst();
            if (cursor != null) cursor.close();
            if (exists && account != ACCOUNT_ANY) {
                markReactionRemoved(account, dialogId, messageId);
            }
            return exists;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }
}
