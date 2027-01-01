package org.veyra.client;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.text.TextUtils;
import android.util.Base64;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

// Veyra: imports a Telethon or Pyrogram (.session SQLite or StringSession) account via `/veyra import`
// and activates it directly in an unused Veyra account slot without restarting the app.
public final class VeyraSessionImporter {

    private static final int AUTH_KEY_LENGTH = 256;
    private static final long MAX_SESSION_FILE_BYTES = 32L * 1024L * 1024L;
    private static final long MAX_STRING_FILE_BYTES = 64L * 1024L;
    private static final long DOWNLOAD_TIMEOUT_SEC = 30L;
    private static final long VERIFY_TIMEOUT_MS = 25_000L;

    private static final byte[] SQLITE_MAGIC = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
    private static final Set<String> TEST_DC_IPS = new HashSet<>(Arrays.asList(
            "149.154.175.10",
            "149.154.175.40",
            "149.154.167.40",
            "149.154.175.117"
    ));

    private static final AtomicBoolean IMPORTING = new AtomicBoolean(false);

    private VeyraSessionImporter() {
    }

    private static final class ParsedSession {
        final String format;
        final int dcId;
        final byte[] authKey;
        final boolean testMode;
        final long userId;
        final boolean isBot;

        ParsedSession(String format, int dcId, byte[] authKey, boolean testMode, long userId, boolean isBot) {
            this.format = format;
            this.dcId = dcId;
            this.authKey = authKey;
            this.testMode = testMode;
            this.userId = userId;
            this.isBot = isBot;
        }
    }

    private static final class ParseResult {
        final ParsedSession session;
        final String error;

        private ParseResult(ParsedSession session, String error) {
            this.session = session;
            this.error = error;
        }

        static ParseResult ok(ParsedSession session) {
            return new ParseResult(session, null);
        }

        static ParseResult fail(String error) {
            return new ParseResult(null, error);
        }
    }

    public static void handleCommand(
            int sourceAccount,
            BaseFragment fragment,
            String rawStr,
            int afterCmd,
            MessageObject replyingMessageObject
    ) {
        String inlineArg = afterCmd < rawStr.length() ? rawStr.substring(afterCmd).trim() : "";

        if (inlineArg.isEmpty() && replyingMessageObject == null) {
            showInfo(fragment, "Reply to a Telethon or Pyrogram .session file with /veyra import");
            return;
        }

        if (!IMPORTING.compareAndSet(false, true)) {
            showInfo(fragment, "Session import is already in progress");
            return;
        }

        final int slot = findFreeAccountSlot();
        if (slot < 0) {
            IMPORTING.set(false);
            showError(fragment, "Account limit reached (" + UserConfig.MAX_ACCOUNT_COUNT + " accounts)");
            return;
        }

        showInfo(fragment, "Importing session…");

        Utilities.globalQueue.postRunnable(() -> {
            try {
                ParseResult parsed;
                if (!inlineArg.isEmpty()) {
                    parsed = parseStringSessionFromText(inlineArg);
                } else {
                    parsed = extractSessionFromMessage(sourceAccount, replyingMessageObject);
                }

                if (parsed.session == null) {
                    IMPORTING.set(false);
                    showError(fragment, parsed.error != null ? parsed.error : "Invalid or unsupported session");
                    return;
                }

                ParsedSession session = parsed.session;
                if (session.isBot) {
                    IMPORTING.set(false);
                    showError(fragment, "Bot sessions are not supported");
                    return;
                }
                if (session.dcId < 1 || session.dcId > 5 || session.authKey == null || session.authKey.length != AUTH_KEY_LENGTH) {
                    IMPORTING.set(false);
                    showError(fragment, "Invalid session DC or auth key");
                    return;
                }

                // Fast duplicate check when session carries user_id (Pyrogram).
                if (session.userId > 0) {
                    int existingSlot = findExistingUserSlot(session.userId);
                    if (existingSlot >= 0) {
                        IMPORTING.set(false);
                        showInfo(fragment, "Account is already in your accounts list");
                        return;
                    }
                }

                verifyAndActivate(sourceAccount, fragment, slot, session);
            } catch (Throwable t) {
                FileLog.e("VeyraSessionImporter: import failed", t);
                IMPORTING.set(false);
                showError(fragment, "Session import failed");
            }
        });
    }

    private static ParseResult extractSessionFromMessage(int sourceAccount, MessageObject msg) {
        if (msg == null || msg.messageOwner == null) {
            return ParseResult.fail("Reply to a Telethon or Pyrogram .session file");
        }

        TLRPC.Document doc = msg.getDocument();
        if (doc == null && msg.messageOwner.media instanceof TLRPC.TL_messageMediaDocument) {
            doc = msg.messageOwner.media.document;
        }

        if (doc != null) {
            if (doc.size > MAX_SESSION_FILE_BYTES) {
                return ParseResult.fail("File is too large to be a session file");
            }
            File localFile = resolveExistingFile(sourceAccount, msg, doc);
            if (localFile == null) {
                localFile = downloadDocumentSync(sourceAccount, msg, doc);
            }
            if (localFile == null || !localFile.exists() || localFile.length() == 0) {
                return ParseResult.fail("Couldn't download the session file");
            }
            return parseSessionFile(localFile);
        }

        // Also support replying to a text message containing a Telethon/Pyrogram StringSession.
        String text = null;
        if (!TextUtils.isEmpty(msg.messageOwner.message)) {
            text = msg.messageOwner.message;
        } else if (msg.messageText != null) {
            text = msg.messageText.toString();
        }
        if (!TextUtils.isEmpty(text)) {
            return parseStringSessionFromText(text);
        }

        return ParseResult.fail("Replied message has no session file or string");
    }

    private static File resolveExistingFile(int account, MessageObject msg, TLRPC.Document doc) {
        FileLoader fl = FileLoader.getInstance(account);
        File file = fl.getPathToMessage(msg.messageOwner);
        if (file != null && file.exists() && file.length() > 0) {
            return file;
        }
        if (!TextUtils.isEmpty(msg.messageOwner.attachPath)) {
            File attach = new File(msg.messageOwner.attachPath);
            if (attach.exists() && attach.length() > 0) {
                return attach;
            }
        }
        if (doc != null) {
            File byDoc = fl.getPathToAttach(doc);
            if (byDoc != null && byDoc.exists() && byDoc.length() > 0) {
                return byDoc;
            }
        }
        return null;
    }

    private static File downloadDocumentSync(int account, MessageObject msg, TLRPC.Document doc) {
        final String expectedName = FileLoader.getAttachFileName(doc);
        if (TextUtils.isEmpty(expectedName)) {
            return null;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final NotificationCenter.NotificationCenterDelegate delegate = (id, acc, args) -> {
            if (id == NotificationCenter.fileLoaded || id == NotificationCenter.fileLoadFailed) {
                if (args != null && args.length > 0 && args[0] instanceof String) {
                    if (expectedName.equals(args[0])) {
                        latch.countDown();
                    }
                }
            }
        };

        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter nc = NotificationCenter.getInstance(account);
            nc.addObserver(delegate, NotificationCenter.fileLoaded);
            nc.addObserver(delegate, NotificationCenter.fileLoadFailed);
            FileLoader.getInstance(account).loadFile(doc, msg, FileLoader.PRIORITY_HIGH, 0);
        });

        try {
            latch.await(DOWNLOAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }

        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter nc = NotificationCenter.getInstance(account);
            nc.removeObserver(delegate, NotificationCenter.fileLoaded);
            nc.removeObserver(delegate, NotificationCenter.fileLoadFailed);
        });

        return resolveExistingFile(account, msg, doc);
    }

    private static ParseResult parseSessionFile(File sourceFile) {
        byte[] header = new byte[SQLITE_MAGIC.length];
        int read = 0;
        try (FileInputStream fis = new FileInputStream(sourceFile)) {
            while (read < header.length) {
                int r = fis.read(header, read, header.length - read);
                if (r < 0) break;
                read += r;
            }
        } catch (Throwable t) {
            FileLog.e("VeyraSessionImporter: read header failed", t);
            return ParseResult.fail("Couldn't read session file");
        }

        if (read == SQLITE_MAGIC.length && Arrays.equals(header, SQLITE_MAGIC)) {
            return parseSqliteSession(sourceFile);
        }

        // Not SQLite: try text file containing a Telethon or Pyrogram StringSession.
        if (sourceFile.length() <= MAX_STRING_FILE_BYTES) {
            try {
                byte[] bytes = readAllBytes(sourceFile, (int) MAX_STRING_FILE_BYTES);
                String text = new String(bytes, StandardCharsets.UTF_8);
                ParseResult strResult = parseStringSessionFromText(text);
                if (strResult.session != null) {
                    return strResult;
                }
            } catch (Throwable ignored) {
            }
        }

        return ParseResult.fail("Unsupported session file (expected Telethon or Pyrogram .session)");
    }

    private static ParseResult parseSqliteSession(File sourceFile) {
        File cacheDir = ApplicationLoader.applicationContext.getCacheDir();
        File tempFile = new File(cacheDir, "veyra_import_" + System.nanoTime() + ".session");
        SQLiteDatabase db = null;
        try {
            copyFile(sourceFile, tempFile);

            try {
                // Open read-write on our private temp copy so WAL-mode SQLite .session files open cleanly
                // even when uploaded without -wal/-shm sidecars.
                db = SQLiteDatabase.openDatabase(
                        tempFile.getAbsolutePath(),
                        null,
                        SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS
                );
            } catch (Throwable rwError) {
                db = SQLiteDatabase.openDatabase(
                        tempFile.getAbsolutePath(),
                        null,
                        SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS
                );
            }

            Set<String> cols = new HashSet<>();
            try (Cursor pragma = db.rawQuery("PRAGMA table_info(sessions)", null)) {
                while (pragma.moveToNext()) {
                    String name = pragma.getString(1);
                    if (name != null) {
                        cols.add(name.toLowerCase(Locale.US));
                    }
                }
            }

            if (!cols.contains("dc_id") || !cols.contains("auth_key")) {
                return ParseResult.fail("Not a valid Telethon or Pyrogram session database");
            }

            boolean hasTestMode = cols.contains("test_mode");
            boolean hasIsBot = cols.contains("is_bot");
            boolean hasUserId = cols.contains("user_id");
            boolean hasServerAddr = cols.contains("server_address");

            StringBuilder sql = new StringBuilder("SELECT dc_id, auth_key");
            if (hasTestMode) sql.append(", test_mode");
            if (hasIsBot) sql.append(", is_bot");
            if (hasUserId) sql.append(", user_id");
            if (hasServerAddr) sql.append(", server_address");
            sql.append(" FROM sessions WHERE auth_key IS NOT NULL AND length(auth_key) = 256 LIMIT 1");

            try (Cursor c = db.rawQuery(sql.toString(), null)) {
                if (!c.moveToFirst()) {
                    return ParseResult.fail("Session file has no valid 256-byte auth key");
                }
                int idx = 0;
                int dcId = c.getInt(idx++);
                byte[] authKey = c.getBlob(idx++);
                boolean testMode = false;
                boolean isBot = false;
                long userId = 0;
                String serverAddress = null;

                if (hasTestMode) {
                    testMode = !c.isNull(idx) && c.getInt(idx) != 0;
                    idx++;
                }
                if (hasIsBot) {
                    isBot = !c.isNull(idx) && c.getInt(idx) != 0;
                    idx++;
                }
                if (hasUserId) {
                    userId = c.isNull(idx) ? 0L : c.getLong(idx);
                    idx++;
                }
                if (hasServerAddr) {
                    serverAddress = c.isNull(idx) ? null : c.getString(idx);
                }

                if (!hasTestMode && serverAddress != null && isTestDcAddress(serverAddress)) {
                    testMode = true;
                }

                if (authKey == null || authKey.length != AUTH_KEY_LENGTH) {
                    return ParseResult.fail("Session file auth key is invalid");
                }
                if (dcId < 1 || dcId > 5) {
                    return ParseResult.fail("Invalid DC ID in session file: " + dcId);
                }

                String format = hasTestMode ? "Pyrogram" : (hasServerAddr ? "Telethon" : "SQLite");
                return ParseResult.ok(new ParsedSession(format, dcId, authKey, testMode, userId, isBot));
            }
        } catch (Throwable t) {
            FileLog.e("VeyraSessionImporter: SQLite parse failed", t);
            return ParseResult.fail("Failed to read SQLite session file");
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
            deleteQuietly(tempFile);
            deleteQuietly(new File(tempFile.getAbsolutePath() + "-wal"));
            deleteQuietly(new File(tempFile.getAbsolutePath() + "-shm"));
            deleteQuietly(new File(tempFile.getAbsolutePath() + "-journal"));
        }
    }

    private static ParseResult parseStringSessionFromText(String text) {
        if (TextUtils.isEmpty(text)) {
            return ParseResult.fail("Empty session string");
        }
        String trimmed = stripWrappingQuotes(text.trim());
        ParseResult direct = tryParseSingleStringSession(trimmed);
        if (direct != null) {
            return direct;
        }
        // Scan whitespace-delimited tokens in case the string session is surrounded by labels/markdown.
        String[] tokens = text.split("\\s+");
        for (String token : tokens) {
            String candidate = stripWrappingQuotes(token);
            if (candidate.length() < 340 || candidate.length() > 420) {
                continue;
            }
            ParseResult res = tryParseSingleStringSession(candidate);
            if (res != null) {
                return res;
            }
        }
        return ParseResult.fail("Unsupported or invalid session string");
    }

    private static ParseResult tryParseSingleStringSession(String candidate) {
        if (candidate == null || candidate.length() < 340 || candidate.length() > 420) {
            return null;
        }

        // 1. Telethon StringSession: version char '1' + URL-safe base64 of (>B4sH256s or >B16sH256s).
        if (candidate.charAt(0) == '1') {
            byte[] raw = decodeBase64Flexible(candidate.substring(1));
            if (raw != null && (raw.length == 263 || raw.length == 275)) {
                int dcId = raw[0] & 0xFF;
                int ipLen = raw.length == 263 ? 4 : 16;
                int port = ((raw[1 + ipLen] & 0xFF) << 8) | (raw[2 + ipLen] & 0xFF);
                if (dcId >= 1 && dcId <= 5 && port > 0) {
                    byte[] authKey = Arrays.copyOfRange(raw, 3 + ipLen, 3 + ipLen + AUTH_KEY_LENGTH);
                    boolean testMode = false;
                    if (ipLen == 4) {
                        String ip = (raw[1] & 0xFF) + "." + (raw[2] & 0xFF) + "." + (raw[3] & 0xFF) + "." + (raw[4] & 0xFF);
                        testMode = isTestDcAddress(ip);
                    }
                    return ParseResult.ok(new ParsedSession("Telethon", dcId, authKey, testMode, 0L, false));
                }
            }
        }

        // 2. Pyrogram StringSession: URL-safe base64 (v2 = 271B, v1-64 = 267B, v1-32 = 263B).
        byte[] raw = decodeBase64Flexible(candidate);
        if (raw != null) {
            ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
            if (raw.length == 271) {
                int dcId = bb.get() & 0xFF;
                bb.getInt(); // api_id
                int testFlag = bb.get() & 0xFF;
                byte[] authKey = new byte[AUTH_KEY_LENGTH];
                bb.get(authKey);
                long userId = bb.getLong();
                int botFlag = bb.get() & 0xFF;
                if (dcId >= 1 && dcId <= 5 && testFlag <= 1 && botFlag <= 1) {
                    return ParseResult.ok(new ParsedSession("Pyrogram", dcId, authKey, testFlag != 0, userId, botFlag != 0));
                }
            } else if (raw.length == 267) {
                int dcId = bb.get() & 0xFF;
                int testFlag = bb.get() & 0xFF;
                byte[] authKey = new byte[AUTH_KEY_LENGTH];
                bb.get(authKey);
                long userId = bb.getLong();
                int botFlag = bb.get() & 0xFF;
                if (dcId >= 1 && dcId <= 5 && testFlag <= 1 && botFlag <= 1) {
                    return ParseResult.ok(new ParsedSession("Pyrogram", dcId, authKey, testFlag != 0, userId, botFlag != 0));
                }
            } else if (raw.length == 263) {
                int dcId = bb.get() & 0xFF;
                int testFlag = bb.get() & 0xFF;
                byte[] authKey = new byte[AUTH_KEY_LENGTH];
                bb.get(authKey);
                long userId = bb.getInt() & 0xFFFFFFFFL;
                int botFlag = bb.get() & 0xFF;
                if (dcId >= 1 && dcId <= 5 && testFlag <= 1 && botFlag <= 1) {
                    return ParseResult.ok(new ParsedSession("Pyrogram", dcId, authKey, testFlag != 0, userId, botFlag != 0));
                }
            }
        }
        return null;
    }

    private static void verifyAndActivate(int sourceAccount, BaseFragment fragment, int slot, ParsedSession session) {
        final long expectedKeyId = computeAuthKeyId(session.authKey);

        AndroidUtilities.runOnUIThread(() -> {
            final ConnectionsManager cm = ConnectionsManager.getInstance(slot);
            cm.importAuthKey(session.dcId, session.authKey, session.testMode);
            cm.setAppPaused(false, false);
            cm.resumeNetworkMaybe();

            final AtomicBoolean finished = new AtomicBoolean(false);
            final int[] reqIdHolder = new int[1];

            final Runnable timeoutRunnable = () -> {
                if (!finished.compareAndSet(false, true)) {
                    return;
                }
                if (reqIdHolder[0] != 0) {
                    cm.cancelRequest(reqIdHolder[0], true);
                }
                cm.cleanup(true);
                cm.setAppPaused(true, false);
                IMPORTING.set(false);
                showError(fragment, "Session verification timed out");
            };
            AndroidUtilities.runOnUIThread(timeoutRunnable, VERIFY_TIMEOUT_MS);

            TLMethod_users_getUsers req = new TLMethod_users_getUsers();
            req.id.add(new TLGen_InputUser_inputUserSelf());

            reqIdHolder[0] = cm.sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (!finished.compareAndSet(false, true)) {
                    return;
                }
                AndroidUtilities.cancelRunOnUIThread(timeoutRunnable);

                if (error != null) {
                    cm.cleanup(true);
                    cm.setAppPaused(true, false);
                    IMPORTING.set(false);
                    showError(fragment, formatRpcError(error));
                    return;
                }

                TLGen_User selfUser = null;
                if (response instanceof Vector) {
                    ArrayList<Object> objects = ((Vector) response).objects;
                    for (int i = 0; i < objects.size(); i++) {
                        if (objects.get(i) instanceof TLGen_User) {
                            selfUser = (TLGen_User) objects.get(i);
                            break;
                        }
                    }
                }

                if (selfUser == null || selfUser.id == 0) {
                    cm.cleanup(true);
                    cm.setAppPaused(true, false);
                    IMPORTING.set(false);
                    showError(fragment, "Session did not return a valid account");
                    return;
                }

                if (selfUser.bot) {
                    cm.cleanup(true);
                    cm.setAppPaused(true, false);
                    IMPORTING.set(false);
                    showError(fragment, "Bot accounts are not supported");
                    return;
                }

                long activeKeyId = cm.getCurrentAuthKeyId();
                if (expectedKeyId != 0 && activeKeyId != 0 && activeKeyId != expectedKeyId) {
                    cm.cleanup(true);
                    cm.setAppPaused(true, false);
                    IMPORTING.set(false);
                    showError(fragment, "Session key was rejected by Telegram");
                    return;
                }

                int existingSlot = findExistingUserSlot(selfUser.id);
                if (existingSlot >= 0) {
                    cm.cleanup(true);
                    cm.setAppPaused(true, false);
                    IMPORTING.set(false);
                    showInfo(fragment, "Account already added: " + UserObject.getUserName(selfUser));
                    return;
                }

                activateAccountSlot(sourceAccount, slot, cm, selfUser);
                IMPORTING.set(false);

                String name = UserObject.getUserName(selfUser);
                String username = UserObject.getPublicUsername(selfUser);
                String sub = !TextUtils.isEmpty(username)
                        ? name + " (@" + username + ") · DC" + session.dcId
                        : name + " · DC" + session.dcId;
                showImportedBulletin(fragment, slot, sub);
            }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        });
    }

    private static void activateAccountSlot(int sourceAccount, int slot, ConnectionsManager cm, TLGen_User selfUser) {
        MessagesController mc = MessagesController.getInstance(slot);
        UserConfig uc = UserConfig.getInstance(slot);
        MessagesStorage storage = MessagesStorage.getInstance(slot);

        mc.cleanup();
        cm.setUserId(selfUser.id);
        uc.loadConfig();
        uc.clearConfig();
        mc.cleanup();
        uc.syncContacts = false;
        uc.setCurrentUser(selfUser);
        uc.saveConfig(true);
        storage.cleanup(true);

        ArrayList<TLGen_User> users = new ArrayList<>();
        users.add(selfUser);
        storage.putUsersAndChats(users, null, true, true);
        mc.putUser(selfUser, false);
        mc.checkPromoInfo(true);
        cm.updateDcSettings();
        mc.loadAppConfig();
        mc.loadWebBrowserConfig();
        mc.checkPeerColors(false);
        MediaDataController.getInstance(slot).loadStickersByEmojiOrName(AndroidUtilities.STICKERS_PLACEHOLDER_PACK_NAME, false, true);

        // Keep the background slot paused until the user switches into it.
        cm.setAppPaused(true, false);

        NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.mainUserInfoChanged);
        NotificationCenter.getInstance(sourceAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);
    }

    private static int findFreeAccountSlot() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig uc = UserConfig.getInstance(a);
            uc.loadConfig();
            if (!uc.isClientActivated()) {
                return a;
            }
        }
        return -1;
    }

    private static int findExistingUserSlot(long userId) {
        if (userId <= 0) {
            return -1;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig uc = UserConfig.getInstance(a);
            uc.loadConfig();
            if (uc.isClientActivated() && uc.getClientUserId() == userId) {
                return a;
            }
        }
        return -1;
    }

    private static long computeAuthKeyId(byte[] authKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] hash = sha1.digest(authKey);
            long id = 0;
            for (int i = 0; i < 8; i++) {
                id |= ((long) (hash[12 + i] & 0xFF)) << (i * 8);
            }
            return id;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String formatRpcError(TLRPC.TL_error error) {
        String text = error != null && error.text != null ? error.text : "";
        if (text.contains("AUTH_KEY_UNREGISTERED") || text.contains("SESSION_REVOKED") || text.contains("SESSION_EXPIRED")) {
            return "Session is expired or revoked";
        }
        if (text.contains("USER_DEACTIVATED")) {
            return "Account is deleted or banned";
        }
        if (text.contains("AUTH_KEY_DUPLICATED")) {
            return "Session key was invalidated (AUTH_KEY_DUPLICATED)";
        }
        return text.isEmpty() ? "Session verification failed" : "Session import failed: " + text;
    }

    private static boolean isTestDcAddress(String addr) {
        if (TextUtils.isEmpty(addr)) {
            return false;
        }
        String trimmed = addr.trim().toLowerCase(Locale.US);
        return TEST_DC_IPS.contains(trimmed) || trimmed.endsWith(":000e") || trimmed.endsWith(":e");
    }

    private static byte[] decodeBase64Flexible(String input) {
        if (TextUtils.isEmpty(input)) {
            return null;
        }
        String clean = input.replace('+', '-').replace('/', '_');
        int mod = clean.length() % 4;
        if (mod == 1) {
            return null;
        }
        if (mod == 2) {
            clean += "==";
        } else if (mod == 3) {
            clean += "=";
        }
        try {
            return Base64.decode(clean, Base64.URL_SAFE | Base64.NO_WRAP);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String stripWrappingQuotes(String s) {
        if (s == null) return "";
        int start = 0;
        int end = s.length();
        while (start < end && isWrapperChar(s.charAt(start))) start++;
        while (end > start && isWrapperChar(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }

    private static boolean isWrapperChar(char c) {
        return c == '`' || c == '"' || c == '\'' || c == '<' || c == '>' || c == '(' || c == ')' || c == '[' || c == ']' || c == ',' || c == ';';
    }

    private static void copyFile(File src, File dst) throws Exception {
        byte[] buf = new byte[16 * 1024];
        try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            int r;
            while ((r = in.read(buf)) >= 0) {
                if (r > 0) {
                    out.write(buf, 0, r);
                }
            }
        }
    }

    private static byte[] readAllBytes(File file, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            int r;
            while ((r = in.read(buf)) >= 0 && total < maxBytes) {
                int take = Math.min(r, maxBytes - total);
                out.write(buf, 0, take);
                total += take;
            }
        }
        return out.toByteArray();
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void showImportedBulletin(BaseFragment fragment, int slot, String subtext) {
        if (fragment == null) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                BulletinFactory.of(fragment).createSimpleBulletin(
                        R.raw.contact_check,
                        "Account added",
                        subtext,
                        "Switch",
                        () -> {
                            if (LaunchActivity.instance != null) {
                                LaunchActivity.instance.switchToAccount(slot, true);
                            }
                        }
                ).show();
            } catch (Throwable ignored) {
            }
        });
    }

    private static void showInfo(BaseFragment fragment, String message) {
        if (fragment == null) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, message).show();
            } catch (Throwable ignored) {
            }
        });
    }

    private static void showError(BaseFragment fragment, String message) {
        if (fragment == null) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.error, message).show();
            } catch (Throwable ignored) {
            }
        });
    }
}
