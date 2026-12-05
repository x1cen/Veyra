package org.veyra.client;

import android.content.ContentValues;
import android.database.Cursor;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

// Veyra: export and import of the Veyra database as one .zip file.
//
// Contents: manifest.json, settings.json (as VeyraSettingsBackup writes it) and accounts/<user id>.db
// for every logged-in account. Each account file holds the kept deleted messages, chats deleted for
// both sides, the Action Log, and the edit and reaction history of that account.
// Not included: media files of kept messages (they stay in Telegram's cache) and anything from
// veyra_credentials_* (API ID/hash, identity).
//
// Import merges: rows already on the device are kept, rows from the file are added, duplicates
// are skipped. An account's data is only imported into the account with the same user id, because
// message ids of private chats are only valid inside one account.
public final class VeyraDatabaseBackup {

    public static final String FORMAT = "veyra-database";
    public static final int VERSION = 1;

    private static final String GROUP_LOG_COLUMNS = "gid, date, type, actor, actor_name, target, target_name, mid, old_value, new_value, extra";
    private static final String REACTION_COLUMNS = "did, mid, date, reactor, reaction, op, count, msg_out, preview, logged_at";
    private static final String[] VEYRA_TABLES = {
            "veyra_deleted_index", "veyra_deleted_messages", "veyra_deleted_chats", "veyra_action_profile",
            "veyra_deleted_times"
    };
    private static final Pattern ACCOUNT_ENTRY = Pattern.compile("accounts/(\\d{1,20})\\.db");
    private static final long MAX_TEXT_ENTRY = 8L * 1024 * 1024;

    public static final class Result {
        public int accounts;
        public int skippedAccounts;
        public boolean settingsRestored;
    }

    private VeyraDatabaseBackup() {
    }

    // ---- export ----

    // Call on a background thread.
    public static int exportTo(OutputStream out) throws Exception {
        File dir = tempDir("veyra_db_export");
        try {
            JSONArray accounts = new JSONArray();
            ZipOutputStream zip = new ZipOutputStream(out);
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                UserConfig uc = UserConfig.getInstance(a);
                if (!uc.isClientActivated()) {
                    continue;
                }
                long userId = uc.getClientUserId();
                File file = new File(dir, userId + ".db");
                exportAccount(a, file);
                JSONObject acc = new JSONObject();
                acc.put("userId", userId);
                acc.put("file", "accounts/" + userId + ".db");
                accounts.put(acc);
                zip.putNextEntry(new ZipEntry("accounts/" + userId + ".db"));
                try (InputStream in = new FileInputStream(file)) {
                    copy(in, zip, Long.MAX_VALUE);
                }
                zip.closeEntry();
            }
            JSONObject manifest = new JSONObject();
            manifest.put("format", FORMAT);
            manifest.put("version", VERSION);
            manifest.put("app", VeyraUpdater.currentVersionLabel());
            manifest.put("created", System.currentTimeMillis());
            manifest.put("accounts", accounts);
            putText(zip, "manifest.json", manifest.toString(2));
            putText(zip, "settings.json", VeyraSettingsBackup.exportJson());
            zip.finish();
            zip.flush();
            return accounts.length();
        } finally {
            deleteRecursive(dir);
        }
    }

    private static void exportAccount(int account, File file) throws Exception {
        // Writes queued by the Action Log go in first.
        CountDownLatch flushed = new CountDownLatch(1);
        VeyraActionLog.flush(flushed::countDown);
        flushed.await(10, TimeUnit.SECONDS);
        CountDownLatch groupFlushed = new CountDownLatch(1);
        VeyraGroupLog.flush(groupFlushed::countDown);
        groupFlushed.await(10, TimeUnit.SECONDS);
        CountDownLatch reactionsFlushed = new CountDownLatch(1);
        VeyraReactions.flush(reactionsFlushed::countDown);
        reactionsFlushed.await(10, TimeUnit.SECONDS);
        VeyraReactions.count(account, 0); // moves rows of the older reaction tables here first

        file.delete();
        Boolean ok = VeyraDatabase.getInstance(account).runLocked(db -> {
            try {
                VeyraActionLog.ensureTables(db);
                VeyraGroupLog.ensureTables(db);
                VeyraReactions.ensureTables(db);
                db.executeFast("ATTACH DATABASE '" + quote(file.getAbsolutePath()) + "' AS ex").stepThis().dispose();
                try {
                    for (String t : VEYRA_TABLES) {
                        db.executeFast("CREATE TABLE ex." + t + " AS SELECT * FROM main." + t).stepThis().dispose();
                    }
                    db.executeFast("CREATE TABLE ex.veyra_action_log AS SELECT uid, date, type, mid, old_value, new_value, extra FROM main.veyra_action_log").stepThis().dispose();
                    db.executeFast("CREATE TABLE ex.veyra_group_log AS SELECT " + GROUP_LOG_COLUMNS + " FROM main.veyra_group_log").stepThis().dispose();
                    db.executeFast("CREATE TABLE ex.veyra_reactions AS SELECT " + REACTION_COLUMNS + " FROM main.veyra_reactions").stepThis().dispose();
                } finally {
                    db.executeFast("DETACH DATABASE ex").stepThis().dispose();
                }
                return true;
            } catch (Throwable t) {
                FileLog.e(t);
                return false;
            }
        });
        if (ok == null || !ok) {
            throw new IllegalStateException("Couldn't read the Veyra database");
        }

        SQLiteDatabase ex = new SQLiteDatabase(file.getPath());
        try {
            ex.executeFast("CREATE TABLE IF NOT EXISTS edit_history (dialog_id INTEGER, message_id INTEGER, date INTEGER, text TEXT, data BLOB)").stepThis().dispose();
            ex.executeFast("CREATE TABLE IF NOT EXISTS reaction_history (dialog_id INTEGER, message_id INTEGER, date INTEGER, reaction TEXT, count INTEGER, user_id INTEGER, action TEXT)").stepThis().dispose();
            android.database.sqlite.SQLiteDatabase adb = VeyraEditHistoryManager.getWritableDatabase(account);
            String[] arg = {String.valueOf(account)};
            ex.beginTransaction();
            SQLitePreparedStatement st = ex.executeFast("INSERT INTO edit_history VALUES (?, ?, ?, ?, ?)");
            try (Cursor c = adb.rawQuery("SELECT dialog_id, message_id, date, text, data FROM " + VeyraEditHistoryManager.editTableName() + " WHERE account = ?", arg)) {
                while (c.moveToNext()) {
                    st.requery();
                    st.bindLong(1, c.getLong(0));
                    st.bindInteger(2, c.getInt(1));
                    st.bindInteger(3, c.getInt(2));
                    bindString(st, 4, c.isNull(3) ? null : c.getString(3));
                    byte[] blob = c.isNull(4) ? null : c.getBlob(4);
                    if (blob == null || blob.length == 0) {
                        st.bindNull(5);
                    } else {
                        ByteBuffer buf = ByteBuffer.allocateDirect(blob.length);
                        buf.put(blob);
                        buf.rewind();
                        st.bindByteBuffer(5, buf);
                    }
                    st.step();
                }
            } finally {
                st.dispose();
            }
            st = ex.executeFast("INSERT INTO reaction_history VALUES (?, ?, ?, ?, ?, ?, ?)");
            try (Cursor c = adb.rawQuery("SELECT dialog_id, message_id, date, reaction, count, user_id, action FROM " + VeyraEditHistoryManager.reactionTableName() + " WHERE account = ?", arg)) {
                while (c.moveToNext()) {
                    st.requery();
                    st.bindLong(1, c.getLong(0));
                    st.bindInteger(2, c.getInt(1));
                    st.bindInteger(3, c.getInt(2));
                    bindString(st, 4, c.isNull(3) ? null : c.getString(3));
                    st.bindInteger(5, c.getInt(4));
                    st.bindLong(6, c.getLong(5));
                    bindString(st, 7, c.isNull(6) ? null : c.getString(6));
                    st.step();
                }
            } finally {
                st.dispose();
            }
            ex.commitTransaction();
        } finally {
            ex.close();
        }
    }

    // ---- import ----

    // Reads the file without changing anything. Throws when it isn't a Veyra database backup.
    public static final class BackupFile {
        File dir;
        JSONObject manifest;
        String settings;

        public boolean hasSettings() {
            return settings != null;
        }

        public int accountCount() {
            JSONArray arr = manifest.optJSONArray("accounts");
            return arr != null ? arr.length() : 0;
        }

        public int matchingAccounts() {
            int n = 0;
            JSONArray arr = manifest.optJSONArray("accounts");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && localAccountFor(o.optLong("userId")) >= 0) {
                    n++;
                }
            }
            return n;
        }

        public void discard() {
            deleteRecursive(dir);
        }
    }

    public static BackupFile read(InputStream input) throws Exception {
        BackupFile p = new BackupFile();
        p.dir = tempDir("veyra_db_import");
        boolean ok = false;
        try (ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry e;
            String manifestText = null;
            while ((e = zip.getNextEntry()) != null) {
                String name = e.getName();
                if (e.isDirectory() || name == null) {
                    continue;
                }
                if (name.equals("manifest.json")) {
                    manifestText = readText(zip);
                } else if (name.equals("settings.json")) {
                    p.settings = readText(zip);
                } else {
                    java.util.regex.Matcher m = ACCOUNT_ENTRY.matcher(name);
                    if (m.matches()) {
                        // Only the digits of the name are used, so the entry can't point outside the folder.
                        try (OutputStream out = new FileOutputStream(new File(p.dir, m.group(1) + ".db"))) {
                            copy(zip, out, Long.MAX_VALUE);
                        }
                    }
                }
                zip.closeEntry();
            }
            if (manifestText == null) {
                throw new IllegalArgumentException("Not a Veyra database backup");
            }
            p.manifest = new JSONObject(manifestText);
            if (!FORMAT.equals(p.manifest.optString("format"))) {
                throw new IllegalArgumentException("Not a Veyra database backup");
            }
            if (p.manifest.optInt("version", 0) > VERSION) {
                throw new IllegalArgumentException("This backup was made by a newer Veyra version");
            }
            ok = true;
            return p;
        } finally {
            if (!ok) {
                p.discard();
            }
        }
    }

    // Call on a background thread. Discards the package when done.
    public static Result apply(BackupFile p, boolean withSettings) throws Exception {
        Result result = new Result();
        try {
            JSONArray arr = p.manifest.optJSONArray("accounts");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                long userId = o.optLong("userId");
                int account = localAccountFor(userId);
                File file = new File(p.dir, userId + ".db");
                if (account < 0 || !file.exists()) {
                    result.skippedAccounts++;
                    continue;
                }
                importAccount(account, file);
                result.accounts++;
            }
            if (withSettings && p.settings != null) {
                VeyraSettingsBackup.importJson(p.settings);
                result.settingsRestored = true;
            }
            return result;
        } finally {
            p.discard();
        }
    }

    private static int localAccountFor(long userId) {
        if (userId == 0) return -1;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig uc = UserConfig.getInstance(a);
            if (uc.isClientActivated() && uc.getClientUserId() == userId) {
                return a;
            }
        }
        return -1;
    }

    private static void importAccount(int account, File file) throws Exception {
        Boolean ok = VeyraDatabase.getInstance(account).runLocked(db -> {
            try {
                VeyraActionLog.ensureTables(db);
                VeyraGroupLog.ensureTables(db);
                VeyraReactions.ensureTables(db);
                db.executeFast("ATTACH DATABASE '" + quote(file.getAbsolutePath()) + "' AS bk").stepThis().dispose();
                try {
                    for (String t : VEYRA_TABLES) {
                        if (hasTable(db, t)) {
                            db.executeFast("INSERT OR IGNORE INTO main." + t + " SELECT * FROM bk." + t).stepThis().dispose();
                        }
                    }
                    if (hasTable(db, "veyra_action_log")) {
                        db.executeFast("INSERT INTO main.veyra_action_log (uid, date, type, mid, old_value, new_value, extra) "
                                + "SELECT b.uid, b.date, b.type, b.mid, b.old_value, b.new_value, b.extra FROM bk.veyra_action_log b "
                                + "WHERE NOT EXISTS (SELECT 1 FROM main.veyra_action_log m WHERE m.uid = b.uid AND m.date = b.date "
                                + "AND m.type = b.type AND m.mid = b.mid AND m.new_value IS b.new_value)").stepThis().dispose();
                    }
                    if (hasTable(db, "veyra_group_log")) {
                        db.executeFast("INSERT INTO main.veyra_group_log (" + GROUP_LOG_COLUMNS + ") "
                                + "SELECT " + GROUP_LOG_COLUMNS.replace("gid,", "b.gid,") + " FROM bk.veyra_group_log b "
                                + "WHERE NOT EXISTS (SELECT 1 FROM main.veyra_group_log m WHERE m.gid = b.gid AND m.date = b.date "
                                + "AND m.type = b.type AND m.mid = b.mid AND m.target = b.target AND m.new_value IS b.new_value)").stepThis().dispose();
                    }
                    // Backups made before reactions had their own table carry them in reaction_history and the
                    // Action Log's rows; VeyraReactions moves those over after the import (resetCache).
                    if (hasTable(db, "veyra_reactions")) {
                        db.executeFast("INSERT INTO main.veyra_reactions (" + REACTION_COLUMNS + ") "
                                + "SELECT " + REACTION_COLUMNS.replace("did,", "b.did,") + " FROM bk.veyra_reactions b "
                                + "WHERE NOT EXISTS (SELECT 1 FROM main.veyra_reactions m WHERE m.did = b.did AND m.mid = b.mid AND m.date = b.date "
                                + "AND m.reactor = b.reactor AND m.reaction IS b.reaction AND m.op = b.op)").stepThis().dispose();
                    }
                } finally {
                    db.executeFast("DETACH DATABASE bk").stepThis().dispose();
                }
                return true;
            } catch (Throwable t) {
                FileLog.e(t);
                return false;
            }
        });
        if (ok == null || !ok) {
            throw new IllegalStateException("Couldn't write the Veyra database");
        }

        importHistory(account, file);

        // Bring the kept messages back into Telegram's own storage and memory, then refresh the chats.
        CountDownLatch done = new CountDownLatch(1);
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                VeyraDatabase vdb = VeyraDatabase.getInstance(account);
                vdb.loadAllIntoMemory();
                vdb.restoreDeletedMessagesToStorage(account, storage.getDatabase());
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                done.countDown();
            }
        });
        done.await(2, TimeUnit.MINUTES);
        VeyraActionLog.resetCache(account);
        VeyraReactions.resetCache(account);
        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
        });
    }

    private static void importHistory(int account, File file) throws Exception {
        SQLiteDatabase src = new SQLiteDatabase(file.getPath());
        android.database.sqlite.SQLiteDatabase adb = VeyraEditHistoryManager.getWritableDatabase(account);
        String edits = VeyraEditHistoryManager.editTableName();
        String reactions = VeyraEditHistoryManager.reactionTableName();
        String acc = String.valueOf(account);
        adb.beginTransaction();
        try {
            if (src.tableExists("edit_history")) {
                SQLiteCursor c = src.queryFinalized("SELECT dialog_id, message_id, date, text, data FROM edit_history");
                try {
                    while (c.next()) {
                        long did = c.longValue(0);
                        int mid = c.intValue(1);
                        int date = c.intValue(2);
                        String text = c.isNull(3) ? null : c.stringValue(3);
                        byte[] data = c.isNull(4) ? null : c.byteArrayValue(4);
                        String where = "account = ? AND dialog_id = ? AND message_id = ? AND date = ? AND " + (text == null ? "text IS NULL" : "text = ?");
                        String[] args = text == null
                                ? new String[]{acc, String.valueOf(did), String.valueOf(mid), String.valueOf(date)}
                                : new String[]{acc, String.valueOf(did), String.valueOf(mid), String.valueOf(date), text};
                        if (exists(adb, edits, where, args)) continue;
                        ContentValues cv = new ContentValues();
                        cv.put("account", account);
                        cv.put("dialog_id", did);
                        cv.put("message_id", mid);
                        cv.put("date", date);
                        cv.put("text", text);
                        if (data != null) cv.put("data", data);
                        adb.insert(edits, null, cv);
                    }
                } finally {
                    c.dispose();
                }
            }
            if (src.tableExists("reaction_history")) {
                SQLiteCursor c = src.queryFinalized("SELECT dialog_id, message_id, date, reaction, count, user_id, action FROM reaction_history");
                try {
                    while (c.next()) {
                        long did = c.longValue(0);
                        int mid = c.intValue(1);
                        int date = c.intValue(2);
                        String reaction = c.isNull(3) ? "" : c.stringValue(3);
                        int count = c.intValue(4);
                        long userId = c.longValue(5);
                        String action = c.isNull(6) ? "add" : c.stringValue(6);
                        String where = "account = ? AND dialog_id = ? AND message_id = ? AND date = ? AND reaction = ? AND user_id = ?";
                        String[] args = {acc, String.valueOf(did), String.valueOf(mid), String.valueOf(date), reaction, String.valueOf(userId)};
                        if (exists(adb, reactions, where, args)) continue;
                        ContentValues cv = new ContentValues();
                        cv.put("account", account);
                        cv.put("dialog_id", did);
                        cv.put("message_id", mid);
                        cv.put("date", date);
                        cv.put("reaction", reaction);
                        cv.put("count", count);
                        cv.put("user_id", userId);
                        cv.put("action", action);
                        adb.insert(reactions, null, cv);
                    }
                } finally {
                    c.dispose();
                }
            }
            adb.setTransactionSuccessful();
        } finally {
            adb.endTransaction();
            src.close();
        }
    }

    // ---- helpers ----

    private static boolean hasTable(SQLiteDatabase db, String table) throws Exception {
        SQLiteCursor c = db.queryFinalized("SELECT 1 FROM bk.sqlite_master WHERE type = 'table' AND name = ?", table);
        try {
            return c.next();
        } finally {
            c.dispose();
        }
    }

    private static boolean exists(android.database.sqlite.SQLiteDatabase db, String table, String where, String[] args) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM " + table + " WHERE " + where + " LIMIT 1", args)) {
            return c.moveToFirst();
        }
    }

    private static void bindString(SQLitePreparedStatement st, int index, String value) throws Exception {
        if (value == null) {
            st.bindNull(index);
        } else {
            st.bindString(index, value);
        }
    }

    private static String quote(String path) {
        return path.replace("'", "''");
    }

    private static File tempDir(String name) {
        File dir = new File(ApplicationLoader.applicationContext.getCacheDir(), name);
        deleteRecursive(dir);
        dir.mkdirs();
        return dir;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    private static void putText(ZipOutputStream zip, String name, String text) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String readText(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        copy(in, buf, MAX_TEXT_ENTRY);
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void copy(InputStream in, OutputStream out, long limit) throws Exception {
        byte[] chunk = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(chunk)) > 0) {
            total += n;
            if (total > limit) {
                throw new IllegalArgumentException("Backup entry too large");
            }
            out.write(chunk, 0, n);
        }
    }
}
