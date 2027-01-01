package org.veyra.client;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.TLGen_Chat;
import org.telegram.tlgen.TLGen_Peer_peerUser;
import org.telegram.tlgen.TLGen_Update;
import org.telegram.tlgen.TLGen_Update_updateEditChannelMessage;
import org.telegram.tlgen.TLGen_Update_updateEditMessage;
import org.telegram.tlgen.TLGen_User;
import org.telegram.tlgen.TLGen_Username;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Intelligent Privacy & Identity Exposure Alert Engine.
 *
 * Monitors incoming (and optionally outgoing accidental-leak) messages off the UI thread to
 * detect exposures of the user's phone number, numeric Telegram user ID, username/mentions,
 * messages forwarded without consent, account login/phishing risks, and custom watched identifiers.
 *
 * Alerts are accessed from the main 3-dot overflow menu in {@link org.telegram.ui.DialogsActivity};
 * whenever unread alerts exist, a circular indicator dot appears on the 3-dot ActionBar icon.
 */
public final class VeyraPrivacyRadar {

    public static final int TYPE_PHONE = 1;
    public static final int TYPE_USER_ID = 2;
    public static final int TYPE_MENTION = 3;
    public static final int TYPE_FORWARDED = 4;
    public static final int TYPE_SECURITY = 5;
    public static final int TYPE_CUSTOM = 6;
    public static final int TYPE_OUTGOING_LEAK = 7;

    public static final int SEVERITY_MEDIUM = 1;
    public static final int SEVERITY_HIGH = 2;

    private static final String PREFS_NAME = "veyra_privacy_radar";
    private static final int MAX_STORED_ALERTS = 200;
    private static final long TELEGRAM_SERVICE_UID = 777000L;

    public static final class AlertEntry {
        public long id;
        public int date;
        public int type;
        public int severity;
        public long dialogId;
        public int messageId;
        public long senderId;
        public String title;
        public String detail;
        public String matched;
        public String snippet;
        public boolean read;
    }

    public interface Listener {
        void onPrivacyAlertsChanged(int account);
    }

    private static final DispatchQueue queue = new DispatchQueue("VeyraPrivacyRadar");
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private static final int[] unreadCounts = new int[UserConfig.MAX_ACCOUNT_COUNT];
    private static final boolean[] unreadHighFlags = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    private static final boolean[] bootstrapped = new boolean[UserConfig.MAX_ACCOUNT_COUNT];

    private static final String[] PHISHING_DOMAINS = {
            "te1egram", "telegrarn", "telegram-verify", "telegram-support",
            "telegram-security", "telegram-auth", "tg-verify", "tg-auth",
            "t-me.", "telegram-gift", "telegram-premium-free", "ton-claim"
    };

    private static final String[] LOGIN_RISK_KEYWORDS = {
            "new login", "login code", "logged into your account", "new device",
            "confirmation code", "verification code", "ورود جدید", "کد ورود", "کد تایید"
    };

    private VeyraPrivacyRadar() {
    }

    // -------------------------------------------------------------------------
    // Listeners & Unread State
    // -------------------------------------------------------------------------

    public static void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public static void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public static int getUnreadCount(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return 0;
        }
        ensureBootstrapped(account);
        return unreadCounts[account];
    }

    public static boolean hasUnreadHighRisk(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return false;
        }
        ensureBootstrapped(account);
        return unreadHighFlags[account];
    }

    private static void ensureBootstrapped(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT || bootstrapped[account]) {
            return;
        }
        bootstrapped[account] = true;
        queue.postRunnable(() -> refreshUnreadStats(account, true));
    }

    private static void notifyListeners(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            for (Listener l : listeners) {
                try {
                    l.onPrivacyAlertsChanged(account);
                } catch (Throwable ignore) {
                }
            }
        });
    }

    // -------------------------------------------------------------------------
    // Settings & Ignore Rules (per account)
    // -------------------------------------------------------------------------

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String key(int account, String base) {
        return account == 0 ? base : base + "_a" + account;
    }

    public static boolean isEnabled(int account) {
        return prefs().getBoolean(key(account, "enabled"), true);
    }

    public static void setEnabled(int account, boolean enabled) {
        prefs().edit().putBoolean(key(account, "enabled"), enabled).apply();
        notifyListeners(account);
    }

    public static boolean isTypeEnabled(int account, int type) {
        switch (type) {
            case TYPE_PHONE:
                return prefs().getBoolean(key(account, "detect_phone"), true);
            case TYPE_USER_ID:
                return prefs().getBoolean(key(account, "detect_user_id"), true);
            case TYPE_MENTION:
                return prefs().getBoolean(key(account, "detect_mention"), true);
            case TYPE_FORWARDED:
                return prefs().getBoolean(key(account, "detect_forward"), true);
            case TYPE_SECURITY:
                return prefs().getBoolean(key(account, "detect_security"), true);
            case TYPE_CUSTOM:
                return prefs().getBoolean(key(account, "detect_custom"), true);
            case TYPE_OUTGOING_LEAK:
                return prefs().getBoolean(key(account, "warn_outgoing_leak"), true);
            default:
                return true;
        }
    }

    public static void setTypeEnabled(int account, int type, boolean enabled) {
        String k;
        switch (type) {
            case TYPE_PHONE: k = "detect_phone"; break;
            case TYPE_USER_ID: k = "detect_user_id"; break;
            case TYPE_MENTION: k = "detect_mention"; break;
            case TYPE_FORWARDED: k = "detect_forward"; break;
            case TYPE_SECURITY: k = "detect_security"; break;
            case TYPE_CUSTOM: k = "detect_custom"; break;
            case TYPE_OUTGOING_LEAK: k = "warn_outgoing_leak"; break;
            default: return;
        }
        prefs().edit().putBoolean(key(account, k), enabled).apply();
    }

    public static boolean isGroupsChannelsOnly(int account) {
        return prefs().getBoolean(key(account, "groups_only"), false);
    }

    public static void setGroupsChannelsOnly(int account, boolean value) {
        prefs().edit().putBoolean(key(account, "groups_only"), value).apply();
    }

    public static boolean isIgnoreContacts(int account) {
        return prefs().getBoolean(key(account, "ignore_contacts"), false);
    }

    public static void setIgnoreContacts(int account, boolean value) {
        prefs().edit().putBoolean(key(account, "ignore_contacts"), value).apply();
    }

    public static Set<Long> getIgnoredChats(int account) {
        Set<String> raw = prefs().getStringSet(key(account, "ignored_chats"), null);
        Set<Long> out = new LinkedHashSet<>();
        if (raw != null) {
            for (String s : raw) {
                try {
                    out.add(Long.parseLong(s));
                } catch (NumberFormatException ignore) {
                }
            }
        }
        return out;
    }

    public static boolean isChatIgnored(int account, long dialogId) {
        return getIgnoredChats(account).contains(dialogId);
    }

    public static void setChatIgnored(int account, long dialogId, boolean ignored) {
        Set<String> next = new HashSet<>();
        Set<String> prev = prefs().getStringSet(key(account, "ignored_chats"), null);
        if (prev != null) {
            next.addAll(prev);
        }
        String s = String.valueOf(dialogId);
        if (ignored) {
            next.add(s);
        } else {
            next.remove(s);
        }
        prefs().edit().putStringSet(key(account, "ignored_chats"), next).apply();
        if (ignored) {
            // Also mark existing unread alerts from this chat as read so badge clears immediately.
            queue.postRunnable(() -> {
                runDb(account, db -> {
                    db.executeFast("UPDATE veyra_privacy_alerts SET read = 1 WHERE dialog_id = " + dialogId).stepThis().dispose();
                    return null;
                });
                refreshUnreadStats(account, true);
            });
        }
    }

    public static Set<Long> getIgnoredSenders(int account) {
        Set<String> raw = prefs().getStringSet(key(account, "ignored_senders"), null);
        Set<Long> out = new LinkedHashSet<>();
        if (raw != null) {
            for (String s : raw) {
                try {
                    out.add(Long.parseLong(s));
                } catch (NumberFormatException ignore) {
                }
            }
        }
        return out;
    }

    public static boolean isSenderIgnored(int account, long senderId) {
        return senderId != 0 && getIgnoredSenders(account).contains(senderId);
    }

    public static void setSenderIgnored(int account, long senderId, boolean ignored) {
        if (senderId == 0) return;
        Set<String> next = new HashSet<>();
        Set<String> prev = prefs().getStringSet(key(account, "ignored_senders"), null);
        if (prev != null) {
            next.addAll(prev);
        }
        String s = String.valueOf(senderId);
        if (ignored) {
            next.add(s);
        } else {
            next.remove(s);
        }
        prefs().edit().putStringSet(key(account, "ignored_senders"), next).apply();
        if (ignored) {
            queue.postRunnable(() -> {
                runDb(account, db -> {
                    db.executeFast("UPDATE veyra_privacy_alerts SET read = 1 WHERE sender_id = " + senderId).stepThis().dispose();
                    return null;
                });
                refreshUnreadStats(account, true);
            });
        }
    }

    public static List<String> getCustomKeywords(int account) {
        Set<String> raw = prefs().getStringSet(key(account, "custom_keywords"), null);
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String s : raw) {
                if (s != null && s.trim().length() >= 3) {
                    out.add(s.trim());
                }
            }
        }
        Collections.sort(out, String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    public static void addCustomKeyword(int account, String keyword) {
        if (keyword == null) return;
        String clean = keyword.trim();
        if (clean.length() < 3) return;
        Set<String> next = new HashSet<>();
        Set<String> prev = prefs().getStringSet(key(account, "custom_keywords"), null);
        if (prev != null) {
            next.addAll(prev);
        }
        next.add(clean);
        prefs().edit().putStringSet(key(account, "custom_keywords"), next).apply();
    }

    public static void removeCustomKeyword(int account, String keyword) {
        if (keyword == null) return;
        Set<String> next = new HashSet<>();
        Set<String> prev = prefs().getStringSet(key(account, "custom_keywords"), null);
        if (prev != null) {
            next.addAll(prev);
        }
        next.remove(keyword);
        prefs().edit().putStringSet(key(account, "custom_keywords"), next).apply();
    }

    // -------------------------------------------------------------------------
    // Hooks from MessagesController
    // -------------------------------------------------------------------------

    /** Hook from {@code MessagesController.updateInterfaceWithMessages} for live incoming/outgoing messages. */
    public static void onNewMessages(int account, long dialogId, ArrayList<MessageObject> messages) {
        if (messages == null || messages.isEmpty() || !isEnabled(account)) {
            return;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (selfId == 0 || dialogId == selfId) {
            return; // Never alert on Saved Messages.
        }
        if (isChatIgnored(account, dialogId)) {
            return;
        }
        MessagesController mc = MessagesController.getInstance(account);
        for (int i = 0; i < messages.size(); i++) {
            MessageObject mo = messages.get(i);
            if (mo == null || mo.messageOwner == null) {
                continue;
            }
            enqueueScan(mc, account, dialogId, mo.messageOwner);
        }
    }

    /** Hook from {@code MessagesController.processUpdateArray} to also inspect edited messages for newly inserted exposures. */
    public static void onUpdate(MessagesController mc, int account, TLGen_Update update) {
        if (update == null || !isEnabled(account)) {
            return;
        }
        TLRPC.Message msg = null;
        if (update instanceof TLGen_Update_updateEditMessage) {
            msg = ((TLGen_Update_updateEditMessage) update).message;
        } else if (update instanceof TLGen_Update_updateEditChannelMessage) {
            msg = ((TLGen_Update_updateEditChannelMessage) update).message;
        }
        if (msg == null || msg instanceof TLRPC.TL_messageEmpty) {
            return;
        }
        long did = MessageObject.getDialogId(msg);
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (selfId == 0 || did == 0 || did == selfId || isChatIgnored(account, did)) {
            return;
        }
        enqueueScan(mc, account, did, msg);
    }

    public static void clearAccount(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return;
        }
        unreadCounts[account] = 0;
        unreadHighFlags[account] = false;
        bootstrapped[account] = false;
        queue.postRunnable(() -> {
            runDb(account, db -> {
                db.executeFast("DELETE FROM veyra_privacy_alerts").stepThis().dispose();
                return null;
            });
            notifyListeners(account);
        });
    }

    // -------------------------------------------------------------------------
    // Scanning Logic (runs off UI thread)
    // -------------------------------------------------------------------------

    private static final class ScanPayload {
        final int account;
        final long dialogId;
        final int messageId;
        final int date;
        final long senderId;
        final long fwdFromUserId;
        final boolean out;
        final boolean isGroupOrChannel;
        final boolean isContact;
        final String text;
        final List<String> entityUrls;
        final List<Long> mentionedUserIds;
        final String chatTitle;
        final String senderName;

        ScanPayload(
                int account, long dialogId, int messageId, int date, long senderId, long fwdFromUserId,
                boolean out, boolean isGroupOrChannel, boolean isContact, String text,
                List<String> entityUrls, List<Long> mentionedUserIds, String chatTitle, String senderName
        ) {
            this.account = account;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.date = date;
            this.senderId = senderId;
            this.fwdFromUserId = fwdFromUserId;
            this.out = out;
            this.isGroupOrChannel = isGroupOrChannel;
            this.isContact = isContact;
            this.text = text;
            this.entityUrls = entityUrls;
            this.mentionedUserIds = mentionedUserIds;
            this.chatTitle = chatTitle;
            this.senderName = senderName;
        }
    }

    private static void enqueueScan(MessagesController mc, int account, long dialogId, TLRPC.Message msg) {
        if (msg == null || msg.id <= 0) {
            return;
        }
        long senderId = 0;
        if (msg.from_id instanceof TLGen_Peer_peerUser) {
            senderId = msg.from_id.user_id;
        } else if (DialogObject.isUserDialog(dialogId) && !msg.out) {
            senderId = dialogId;
        }
        if (senderId != 0 && isSenderIgnored(account, senderId)) {
            return;
        }

        boolean isGroupOrChannel = DialogObject.isChatDialog(dialogId);
        if (isGroupsChannelsOnly(account) && !isGroupOrChannel && senderId != TELEGRAM_SERVICE_UID) {
            return;
        }

        boolean isContact = false;
        if (senderId > 0 && senderId != TELEGRAM_SERVICE_UID) {
            try {
                isContact = ContactsController.getInstance(account).isContact(senderId);
            } catch (Throwable ignore) {
            }
        }
        if (isIgnoreContacts(account) && isContact && !msg.out) {
            return;
        }

        long fwdFromUserId = 0;
        if (msg.fwd_from != null && msg.fwd_from.from_id instanceof TLGen_Peer_peerUser) {
            fwdFromUserId = msg.fwd_from.from_id.user_id;
        }

        String text = msg.message != null ? msg.message : "";
        List<String> entityUrls = null;
        List<Long> mentionedUserIds = null;
        if (msg.entities != null && !msg.entities.isEmpty()) {
            for (int i = 0; i < msg.entities.size(); i++) {
                TLRPC.MessageEntity e = msg.entities.get(i);
                if (e instanceof TLRPC.TL_messageEntityMentionName) {
                    if (mentionedUserIds == null) mentionedUserIds = new ArrayList<>(2);
                    mentionedUserIds.add(((TLRPC.TL_messageEntityMentionName) e).user_id);
                } else if (e instanceof TLRPC.TL_messageEntityTextUrl && !TextUtils.isEmpty(e.url)) {
                    if (entityUrls == null) entityUrls = new ArrayList<>(2);
                    entityUrls.add(e.url);
                }
            }
        }

        if (text.isEmpty() && entityUrls == null && mentionedUserIds == null && fwdFromUserId == 0) {
            return;
        }

        String chatTitle = resolveDialogName(mc, dialogId);
        String senderName = senderId > 0 ? resolveUserName(mc, senderId) : chatTitle;
        int date = msg.date > 0 ? msg.date : (int) (System.currentTimeMillis() / 1000L);

        final ScanPayload payload = new ScanPayload(
                account, dialogId, msg.id, date, senderId, fwdFromUserId,
                msg.out, isGroupOrChannel, isContact, text,
                entityUrls, mentionedUserIds, chatTitle, senderName
        );
        queue.postRunnable(() -> analyzePayload(payload));
    }

    private static void analyzePayload(ScanPayload p) {
        if (!isEnabled(p.account) || isChatIgnored(p.account, p.dialogId) || isSenderIgnored(p.account, p.senderId)) {
            return;
        }
        UserConfig uc = UserConfig.getInstance(p.account);
        long selfId = uc.getClientUserId();
        TLGen_User me = uc.getCurrentUser();
        if (selfId == 0 || me == null) {
            return;
        }

        String normalizedText = normalizeDigits(p.text);
        String lowerText = normalizedText.toLowerCase(Locale.US);
        StringBuilder allUrlsLower = new StringBuilder();
        if (p.entityUrls != null) {
            for (String u : p.entityUrls) {
                allUrlsLower.append(' ').append(normalizeDigits(u).toLowerCase(Locale.US));
            }
        }
        String combinedLower = allUrlsLower.length() > 0 ? (lowerText + allUrlsLower) : lowerText;

        List<AlertEntry> detected = new ArrayList<>();

        // Outgoing messages: only Accidental Leak Guard inside groups/channels (never alert on normal DMs/mentions).
        if (p.out) {
            if (p.isGroupOrChannel && isTypeEnabled(p.account, TYPE_OUTGOING_LEAK)) {
                String phoneMatch = matchUserPhone(normalizedText, me.phone);
                if (phoneMatch != null) {
                    detected.add(makeEntry(p, TYPE_OUTGOING_LEAK, SEVERITY_HIGH,
                            "Accidental Phone Number Leak",
                            "You sent your phone number in " + p.chatTitle,
                            maskPhone(phoneMatch),
                            buildSnippet(p.text)));
                } else {
                    String kw = matchCustomKeyword(p.account, combinedLower);
                    if (kw != null) {
                        detected.add(makeEntry(p, TYPE_OUTGOING_LEAK, SEVERITY_HIGH,
                                "Accidental Sensitive Info Leak",
                                "You sent watched info (" + kw + ") in " + p.chatTitle,
                                kw,
                                buildSnippet(p.text)));
                    }
                }
            }
            persistDetected(p.account, detected);
            return;
        }

        // 1. Phone Number Exposure (High Risk)
        if (isTypeEnabled(p.account, TYPE_PHONE) && p.senderId != TELEGRAM_SERVICE_UID) {
            String phoneMatch = matchUserPhone(normalizedText, me.phone);
            if (phoneMatch != null) {
                detected.add(makeEntry(p, TYPE_PHONE, SEVERITY_HIGH,
                        "Phone Number Exposed",
                        formatContext(p, "shared your phone number"),
                        maskPhone(phoneMatch),
                        buildSnippet(p.text)));
            }
        }

        // 2. Numeric Telegram User ID Exposure (High Risk)
        if (isTypeEnabled(p.account, TYPE_USER_ID) && p.senderId != TELEGRAM_SERVICE_UID) {
            String uidStr = String.valueOf(selfId);
            if (uidStr.length() >= 6 && (containsStandaloneNumber(normalizedText, uidStr)
                    || combinedLower.contains("tg://user?id=" + uidStr))) {
                detected.add(makeEntry(p, TYPE_USER_ID, SEVERITY_HIGH,
                        "Telegram User ID Shared",
                        formatContext(p, "shared your numeric User ID"),
                        "ID " + uidStr,
                        buildSnippet(p.text)));
            }
        }

        // 3. Mentions & Profile Link Exposure (Medium Risk)
        if (isTypeEnabled(p.account, TYPE_MENTION) && p.senderId != TELEGRAM_SERVICE_UID) {
            String mentionMatch = matchMentionOrUsername(p, combinedLower, me, selfId);
            if (mentionMatch != null) {
                detected.add(makeEntry(p, TYPE_MENTION, SEVERITY_MEDIUM,
                        p.isGroupOrChannel ? "Mentioned in " + p.chatTitle : "Your Profile Referenced",
                        formatContext(p, "referenced " + mentionMatch),
                        mentionMatch,
                        buildSnippet(p.text)));
            }
        }

        // 4. Your Message Forwarded Into Another Chat (Medium Risk)
        if (isTypeEnabled(p.account, TYPE_FORWARDED) && p.fwdFromUserId == selfId) {
            detected.add(makeEntry(p, TYPE_FORWARDED, SEVERITY_MEDIUM,
                    "Your Message Forwarded",
                    formatContext(p, "forwarded a message linking back to your account"),
                    "Forwarded identity",
                    buildSnippet(p.text)));
        }

        // 5. Account Login Alerts & Phishing / Code-Stealing Risks (High Risk)
        if (isTypeEnabled(p.account, TYPE_SECURITY)) {
            String secReason = matchSecurityRisk(p, combinedLower);
            if (secReason != null) {
                boolean isTgService = p.senderId == TELEGRAM_SERVICE_UID || p.dialogId == TELEGRAM_SERVICE_UID;
                detected.add(makeEntry(p, TYPE_SECURITY, SEVERITY_HIGH,
                        isTgService ? "Account Login Activity" : "Suspicious Security Risk",
                        isTgService ? "Telegram reported account login/code activity" : formatContext(p, secReason),
                        secReason,
                        buildSnippet(p.text)));
            }
        }

        // 6. Custom Watched Identifiers (High Risk)
        if (isTypeEnabled(p.account, TYPE_CUSTOM) && p.senderId != TELEGRAM_SERVICE_UID) {
            String kw = matchCustomKeyword(p.account, combinedLower);
            if (kw != null) {
                detected.add(makeEntry(p, TYPE_CUSTOM, SEVERITY_HIGH,
                        "Watched Info Detected",
                        formatContext(p, "matched watched keyword \"" + kw + "\""),
                        kw,
                        buildSnippet(p.text)));
            }
        }

        persistDetected(p.account, detected);
    }

    private static AlertEntry makeEntry(
            ScanPayload p, int type, int severity, String title, String detail, String matched, String snippet
    ) {
        AlertEntry e = new AlertEntry();
        e.date = p.date;
        e.type = type;
        e.severity = severity;
        e.dialogId = p.dialogId;
        e.messageId = p.messageId;
        e.senderId = p.senderId;
        e.title = title;
        e.detail = detail;
        e.matched = matched != null ? matched : "";
        e.snippet = snippet != null ? snippet : "";
        e.read = false;
        return e;
    }

    private static String formatContext(ScanPayload p, String action) {
        if (p.isGroupOrChannel) {
            if (!TextUtils.isEmpty(p.senderName) && !p.senderName.equals(p.chatTitle)) {
                return p.senderName + " " + action + " in " + p.chatTitle;
            }
            return p.chatTitle + ": " + action;
        }
        return (!TextUtils.isEmpty(p.senderName) ? p.senderName : p.chatTitle) + " " + action;
    }

    // -------------------------------------------------------------------------
    // Smart Matchers
    // -------------------------------------------------------------------------

    /** Converts Persian (۰-۹) and Arabic-Indic (٠-٩) digits into ASCII 0-9. */
    public static String normalizeDigits(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = null;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            char rep = c;
            if (c >= '\u06F0' && c <= '\u06F9') {
                rep = (char) ('0' + (c - '\u06F0'));
            } else if (c >= '\u0660' && c <= '\u0669') {
                rep = (char) ('0' + (c - '\u0660'));
            }
            if (rep != c) {
                if (sb == null) {
                    sb = new StringBuilder(input.length());
                    sb.append(input, 0, i);
                }
            }
            if (sb != null) {
                sb.append(rep);
            }
        }
        return sb != null ? sb.toString() : input;
    }

    private static String matchUserPhone(String normalizedText, String rawPhone) {
        if (TextUtils.isEmpty(normalizedText) || TextUtils.isEmpty(rawPhone)) {
            return null;
        }
        String phoneDigits = digitsOnly(normalizeDigits(rawPhone));
        if (phoneDigits.length() < 7) {
            return null;
        }

        List<String> forms = new ArrayList<>(3);
        forms.add(phoneDigits);
        if (phoneDigits.length() >= 10) {
            String last10 = phoneDigits.substring(phoneDigits.length() - 10);
            forms.add(last10);
            forms.add("0" + last10);
        }

        // Scan contiguous phone-like runs (digits separated by spaces, dashes, dots, parens, ZWNJ).
        int n = normalizedText.length();
        int i = 0;
        while (i < n) {
            if (!isAsciiDigit(normalizedText.charAt(i))) {
                i++;
                continue;
            }
            int j = i;
            StringBuilder run = new StringBuilder(16);
            while (j < n) {
                char c = normalizedText.charAt(j);
                if (isAsciiDigit(c)) {
                    run.append(c);
                    j++;
                } else if (isPhoneSeparator(c)) {
                    // Only allow separator if followed soon by another digit.
                    int k = j + 1;
                    while (k < n && isPhoneSeparator(normalizedText.charAt(k))) {
                        k++;
                    }
                    if (k < n && isAsciiDigit(normalizedText.charAt(k)) && (k - j) <= 2) {
                        j = k;
                    } else {
                        break;
                    }
                } else {
                    break;
                }
            }
            String runDigits = run.toString();
            // Avoid matching inside huge hashes / 16+ digit card numbers.
            if (runDigits.length() >= 7 && runDigits.length() <= 15) {
                for (int f = 0; f < forms.size(); f++) {
                    String form = forms.get(f);
                    if (runDigits.equals(form)
                            || (runDigits.startsWith("00") && runDigits.substring(2).equals(form))) {
                        return form;
                    }
                }
            }
            i = Math.max(j, i + 1);
        }
        return null;
    }

    private static boolean containsStandaloneNumber(String normalizedText, String targetDigits) {
        if (TextUtils.isEmpty(normalizedText) || TextUtils.isEmpty(targetDigits)) {
            return false;
        }
        int idx = 0;
        int len = targetDigits.length();
        while ((idx = normalizedText.indexOf(targetDigits, idx)) >= 0) {
            boolean leftOk = idx == 0 || !isAsciiDigit(normalizedText.charAt(idx - 1));
            int after = idx + len;
            boolean rightOk = after >= normalizedText.length() || !isAsciiDigit(normalizedText.charAt(after));
            if (leftOk && rightOk) {
                return true;
            }
            idx += len;
        }
        return false;
    }

    private static String matchMentionOrUsername(ScanPayload p, String combinedLower, TLGen_User me, long selfId) {
        if (p.mentionedUserIds != null && p.mentionedUserIds.contains(selfId)) {
            return "direct mention";
        }
        List<String> usernames = collectUsernames(me);
        for (int i = 0; i < usernames.size(); i++) {
            String u = usernames.get(i);
            String at = "@" + u;
            if (containsTokenBoundary(combinedLower, at)) {
                return at;
            }
            String tme = "t.me/" + u;
            if (containsTokenBoundary(combinedLower, tme)) {
                return tme;
            }
            String tgme = "telegram.me/" + u;
            if (containsTokenBoundary(combinedLower, tgme)) {
                return tgme;
            }
        }
        return null;
    }

    private static List<String> collectUsernames(TLGen_User me) {
        List<String> out = new ArrayList<>(2);
        if (!TextUtils.isEmpty(me.username)) {
            out.add(me.username.toLowerCase(Locale.US));
        }
        if (me.usernames != null) {
            for (int i = 0; i < me.usernames.size(); i++) {
                TLGen_Username u = me.usernames.get(i);
                if (u != null && u.active && !TextUtils.isEmpty(u.username)) {
                    String lower = u.username.toLowerCase(Locale.US);
                    if (!out.contains(lower)) {
                        out.add(lower);
                    }
                }
            }
        }
        return out;
    }

    private static String matchSecurityRisk(ScanPayload p, String combinedLower) {
        if (p.senderId == TELEGRAM_SERVICE_UID || p.dialogId == TELEGRAM_SERVICE_UID) {
            for (String kw : LOGIN_RISK_KEYWORDS) {
                if (combinedLower.contains(kw)) {
                    return "Telegram login/code alert";
                }
            }
            return null;
        }
        for (String domain : PHISHING_DOMAINS) {
            if (combinedLower.contains(domain)) {
                return "sent a suspicious lookalike link (" + domain + ")";
            }
        }
        boolean hasLink = combinedLower.contains("http://") || combinedLower.contains("https://")
                || (p.entityUrls != null && !p.entityUrls.isEmpty());
        if (hasLink) {
            boolean asksCode = combinedLower.contains("login code")
                    || combinedLower.contains("verification code")
                    || combinedLower.contains("کد ورود")
                    || combinedLower.contains("کد تایید")
                    || (combinedLower.contains("telegram") && combinedLower.contains("verify"));
            if (asksCode) {
                return "sent a link mentioning Telegram login/verification codes";
            }
        }
        return null;
    }

    private static String matchCustomKeyword(int account, String combinedLower) {
        List<String> keywords = getCustomKeywords(account);
        if (keywords.isEmpty()) {
            return null;
        }
        for (int i = 0; i < keywords.size(); i++) {
            String raw = keywords.get(i);
            String norm = normalizeDigits(raw).toLowerCase(Locale.US);
            if (norm.length() >= 3 && combinedLower.contains(norm)) {
                return raw;
            }
        }
        return null;
    }

    private static boolean containsTokenBoundary(String text, String token) {
        int idx = 0;
        int len = token.length();
        while ((idx = text.indexOf(token, idx)) >= 0) {
            boolean leftOk = idx == 0 || !isUsernameChar(text.charAt(idx - 1));
            int after = idx + len;
            boolean rightOk = after >= text.length() || !isUsernameChar(text.charAt(after));
            if (leftOk && rightOk) {
                return true;
            }
            idx += len;
        }
        return false;
    }

    private static boolean isUsernameChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isPhoneSeparator(char c) {
        return c == ' ' || c == '-' || c == '.' || c == '(' || c == ')' || c == '\u200c' || c == '\u00A0';
    }

    private static String digitsOnly(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isAsciiDigit(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String maskPhone(String digits) {
        if (digits == null || digits.length() <= 4) {
            return "***";
        }
        return "***" + digits.substring(digits.length() - 4);
    }

    private static String buildSnippet(String text) {
        if (TextUtils.isEmpty(text)) {
            return "";
        }
        String single = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (single.length() > 140) {
            return single.substring(0, 137) + "...";
        }
        return single;
    }

    private static String resolveDialogName(MessagesController mc, long dialogId) {
        try {
            if (DialogObject.isChatDialog(dialogId)) {
                TLGen_Chat chat = mc.getChat(-dialogId);
                if (chat != null && !TextUtils.isEmpty(chat.title)) {
                    return chat.title;
                }
                return "Group";
            }
            if (DialogObject.isUserDialog(dialogId)) {
                return resolveUserName(mc, dialogId);
            }
        } catch (Throwable ignore) {
        }
        return "Chat";
    }

    private static String resolveUserName(MessagesController mc, long uid) {
        try {
            TLGen_User user = mc.getUser(uid);
            if (user != null) {
                String name = UserObject.getUserName(user);
                if (!TextUtils.isEmpty(name)) {
                    return name;
                }
            }
        } catch (Throwable ignore) {
        }
        return "User";
    }

    // -------------------------------------------------------------------------
    // SQLite Storage & Queries
    // -------------------------------------------------------------------------

    private interface DbTask<T> {
        T run(SQLiteDatabase db) throws Exception;
    }

    private static void ensureTables(SQLiteDatabase db) throws Exception {
        db.executeFast(
                "CREATE TABLE IF NOT EXISTS veyra_privacy_alerts ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "date INTEGER, "
                        + "type INTEGER, "
                        + "severity INTEGER, "
                        + "dialog_id INTEGER, "
                        + "mid INTEGER, "
                        + "sender_id INTEGER, "
                        + "title TEXT, "
                        + "detail TEXT, "
                        + "matched TEXT, "
                        + "snippet TEXT, "
                        + "read INTEGER DEFAULT 0)"
        ).stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS veyra_privacy_alerts_dedup ON veyra_privacy_alerts (type, dialog_id, mid)").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS veyra_privacy_alerts_date ON veyra_privacy_alerts (date)").stepThis().dispose();
    }

    private static <T> T runDb(int account, DbTask<T> task) {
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

    private static void persistDetected(int account, List<AlertEntry> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        Boolean insertedAny = runDb(account, db -> {
            boolean any = false;
            for (int i = 0; i < list.size(); i++) {
                AlertEntry e = list.get(i);
                SQLiteCursor dup = db.queryFinalized(
                        "SELECT id FROM veyra_privacy_alerts WHERE type = ? AND dialog_id = ? AND mid = ? LIMIT 1",
                        e.type, e.dialogId, e.messageId
                );
                boolean exists = dup.next();
                dup.dispose();
                if (exists) {
                    continue;
                }
                SQLitePreparedStatement st = db.executeFast(
                        "INSERT INTO veyra_privacy_alerts (date, type, severity, dialog_id, mid, sender_id, title, detail, matched, snippet, read) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)"
                );
                st.bindInteger(1, e.date);
                st.bindInteger(2, e.type);
                st.bindInteger(3, e.severity);
                st.bindLong(4, e.dialogId);
                st.bindInteger(5, e.messageId);
                st.bindLong(6, e.senderId);
                st.bindString(7, e.title);
                st.bindString(8, e.detail);
                st.bindString(9, e.matched);
                st.bindString(10, e.snippet);
                st.step();
                st.dispose();
                any = true;
            }
            if (any) {
                db.executeFast(
                        "DELETE FROM veyra_privacy_alerts WHERE id NOT IN (SELECT id FROM veyra_privacy_alerts ORDER BY id DESC LIMIT " + MAX_STORED_ALERTS + ")"
                ).stepThis().dispose();
            }
            return any;
        });
        if (Boolean.TRUE.equals(insertedAny)) {
            refreshUnreadStats(account, true);
        }
    }

    private static void refreshUnreadStats(int account, boolean notify) {
        int[] stats = runDb(account, db -> {
            int count = 0;
            int high = 0;
            SQLiteCursor c = db.queryFinalized(
                    "SELECT COUNT(*), COALESCE(MAX(CASE WHEN severity >= " + SEVERITY_HIGH + " THEN 1 ELSE 0 END), 0) FROM veyra_privacy_alerts WHERE read = 0"
            );
            if (c.next()) {
                count = c.intValue(0);
                high = c.intValue(1);
            }
            c.dispose();
            return new int[]{count, high};
        });
        if (stats != null && account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {
            unreadCounts[account] = stats[0];
            unreadHighFlags[account] = stats[1] > 0;
            bootstrapped[account] = true;
            if (notify) {
                notifyListeners(account);
            }
        }
    }

    public static void loadAlerts(int account, Consumer<List<AlertEntry>> callback) {
        queue.postRunnable(() -> {
            List<AlertEntry> result = runDb(account, db -> {
                List<AlertEntry> list = new ArrayList<>();
                SQLiteCursor c = db.queryFinalized(
                        "SELECT id, date, type, severity, dialog_id, mid, sender_id, title, detail, matched, snippet, read "
                                + "FROM veyra_privacy_alerts ORDER BY read ASC, date DESC, id DESC LIMIT " + MAX_STORED_ALERTS
                );
                while (c.next()) {
                    AlertEntry e = new AlertEntry();
                    e.id = c.longValue(0);
                    e.date = c.intValue(1);
                    e.type = c.intValue(2);
                    e.severity = c.intValue(3);
                    e.dialogId = c.longValue(4);
                    e.messageId = c.intValue(5);
                    e.senderId = c.longValue(6);
                    e.title = c.stringValue(7);
                    e.detail = c.stringValue(8);
                    e.matched = c.stringValue(9);
                    e.snippet = c.stringValue(10);
                    e.read = c.intValue(11) != 0;
                    list.add(e);
                }
                c.dispose();
                return list;
            });
            refreshUnreadStats(account, false);
            final List<AlertEntry> finalResult = result != null ? result : Collections.emptyList();
            AndroidUtilities.runOnUIThread(() -> {
                if (callback != null) {
                    callback.accept(finalResult);
                }
            });
        });
    }

    public static void markRead(int account, long alertId) {
        queue.postRunnable(() -> {
            runDb(account, db -> {
                db.executeFast("UPDATE veyra_privacy_alerts SET read = 1 WHERE id = " + alertId).stepThis().dispose();
                return null;
            });
            refreshUnreadStats(account, true);
        });
    }

    public static void dismissAlert(int account, long alertId) {
        queue.postRunnable(() -> {
            runDb(account, db -> {
                db.executeFast("DELETE FROM veyra_privacy_alerts WHERE id = " + alertId).stepThis().dispose();
                return null;
            });
            refreshUnreadStats(account, true);
        });
    }

    public static void markAllRead(int account) {
        queue.postRunnable(() -> {
            runDb(account, db -> {
                db.executeFast("UPDATE veyra_privacy_alerts SET read = 1 WHERE read = 0").stepThis().dispose();
                return null;
            });
            refreshUnreadStats(account, true);
        });
    }

    public static void clearAllAlerts(int account) {
        queue.postRunnable(() -> {
            runDb(account, db -> {
                db.executeFast("DELETE FROM veyra_privacy_alerts").stepThis().dispose();
                return null;
            });
            refreshUnreadStats(account, true);
        });
    }

    public static String typeDisplayName(int type) {
        switch (type) {
            case TYPE_PHONE: return "Phone Number Exposure";
            case TYPE_USER_ID: return "Numeric User ID";
            case TYPE_MENTION: return "Mentions & Profile Links";
            case TYPE_FORWARDED: return "Forwarded Messages";
            case TYPE_SECURITY: return "Login & Phishing Risks";
            case TYPE_CUSTOM: return "Custom Watched Info";
            case TYPE_OUTGOING_LEAK: return "Accidental Leak Guard";
            default: return "Security Alert";
        }
    }

    // -------------------------------------------------------------------------
    // ActionBar 3-Dot Unread Indicator & Overflow Menu Entry (DialogsActivity)
    // -------------------------------------------------------------------------

    public static Drawable createOptionsDotDrawable(Context context, int account) {
        return new OptionsDotDrawable(context, getUnreadCount(account) > 0);
    }

    public static void updateOptionsMenuItem(ActionBarMenuItem item, int account) {
        if (item == null || item.getIconView() == null) {
            return;
        }
        Drawable d = item.getIconView().getDrawable();
        if (!(d instanceof OptionsDotDrawable)) {
            return;
        }
        int unread = getUnreadCount(account);
        ((OptionsDotDrawable) d).update(unread > 0);
        String baseDesc = LocaleController.getString(R.string.AccDescrMoreOptions);
        item.setContentDescription(unread > 0
                ? baseDesc + ", " + unread + (unread == 1 ? " unread security alert" : " unread security alerts")
                : baseDesc);
    }

    public static void addAlertsMenuOption(
            ItemOptions io,
            int account,
            Runnable onOpen,
            @Nullable Runnable onOpenSettings
    ) {
        if (io == null) {
            return;
        }
        int unread = getUnreadCount(account);
        boolean highRisk = hasUnreadHighRisk(account);
        io.add(R.drawable.msg_notifications, "Security Alerts", onOpen);
        ActionBarMenuSubItem sub = io.getLast();
        if (sub == null) {
            return;
        }
        if (onOpenSettings != null) {
            sub.setOnLongClickListener(v -> {
                io.dismiss();
                onOpenSettings.run();
                return true;
            });
        }
        if (unread <= 0) {
            return;
        }

        int badgeBg = highRisk
                ? Theme.getColor(Theme.key_text_RedBold)
                : Theme.getColor(Theme.key_chats_unreadCounter);
        if (badgeBg == 0) {
            badgeBg = highRisk ? 0xFFE53935 : 0xFF3390EC;
        }
        int badgeText = highRisk
                ? 0xFFFFFFFF
                : Theme.getColor(Theme.key_chats_unreadCounterText);
        if (badgeText == 0) {
            badgeText = 0xFFFFFFFF;
        }
        sub.setIconColor(badgeBg);

        TextView badge = new TextView(sub.getContext());
        badge.setText(unread > 99 ? "99+" : String.valueOf(unread));
        badge.setTypeface(AndroidUtilities.bold());
        badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        badge.setTextColor(badgeText);
        badge.setGravity(Gravity.CENTER);
        badge.setSingleLine(true);
        badge.setMinWidth(AndroidUtilities.dp(20));
        badge.setPadding(AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6), 0);
        badge.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10), badgeBg));
        sub.addView(badge, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT,
                20,
                Gravity.CENTER_VERTICAL | (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT)
        ));

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) sub.getTextView().getLayoutParams();
        if (lp != null) {
            int extra = AndroidUtilities.dp(unread > 9 ? 44 : 34);
            if (LocaleController.isRTL) {
                lp.leftMargin = Math.max(lp.leftMargin, extra);
            } else {
                lp.rightMargin = Math.max(lp.rightMargin, extra);
            }
            sub.getTextView().setLayoutParams(lp);
        }
    }

    private static final class OptionsDotDrawable extends Drawable {
        private final Drawable baseIcon;
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cutoutPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean hasUnread;
        private int currentAlpha = 255;

        OptionsDotDrawable(Context context, boolean hasUnread) {
            Drawable src = ContextCompat.getDrawable(context, R.drawable.ic_ab_other);
            this.baseIcon = src != null ? src.mutate() : null;
            this.cutoutPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            update(hasUnread);
        }

        void update(boolean hasUnread) {
            if (this.hasUnread == hasUnread) {
                return;
            }
            this.hasUnread = hasUnread;
            invalidateSelf();
        }

        @Override
        public int getIntrinsicWidth() {
            int base = baseIcon != null ? baseIcon.getIntrinsicWidth() : 0;
            return Math.max(base, AndroidUtilities.dp(28));
        }

        @Override
        public int getIntrinsicHeight() {
            int base = baseIcon != null ? baseIcon.getIntrinsicHeight() : 0;
            return Math.max(base, AndroidUtilities.dp(28));
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            if (baseIcon != null) {
                int iconW = baseIcon.getIntrinsicWidth() > 0 ? baseIcon.getIntrinsicWidth() : AndroidUtilities.dp(24);
                int iconH = baseIcon.getIntrinsicHeight() > 0 ? baseIcon.getIntrinsicHeight() : AndroidUtilities.dp(24);
                int cx = bounds.centerX();
                int cy = bounds.centerY();
                baseIcon.setBounds(cx - iconW / 2, cy - iconH / 2, cx + iconW / 2, cy + iconH / 2);
            }

            if (!hasUnread) {
                if (baseIcon != null) {
                    baseIcon.draw(canvas);
                }
                return;
            }

            float dotR = AndroidUtilities.dpf2(4f);
            float cutoutR = dotR + AndroidUtilities.dpf2(1.5f);
            float dotCx = bounds.centerX() + AndroidUtilities.dpf2(6.5f);
            float dotCy = bounds.centerY() - AndroidUtilities.dpf2(6.5f);

            int save = canvas.saveLayer(
                    bounds.left - cutoutR,
                    bounds.top - cutoutR,
                    bounds.right + cutoutR,
                    bounds.bottom + cutoutR,
                    null
            );
            if (baseIcon != null) {
                baseIcon.draw(canvas);
            }
            canvas.drawCircle(dotCx, dotCy, cutoutR, cutoutPaint);

            int dotColor = Theme.getColor(Theme.key_text_RedBold);
            if (dotColor == 0) {
                dotColor = 0xFFE53935;
            }
            dotPaint.setColor(dotColor);
            dotPaint.setAlpha(currentAlpha);
            canvas.drawCircle(dotCx, dotCy, dotR, dotPaint);

            canvas.restoreToCount(save);
        }

        @Override
        public void setAlpha(int alpha) {
            currentAlpha = alpha;
            if (baseIcon != null) {
                baseIcon.setAlpha(alpha);
            }
            dotPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            if (baseIcon != null) {
                baseIcon.setColorFilter(colorFilter);
            }
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
