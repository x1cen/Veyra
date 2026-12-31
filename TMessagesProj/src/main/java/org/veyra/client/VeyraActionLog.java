package org.veyra.client;

import android.text.TextUtils;
import android.util.LongSparseArray;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tlgen.*;

import java.io.File;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

// Veyra: Action Log of private chats. Records what the other person did in the chat and to their
// profile: deleted, edited and reacted-to messages, name, username, photo, phone, bio, Premium,
// contact, emoji status, birthday, last seen hidden/shown, new stories, typing that ended without a
// message, online changes, and a wiped chat. Each category can be turned off (VeyraUIConfig.actionLog*);
// entries older than the retention period are deleted. Reads of your messages are not logged (too
// frequent to be worth keeping); only how long they take to read is kept, as one running average.
// Profile photos are saved as small files (files/veyra_avatars/hist_*) for the profile history.
//
// Storage: two tables in the account's veyra.db, so the log follows the Veyra database (export,
// import, logout).
//   veyra_action_log      one row per event (uid = the user's id, mid = message id when there is one);
//   veyra_action_profile  the last known profile values, so a change is noticed even when it happened
//                         while the app was closed. The first value seen only sets the baseline.
// Hooks run on Telegram's threads and only copy plain values; comparing and writing happens on an
// own queue, never on the UI thread.
public final class VeyraActionLog {

    public static final int TYPE_MESSAGE_DELETED = 1;
    public static final int TYPE_MESSAGES_DELETED = 2;
    public static final int TYPE_MESSAGE_EDITED = 3;
    public static final int TYPE_REACTION_ADDED = 4;
    public static final int TYPE_REACTION_REMOVED = 5;
    public static final int TYPE_NAME = 6;
    public static final int TYPE_USERNAME = 7;
    public static final int TYPE_PHOTO = 8;
    public static final int TYPE_PHONE = 9;
    public static final int TYPE_BIO = 10;
    public static final int TYPE_PREMIUM = 11;
    public static final int TYPE_CONTACT = 12;
    public static final int TYPE_ONLINE = 13;
    // No longer logged; kept so old rows can be recognised and removed.
    public static final int TYPE_READ = 14;
    public static final int TYPE_CHAT_WIPED = 15;
    public static final int TYPE_ACCOUNT_DELETED = 16;
    // They typed (or recorded) and stopped without sending; extra = seconds of typing, new_value = kind.
    public static final int TYPE_TYPED_NOT_SENT = 17;
    // new_value "0" = last seen hidden by their privacy settings, "1" = visible again.
    public static final int TYPE_LAST_SEEN = 18;
    // Values: custom emoji document id, "0" = none.
    public static final int TYPE_EMOJI_STATUS = 19;
    // Values: "d.m" or "d.m.yyyy", "" = none.
    public static final int TYPE_BIRTHDAY = 20;
    // New stories: old/new value = highest story id seen (ids grow by one per story).
    public static final int TYPE_STORY = 21;
    // Profile-table key, not an event: "reads:seconds:lastMaxId" of how fast they read your messages.
    private static final int KEY_READ_DELAY = 22;

    public static final String TYPING_TEXT = "text";
    public static final String TYPING_VOICE = "voice";
    public static final String TYPING_ROUND = "round";

    // Filter groups for the log screen.
    public static final int GROUP_ALL = 0;
    public static final int GROUP_MESSAGES = 1;
    public static final int GROUP_PROFILE = 2;
    public static final int GROUP_ACTIVITY = 3;
    public static final int GROUP_REACTIONS = 4;

    // A batch with more deleted messages than this is logged as one "deleted N messages" entry.
    private static final int MAX_SINGLE_DELETIONS = 10;
    // Older entries of a user are dropped beyond this.
    private static final int MAX_ENTRIES_PER_USER = 5000;
    // Online changes this close to the previous one of the same kind replace it.
    private static final int MERGE_WINDOW = 60;
    private static final int PREVIEW_LENGTH = 300;

    public static int groupOf(int type) {
        switch (type) {
            case TYPE_MESSAGE_DELETED:
            case TYPE_MESSAGES_DELETED:
            case TYPE_MESSAGE_EDITED:
            case TYPE_CHAT_WIPED:
                return GROUP_MESSAGES;
            case TYPE_REACTION_ADDED:
            case TYPE_REACTION_REMOVED:
                return GROUP_REACTIONS;
            case TYPE_ONLINE:
            case TYPE_TYPED_NOT_SENT:
            case TYPE_LAST_SEEN:
            case TYPE_STORY:
                return GROUP_ACTIVITY;
            default:
                return GROUP_PROFILE;
        }
    }

    // The per-category switches of the settings.
    public static boolean isTypeEnabled(int type) {
        switch (type) {
            case TYPE_MESSAGE_DELETED:
            case TYPE_MESSAGES_DELETED:
            case TYPE_MESSAGE_EDITED:
            case TYPE_CHAT_WIPED:
                return VeyraUIConfig.actionLogMessages;
            case TYPE_REACTION_ADDED:
            case TYPE_REACTION_REMOVED:
                return VeyraUIConfig.actionLogReactions;
            case TYPE_ONLINE:
                return VeyraUIConfig.actionLogOnline;
            case TYPE_TYPED_NOT_SENT:
                return VeyraUIConfig.actionLogTyping;
            case TYPE_LAST_SEEN:
                return VeyraUIConfig.actionLogLastSeen;
            case TYPE_STORY:
                return VeyraUIConfig.actionLogStories;
            case TYPE_ACCOUNT_DELETED:
                return true;
            default:
                return VeyraUIConfig.actionLogProfile;
        }
    }

    public static final class Entry {
        public long id;
        public long uid;
        public int date;
        public int type;
        public int mid;
        public String oldValue;
        public String newValue;
        public int extra;
    }

    public interface Listener {
        void onActionLogChanged(int account, long uid);
    }

    private static final DispatchQueue queue = new DispatchQueue("veyraActionLog");
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private VeyraActionLog() {
    }

    public static void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public static void removeListener(Listener l) {
        listeners.remove(l);
    }

    static void notifyChanged(int account, long uid) {
        if (listeners.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (Listener l : listeners) {
                l.onActionLogChanged(account, uid);
            }
        });
    }

    public static boolean isEnabled() {
        return VeyraUIConfig.actionLogEnabled;
    }

    // ---- which chats are logged ----

    // Telegram's own accounts: notifications (777000, 42777) and the local support users (333xxx).
    private static boolean isServiceId(long uid) {
        return uid == 777000 || uid == 42777 || uid / 1000 == 333;
    }

    // Private chats with real people: no bots, no yourself, no Telegram service account.
    private static boolean isLoggableUser(int account, TLGen_User user) {
        if (user == null || user.bot || user.self || user.deleted || user.id <= 0 || isServiceId(user.id)) {
            return false;
        }
        if (VeyraProtection.isProtectedUser(account, user.id)) {
            return false;
        }
        return user.id != UserConfig.getInstance(account).getClientUserId();
    }

    private static boolean isLoggableUserId(MessagesController mc, int account, long uid) {
        if (uid <= 0 || isServiceId(uid) || uid == UserConfig.getInstance(account).getClientUserId() || VeyraProtection.isProtectedUser(account, uid)) {
            return false;
        }
        TLGen_User user = null;
        try {
            user = mc.getUser(uid);
        } catch (Throwable ignore) {
        }
        return user == null || !user.bot;
    }

    private static boolean isLoggableUserId(int account, long uid) {
        return isLoggableUserId(MessagesController.getInstance(account), account, uid);
    }

    // Users we already have a profile baseline or log history for, so peer-deleting a chat does not
    // silently stop logging their future updates.
    private static final java.util.concurrent.ConcurrentHashMap<Integer, java.util.Set<Long>> knownUsersByAccount = new java.util.concurrent.ConcurrentHashMap<>();
    private static final boolean[] knownUsersLoaded = new boolean[UserConfig.MAX_ACCOUNT_COUNT];

    private static java.util.Set<Long> knownUsers(int account) {
        return knownUsersByAccount.computeIfAbsent(account, k -> java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>()));
    }

    private static void ensureKnownUsersLoaded(int account) {
        if (account < 0 || account >= knownUsersLoaded.length || knownUsersLoaded[account]) {
            return;
        }
        knownUsersLoaded[account] = true;
        queue.postRunnable(() -> run(account, db -> {
            java.util.Set<Long> set = knownUsers(account);
            SQLiteCursor c = null;
            try {
                c = db.queryFinalized("SELECT DISTINCT uid FROM veyra_action_profile UNION SELECT DISTINCT uid FROM veyra_action_log");
                while (c.next()) {
                    set.add(c.longValue(0));
                }
            } finally {
                if (c != null) c.dispose();
            }
            return null;
        }));
    }

    // Only people you have (or had) a private chat with, or actively watch; random group members aren't followed.
    private static boolean hasPrivateChat(MessagesController mc, int account, long uid) {
        try {
            if (mc.dialogs_dict.get(uid) != null) {
                return true;
            }
        } catch (Throwable ignore) {
        }
        if (VeyraAntiDelete.isChatDeleted(account, uid, null) || VeyraActionWatch.isWatched(account, uid)) {
            return true;
        }
        ensureKnownUsersLoaded(account);
        java.util.Set<Long> set = knownUsersByAccount.get(account);
        return set != null && set.contains(uid);
    }

    // ---- hooks ----

    // MessagesController.putUser: a full (non-min) user object arrived from the server.
    // The controller is passed in: putUser also runs inside the MessagesController constructor
    // (addSupportUser), where MessagesController.getInstance would build another controller.
    public static void onUserObject(MessagesController mc, int account, TLGen_User user) {
        if (mc != null && user != null && !user.min && user.deleted && user.id > 0 && !isServiceId(user.id)
                && !VeyraProtection.isProtectedUser(account, user.id)
                && user.id != UserConfig.getInstance(account).getClientUserId() && hasPrivateChat(mc, account, user.id)) {
            onAccountDeleted(mc, account, user);
            return;
        }
        if (!isEnabled() || mc == null || user == null || user.min || !isLoggableUser(account, user) || !hasPrivateChat(mc, account, user.id)) {
            return;
        }
        final long uid = user.id;
        // A contact's name is the one you saved, not theirs: only TL_updateUserName carries their own.
        final String name = user.contact ? null : fullName(user.first_name, user.last_name);
        final String username = usernames(user.username, user.usernames);
        final Long photo = user.photo == null ? Long.valueOf(0) : (user.photo.personal ? null : Long.valueOf(user.photo.photo_id));
        final String phone = TextUtils.isEmpty(user.phone) ? null : user.phone;
        final boolean premium = user.premium;
        final Boolean mutual = user.contact ? Boolean.valueOf(user.mutual_contact) : null;
        final String emoji = String.valueOf(DialogObject.getEmojiStatusDocumentId(user.emoji_status));
        final String lastSeen = lastSeenValue(user.status);
        final int storyMax = user.stories_max_id != null ? user.stories_max_id.max_id : 0;
        if (photo != null) {
            TLGen_User previous = mc.getUser(uid);
            if (previous != null && previous.photo != null && !previous.photo.personal && previous.photo.photo_id != photo) {
                snapshotPhoto(account, uid, previous.photo);
            }
            if (photo != 0) {
                snapshotPhoto(account, uid, user.photo);
            }
        }
        queue.postRunnable(() -> {
            Profile p = profile(account, uid);
            boolean changed = false;
            changed |= compare(account, uid, p, TYPE_EMOJI_STATUS, emoji);
            if (lastSeen != null) changed |= compare(account, uid, p, TYPE_LAST_SEEN, lastSeen);
            if (storyMax > 0) changed |= storySeen(account, uid, p, storyMax);
            if (name != null) changed |= compare(account, uid, p, TYPE_NAME, name);
            changed |= compare(account, uid, p, TYPE_USERNAME, username);
            if (photo != null) changed |= compare(account, uid, p, TYPE_PHOTO, String.valueOf(photo));
            if (phone != null) changed |= compare(account, uid, p, TYPE_PHONE, phone);
            changed |= compare(account, uid, p, TYPE_PREMIUM, premium ? "1" : "0");
            if (mutual != null) changed |= compare(account, uid, p, TYPE_CONTACT, mutual ? "1" : "0");
            if (changed) {
                saveProfile(account, uid, p);
            }
        });
    }

    // The person deleted their Telegram account. putUser hasn't stored the new object yet, so the
    // controller still holds the account as it was: VeyraDeletedAccounts remembers its name, username
    // and photo. Without it (never loaded), the last values this log saw are used. Logged once.
    private static void onAccountDeleted(MessagesController mc, int account, TLGen_User user) {
        final long uid = user.id;
        TLGen_User previous = null;
        try {
            previous = mc.getUser(uid);
        } catch (Throwable ignore) {
        }
        final boolean usable = previous != null && !previous.deleted;
        if (usable) {
            VeyraDeletedAccounts.onUserDeleted(account, user, previous, null, null);
        }
        queue.postRunnable(() -> {
            Profile p = profile(account, uid);
            if (!usable) {
                VeyraDeletedAccounts.onUserDeleted(account, user, null, p.get(TYPE_NAME), firstUsername(p.get(TYPE_USERNAME)));
            }
            if (isEnabled() && !"1".equals(p.get(TYPE_ACCOUNT_DELETED))) {
                p.set(TYPE_ACCOUNT_DELETED, "1");
                saveProfile(account, uid, p);
                insert(account, uid, now(account, 0), TYPE_ACCOUNT_DELETED, 0, null, null, 0, false);
            }
        });
    }

    // "@a @b" (as stored) -> "a".
    private static String firstUsername(String stored) {
        if (TextUtils.isEmpty(stored)) {
            return null;
        }
        String first = stored.trim().split(" ")[0];
        return first.startsWith("@") ? first.substring(1) : first;
    }

    // Drops everything logged about one person (VeyraDeletedAccounts, when a deleted account's chat is deleted).
    public static void forgetUser(int account, long uid) {
        queue.postRunnable(() -> {
            run(account, db -> {
                db.executeFast(String.format(Locale.US, "DELETE FROM veyra_action_log WHERE uid = %d", uid)).stepThis().dispose();
                db.executeFast(String.format(Locale.US, "DELETE FROM veyra_action_profile WHERE uid = %d", uid)).stepThis().dispose();
                return null;
            });
            LongSparseArray<Profile> map = profiles.get(account);
            if (map != null) {
                map.remove(uid);
            }
            java.util.Set<Long> known = knownUsersByAccount.get(account);
            if (known != null) {
                known.remove(uid);
            }
            deletePhotos(account, uid);
            VeyraActionWatch.setWatched(account, uid, false);
            notifyChanged(account, uid);
        });
    }

    // MessagesController.loadFullUser: the user's full info (bio) arrived from the server.
    public static void onUserFull(MessagesController mc, int account, TLGen_UserFull full) {
        if (!isEnabled() || mc == null || full == null) {
            return;
        }
        TLGen_User user = full.user;
        final long uid = full.id != 0 ? full.id : (user != null ? user.id : 0);
        if (user != null ? !isLoggableUser(account, user) : !isLoggableUserId(mc, account, uid)) {
            return;
        }
        if (!hasPrivateChat(mc, account, uid)) {
            return;
        }
        final String bio = full.about == null ? "" : full.about;
        final String birthday = birthdayValue(full.birthday);
        queue.postRunnable(() -> {
            Profile p = profile(account, uid);
            boolean changed = compare(account, uid, p, TYPE_BIO, bio);
            changed |= compare(account, uid, p, TYPE_BIRTHDAY, birthday);
            if (changed) {
                saveProfile(account, uid, p);
            }
        });
    }

    // MessagesController.processUpdateArray: every incoming update passes here once.
    // fromDifference: the update arrived late, through getDifference (its timing says nothing).
    public static void onUpdate(MessagesController mc, int account, TLGen_Update update, int date, boolean fromDifference) {
        if (!isEnabled() || mc == null || update == null) {
            return;
        }
        try {
            if (update instanceof TLGen_Update_updateUserName) {
                TLGen_Update_updateUserName u = (TLGen_Update_updateUserName) update;
                if (!isLoggableUserId(mc, account, u.user_id) || !hasPrivateChat(mc, account, u.user_id)) return;
                final String name = fullName(u.first_name, u.last_name);
                final String username = usernames(null, u.usernames);
                final long uid = u.user_id;
                queue.postRunnable(() -> {
                    Profile p = profile(account, uid);
                    boolean changed = compare(account, uid, p, TYPE_NAME, name);
                    changed |= compare(account, uid, p, TYPE_USERNAME, username);
                    if (changed) saveProfile(account, uid, p);
                });
            } else if (update instanceof TLGen_Update_updateUserPhone) {
                TLGen_Update_updateUserPhone u = (TLGen_Update_updateUserPhone) update;
                if (TextUtils.isEmpty(u.phone) || !isLoggableUserId(mc, account, u.user_id) || !hasPrivateChat(mc, account, u.user_id)) return;
                final String phone = u.phone;
                final long uid = u.user_id;
                queue.postRunnable(() -> {
                    Profile p = profile(account, uid);
                    if (compare(account, uid, p, TYPE_PHONE, phone)) saveProfile(account, uid, p);
                });
            } else if (update instanceof TLGen_Update_updateUserStatus) {
                TLGen_Update_updateUserStatus u = (TLGen_Update_updateUserStatus) update;
                final String seen = lastSeenValue(u.status);
                if (seen != null && isLoggableUserId(mc, account, u.user_id) && hasPrivateChat(mc, account, u.user_id)) {
                    final long seenUid = u.user_id;
                    queue.postRunnable(() -> {
                        Profile p = profile(account, seenUid);
                        if (compare(account, seenUid, p, TYPE_LAST_SEEN, seen)) saveProfile(account, seenUid, p);
                    });
                }
                if (!VeyraUIConfig.actionLogOnline && !VeyraActionWatch.wantsOnlineTracking(account, u.user_id)) return;
                final String online;
                if (u.status instanceof TLGen_UserStatus_userStatusOnline) {
                    online = "1";
                } else if (u.status instanceof TLGen_UserStatus_userStatusOffline) {
                    online = "0";
                } else {
                    return; // hidden by their privacy settings: nothing to tell
                }
                if (!isLoggableUserId(mc, account, u.user_id) || !hasPrivateChat(mc, account, u.user_id)) return;
                final long uid = u.user_id;
                final int when = online.equals("0") && u.status.expires > 0 ? u.status.expires : now(account, date);
                queue.postRunnable(() -> {
                    Profile p = profile(account, uid);
                    String old = p.get(TYPE_ONLINE);
                    if (online.equals(old)) return;
                    p.set(TYPE_ONLINE, online);
                    saveProfile(account, uid, p);
                    if (old != null) {
                        insert(account, uid, when, TYPE_ONLINE, 0, old, online, 0, false);
                    }
                });
            } else if (update instanceof TLGen_Update_updateUserEmojiStatus) {
                TLGen_Update_updateUserEmojiStatus u = (TLGen_Update_updateUserEmojiStatus) update;
                if (!isLoggableUserId(mc, account, u.user_id) || !hasPrivateChat(mc, account, u.user_id)) return;
                final String emoji = String.valueOf(DialogObject.getEmojiStatusDocumentId(u.emoji_status));
                final long uid = u.user_id;
                queue.postRunnable(() -> {
                    Profile p = profile(account, uid);
                    if (compare(account, uid, p, TYPE_EMOJI_STATUS, emoji)) saveProfile(account, uid, p);
                });
            } else if (update instanceof TLGen_Update_updateUserTyping) {
                TLGen_Update_updateUserTyping u = (TLGen_Update_updateUserTyping) update;
                boolean trackUnsent = VeyraUIConfig.actionLogTyping || VeyraActionWatch.wantsTypingTracking(account, u.user_id);
                boolean liveWatch = VeyraActionWatch.wantsLiveTyping(account, u.user_id);
                if ((!trackUnsent && !liveWatch) || u.top_msg_id != 0 || !isLoggableUserId(mc, account, u.user_id) || !hasPrivateChat(mc, account, u.user_id)) return;
                String kind;
                if (u.action instanceof TLGen_SendMessageAction_sendMessageTypingAction) {
                    kind = TYPING_TEXT;
                } else if (u.action instanceof TLGen_SendMessageAction_sendMessageRecordAudioAction) {
                    kind = TYPING_VOICE;
                } else if (u.action instanceof TLGen_SendMessageAction_sendMessageRecordRoundAction) {
                    kind = TYPING_ROUND;
                } else if (u.action instanceof TLGen_SendMessageAction_sendMessageCancelAction) {
                    kind = null;
                } else {
                    return; // choosing a sticker, uploading, ...: not typing
                }
                if (liveWatch && kind != null) {
                    final long typingUid = u.user_id;
                    final String liveKind = kind;
                    queue.postRunnable(() -> VeyraActionWatch.onLiveTyping(account, typingUid, liveKind));
                }
                if (trackUnsent) {
                    onTyping(account, u.user_id, kind, now(account, 0));
                }
            } else if (update instanceof TLGen_Update_updateReadHistoryOutbox) {
                TLGen_Update_updateReadHistoryOutbox u = (TLGen_Update_updateReadHistoryOutbox) update;
                if (fromDifference || !(u.peer instanceof TLGen_Peer_peerUser)) return;
                final long uid = u.peer.user_id;
                if (!isLoggableUserId(mc, account, uid) || !hasPrivateChat(mc, account, uid)) return;
                onReadOutbox(account, uid, u.max_id, now(account, date));
            } else if (update instanceof TLGen_Update_updateStory) {
                TLGen_Update_updateStory u = (TLGen_Update_updateStory) update;
                if (!(u.peer instanceof TLGen_Peer_peerUser) || !(u.story instanceof TL_stories.TL_storyItem)) return;
                final long uid = u.peer.user_id;
                if (!isLoggableUserId(mc, account, uid) || !hasPrivateChat(mc, account, uid)) return;
                final int storyId = u.story.id;
                queue.postRunnable(() -> {
                    Profile p = profile(account, uid);
                    if (storySeen(account, uid, p, storyId)) saveProfile(account, uid, p);
                });
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    // ---- new event sources ----

    // "1" = last seen visible (online/offline), "0" = hidden by their privacy settings, null = unknown or
    // hidden only because you hid yours (by_me): that says nothing about them.
    private static String lastSeenValue(TLGen_UserStatus status) {
        if (status == null) {
            return null;
        }
        if (status instanceof TLGen_UserStatus_userStatusOnline || status instanceof TLGen_UserStatus_userStatusOffline) {
            return "1";
        }
        if (status.by_me) {
            return null;
        }
        if (status instanceof TLGen_UserStatus_userStatusRecently || status instanceof TLGen_UserStatus_userStatusLastWeek || status instanceof TLGen_UserStatus_userStatusLastMonth) {
            return "0";
        }
        return null;
    }

    private static String birthdayValue(TLGen_Birthday b) {
        if (b == null || b.day <= 0 || b.month <= 0) {
            return "";
        }
        return b.day + "." + b.month + ((b.flags & 1) != 0 && b.year > 0 ? "." + b.year : "");
    }

    // Log queue. Story ids of a person grow by one per story, so the gap is the number of new stories.
    private static boolean storySeen(int account, long uid, Profile p, int storyId) {
        int old = parseInt(p.get(TYPE_STORY));
        if (storyId <= old) {
            return false;
        }
        p.set(TYPE_STORY, String.valueOf(storyId));
        if (old > 0 && isTypeEnabled(TYPE_STORY)) {
            insert(account, uid, now(account, 0), TYPE_STORY, 0, String.valueOf(old), String.valueOf(storyId), storyId - old, true);
        }
        return true;
    }

    // -- typing that ends without a message --

    // A typing session ends this long after the last "typing" (Telegram repeats it every ~5 s) ...
    private static final int TYPING_IDLE = 30;
    // ... or this long after an explicit "stopped typing".
    private static final int TYPING_CANCEL_WAIT = 12;
    // Typing more than this after the previous one starts a new session.
    private static final int TYPING_GAP = 60;

    private static final class TypingSession {
        int start;
        int last;
        int cancelledAt;
        String kind;
    }

    // "<account>_<uid>" -> session. Log queue only.
    private static final HashMap<String, TypingSession> typing = new HashMap<>();

    private static void onTyping(int account, long uid, String kind, int when) {
        queue.postRunnable(() -> {
            String key = account + "_" + uid;
            TypingSession s = typing.get(key);
            if (kind == null) {
                if (s != null) {
                    s.cancelledAt = when;
                    scheduleTypingCheck(account, uid, key, s, TYPING_CANCEL_WAIT);
                }
                return;
            }
            if (s == null || when - s.last > TYPING_GAP) {
                s = new TypingSession();
                s.start = when;
                typing.put(key, s);
            }
            s.last = when;
            s.cancelledAt = 0;
            // A recording outranks text typing in the same session.
            if (s.kind == null || TYPING_TEXT.equals(s.kind)) {
                s.kind = kind;
            }
            scheduleTypingCheck(account, uid, key, s, TYPING_IDLE + 2);
        });
    }

    private static void scheduleTypingCheck(int account, long uid, String key, TypingSession s, int delaySeconds) {
        queue.postRunnable(() -> {
            if (typing.get(key) != s) {
                return;
            }
            int now = now(account, 0);
            boolean over = s.cancelledAt > 0 ? now - s.cancelledAt >= TYPING_CANCEL_WAIT : now - s.last >= TYPING_IDLE;
            if (!over) {
                return; // a later check covers it
            }
            typing.remove(key);
            final int start = s.start;
            final int length = Math.max(1, s.last - s.start + 5);
            final String kind = s.kind;
            // Did a message from them arrive since they started? Then it wasn't abandoned.
            MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
                int count = 1;
                try {
                    SQLiteDatabase db = MessagesStorage.getInstance(account).getDatabase();
                    if (db != null) {
                        Integer n = db.executeInt(String.format(Locale.US, "SELECT COUNT(*) FROM messages_v2 WHERE uid = %d AND out = 0 AND date >= %d", uid, start - 5));
                        count = n != null ? n : 1;
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                }
                if (count == 0) {
                    queue.postRunnable(() -> insert(account, uid, now(account, 0), TYPE_TYPED_NOT_SENT, 0, null, kind, length, false));
                }
            });
        }, delaySeconds * 1000L);
    }

    // -- how fast they read your messages --

    // Ignored above this: a read that late is more likely an old chat opened again than a reply time.
    private static final int MAX_READ_DELAY = 7 * 86400;

    private static void onReadOutbox(int account, long uid, int maxId, int when) {
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            int sent = 0;
            SQLiteCursor c = null;
            try {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    c = db.queryFinalized(String.format(Locale.US, "SELECT date FROM messages_v2 WHERE uid = %d AND mid = %d AND out = 1", uid, maxId));
                    if (c.next()) sent = c.intValue(0);
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (c != null) c.dispose();
            }
            final int delay = when - sent;
            if (sent <= 0 || delay < 0 || delay > MAX_READ_DELAY) {
                return;
            }
            queue.postRunnable(() -> {
                Profile p = profile(account, uid);
                long[] v = readDelayValues(p.get(KEY_READ_DELAY));
                if (maxId <= v[2]) {
                    return; // already counted
                }
                p.set(KEY_READ_DELAY, (v[0] + 1) + ":" + (v[1] + delay) + ":" + maxId);
                saveProfile(account, uid, p);
            });
        });
    }

    private static long[] readDelayValues(String stored) {
        long[] v = new long[3];
        if (!TextUtils.isEmpty(stored)) {
            String[] parts = stored.split(":");
            for (int i = 0; i < Math.min(3, parts.length); i++) {
                try {
                    v[i] = Long.parseLong(parts[i]);
                } catch (NumberFormatException ignore) {
                }
            }
        }
        return v;
    }

    // {number of reads measured, average seconds} (all time). Result on the UI thread.
    public static void readDelay(int account, long uid, Callback<int[]> callback) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            AndroidUtilities.runOnUIThread(() -> callback.run(new int[]{0, -1}));
            return;
        }
        queue.postRunnable(() -> {
            long[] v = readDelayValues(profile(account, uid).get(KEY_READ_DELAY));
            final int[] result = {(int) v[0], v[0] > 0 ? (int) (v[1] / v[0]) : -1};
            AndroidUtilities.runOnUIThread(() -> callback.run(result));
        });
    }

    // -- profile photos, for the profile history --

    // Small copy of a profile photo: files/veyra_avatars/hist_<account>_<uid>_<photo id>.jpg.
    public static File photoFile(int account, long uid, long photoId) {
        return new File(VeyraDeletedAccounts.avatarsDir(), "hist_" + account + "_" + uid + "_" + photoId + ".jpg");
    }

    // Photos saved from a downloaded avatar; a copy made from the blurred thumbnail is replaced later.
    private static final java.util.Set<String> goodPhotos = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    // A blurred thumbnail is a few hundred bytes; a downloaded avatar is larger.
    private static final int STRIPPED_MAX_SIZE = 3000;

    private static void snapshotPhoto(int account, long uid, TLRPC.UserProfilePhoto photo) {
        if (photo == null || photo.photo_id == 0 || photo.personal || !VeyraUIConfig.actionLogProfile) {
            return;
        }
        final String key = account + "_" + uid + "_" + photo.photo_id;
        if (goodPhotos.contains(key)) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            File target = photoFile(account, uid, photo.photo_id);
            if (target.exists() && target.length() > STRIPPED_MAX_SIZE) {
                goodPhotos.add(key);
                return;
            }
            String saved = VeyraDeletedAccounts.savePhoto(account, photo, target, false);
            if (saved != null) {
                goodPhotos.add(key);
            } else if (!target.exists()) {
                VeyraDeletedAccounts.savePhoto(account, photo, target, true);
            }
        });
    }

    private static void deletePhotos(int account, long uid) {
        Utilities.globalQueue.postRunnable(() -> {
            String prefix = uid == 0 ? "hist_" + account + "_" : "hist_" + account + "_" + uid + "_";
            File[] files = VeyraDeletedAccounts.avatarsDir().listFiles();
            if (files == null) {
                return;
            }
            for (File f : files) {
                if (f.getName().startsWith(prefix)) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
            goodPhotos.clear();
        });
    }

    // MessagesController, storage queue: messages are about to be marked deleted by an update.
    // dialogId is 0 when Telegram didn't say which private chat or basic group they belong to.
    public static void onMessagesDeleted(int account, long dialogId, List<Integer> ids) {
        if (!isEnabled() || !VeyraUIConfig.actionLogMessages || ids == null || ids.isEmpty() || dialogId < 0) {
            return;
        }
        HashMap<Long, ArrayList<TLRPC.Message>> byUser = new HashMap<>();
        SQLiteCursor cursor = null;
        try {
            SQLiteDatabase db = MessagesStorage.getInstance(account).getDatabase();
            if (db == null) return;
            for (int start = 0; start < ids.size(); start += 500) {
                String list = TextUtils.join(",", ids.subList(start, Math.min(ids.size(), start + 500)));
                String sql = dialogId != 0
                        ? String.format(Locale.US, "SELECT uid, data FROM messages_v2 WHERE mid IN(%s) AND uid = %d", list, dialogId)
                        : String.format(Locale.US, "SELECT uid, data FROM messages_v2 WHERE mid IN(%s) AND is_channel = 0 AND uid > 0", list);
                cursor = db.queryFinalized(sql);
                while (cursor.next()) {
                    long uid = cursor.longValue(0);
                    TLRPC.Message msg = readMessage(cursor, 1);
                    if (msg == null || msg.isDeleted || uid <= 0
                            || VeyraAntiDelete.isSelfDeleted(account, uid, msg.id)
                            || VeyraAntiDelete.isMessageDeleted(account, uid, msg.id)) {
                        continue;
                    }
                    ArrayList<TLRPC.Message> arr = byUser.get(uid);
                    if (arr == null) {
                        arr = new ArrayList<>();
                        byUser.put(uid, arr);
                    }
                    arr.add(msg);
                }
                cursor.dispose();
                cursor = null;
            }
        } catch (Throwable t) {
            FileLog.e(t);
        } finally {
            if (cursor != null) cursor.dispose();
        }
        if (byUser.isEmpty()) {
            return;
        }
        final int when = now(account, 0);
        for (java.util.Map.Entry<Long, ArrayList<TLRPC.Message>> e : byUser.entrySet()) {
            final long uid = e.getKey();
            if (!isLoggableUserId(account, uid)) continue;
            final ArrayList<TLRPC.Message> msgs = e.getValue();
            if (msgs.size() > MAX_SINGLE_DELETIONS) {
                int mine = 0;
                for (int i = 0; i < msgs.size(); i++) {
                    if (msgs.get(i).out) mine++;
                }
                final String summary = msgs.size() + ":" + mine;
                queue.postRunnable(() -> insert(account, uid, when, TYPE_MESSAGES_DELETED, 0, null, summary, msgs.size(), false));
            } else {
                for (int i = 0; i < msgs.size(); i++) {
                    final TLRPC.Message m = msgs.get(i);
                    final String preview = preview(m);
                    final int out = m.out ? 1 : 0;
                    queue.postRunnable(() -> insert(account, uid, when, TYPE_MESSAGE_DELETED, m.id, preview, null, out, false));
                }
            }
        }
    }

    // An incoming message changed its text (live edit update or a reload of history).
    public static void onMessageEdited(int account, long dialogId, int mid, String oldText, String newText) {
        if (!isEnabled() || !VeyraUIConfig.actionLogMessages || dialogId <= 0 || TextUtils.equals(oldText, newText) || !isLoggableUserId(account, dialogId)) {
            return;
        }
        final String o = trim(oldText);
        final String n = trim(newText);
        final int when = now(account, 0);
        queue.postRunnable(() -> {
            Entry last = lastEntry(account, dialogId, TYPE_MESSAGE_EDITED, mid);
            if (last != null && TextUtils.equals(last.newValue, n)) {
                return; // the same edit seen through both paths
            }
            insert(account, dialogId, when, TYPE_MESSAGE_EDITED, mid, o, n, 0, false);
        });
    }

    // Reactions are recorded by VeyraReactions (one record shared with Reaction History and the Group Action
    // Log); this log shows the other person's rows of a private chat. Whether it wants them:
    static boolean wantsReactions(int account, long uid) {
        return isEnabled() && VeyraUIConfig.actionLogReactions && isLoggableUserId(account, uid);
    }

    // A reaction row as an entry of this log: oldValue = the message, newValue = the reaction, extra = count.
    private static Entry fromReaction(VeyraReactions.Entry r) {
        Entry e = new Entry();
        e.id = -r.id;
        e.uid = r.did;
        e.date = r.date;
        e.type = r.op == VeyraReactions.OP_ADDED ? TYPE_REACTION_ADDED : TYPE_REACTION_REMOVED;
        e.mid = r.mid;
        e.oldValue = r.preview;
        e.newValue = r.reaction;
        e.extra = r.count;
        return e;
    }

    // Newest first, by date then id; reaction rows (negative ids) go after log rows of the same second.
    private static void sortNewestFirst(ArrayList<Entry> list) {
        java.util.Collections.sort(list, (a, b) -> {
            if (a.date != b.date) return Integer.compare(b.date, a.date);
            return Long.compare(b.id, a.id);
        });
    }

    // VeyraDatabase / MessagesStorage: the other person deleted the whole chat for both sides.
    public static void onChatWiped(int account, long dialogId) {
        if (!isEnabled() || dialogId <= 0 || !isLoggableUserId(account, dialogId)) {
            return;
        }
        final int when = now(account, 0);
        queue.postRunnable(() -> {
            Entry last = lastEntry(account, dialogId, TYPE_CHAT_WIPED, 0);
            if (last != null && Math.abs(when - last.date) <= MERGE_WINDOW) {
                return;
            }
            insert(account, dialogId, when, TYPE_CHAT_WIPED, 0, null, null, 0, false);
        });
    }

    // ---- reading ----

    public interface Callback<T> {
        void run(T result);
    }

    // Newest first. Result on the UI thread.
    public static void load(int account, long uid, Callback<ArrayList<Entry>> callback) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            AndroidUtilities.runOnUIThread(() -> callback.run(new ArrayList<>()));
            return;
        }
        queue.postRunnable(() -> {
            ArrayList<Entry> result = run(account, db -> {
                ArrayList<Entry> out = new ArrayList<>();
                SQLiteCursor c = null;
                try {
                    c = db.queryFinalized("SELECT id, uid, date, type, mid, old_value, new_value, extra FROM veyra_action_log WHERE uid = ? AND type != " + TYPE_READ + " ORDER BY date DESC, id DESC", uid);
                    while (c.next()) {
                        out.add(readEntry(c));
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    if (c != null) c.dispose();
                }
                return out;
            });
            final ArrayList<Entry> list = result != null ? result : new ArrayList<>();
            ArrayList<VeyraReactions.Entry> reactions = VeyraReactions.loadPersonal(account, uid, 0);
            if (!reactions.isEmpty()) {
                for (int i = 0; i < reactions.size(); i++) list.add(fromReaction(reactions.get(i)));
                sortNewestFirst(list);
            }
            AndroidUtilities.runOnUIThread(() -> callback.run(list));
        });
    }

    // The newest entries of everyone, newest first (the dashboard's feed). Result on the UI thread.
    public static void loadRecent(int account, int limit, Callback<ArrayList<Entry>> callback) {
        queue.postRunnable(() -> {
            ArrayList<Entry> result = run(account, db -> {
                ArrayList<Entry> out = new ArrayList<>();
                SQLiteCursor c = null;
                try {
                    c = db.queryFinalized("SELECT id, uid, date, type, mid, old_value, new_value, extra FROM veyra_action_log WHERE type != " + TYPE_READ + " ORDER BY date DESC, id DESC LIMIT " + Math.max(1, limit));
                    while (c.next()) {
                        Entry e = readEntry(c);
                        if (!VeyraProtection.isProtectedUser(account, e.uid)) {
                            out.add(e);
                        }
                    }
                } finally {
                    if (c != null) c.dispose();
                }
                return out;
            });
            final ArrayList<Entry> list = result != null ? result : new ArrayList<>();
            ArrayList<VeyraReactions.Entry> reactions = VeyraReactions.loadPersonal(account, 0, limit == Integer.MAX_VALUE ? 0 : Math.max(1, limit));
            if (!reactions.isEmpty()) {
                for (int i = 0; i < reactions.size(); i++) list.add(fromReaction(reactions.get(i)));
                sortNewestFirst(list);
                while (list.size() > limit) list.remove(list.size() - 1);
            }
            AndroidUtilities.runOnUIThread(() -> callback.run(list));
        });
    }

    // Every entry of an account, newest first (export of all logs). Result on the UI thread.
    public static void loadAll(int account, Callback<ArrayList<Entry>> callback) {
        loadRecent(account, Integer.MAX_VALUE, callback);
    }

    // Per-person totals for the dashboard's leaderboard.
    public static final class PersonStats {
        public long uid;
        public int total;
        public int deleted;
        public int edited;
        public int reactions;
        public int profile;
        public int typed;
        public int first;
        public int last;
    }

    public static void loadPeople(int account, Callback<ArrayList<PersonStats>> callback) {
        queue.postRunnable(() -> {
            ArrayList<PersonStats> result = run(account, db -> {
                ArrayList<PersonStats> out = new ArrayList<>();
                SQLiteCursor c = null;
                try {
                    c = db.queryFinalized(String.format(Locale.US, "SELECT uid, COUNT(*), "
                            + "SUM(CASE WHEN type = %d THEN 1 WHEN type = %d THEN MAX(extra, 1) ELSE 0 END), "
                            + "SUM(CASE WHEN type = %d THEN 1 ELSE 0 END), "
                            + "SUM(CASE WHEN type IN (%d, %d) THEN 1 ELSE 0 END), "
                            + "SUM(CASE WHEN type IN (%d, %d, %d, %d, %d, %d, %d, %d, %d) THEN 1 ELSE 0 END), "
                            + "SUM(CASE WHEN type = %d THEN 1 ELSE 0 END), "
                            + "MIN(date), MAX(date) FROM veyra_action_log WHERE type != %d GROUP BY uid",
                            TYPE_MESSAGE_DELETED, TYPE_MESSAGES_DELETED,
                            TYPE_MESSAGE_EDITED,
                            TYPE_REACTION_ADDED, TYPE_REACTION_REMOVED,
                            TYPE_NAME, TYPE_USERNAME, TYPE_PHOTO, TYPE_PHONE, TYPE_BIO, TYPE_PREMIUM, TYPE_CONTACT, TYPE_EMOJI_STATUS, TYPE_BIRTHDAY,
                            TYPE_TYPED_NOT_SENT,
                            TYPE_READ));
                    while (c.next()) {
                        long uid = c.longValue(0);
                        if (VeyraProtection.isProtectedUser(account, uid)) {
                            continue;
                        }
                        PersonStats p = new PersonStats();
                        p.uid = uid;
                        p.total = c.intValue(1);
                        p.deleted = c.intValue(2);
                        p.edited = c.intValue(3);
                        p.reactions = c.intValue(4);
                        p.profile = c.intValue(5);
                        p.typed = c.intValue(6);
                        p.first = c.intValue(7);
                        p.last = c.intValue(8);
                        out.add(p);
                    }
                } finally {
                    if (c != null) c.dispose();
                }
                return out;
            });
            final ArrayList<PersonStats> list = result != null ? result : new ArrayList<>();
            // Reactions come from VeyraReactions: {added, removed, first, last} per person.
            HashMap<Long, int[]> reactions = VeyraReactions.personalTotals(account);
            if (!reactions.isEmpty()) {
                HashMap<Long, PersonStats> byUid = new HashMap<>();
                for (int i = 0; i < list.size(); i++) byUid.put(list.get(i).uid, list.get(i));
                for (java.util.Map.Entry<Long, int[]> e : reactions.entrySet()) {
                    int[] v = e.getValue();
                    PersonStats p = byUid.get(e.getKey());
                    if (p == null) {
                        p = new PersonStats();
                        p.uid = e.getKey();
                        p.first = v[2];
                        p.last = v[3];
                        list.add(p);
                    }
                    p.reactions += v[0] + v[1];
                    p.total += v[0] + v[1];
                    if (v[2] > 0 && (p.first == 0 || v[2] < p.first)) p.first = v[2];
                    if (v[3] > p.last) p.last = v[3];
                }
            }
            AndroidUtilities.runOnUIThread(() -> callback.run(list));
        });
    }

    public static void count(int account, long uid, Callback<Integer> callback) {
        if (VeyraProtection.isProtectedUser(account, uid)) {
            AndroidUtilities.runOnUIThread(() -> callback.run(0));
            return;
        }
        queue.postRunnable(() -> {
            Integer n = run(account, db -> {
                try {
                    return db.executeInt("SELECT COUNT(*) FROM veyra_action_log WHERE uid = ? AND type != " + TYPE_READ, uid);
                } catch (Throwable t) {
                    return 0;
                }
            });
            final int value = (n != null ? n : 0) + VeyraReactions.loadPersonal(account, uid, 0).size();
            AndroidUtilities.runOnUIThread(() -> callback.run(value));
        });
    }

    public static void clear(int account, long uid, Runnable done) {
        queue.postRunnable(() -> {
            run(account, db -> {
                try {
                    if (uid == 0) {
                        db.executeFast("DELETE FROM veyra_action_log").stepThis().dispose();
                    } else {
                        db.executeFast(String.format(Locale.US, "DELETE FROM veyra_action_log WHERE uid = %d", uid)).stepThis().dispose();
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                }
                return null;
            });
            // The person's reactions are part of their log (the chat's reaction record, also Reaction History's).
            if (uid != 0) {
                VeyraReactions.clear(account, uid);
            } else {
                VeyraReactions.clearPersonal(account);
            }
            deletePhotos(account, uid);
            notifyChanged(account, uid);
            if (done != null) AndroidUtilities.runOnUIThread(done);
        });
    }

    // Called when the Veyra database of an account was replaced or wiped.
    public static void resetCache(int account) {
        queue.postRunnable(() -> {
            profiles.remove(account);
            knownUsersByAccount.remove(account);
            if (account >= 0 && account < knownUsersLoaded.length) {
                knownUsersLoaded[account] = false;
            }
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
        db.executeFast("CREATE TABLE IF NOT EXISTS veyra_action_log (id INTEGER PRIMARY KEY AUTOINCREMENT, uid INTEGER, date INTEGER, type INTEGER, mid INTEGER, old_value TEXT, new_value TEXT, extra INTEGER)").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS veyra_action_log_uid_date ON veyra_action_log (uid, date)").stepThis().dispose();
        db.executeFast("CREATE TABLE IF NOT EXISTS veyra_action_profile (uid INTEGER, type INTEGER, value TEXT, PRIMARY KEY (uid, type))").stepThis().dispose();
    }

    // Accounts whose old read entries were already removed in this process.
    private static final boolean[] readsPurged = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    // When old entries were last deleted for the retention period, per account (uptime ms; 0 = not yet).
    private static final long[] retentionCheckedAt = new long[UserConfig.MAX_ACCOUNT_COUNT];
    private static final long RETENTION_CHECK_INTERVAL = 6 * 60 * 60 * 1000L;

    // The retention setting changed: apply it now to every account that has a log open.
    public static void applyRetention() {
        queue.postRunnable(() -> {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                retentionCheckedAt[a] = 0;
                if (UserConfig.getInstance(a).isClientActivated()) {
                    run(a, db -> null);
                    notifyChanged(a, 0);
                }
            }
        });
    }

    private static <T> T run(int account, DbTask<T> task) {
        return VeyraDatabase.getInstance(account).runLocked(db -> {
            try {
                ensureTables(db);
                if (!readsPurged[account]) {
                    readsPurged[account] = true;
                    db.executeFast("DELETE FROM veyra_action_log WHERE type = " + TYPE_READ).stepThis().dispose();
                    db.executeFast("DELETE FROM veyra_action_profile WHERE type = " + TYPE_READ).stepThis().dispose();
                }
                long uptime = android.os.SystemClock.elapsedRealtime();
                if (retentionCheckedAt[account] == 0 || uptime - retentionCheckedAt[account] > RETENTION_CHECK_INTERVAL) {
                    retentionCheckedAt[account] = uptime;
                    int days = VeyraUIConfig.actionLogRetentionDays;
                    if (days > 0) {
                        int limit = (int) (System.currentTimeMillis() / 1000) - days * 86400;
                        db.executeFast("DELETE FROM veyra_action_log WHERE date < " + limit).stepThis().dispose();
                    }
                }
                return task.run(db);
            } catch (Throwable t) {
                FileLog.e(t);
                return null;
            }
        });
    }

    private static int insertsSincePrune;

    private static boolean isTypeEnabledForUser(int account, long uid, int type) {
        if (isTypeEnabled(type)) {
            return true;
        }
        if (type == TYPE_ONLINE && VeyraActionWatch.wantsOnlineTracking(account, uid)) {
            return true;
        }
        return type == TYPE_TYPED_NOT_SENT && VeyraActionWatch.wantsTypingTracking(account, uid);
    }

    private static void insert(int account, long uid, int date, int type, int mid, String oldValue, String newValue, int extra, boolean merge) {
        if (!isEnabled() || !isTypeEnabledForUser(account, uid, type)) {
            return;
        }
        knownUsers(account).add(uid);
        run(account, db -> {
            boolean mergedUpdate = false;
            if (merge) {
                SQLiteCursor c = null;
                try {
                    c = db.queryFinalized("SELECT id, date, type FROM veyra_action_log WHERE uid = ? ORDER BY date DESC, id DESC LIMIT 1", uid);
                    if (c.next() && c.intValue(2) == type && Math.abs(date - c.intValue(1)) <= MERGE_WINDOW) {
                        long id = c.longValue(0);
                        c.dispose();
                        c = null;
                        if (type == TYPE_ONLINE) {
                            // online → offline → online within a minute: the last state is all that matters
                            db.executeFast(String.format(Locale.US, "DELETE FROM veyra_action_log WHERE id = %d", id)).stepThis().dispose();
                        } else {
                            SQLitePreparedStatement st = db.executeFast("UPDATE veyra_action_log SET date = ?, mid = ?, new_value = ? WHERE id = ?");
                            st.bindInteger(1, date);
                            st.bindInteger(2, mid);
                            bind(st, 3, newValue);
                            st.bindLong(4, id);
                            st.step();
                            st.dispose();
                            mergedUpdate = true;
                        }
                    }
                } finally {
                    if (c != null) c.dispose();
                }
            }
            if (!mergedUpdate) {
                SQLitePreparedStatement st = db.executeFast("INSERT INTO veyra_action_log (uid, date, type, mid, old_value, new_value, extra) VALUES (?, ?, ?, ?, ?, ?, ?)");
                st.bindLong(1, uid);
                st.bindInteger(2, date);
                st.bindInteger(3, type);
                st.bindInteger(4, mid);
                bind(st, 5, oldValue);
                bind(st, 6, newValue);
                st.bindInteger(7, extra);
                st.step();
                st.dispose();
            }
            if (VeyraActionWatch.isWatched(account, uid)) {
                Entry e = new Entry();
                e.uid = uid;
                e.date = date;
                e.type = type;
                e.mid = mid;
                e.oldValue = oldValue;
                e.newValue = newValue;
                e.extra = extra;
                VeyraActionWatch.onEvent(account, e);
            }
            if (!mergedUpdate && ++insertsSincePrune >= 100) {
                insertsSincePrune = 0;
                db.executeFast(String.format(Locale.US,
                        "DELETE FROM veyra_action_log WHERE uid = %d AND id NOT IN (SELECT id FROM veyra_action_log WHERE uid = %d ORDER BY date DESC, id DESC LIMIT %d)",
                        uid, uid, MAX_ENTRIES_PER_USER)).stepThis().dispose();
            }
            return null;
        });
        notifyChanged(account, uid);
    }

    private static void bind(SQLitePreparedStatement st, int index, String value) throws Exception {
        if (value == null) {
            st.bindNull(index);
        } else {
            st.bindString(index, value);
        }
    }

    private static Entry lastEntry(int account, long uid, int type, int mid) {
        return run(account, db -> {
            SQLiteCursor c = null;
            try {
                c = db.queryFinalized("SELECT id, uid, date, type, mid, old_value, new_value, extra FROM veyra_action_log WHERE uid = ? AND type = ? AND mid = ? ORDER BY id DESC LIMIT 1", uid, type, mid);
                return c.next() ? readEntry(c) : null;
            } finally {
                if (c != null) c.dispose();
            }
        });
    }

    private static Entry readEntry(SQLiteCursor c) throws Exception {
        Entry e = new Entry();
        e.id = c.longValue(0);
        e.uid = c.longValue(1);
        e.date = c.intValue(2);
        e.type = c.intValue(3);
        e.mid = c.intValue(4);
        e.oldValue = c.isNull(5) ? null : c.stringValue(5);
        e.newValue = c.isNull(6) ? null : c.stringValue(6);
        e.extra = c.intValue(7);
        return e;
    }

    // ---- last known profile ----

    private static final class Profile {
        final HashMap<Integer, String> values = new HashMap<>();
        final HashSet<Integer> dirty = new HashSet<>();

        String get(int type) {
            return values.get(type);
        }

        void set(int type, String value) {
            values.put(type, value);
            dirty.add(type);
        }
    }

    // Only touched on the log queue.
    private static final HashMap<Integer, LongSparseArray<Profile>> profiles = new HashMap<>();

    private static Profile profile(int account, long uid) {
        LongSparseArray<Profile> map = profiles.get(account);
        if (map == null) {
            map = new LongSparseArray<>();
            final LongSparseArray<Profile> target = map;
            run(account, db -> {
                SQLiteCursor c = null;
                try {
                    c = db.queryFinalized("SELECT uid, type, value FROM veyra_action_profile");
                    while (c.next()) {
                        long id = c.longValue(0);
                        Profile p = target.get(id);
                        if (p == null) {
                            p = new Profile();
                            target.put(id, p);
                        }
                        p.values.put(c.intValue(1), c.isNull(2) ? "" : c.stringValue(2));
                    }
                } finally {
                    if (c != null) c.dispose();
                }
                return null;
            });
            profiles.put(account, map);
        }
        Profile p = map.get(uid);
        if (p == null) {
            p = new Profile();
            map.put(uid, p);
        }
        return p;
    }

    // Logs a change of one profile value. The first value ever seen is only remembered. With the
    // category off the value is still kept up to date, so turning it on doesn't log old changes.
    private static boolean compare(int account, long uid, Profile p, int type, String value) {
        String v = value == null ? "" : value;
        String old = p.get(type);
        if (v.equals(old)) {
            return false;
        }
        p.set(type, v);
        if (old != null) {
            insert(account, uid, now(account, 0), type, 0, old, v, 0, false);
        }
        return true;
    }

    private static void saveProfile(int account, long uid, Profile p) {
        if (p.dirty.isEmpty()) {
            return;
        }
        knownUsers(account).add(uid);
        run(account, db -> {
            SQLitePreparedStatement st = db.executeFast("INSERT OR REPLACE INTO veyra_action_profile (uid, type, value) VALUES (?, ?, ?)");
            try {
                for (Integer type : p.dirty) {
                    st.requery();
                    st.bindLong(1, uid);
                    st.bindInteger(2, type);
                    bind(st, 3, p.values.get(type));
                    st.step();
                }
            } finally {
                st.dispose();
            }
            return null;
        });
        p.dirty.clear();
    }

    // ---- helpers ----

    private static int now(int account, int fallback) {
        try {
            return org.telegram.tgnet.ConnectionsManager.getInstance(account).getCurrentTime();
        } catch (Throwable ignore) {
            return fallback > 0 ? fallback : (int) (System.currentTimeMillis() / 1000);
        }
    }

    private static int parseInt(String s) {
        if (s == null) return 0;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String fullName(String first, String last) {
        String f = first == null ? "" : first.trim();
        String l = last == null ? "" : last.trim();
        return (f + " " + l).trim();
    }

    private static String usernames(String single, ArrayList<TLGen_Username> list) {
        StringBuilder sb = new StringBuilder();
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                TLGen_Username u = list.get(i);
                if (u != null && u.active && !TextUtils.isEmpty(u.username)) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append('@').append(u.username);
                }
            }
        }
        if (sb.length() == 0 && !TextUtils.isEmpty(single)) {
            sb.append('@').append(single);
        }
        return sb.toString();
    }

    private static String trim(String text) {
        if (text == null) return "";
        return text.length() > PREVIEW_LENGTH ? text.substring(0, PREVIEW_LENGTH) + "…" : text;
    }

    // Which logged messages Telegram's storage still has (kept deleted messages included), so the logs offer
    // "Show in chat" only where the chat can show the message. wanted: dialog id -> message ids. Read on the
    // storage queue; done gets "<dialogId>_<mid>" keys on the UI thread.
    public static void findInChat(int account, HashMap<Long, HashSet<Integer>> wanted, Utilities.Callback<HashSet<String>> done) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            HashSet<String> found = new HashSet<>();
            SQLiteCursor cursor = null;
            try {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    for (java.util.Map.Entry<Long, HashSet<Integer>> e : wanted.entrySet()) {
                        ArrayList<Integer> mids = new ArrayList<>(e.getValue());
                        for (int i = 0; i < mids.size(); i += 500) {
                            String in = TextUtils.join(",", mids.subList(i, Math.min(mids.size(), i + 500)));
                            cursor = db.queryFinalized(String.format(Locale.US, "SELECT mid FROM messages_v2 WHERE uid = %d AND mid IN(%s)", e.getKey(), in));
                            while (cursor.next()) {
                                found.add(e.getKey() + "_" + cursor.intValue(0));
                            }
                            cursor.dispose();
                            cursor = null;
                        }
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (cursor != null) cursor.dispose();
            }
            AndroidUtilities.runOnUIThread(() -> done.run(found));
        });
    }

    // Short text for a message: its text, or the kind of media it has.
    public static String preview(TLRPC.Message m) {
        if (m == null) return "";
        String kind = null;
        try {
            if (m.media instanceof TLRPC.TL_messageMediaPhoto) kind = "Photo";
            else if (MessageObject.isRoundVideoMessage(m)) kind = "Video message";
            else if (MessageObject.isVoiceMessage(m)) kind = "Voice message";
            else if (MessageObject.isStickerMessage(m) || MessageObject.isAnimatedStickerMessage(m)) kind = "Sticker";
            else if (MessageObject.isGifMessage(m)) kind = "GIF";
            else if (MessageObject.isVideoMessage(m)) kind = "Video";
            else if (MessageObject.isMusicMessage(m)) kind = "Music";
            else if (m.media instanceof TLRPC.TL_messageMediaDocument) kind = "File";
            else if (m.media instanceof TLRPC.TL_messageMediaGeo || m.media instanceof TLRPC.TL_messageMediaVenue || m.media instanceof TLRPC.TL_messageMediaGeoLive) kind = "Location";
            else if (m.media instanceof TLRPC.TL_messageMediaContact) kind = "Contact";
            else if (m.media instanceof TLRPC.TL_messageMediaPoll) kind = "Poll";
        } catch (Throwable ignore) {
        }
        String text = m.message == null ? "" : m.message.trim();
        if (kind != null) {
            return text.isEmpty() ? "[" + kind + "]" : "[" + kind + "] " + trim(text);
        }
        return trim(text);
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

    // Storage queue only.
    private static TLRPC.Message loadMessage(int account, long dialogId, int mid) {
        SQLiteCursor c = null;
        try {
            SQLiteDatabase db = MessagesStorage.getInstance(account).getDatabase();
            if (db == null) return null;
            c = db.queryFinalized(String.format(Locale.US, "SELECT data FROM messages_v2 WHERE uid = %d AND mid = %d", dialogId, mid));
            return c.next() ? readMessage(c, 0) : null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.dispose();
        }
    }
}
