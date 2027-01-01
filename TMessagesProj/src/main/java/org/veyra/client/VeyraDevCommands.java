package org.veyra.client;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

// Veyra: developer-only /veyra chat commands (repeatMessage, repeatRepliedMessage, stop).
// Gated strictly to BuildVars.DEVELOPER_USER_ID via VeyraProtection.isSelfExempt(account).
public final class VeyraDevCommands {

    public static final int MIN_COUNT = 2;
    public static final int MAX_COUNT = 1000;
    // Standard safe client-side minimum interval (~3.3 msgs/sec) and 30s ceiling.
    public static final double MIN_DELAY_SEC = 0.3d;
    public static final double MAX_DELAY_SEC = 30.0d;

    private static final String KIND_REPEAT_MESSAGE = "repeatMessage";
    private static final String KIND_REPEAT_REPLIED = "repeatRepliedMessage";
    private static final String MODE_IF_REPLIED = "if-replied";
    private static final String MODE_IF_ENDED = "if-ended";

    private static final Object LOCK = new Object();
    // Key: account + ":" + dialogId + ":" + kind
    private static final HashMap<String, RepeatTask> ACTIVE_TASKS = new HashMap<>();

    private VeyraDevCommands() {
    }

    private static final class RepeatTask {
        final String key;
        final int account;
        final long dialogId;
        final String kind;
        final int totalCount;
        final long delayMs;
        final boolean stopOnReply;
        final int startedAtSec;
        final boolean notify;
        final long payStars;
        final long monoForumPeerId;
        final MessageObject replyToTopMsg;

        // Text mode fields
        final String text;
        final ArrayList<TLRPC.MessageEntity> entities;

        // Replied-copy mode field
        final MessageObject repliedMessage;

        volatile boolean cancelled;
        int sentCount;
        Runnable scheduledRunnable;

        RepeatTask(
                String key,
                int account,
                long dialogId,
                String kind,
                int totalCount,
                long delayMs,
                boolean stopOnReply,
                int startedAtSec,
                boolean notify,
                long payStars,
                long monoForumPeerId,
                MessageObject replyToTopMsg,
                String text,
                ArrayList<TLRPC.MessageEntity> entities,
                MessageObject repliedMessage
        ) {
            this.key = key;
            this.account = account;
            this.dialogId = dialogId;
            this.kind = kind;
            this.totalCount = totalCount;
            this.delayMs = delayMs;
            this.stopOnReply = stopOnReply;
            this.startedAtSec = startedAtSec;
            this.notify = notify;
            this.payStars = payStars;
            this.monoForumPeerId = monoForumPeerId;
            this.replyToTopMsg = replyToTopMsg;
            this.text = text;
            this.entities = entities;
            this.repliedMessage = repliedMessage;
        }
    }

    public static boolean isDeveloper(int account) {
        return VeyraProtection.isSelfExempt(account);
    }

    public static boolean tryHandle(
            int account,
            BaseFragment fragment,
            long dialogId,
            CharSequence rawInput,
            MessageObject replyingMessageObject,
            MessageObject replyToTopMsg,
            long monoForumPeerId,
            boolean supportsNewEntities,
            boolean notify,
            long payStars
    ) {
        if (!isDeveloper(account) || rawInput == null) {
            return false;
        }
        String rawStr = rawInput.toString();
        int lead = skipSpaces(rawStr, 0);
        if (!matchesPrefixToken(rawStr, lead, "/veyra")) {
            return false;
        }

        int pos = skipSpaces(rawStr, lead + 6);
        if (pos >= rawStr.length()) {
            showInfo(fragment, "Usage: /veyra repeatMessage|repeatRepliedMessage|stop|import ...");
            return true;
        }

        int cmdEnd = findTokenEnd(rawStr, pos);
        String subcmd = rawStr.substring(pos, cmdEnd);

        if (subcmd.equalsIgnoreCase(KIND_REPEAT_MESSAGE)) {
            handleRepeatMessage(account, fragment, dialogId, rawInput, rawStr, cmdEnd, replyToTopMsg, monoForumPeerId, supportsNewEntities, notify, payStars);
            return true;
        }
        if (subcmd.equalsIgnoreCase(KIND_REPEAT_REPLIED)) {
            handleRepeatReplied(account, fragment, dialogId, rawStr, cmdEnd, replyingMessageObject, replyToTopMsg, monoForumPeerId, notify, payStars);
            return true;
        }
        if (subcmd.equalsIgnoreCase("stop")) {
            handleStop(account, fragment, dialogId, rawStr, cmdEnd);
            return true;
        }
        if (subcmd.equalsIgnoreCase("import")) {
            VeyraSessionImporter.handleCommand(account, fragment, rawStr, cmdEnd, replyingMessageObject);
            return true;
        }

        showError(fragment, "Unknown /veyra command: " + subcmd);
        return true;
    }

    private static void handleRepeatMessage(
            int account,
            BaseFragment fragment,
            long dialogId,
            CharSequence rawInput,
            String rawStr,
            int afterCmd,
            MessageObject replyToTopMsg,
            long monoForumPeerId,
            boolean supportsNewEntities,
            boolean notify,
            long payStars
    ) {
        int countStart = skipSpaces(rawStr, afterCmd);
        int countEnd = findTokenEnd(rawStr, countStart);
        int delayStart = skipSpaces(rawStr, countEnd);
        int delayEnd = findTokenEnd(rawStr, delayStart);
        int bodyStart = skipHorizontalSpaces(rawStr, delayEnd);

        if (countStart >= countEnd || delayStart >= delayEnd || bodyStart >= rawStr.length()) {
            showError(fragment, "Usage: /veyra repeatMessage <2..1000> <0.3..30> <message> [if-replied|if-ended]");
            return;
        }

        Integer count = parseCount(rawStr.substring(countStart, countEnd));
        if (count == null) {
            showError(fragment, "Count must be between " + MIN_COUNT + " and " + MAX_COUNT);
            return;
        }

        Double delaySec = parseDelay(rawStr.substring(delayStart, delayEnd));
        if (delaySec == null) {
            showError(fragment, "Duration must be between " + formatSec(MIN_DELAY_SEC) + "s and " + formatSec(MAX_DELAY_SEC) + "s");
            return;
        }

        CharSequence bodySeq = rawInput.subSequence(bodyStart, rawInput.length());
        bodySeq = trimTrailingWhitespace(bodySeq);
        boolean stopOnReply = true; // default: if-replied
        String bodyStr = bodySeq.toString();
        int lastTokenStart = findLastTokenStart(bodyStr);
        if (lastTokenStart >= 0) {
            String lastToken = bodyStr.substring(lastTokenStart);
            if (lastToken.equalsIgnoreCase(MODE_IF_REPLIED) || lastToken.equalsIgnoreCase(MODE_IF_ENDED)) {
                stopOnReply = lastToken.equalsIgnoreCase(MODE_IF_REPLIED);
                bodySeq = trimTrailingWhitespace(bodySeq.subSequence(0, lastTokenStart));
            }
        }
        if (bodySeq.length() == 0) {
            showError(fragment, "Message text cannot be empty");
            return;
        }

        int maxLen = MessagesController.getInstance(account).getMaxMessageLength();
        if (bodySeq.length() > maxLen) {
            showError(fragment, "Message is too long (max " + maxLen + " chars)");
            return;
        }

        String preflightErr = checkCanStart(account, dialogId, payStars);
        if (preflightErr != null) {
            showError(fragment, preflightErr);
            return;
        }

        CharSequence[] holder = new CharSequence[]{ bodySeq };
        ArrayList<TLRPC.MessageEntity> entities = MediaDataController.getInstance(account).getEntities(holder, supportsNewEntities);
        String finalText = holder[0] != null ? holder[0].toString() : "";
        if (finalText.isEmpty()) {
            showError(fragment, "Message text cannot be empty");
            return;
        }

        long delayMs = Math.max(Math.round(MIN_DELAY_SEC * 1000.0d), Math.round(delaySec * 1000.0d));
        int startedAtSec = ConnectionsManager.getInstance(account).getCurrentTime();
        startTask(
                fragment,
                new RepeatTask(
                        taskKey(account, dialogId, KIND_REPEAT_MESSAGE),
                        account,
                        dialogId,
                        KIND_REPEAT_MESSAGE,
                        count,
                        delayMs,
                        stopOnReply,
                        startedAtSec,
                        notify,
                        payStars,
                        monoForumPeerId,
                        replyToTopMsg,
                        finalText,
                        entities,
                        null
                ),
                delaySec
        );
    }

    private static void handleRepeatReplied(
            int account,
            BaseFragment fragment,
            long dialogId,
            String rawStr,
            int afterCmd,
            MessageObject replyingMessageObject,
            MessageObject replyToTopMsg,
            long monoForumPeerId,
            boolean notify,
            long payStars
    ) {
        if (replyingMessageObject == null) {
            showError(fragment, "Reply to a message first");
            return;
        }

        int countStart = skipSpaces(rawStr, afterCmd);
        int countEnd = findTokenEnd(rawStr, countStart);
        int delayStart = skipSpaces(rawStr, countEnd);
        int delayEnd = findTokenEnd(rawStr, delayStart);

        if (countStart >= countEnd || delayStart >= delayEnd) {
            showError(fragment, "Usage: /veyra repeatRepliedMessage <2..1000> <0.3..30> [if-replied|if-ended]");
            return;
        }

        Integer count = parseCount(rawStr.substring(countStart, countEnd));
        if (count == null) {
            showError(fragment, "Count must be between " + MIN_COUNT + " and " + MAX_COUNT);
            return;
        }

        Double delaySec = parseDelay(rawStr.substring(delayStart, delayEnd));
        if (delaySec == null) {
            showError(fragment, "Duration must be between " + formatSec(MIN_DELAY_SEC) + "s and " + formatSec(MAX_DELAY_SEC) + "s");
            return;
        }

        boolean stopOnReply = true; // default: if-replied
        int modeStart = skipSpaces(rawStr, delayEnd);
        if (modeStart < rawStr.length()) {
            int modeEnd = findTokenEnd(rawStr, modeStart);
            String modeToken = rawStr.substring(modeStart, modeEnd);
            if (modeToken.equalsIgnoreCase(MODE_IF_REPLIED)) {
                stopOnReply = true;
            } else if (modeToken.equalsIgnoreCase(MODE_IF_ENDED)) {
                stopOnReply = false;
            } else {
                showError(fragment, "Mode must be if-replied or if-ended");
                return;
            }
            if (skipSpaces(rawStr, modeEnd) < rawStr.length()) {
                showError(fragment, "Usage: /veyra repeatRepliedMessage <2..1000> <0.3..30> [if-replied|if-ended]");
                return;
            }
        }

        String copyErr = checkCanCopyMessage(account, replyingMessageObject);
        if (copyErr != null) {
            showError(fragment, copyErr);
            return;
        }

        String preflightErr = checkCanStart(account, dialogId, payStars);
        if (preflightErr != null) {
            showError(fragment, preflightErr);
            return;
        }

        long delayMs = Math.max(Math.round(MIN_DELAY_SEC * 1000.0d), Math.round(delaySec * 1000.0d));
        int startedAtSec = ConnectionsManager.getInstance(account).getCurrentTime();
        startTask(
                fragment,
                new RepeatTask(
                        taskKey(account, dialogId, KIND_REPEAT_REPLIED),
                        account,
                        dialogId,
                        KIND_REPEAT_REPLIED,
                        count,
                        delayMs,
                        stopOnReply,
                        startedAtSec,
                        notify,
                        payStars,
                        monoForumPeerId,
                        replyToTopMsg,
                        null,
                        null,
                        replyingMessageObject
                ),
                delaySec
        );
    }

    private static void handleStop(int account, BaseFragment fragment, long dialogId, String rawStr, int afterCmd) {
        int argStart = skipSpaces(rawStr, afterCmd);
        int argEnd = findTokenEnd(rawStr, argStart);
        String target = argStart < argEnd ? rawStr.substring(argStart, argEnd) : "all";

        if (target.equalsIgnoreCase(KIND_REPEAT_MESSAGE)) {
            boolean stopped = stopTask(account, dialogId, KIND_REPEAT_MESSAGE, "user stop");
            if (stopped) {
                showInfo(fragment, "Stopped repeatMessage in this chat");
            } else {
                showInfo(fragment, "No active repeatMessage in this chat");
            }
            return;
        }
        if (target.equalsIgnoreCase(KIND_REPEAT_REPLIED)) {
            boolean stopped = stopTask(account, dialogId, KIND_REPEAT_REPLIED, "user stop");
            if (stopped) {
                showInfo(fragment, "Stopped repeatRepliedMessage in this chat");
            } else {
                showInfo(fragment, "No active repeatRepliedMessage in this chat");
            }
            return;
        }
        if (target.equalsIgnoreCase("all")) {
            int stopped = cancelDialogTasks(account, dialogId, "user stop all");
            if (stopped > 0) {
                showInfo(fragment, "Stopped " + stopped + " repeat task(s) in this chat");
            } else {
                showInfo(fragment, "No active repeat task in this chat");
            }
            return;
        }

        showError(fragment, "Usage: /veyra stop repeatMessage | repeatRepliedMessage");
    }

    private static void startTask(BaseFragment fragment, RepeatTask task, double delaySec) {
        synchronized (LOCK) {
            RepeatTask prev = ACTIVE_TASKS.put(task.key, task);
            if (prev != null) {
                cancelLocked(prev);
            }
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("VeyraDevCommands: start " + task.kind + " count=" + task.totalCount + " delayMs=" + task.delayMs + " mode=" + (task.stopOnReply ? MODE_IF_REPLIED : MODE_IF_ENDED));
        }
        boolean ok = executeOneSend(task, fragment);
        if (!ok) {
            return;
        }
        String modeLabel = task.stopOnReply ? MODE_IF_REPLIED : MODE_IF_ENDED;
        showInfo(fragment, "Started " + task.kind + " (" + task.totalCount + "× every " + formatSec(delaySec) + "s, " + modeLabel + ")");
        scheduleNext(task);
    }

    private static void scheduleNext(RepeatTask task) {
        synchronized (LOCK) {
            if (task.cancelled || ACTIVE_TASKS.get(task.key) != task) {
                return;
            }
            if (task.sentCount >= task.totalCount) {
                ACTIVE_TASKS.remove(task.key);
                return;
            }
            Runnable r = () -> {
                if (task.cancelled) {
                    return;
                }
                if (executeOneSend(task, null)) {
                    scheduleNext(task);
                }
            };
            task.scheduledRunnable = r;
            AndroidUtilities.runOnUIThread(r, task.delayMs);
        }
    }

    private static boolean executeOneSend(RepeatTask task, BaseFragment immediateFragment) {
        synchronized (LOCK) {
            if (task.cancelled || ACTIVE_TASKS.get(task.key) != task) {
                return false;
            }
        }

        if (!isDeveloper(task.account)) {
            eliminateTask(task, "not developer");
            return false;
        }

        if (!isOnlineAndConnected(task.account)) {
            eliminateAllTasks("offline/disconnected");
            if (immediateFragment != null) {
                showError(immediateFragment, "Telegram is offline");
            }
            return false;
        }

        String canSendErr = checkCanSendNow(task.account, task.dialogId, task.payStars);
        if (canSendErr != null) {
            eliminateTask(task, canSendErr);
            if (immediateFragment != null) {
                showError(immediateFragment, canSendErr);
            }
            return false;
        }

        try {
            if (KIND_REPEAT_MESSAGE.equals(task.kind)) {
                ArrayList<TLRPC.MessageEntity> entitiesCopy = task.entities != null ? new ArrayList<>(task.entities) : null;
                SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(
                        task.text,
                        task.dialogId,
                        null,
                        task.replyToTopMsg,
                        null,
                        false,
                        entitiesCopy,
                        null,
                        null,
                        task.notify,
                        0,
                        0,
                        null,
                        false
                );
                params.payStars = task.payStars;
                params.monoForumPeer = task.monoForumPeerId;
                SendMessagesHelper.getInstance(task.account).sendMessage(params);
            } else {
                ArrayList<MessageObject> one = new ArrayList<>(1);
                one.add(task.repliedMessage);
                int sendResult = SendMessagesHelper.getInstance(task.account).sendMessage(
                        one,
                        task.dialogId,
                        true,
                        false,
                        task.notify,
                        0,
                        0,
                        task.replyToTopMsg,
                        -1,
                        task.payStars,
                        task.monoForumPeerId,
                        null
                );
                if (sendResult != 0) {
                    eliminateTask(task, "sendResult=" + sendResult);
                    if (immediateFragment != null) {
                        showError(immediateFragment, "Cannot send this message type in this chat");
                    }
                    return false;
                }
            }
        } catch (Throwable t) {
            FileLog.e("VeyraDevCommands: send failed", t);
            eliminateTask(task, "exception");
            if (immediateFragment != null) {
                showError(immediateFragment, "Failed to send message");
            }
            return false;
        }

        synchronized (LOCK) {
            if (task.cancelled || ACTIVE_TASKS.get(task.key) != task) {
                return false;
            }
            task.sentCount++;
            if (task.sentCount >= task.totalCount) {
                ACTIVE_TASKS.remove(task.key);
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("VeyraDevCommands: finished " + task.kind + " (" + task.sentCount + "/" + task.totalCount + ")");
                }
                return false;
            }
        }
        return true;
    }

    // Called from MessagesController.updateInterfaceWithMessages when live messages arrive in a dialog.
    public static void onNewMessages(int account, long dialogId, ArrayList<MessageObject> messages) {
        if (dialogId == 0 || messages == null || messages.isEmpty()) {
            return;
        }
        boolean hasCandidateTask;
        synchronized (LOCK) {
            if (ACTIVE_TASKS.isEmpty()) {
                return;
            }
            hasCandidateTask = false;
            for (RepeatTask t : ACTIVE_TASKS.values()) {
                if (t.account == account && t.dialogId == dialogId && t.stopOnReply && !t.cancelled) {
                    hasCandidateTask = true;
                    break;
                }
            }
        }
        if (!hasCandidateTask) {
            return;
        }

        long selfId = UserConfig.getInstance(account).getClientUserId();
        ArrayList<MessageObject> incoming = null;
        for (int i = 0; i < messages.size(); i++) {
            MessageObject msg = messages.get(i);
            if (msg == null || msg.messageOwner == null || msg.messageOwner.action != null) {
                continue;
            }
            if (msg.isOut() || msg.isOutOwner()) {
                continue;
            }
            if (msg.messageOwner.from_id instanceof TLGen_Peer_peerUser && msg.messageOwner.from_id.user_id == selfId) {
                continue;
            }
            if (incoming == null) {
                incoming = new ArrayList<>();
            }
            incoming.add(msg);
        }
        if (incoming == null || incoming.isEmpty()) {
            return;
        }

        int eliminated = 0;
        synchronized (LOCK) {
            if (ACTIVE_TASKS.isEmpty()) {
                return;
            }
            Iterator<Map.Entry<String, RepeatTask>> it = ACTIVE_TASKS.entrySet().iterator();
            while (it.hasNext()) {
                RepeatTask t = it.next().getValue();
                if (t.account != account || t.dialogId != dialogId || !t.stopOnReply || t.cancelled) {
                    continue;
                }
                if (matchesIncomingReply(t, incoming)) {
                    it.remove();
                    cancelLocked(t);
                    eliminated++;
                }
            }
        }
        if (eliminated > 0 && BuildVars.LOGS_ENABLED) {
            FileLog.d("VeyraDevCommands: eliminated " + eliminated + " task(s) (if-replied: incoming message)");
        }
    }

    private static boolean matchesIncomingReply(RepeatTask task, ArrayList<MessageObject> incoming) {
        for (int i = 0; i < incoming.size(); i++) {
            MessageObject msg = incoming.get(i);
            TLRPC.Message owner = msg.messageOwner;
            if (owner.date > 0 && owner.date < task.startedAtSec - 2) {
                continue;
            }
            if (task.replyToTopMsg != null) {
                long taskThreadId = task.replyToTopMsg.getId();
                if (task.replyToTopMsg.isTopicMainMessage) {
                    long msgTopicId = MessageObject.getTopicId(task.account, owner, true);
                    if (msgTopicId != taskThreadId) {
                        continue;
                    }
                } else {
                    int msgTop = owner.reply_to != null ? (owner.reply_to.reply_to_top_id != 0 ? owner.reply_to.reply_to_top_id : owner.reply_to.reply_to_msg_id) : 0;
                    if (msgTop != taskThreadId) {
                        continue;
                    }
                }
            }
            return true;
        }
        return false;
    }

    // Called from ConnectionsManager.onConnectionStateChanged when Telegram drops connection.
    public static void onConnectionStateChanged(int account, int state) {
        if (state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating) {
            return;
        }
        cancelAccountTasks(account, "connection state=" + state);
    }

    // Called from ConnectionsManager.checkConnection when Android reports network offline.
    public static void onNetworkOffline() {
        eliminateAllTasks("network offline");
    }

    // Called from SendMessagesHelper / SecretChatHelper when a server send error occurs for a dialog.
    public static void onSendError(int account, long dialogId, TLRPC.TL_error error) {
        if (dialogId == 0) {
            return;
        }
        String reason = error != null && !TextUtils.isEmpty(error.text)
                ? ("send error: " + error.text)
                : ("send error: code=" + (error != null ? error.code : 0));
        cancelDialogTasks(account, dialogId, reason);
    }

    // Called when a dialog or secret chat is deleted/discarded.
    public static void onDialogUnavailable(int account, long dialogId) {
        if (dialogId == 0) {
            return;
        }
        cancelDialogTasks(account, dialogId, "dialog unavailable");
    }

    // Called on account logout.
    public static void onLogout(int account) {
        cancelAccountTasks(account, "logout");
    }

    private static boolean stopTask(int account, long dialogId, String kind, String reason) {
        RepeatTask removed;
        synchronized (LOCK) {
            removed = ACTIVE_TASKS.remove(taskKey(account, dialogId, kind));
            if (removed != null) {
                cancelLocked(removed);
            }
        }
        if (removed != null && BuildVars.LOGS_ENABLED) {
            FileLog.d("VeyraDevCommands: eliminated " + removed.kind + " (" + reason + ")");
        }
        return removed != null;
    }

    private static void eliminateTask(RepeatTask task, String reason) {
        boolean removed;
        synchronized (LOCK) {
            removed = ACTIVE_TASKS.get(task.key) == task;
            if (removed) {
                ACTIVE_TASKS.remove(task.key);
            }
            cancelLocked(task);
        }
        if (removed && BuildVars.LOGS_ENABLED) {
            FileLog.d("VeyraDevCommands: eliminated " + task.kind + " after " + task.sentCount + "/" + task.totalCount + " (" + reason + ")");
        }
    }

    private static int cancelDialogTasks(int account, long dialogId, String reason) {
        int count = 0;
        synchronized (LOCK) {
            if (ACTIVE_TASKS.isEmpty()) {
                return 0;
            }
            Iterator<Map.Entry<String, RepeatTask>> it = ACTIVE_TASKS.entrySet().iterator();
            while (it.hasNext()) {
                RepeatTask t = it.next().getValue();
                if (t.account == account && t.dialogId == dialogId) {
                    it.remove();
                    cancelLocked(t);
                    count++;
                }
            }
        }
        if (count > 0 && BuildVars.LOGS_ENABLED) {
            FileLog.d("VeyraDevCommands: eliminated " + count + " dialog task(s) (" + reason + ")");
        }
        return count;
    }

    private static int cancelAccountTasks(int account, String reason) {
        int count = 0;
        synchronized (LOCK) {
            if (ACTIVE_TASKS.isEmpty()) {
                return 0;
            }
            Iterator<Map.Entry<String, RepeatTask>> it = ACTIVE_TASKS.entrySet().iterator();
            while (it.hasNext()) {
                RepeatTask t = it.next().getValue();
                if (t.account == account) {
                    it.remove();
                    cancelLocked(t);
                    count++;
                }
            }
        }
        if (count > 0 && BuildVars.LOGS_ENABLED) {
            FileLog.d("VeyraDevCommands: eliminated " + count + " account task(s) (" + reason + ")");
        }
        return count;
    }

    private static void eliminateAllTasks(String reason) {
        int count = 0;
        synchronized (LOCK) {
            if (ACTIVE_TASKS.isEmpty()) {
                return;
            }
            for (RepeatTask t : ACTIVE_TASKS.values()) {
                cancelLocked(t);
                count++;
            }
            ACTIVE_TASKS.clear();
        }
        if (count > 0 && BuildVars.LOGS_ENABLED) {
            FileLog.d("VeyraDevCommands: eliminated all " + count + " task(s) (" + reason + ")");
        }
    }

    private static void cancelLocked(RepeatTask task) {
        task.cancelled = true;
        final Runnable r = task.scheduledRunnable;
        task.scheduledRunnable = null;
        if (r != null) {
            AndroidUtilities.cancelRunOnUIThread(r);
        }
    }

    private static boolean isOnlineAndConnected(int account) {
        if (!ApplicationLoader.isNetworkOnline()) {
            return false;
        }
        int state = ConnectionsManager.getInstance(account).getConnectionState();
        return state == ConnectionsManager.ConnectionStateConnected
                || state == ConnectionsManager.ConnectionStateUpdating;
    }

    private static String checkCanStart(int account, long dialogId, long payStars) {
        if (!isOnlineAndConnected(account)) {
            return "Telegram is offline";
        }
        return checkCanSendNow(account, dialogId, payStars);
    }

    private static String checkCanSendNow(int account, long dialogId, long payStars) {
        if (dialogId == 0) {
            return "Invalid chat";
        }
        MessagesController mc = MessagesController.getInstance(account);
        if (DialogObject.isUserDialog(dialogId)) {
            if (UserObject.isService(dialogId) || UserObject.isReplyUser(dialogId)) {
                return "Cannot send messages to this account";
            }
            if (mc.blockePeers.indexOfKey(dialogId) >= 0) {
                return "This user is blocked";
            }
            TLGen_User user = mc.getUser(dialogId);
            if (user != null && UserObject.isDeleted(user)) {
                return "This account is deleted";
            }
        } else if (DialogObject.isChatDialog(dialogId)) {
            if (VeyraRemovedChats.isKept(account, dialogId)) {
                return "You are no longer in this chat";
            }
            TLGen_Chat chat = mc.getChat(-dialogId);
            if (chat == null || ChatObject.isNotInChat(chat) || !ChatObject.canSendMessages(chat)) {
                return "Cannot send messages in this chat";
            }
        } else if (DialogObject.isEncryptedDialog(dialogId)) {
            TLRPC.EncryptedChat enc = mc.getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
            if (!(enc instanceof TLRPC.TL_encryptedChat)) {
                return "Secret chat is not active";
            }
        }
        if (!DialogObject.isEncryptedDialog(dialogId)) {
            long requiredStars = mc.getSendPaidMessagesStars(dialogId);
            if (requiredStars <= 0) {
                requiredStars = DialogObject.getMessagesStarsPrice(mc.isUserContactBlocked(dialogId));
            }
            if (requiredStars > 0 && requiredStars != payStars) {
                return "Paid-message chats are not supported for repeat";
            }
        }
        return null;
    }

    private static String checkCanCopyMessage(int account, MessageObject msg) {
        if (msg == null || msg.messageOwner == null || msg.messageOwner.action != null) {
            return "This message cannot be copied";
        }
        if (VeyraProtection.isProtectedSecretMedia(account, msg)) {
            return "This message cannot be copied";
        }
        if (VeyraForwarder.needsResend(account, msg)) {
            if (!VeyraForwarder.canResend(msg)) {
                return "This message type cannot be copied";
            }
            return null;
        }
        if (msg.getId() <= 0) {
            if (msg.type == MessageObject.TYPE_TEXT && !TextUtils.isEmpty(msg.messageText)) {
                return null;
            }
            return "Wait until the message finishes sending";
        }
        if (!msg.canForwardMessage()) {
            return "This message cannot be copied";
        }
        return null;
    }

    private static String taskKey(int account, long dialogId, String kind) {
        return account + ":" + dialogId + ":" + kind;
    }

    private static Integer parseCount(String token) {
        try {
            int value = Integer.parseInt(normalizeDigits(token));
            if (value < MIN_COUNT || value > MAX_COUNT) {
                return null;
            }
            return value;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Double parseDelay(String token) {
        try {
            String normalized = normalizeDigits(token).replace(',', '.').replace('٫', '.');
            double value = Double.parseDouble(normalized);
            if (Double.isNaN(value) || Double.isInfinite(value)) {
                return null;
            }
            if (value < MIN_DELAY_SEC || value > MAX_DELAY_SEC) {
                return null;
            }
            return value;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String normalizeDigits(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u06F0' && c <= '\u06F9') {
                sb.append((char) ('0' + (c - '\u06F0')));
            } else if (c >= '\u0660' && c <= '\u0669') {
                sb.append((char) ('0' + (c - '\u0660')));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String formatSec(double sec) {
        if (sec == Math.rint(sec)) {
            return String.format(Locale.US, "%.0f", sec);
        }
        return String.format(Locale.US, "%s", Double.toString(sec));
    }

    private static boolean matchesPrefixToken(String s, int start, String token) {
        int len = token.length();
        if (start + len > s.length()) {
            return false;
        }
        if (!s.regionMatches(true, start, token, 0, len)) {
            return false;
        }
        return start + len == s.length() || Character.isWhitespace(s.charAt(start + len));
    }

    private static int skipSpaces(String s, int idx) {
        while (idx < s.length() && Character.isWhitespace(s.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private static int skipHorizontalSpaces(String s, int idx) {
        while (idx < s.length()) {
            char c = s.charAt(idx);
            if (c == ' ' || c == '\t') {
                idx++;
            } else if (c == '\n' || c == '\r') {
                idx++;
                break;
            } else {
                break;
            }
        }
        return idx;
    }

    private static int findTokenEnd(String s, int idx) {
        while (idx < s.length() && !Character.isWhitespace(s.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private static int findLastTokenStart(String s) {
        if (s == null || s.isEmpty()) {
            return -1;
        }
        int i = s.length() - 1;
        while (i >= 0 && !Character.isWhitespace(s.charAt(i))) {
            i--;
        }
        return i + 1;
    }

    private static CharSequence trimTrailingWhitespace(CharSequence seq) {
        int end = seq.length();
        while (end > 0 && Character.isWhitespace(seq.charAt(end - 1))) {
            end--;
        }
        return end == seq.length() ? seq : seq.subSequence(0, end);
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
