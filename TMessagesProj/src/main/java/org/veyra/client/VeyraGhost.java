package org.veyra.client;

import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tlgen.*;

// Veyra: Ghost Mode state and decision rules.
// Safety rules enforced here (not in the UI), so a wrong combination of switches cannot hurt the account:
// - every sub-option is ignored unless Ghost Mode and its parent switch are on;
// - typing "cancel" actions are never blocked, so an indicator can never get stuck on the other side;
// - mentions and view-once / self-destruct / secret media receipts are never blocked (timers and counters depend on them);
// - blocked requests never feed fake pts values into update sync.
public class VeyraGhost {
    private static SharedPreferences prefs;

    public static boolean ghostMode = true;

    // Online status
    public static boolean hideOnline = true;
    public static boolean offlineAfterMessage = false;

    // Typing and chat actions
    public static boolean hideTyping = true;
    public static boolean hideTypingText = true;
    public static boolean hideTypingVoice = true;
    public static boolean hideTypingVideo = true;
    public static boolean hideTypingFiles = true;

    // Read receipts
    public static boolean hideRead = true;
    public static boolean readOnReply = true;
    public static boolean hideSecretRead = true;
    public static boolean hideReadReactions = false;
    public static boolean hideMediaReceipts = false;
    // "Mark all as read" only clears the unread state on this device and never tells Telegram.
    public static boolean markAllReadLocalOnly = false;

    // Views
    public static boolean hideStories = true;
    public static boolean hideChannelViews = false;

    public static final int LARGE_GROUP_MIN_MEMBERS = 100;

    private static final java.util.concurrent.ConcurrentHashMap<Long, Long> allowedReadDialogs = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Long, Long> forcedLocalDialogs = new java.util.concurrent.ConcurrentHashMap<>();

    static {
        load();
    }

    private static void ensurePrefs() {
        if (prefs == null && ApplicationLoader.applicationContext != null) {
            prefs = ApplicationLoader.applicationContext.getSharedPreferences("veyra_ghost", 0);
        }
    }

    public static void load() {
        ensurePrefs();
        if (prefs == null) {
            return;
        }
        ghostMode = prefs.getBoolean("ghostMode", true);
        hideOnline = prefs.getBoolean("hideOnline", true);
        offlineAfterMessage = prefs.getBoolean("offlineAfterMessage", false);
        hideTyping = prefs.getBoolean("hideTyping", true);
        hideTypingText = prefs.getBoolean("hideTypingText", true);
        hideTypingVoice = prefs.getBoolean("hideTypingVoice", true);
        hideTypingVideo = prefs.getBoolean("hideTypingVideo", true);
        hideTypingFiles = prefs.getBoolean("hideTypingFiles", true);
        readOnReply = prefs.getBoolean("readOnReply", true);
        // Migration: the old single "readOnReply" switch both hid reads and released them on reply.
        hideRead = prefs.contains("hideRead") ? prefs.getBoolean("hideRead", true) : readOnReply;
        hideSecretRead = prefs.getBoolean("hideSecretRead", true);
        hideReadReactions = prefs.getBoolean("hideReadReactions", false);
        hideMediaReceipts = prefs.getBoolean("hideMediaReceipts", false);
        markAllReadLocalOnly = prefs.getBoolean("markAllReadLocalOnly", false);
        hideStories = prefs.getBoolean("hideStories", true);
        hideChannelViews = prefs.getBoolean("hideChannelViews", false);
    }

    private static void save(String key, boolean val) {
        ensurePrefs();
        if (prefs != null) {
            prefs.edit().putBoolean(key, val).apply();
        }
    }

    public static void toggleGhostMode() {
        ghostMode = !ghostMode;
        save("ghostMode", ghostMode);
        if (shouldHideOnline()) {
            sendOfflineNow();
        }
    }

    public static void toggleHideOnline() {
        hideOnline = !hideOnline;
        save("hideOnline", hideOnline);
        if (shouldHideOnline()) {
            sendOfflineNow();
        }
    }

    public static void toggleOfflineAfterMessage() { offlineAfterMessage = !offlineAfterMessage; save("offlineAfterMessage", offlineAfterMessage); }
    public static void toggleHideTyping() { hideTyping = !hideTyping; save("hideTyping", hideTyping); }
    public static void toggleHideTypingText() { hideTypingText = !hideTypingText; save("hideTypingText", hideTypingText); }
    public static void toggleHideTypingVoice() { hideTypingVoice = !hideTypingVoice; save("hideTypingVoice", hideTypingVoice); }
    public static void toggleHideTypingVideo() { hideTypingVideo = !hideTypingVideo; save("hideTypingVideo", hideTypingVideo); }
    public static void toggleHideTypingFiles() { hideTypingFiles = !hideTypingFiles; save("hideTypingFiles", hideTypingFiles); }
    public static void toggleHideRead() { hideRead = !hideRead; save("hideRead", hideRead); }
    public static void toggleReadOnReply() { readOnReply = !readOnReply; save("readOnReply", readOnReply); }
    public static void toggleHideSecretRead() { hideSecretRead = !hideSecretRead; save("hideSecretRead", hideSecretRead); }
    public static void toggleHideReadReactions() { hideReadReactions = !hideReadReactions; save("hideReadReactions", hideReadReactions); }
    public static void toggleHideMediaReceipts() { hideMediaReceipts = !hideMediaReceipts; save("hideMediaReceipts", hideMediaReceipts); }
    public static void toggleMarkAllReadLocalOnly() { markAllReadLocalOnly = !markAllReadLocalOnly; save("markAllReadLocalOnly", markAllReadLocalOnly); }
    public static void toggleHideStories() { hideStories = !hideStories; save("hideStories", hideStories); }
    public static void toggleHideChannelViews() { hideChannelViews = !hideChannelViews; save("hideChannelViews", hideChannelViews); }

    // Read-hiding scope. Exempt = send read receipts normally (don't hide). A chat is exempt
    // when it falls OUTSIDE the configured Ghost read scope. Unknown chats default to in-scope
    // (keep hiding), so privacy is preserved when the chat can't be classified yet.
    public static boolean isReadExempt(int account, long dialogId) {
        return !VeyraScope.GHOST_READ.isInScope(account, dialogId, true);
    }

    // The server keeps an account "online" for minutes after the last update; go offline right away when hiding starts.
    private static void sendOfflineNow() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                continue;
            }
            TLMethod_account_updateStatus req = new TLMethod_account_updateStatus();
            req.offline = true;
            ConnectionsManager.getInstance(a).sendRequest(req, null);
        }
    }

    // Explicit user actions (opening the menu, marking a chat read) let the next receipt through.
    // The window is generous because forum topics and large lists are processed asynchronously.
    public static void allowSendReadOnce(long dialogId) {
        if (dialogId != 0) {
            allowedReadDialogs.put(dialogId, System.currentTimeMillis() + 10000L);
        }
    }

    // Chats marked by the "Mark all as read" button: the receipt goes out, unless the user chose to keep
    // that button local, in which case it is blocked even when Ghost Mode itself is off.
    public static void prepareMarkAllRead(long dialogId) {
        if (dialogId == 0) {
            return;
        }
        if (markAllReadLocalOnly) {
            allowedReadDialogs.remove(dialogId);
            forcedLocalDialogs.put(dialogId, System.currentTimeMillis() + 15000L);
        } else {
            forcedLocalDialogs.remove(dialogId);
            allowedReadDialogs.put(dialogId, System.currentTimeMillis() + 15000L);
        }
    }

    private static boolean isForcedLocal(long dialogId) {
        Long expire = forcedLocalDialogs.get(dialogId);
        if (expire == null) {
            return false;
        }
        if (System.currentTimeMillis() <= expire) {
            return true;
        }
        forcedLocalDialogs.remove(dialogId);
        return false;
    }

    // ---- Mark as Read up to Here ----

    // Requests built by markReadUpTo. ConnectionsManager lets exactly these objects through, so the
    // receipt covers only the chosen message: a read task that happens to run at the same moment
    // (with a higher max id) stays blocked.
    private static final java.util.Set<Object> explicitRequests =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));

    public static boolean consumeExplicitRequest(Object request) {
        return request != null && !explicitRequests.isEmpty() && explicitRequests.remove(request);
    }

    // Message menu entry: incoming message in a chat whose read receipts are being hidden.
    public static boolean canMarkReadUpTo(int account, MessageObject mo) {
        if (!ghostMode || !hideRead || mo == null || mo.messageOwner == null || mo.isOut() || mo.getId() <= 0
                || mo.scheduled || mo.isSponsored()) {
            return false;
        }
        long did = mo.getDialogId();
        if (did == 0 || org.telegram.messenger.DialogObject.isEncryptedDialog(did) || did == UserConfig.getInstance(account).getClientUserId()) {
            return false;
        }
        return !isReadExempt(account, did);
    }

    // Sends a real read receipt up to (and including) mid; everything after it stays unread for the
    // sender. The local read state and any held-back receipt are left as they are.
    // threadId: the forum topic (or comment thread) shown, 0 for the whole chat.
    public static void markReadUpTo(int account, long dialogId, int mid, long threadId) {
        if (dialogId == 0 || mid <= 0) {
            return;
        }
        org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(account);
        org.telegram.tgnet.TLMethod<?> req;
        if (threadId != 0) {
            TLMethod_messages_readDiscussion r = new TLMethod_messages_readDiscussion();
            r.peer = mc.getInputPeer(dialogId);
            r.msg_id = (int) threadId;
            r.read_max_id = mid;
            req = r;
        } else if (dialogId < 0 && org.telegram.messenger.ChatObject.isChannel(mc.getChat(-dialogId))) {
            TLMethod_channels_readHistory r = new TLMethod_channels_readHistory();
            r.channel = mc.getInputChannel(-dialogId);
            r.max_id = mid;
            req = r;
        } else {
            TLMethod_messages_readHistory r = new TLMethod_messages_readHistory();
            r.peer = mc.getInputPeer(dialogId);
            r.max_id = mid;
            req = r;
        }
        explicitRequests.add(req);
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (error == null && response instanceof TLGen_messages_AffectedMessages) {
                TLGen_messages_AffectedMessages res = (TLGen_messages_AffectedMessages) response;
                mc.processNewDifferenceParams(-1, res.pts, -1, res.pts_count);
            }
        });
    }

    public static boolean consumeSendReadAllowed(long dialogId) {
        Long expire = allowedReadDialogs.get(dialogId);
        if (expire != null) {
            if (System.currentTimeMillis() <= expire) {
                return true;
            } else {
                allowedReadDialogs.remove(dialogId);
            }
        }
        return false;
    }

    public static boolean isGhostActive() {
        return ghostMode;
    }

    public static boolean shouldHideOnline() {
        return ghostMode && hideOnline;
    }

    public static boolean shouldGoOfflineAfterMessage() {
        return shouldHideOnline() && offlineAfterMessage;
    }

    // action == null means plain typing (also used for secret chats, which have no action types).
    public static boolean shouldHideTypingAction(TLGen_SendMessageAction action) {
        if (!ghostMode || !hideTyping) {
            return false;
        }
        if (action instanceof TLGen_SendMessageAction_sendMessageCancelAction
                || action instanceof TLGen_SendMessageAction_sendMessageStopDraftAction
                || action instanceof TLGen_SendMessageAction_sendMessageEmojiInteraction
                || action instanceof TLGen_SendMessageAction_sendMessageEmojiInteractionSeen
                || action instanceof TLGen_SendMessageAction_sendMessageHistoryImportAction) {
            return false;
        }
        if (action instanceof TLGen_SendMessageAction_sendMessageRecordAudioAction || action instanceof TLGen_SendMessageAction_sendMessageUploadAudioAction) {
            return hideTypingVoice;
        }
        if (action instanceof TLGen_SendMessageAction_sendMessageRecordVideoAction || action instanceof TLGen_SendMessageAction_sendMessageUploadVideoAction
                || action instanceof TLGen_SendMessageAction_sendMessageRecordRoundAction || action instanceof TLGen_SendMessageAction_sendMessageUploadRoundAction) {
            return hideTypingVideo;
        }
        if (action instanceof TLGen_SendMessageAction_sendMessageUploadDocumentAction || action instanceof TLGen_SendMessageAction_sendMessageUploadPhotoAction) {
            return hideTypingFiles;
        }
        return hideTypingText;
    }

    public static boolean shouldHideRead(long dialogId) {
        if (isForcedLocal(dialogId)) {
            return true;
        }
        if (!ghostMode || !hideRead) {
            return false;
        }
        return !consumeSendReadAllowed(dialogId);
    }

    public static boolean shouldHideRead(int account, long dialogId) {
        if (isForcedLocal(dialogId)) {
            return true;
        }
        if (isReadExempt(account, dialogId)) {
            return false;
        }
        return shouldHideRead(dialogId);
    }

    public static boolean shouldHideSecretRead(long encryptedDialogId) {
        return isForcedLocal(encryptedDialogId) || hideSecretRead && shouldHideRead(encryptedDialogId);
    }

    public static boolean shouldHideSecretRead(int account, long encryptedDialogId) {
        return isForcedLocal(encryptedDialogId) || hideSecretRead && shouldHideRead(account, encryptedDialogId);
    }

    public static boolean shouldHideReadReactions() {
        return ghostMode && hideRead && hideReadReactions;
    }

    public static boolean shouldHideReadReactions(int account, long dialogId) {
        return shouldHideReadReactions() && !isReadExempt(account, dialogId);
    }

    public static boolean shouldHideMediaReceipt(MessageObject messageObject) {
        if (!ghostMode || !hideRead || !hideMediaReceipts || messageObject == null || messageObject.messageOwner == null) {
            return false;
        }
        if (messageObject.messageOwner.mentioned) {
            return false;
        }
        if (isReadExempt(messageObject.currentAccount, messageObject.getDialogId())) {
            return false;
        }
        if (messageObject.isVoiceOnce() || messageObject.isRoundOnce() || messageObject.needDrawBluredPreview() || messageObject.isSecretMedia()) {
            return false;
        }
        return true;
    }

    public static boolean shouldHideStories() {
        return ghostMode && hideStories;
    }

    public static boolean shouldHideChannelViews() {
        return ghostMode && hideChannelViews;
    }
}
