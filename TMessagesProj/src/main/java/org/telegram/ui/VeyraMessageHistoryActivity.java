package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatActionCell;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Cells.TextSelectionHelper;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraEditHistoryManager;

import java.util.ArrayList;
import java.util.List;

// Veyra: chat-style Edit & Reaction History screen matching Telegram Chat & Observation Messages tabs.
// Renders every message version (Original -> Edit #1 -> ... -> Current Version) as a real
// ChatMessageCell over the user's chat wallpaper, highlighting added/removed words directly inside
// each bubble while keeping authoritative Current Version resolution and full media/entity fidelity.
public class VeyraMessageHistoryActivity extends BaseFragment {

    public static final int MODE_MESSAGES = 0;
    public static final int MODE_REACTIONS = 1;
    public static final int MODE_ALL = 2;

    private static final int MENU_OPEN_IN_CHAT = 1;

    private final long dialogId;
    private final int realMessageId;
    private final byte[] initialCurrentBlob;
    private final String initialAttachPath;
    private final String fallbackCurrentText;
    private final int fallbackDate;
    private final boolean fallbackOut;
    private final long fallbackSenderId;
    private final int mode;

    private MessageObject resolvedCurrentMessage;
    private RecyclerListView listView;
    private HistoryAdapter adapter;
    private RadialProgressView progressView;
    private TextSelectionHelper.ChatListTextSelectionHelper textSelectionHelper;
    private ChatMessageCell.ChatMessageCellDelegate messageDelegate;
    private ChatMessageCell menuCell;
    private ItemOptions menuOptions;
    private boolean loaded;
    private boolean isGroupChat;
    private boolean hasEditHistory;
    private int editCount;

    private static final class PillRow {
        final CharSequence text;

        PillRow(CharSequence text) {
            this.text = text;
        }
    }

    private static final class BubbleRow {
        final MessageObject messageObject;

        BubbleRow(MessageObject messageObject) {
            this.messageObject = messageObject;
        }
    }

    private static final class ReactionItem {
        final String who;
        final String key;
        final int count;
        final int date;
        final boolean added;

        ReactionItem(String who, String key, int count, int date, boolean added) {
            this.who = who;
            this.key = key;
            this.count = count;
            this.date = date;
            this.added = added;
        }
    }

    private final ArrayList<Object> rows = new ArrayList<>();

    public VeyraMessageHistoryActivity(long dialogId, MessageObject messageObject) {
        this(dialogId, messageObject, MODE_ALL);
    }

    public VeyraMessageHistoryActivity(long dialogId, MessageObject messageObject, int mode) {
        super();
        this.dialogId = dialogId;
        this.mode = mode;
        TLRPC.Message owner = messageObject != null ? messageObject.messageOwner : null;
        this.realMessageId = owner != null ? (owner.realId > 0 ? owner.realId : owner.id) : 0;
        this.initialCurrentBlob = owner != null ? VeyraChatHistoryHelper.serializeMessage(owner) : null;
        this.initialAttachPath = owner != null ? owner.attachPath : null;
        this.fallbackCurrentText = owner != null ? owner.message : null;
        this.fallbackDate = owner != null ? (owner.edit_date > 0 ? owner.edit_date : owner.date) : 0;
        this.fallbackOut = owner != null && owner.out;
        this.fallbackSenderId = owner != null && owner.from_id != null ? MessageObject.getPeerId(owner.from_id) : 0;
    }

    public VeyraMessageHistoryActivity(long dialogId, int realMessageId, byte[] currentBlob,
                                       String fallbackCurrentText, int fallbackDate,
                                       boolean fallbackOut, long fallbackSenderId, int mode) {
        super();
        this.dialogId = dialogId;
        this.realMessageId = realMessageId;
        this.initialCurrentBlob = currentBlob;
        this.initialAttachPath = null;
        this.fallbackCurrentText = fallbackCurrentText;
        this.fallbackDate = fallbackDate;
        this.fallbackOut = fallbackOut;
        this.fallbackSenderId = fallbackSenderId;
        this.mode = mode;
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        if (ApplicationLoader.applicationContext != null) {
            Theme.createChatResources(ApplicationLoader.applicationContext, false);
        }
        if (dialogId < 0) {
            TLGen_Chat chat = getMessagesController().getChat(-dialogId);
            isGroupChat = chat == null || !ChatObject.isChannel(chat) || chat.megagroup;
        } else {
            isGroupChat = false;
        }
        loadData();
        return true;
    }

    private static TLRPC.Message deserializeMessage(int account, byte[] data, String attachPath) {
        if (data == null || data.length == 0) return null;
        NativeByteBuffer buf = null;
        try {
            buf = new NativeByteBuffer(data.length);
            buf.writeBytes(data);
            buf.position(0);
            int constructor = buf.readInt32(false);
            TLRPC.Message msg = TLRPC.Message.TLdeserialize(buf, constructor, false);
            if (msg != null) {
                if (msg instanceof TLRPC.TL_messageEmpty) return null;
                try {
                    msg.readAttachPath(buf, UserConfig.getInstance(account).clientUserId);
                } catch (Throwable ignored) {}
                if (!TextUtils.isEmpty(attachPath) && TextUtils.isEmpty(msg.attachPath)) {
                    msg.attachPath = attachPath;
                }
            }
            return msg;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        } finally {
            if (buf != null) buf.reuse();
        }
    }

    private static int effectiveMessageTimestamp(TLRPC.Message msg) {
        if (msg == null) return 0;
        return msg.edit_date > 0 ? msg.edit_date : msg.date;
    }

    private static TLRPC.Message pickNewerMessage(TLRPC.Message a, TLRPC.Message b) {
        if (a == null) return b;
        if (b == null) return a;
        int ta = effectiveMessageTimestamp(a);
        int tb = effectiveMessageTimestamp(b);
        if (tb > ta) return b;
        if (ta > tb) return a;
        if (b.edit_date > a.edit_date) return b;
        if (a.edit_date > b.edit_date) return a;
        boolean aRich = (a.entities != null && !a.entities.isEmpty()) || a.media != null || a.from_id != null;
        boolean bRich = (b.entities != null && !b.entities.isEmpty()) || b.media != null || b.from_id != null;
        if (bRich && !aRich) return b;
        return a;
    }

    private MessageObject buildVersionMessageObject(int account, TLRPC.Message msg, int displayId,
                                                    String fallbackText, int fbDate, boolean fbOut,
                                                    long fbSenderId, boolean markDeleted, boolean markEdited) {
        if (msg == null || msg instanceof TLRPC.TL_messageEmpty) {
            TLRPC.TL_message synthetic = new TLRPC.TL_message();
            synthetic.id = realMessageId;
            synthetic.date = fbDate;
            synthetic.out = fbOut;
            synthetic.message = fallbackText != null ? fallbackText : "";
            msg = synthetic;
        }
        msg.dialog_id = dialogId;
        if (msg.peer_id == null) {
            msg.peer_id = VeyraChatHistoryHelper.peerForDialog(account, dialogId);
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (msg.from_id == null) {
            long sender = fbSenderId;
            if (sender == 0) {
                sender = msg.out ? selfId : (dialogId > 0 ? dialogId : 0);
            }
            if (sender != 0) {
                msg.from_id = VeyraChatHistoryHelper.peerForId(account, sender);
            }
        }
        if (fbDate > 0) {
            if (msg.date == 0) {
                msg.date = fbDate;
            }
        }
        msg.realId = realMessageId > 0 ? realMessageId : msg.id;
        msg.id = displayId;
        msg.isDeleted = markDeleted;
        if (markEdited) {
            msg.flags |= TLRPC.MESSAGE_FLAG_EDITED;
            msg.edit_hide = false;
            if (msg.edit_date == 0) {
                msg.edit_date = fbDate > 0 ? fbDate : msg.date;
            }
        } else {
            msg.flags &= ~TLRPC.MESSAGE_FLAG_EDITED;
            msg.edit_date = 0;
        }
        MessageObject obj = new MessageObject(account, msg, true, true);
        obj.deleted = markDeleted;
        obj.forceAvatar = isGroupChat && !obj.isOutOwner();
        try {
            obj.checkMediaExistance();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return obj;
    }

    // Runs on MessagesStorage's storageQueue so reading live messages_v2 + VeyraDatabase + EditHistory is thread-safe.
    private void loadData() {
        final int account = currentAccount;
        MessagesStorage storage = getMessagesStorage();
        if (storage == null || realMessageId <= 0) {
            loaded = true;
            return;
        }
        storage.getStorageQueue().postRunnable(() -> {
            final ArrayList<Object> builtRows = new ArrayList<>();
            final ArrayList<ReactionItem> builtReactions = new ArrayList<>();
            MessageObject currentMsgObj = null;
            int builtEditCount = 0;

            try {
                // 1. Resolve the authoritative Current Version from all sources:
                //    live messages_v2, caller-supplied live snapshot, Veyra deleted backup, and edit_current.
                TLRPC.Message bestCurrent = null;
                boolean currentWasDeleted = false;
                try {
                    java.util.HashMap<Integer, byte[]> storageMap = VeyraChatHistoryHelper.loadStorageBlobsForDialog(
                            storage.getDatabase(), dialogId, java.util.Collections.singletonList(realMessageId));
                    byte[] storageBlob = storageMap.get(realMessageId);
                    TLRPC.Message storageMsg = deserializeMessage(account, storageBlob, null);
                    if (storageMsg != null) {
                        bestCurrent = pickNewerMessage(bestCurrent, storageMsg);
                        if (storageMsg.isDeleted) currentWasDeleted = true;
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                }

                TLRPC.Message initialMsg = deserializeMessage(account, initialCurrentBlob, initialAttachPath);
                if (initialMsg != null) {
                    bestCurrent = pickNewerMessage(bestCurrent, initialMsg);
                    if (initialMsg.isDeleted) currentWasDeleted = true;
                }

                byte[] deletedBlob = VeyraDatabase.getInstance(account).loadDeletedMessageBlob(dialogId, realMessageId);
                TLRPC.Message deletedMsg = deserializeMessage(account, deletedBlob, null);
                if (deletedMsg != null) {
                    currentWasDeleted = true;
                    bestCurrent = pickNewerMessage(bestCurrent, deletedMsg);
                }

                VeyraEditHistoryManager.EditEntry savedCurrent =
                        VeyraEditHistoryManager.getLatestCurrent(account, dialogId, realMessageId);
                if (savedCurrent != null) {
                    TLRPC.Message savedCurMsg = deserializeMessage(account, savedCurrent.data, null);
                    if (savedCurMsg != null) {
                        bestCurrent = pickNewerMessage(bestCurrent, savedCurMsg);
                    }
                }

                String curFallbackText = !TextUtils.isEmpty(fallbackCurrentText)
                        ? fallbackCurrentText
                        : (savedCurrent != null ? savedCurrent.text : "");
                int curFallbackDate = fallbackDate > 0
                        ? fallbackDate
                        : (savedCurrent != null ? savedCurrent.date : 0);

                // 2. Load saved prior versions (oldest -> newest).
                List<VeyraEditHistoryManager.EditEntry> rawHistory =
                        VeyraEditHistoryManager.getHistory(account, dialogId, realMessageId);

                boolean resolvedOut = fallbackOut;
                long resolvedSender = fallbackSenderId;
                if (bestCurrent != null) {
                    resolvedOut = bestCurrent.out;
                    if (bestCurrent.from_id != null) {
                        resolvedSender = MessageObject.getPeerId(bestCurrent.from_id);
                    }
                } else if (rawHistory != null && !rawHistory.isEmpty()) {
                    TLRPC.Message lastOld = deserializeMessage(account, rawHistory.get(rawHistory.size() - 1).data, null);
                    if (lastOld != null) {
                        resolvedOut = lastOld.out;
                        if (lastOld.from_id != null) {
                            resolvedSender = MessageObject.getPeerId(lastOld.from_id);
                        }
                    }
                }

                String curText = bestCurrent != null && bestCurrent.message != null
                        ? bestCurrent.message : (curFallbackText != null ? curFallbackText : "");
                long curMediaKey = bestCurrent != null ? VeyraEditHistoryManager.mediaKey(bestCurrent) : 0L;
                String curMediaLabel = bestCurrent != null ? VeyraDeletedMessagesActivity.mediaLabel(bestCurrent) : null;
                int curDate = bestCurrent != null ? effectiveMessageTimestamp(bestCurrent) : curFallbackDate;

                // 3. Clean & deduplicate prior versions so identical copies (or a copy matching Current) never repeat.
                ArrayList<TLRPC.Message> versionMsgs = new ArrayList<>();
                ArrayList<String> versionTexts = new ArrayList<>();
                ArrayList<Integer> versionDates = new ArrayList<>();
                ArrayList<Long> versionMediaKeys = new ArrayList<>();
                ArrayList<String> versionMediaLabels = new ArrayList<>();

                if (rawHistory != null) {
                    for (int i = 0; i < rawHistory.size(); i++) {
                        VeyraEditHistoryManager.EditEntry e = rawHistory.get(i);
                        TLRPC.Message oldMsg = deserializeMessage(account, e.data, null);
                        String txt = oldMsg != null && oldMsg.message != null
                                ? oldMsg.message
                                : (e.text != null ? e.text : "");
                        long mKey = oldMsg != null ? VeyraEditHistoryManager.mediaKey(oldMsg) : 0L;
                        String mLabel = oldMsg != null ? VeyraDeletedMessagesActivity.mediaLabel(oldMsg) : null;
                        int d = e.date > 0 ? e.date : (oldMsg != null ? effectiveMessageTimestamp(oldMsg) : 0);

                        if (!versionTexts.isEmpty()) {
                            int lastIdx = versionTexts.size() - 1;
                            if (txt.equals(versionTexts.get(lastIdx)) && mKey == versionMediaKeys.get(lastIdx)) {
                                continue;
                            }
                        }
                        versionMsgs.add(oldMsg);
                        versionTexts.add(txt);
                        versionDates.add(d);
                        versionMediaKeys.add(mKey);
                        versionMediaLabels.add(mLabel);
                    }
                }

                while (!versionTexts.isEmpty()) {
                    int lastIdx = versionTexts.size() - 1;
                    if (curText.equals(versionTexts.get(lastIdx)) && curMediaKey == versionMediaKeys.get(lastIdx)) {
                        versionMsgs.remove(lastIdx);
                        versionTexts.remove(lastIdx);
                        versionDates.remove(lastIdx);
                        versionMediaKeys.remove(lastIdx);
                        versionMediaLabels.remove(lastIdx);
                    } else {
                        break;
                    }
                }

                // Append the authoritative Current Version as the latest message in chronological chat order.
                versionMsgs.add(bestCurrent);
                versionTexts.add(curText);
                versionDates.add(curDate);
                versionMediaKeys.add(curMediaKey);
                versionMediaLabels.add(curMediaLabel);

                int total = versionTexts.size();
                builtEditCount = Math.max(0, total - 1);

                // 4. Build chat bubbles (Original -> Edit #1 -> ... -> Current Version) with in-bubble word-level highlights.
                for (int i = 0; i < total; i++) {
                    boolean isOriginal = i == 0;
                    boolean isCurrent = i == total - 1;
                    String txt = versionTexts.get(i);
                    String prevTxt = i > 0 ? versionTexts.get(i - 1) : null;
                    String nextTxt = i + 1 < total ? versionTexts.get(i + 1) : null;
                    int date = versionDates.get(i);
                    int prevDate = i > 0 ? versionDates.get(i - 1) : 0;

                    int displayId = isCurrent ? realMessageId : (Integer.MAX_VALUE - 1 - i);
                    MessageObject msgObj = buildVersionMessageObject(
                            account,
                            versionMsgs.get(i),
                            displayId,
                            txt,
                            date,
                            resolvedOut,
                            resolvedSender,
                            isCurrent && currentWasDeleted,
                            !isOriginal);

                    if (total > 1) {
                        VeyraChatHistoryHelper.applyBubbleDiffHighlights(msgObj, prevTxt, txt, nextTxt);
                    }
                    if (isCurrent) {
                        currentMsgObj = msgObj;
                    }

                    // Frosted Telegram chat pill labeling this version & timestamp.
                    StringBuilder pill = new StringBuilder();
                    if (total == 1) {
                        pill.append(date > 0 ? LocaleController.formatDateTime(date, false) : "Message");
                    } else {
                        if (isOriginal) {
                            pill.append(LocaleController.getString(R.string.OriginalMessage));
                        } else if (isCurrent) {
                            pill.append("Current Version");
                        } else {
                            pill.append("Edit #").append(i);
                        }
                        if (date > 0) {
                            pill.append(" \u00B7 ").append(LocaleController.formatDateTime(date, false));
                        }
                        String delta = !isOriginal ? formatTimeDelta(prevDate, date) : "";
                        if (!TextUtils.isEmpty(delta)) {
                            pill.append(" (").append(delta).append(")");
                        }
                        if (i > 0) {
                            long prevKey = versionMediaKeys.get(i - 1);
                            long curKey = versionMediaKeys.get(i);
                            String prevLabel = versionMediaLabels.get(i - 1);
                            String curLabel = versionMediaLabels.get(i);
                            if (curKey != prevKey || !TextUtils.equals(curLabel, prevLabel)) {
                                String fromM = !TextUtils.isEmpty(prevLabel) ? prevLabel : "Text";
                                String toM = !TextUtils.isEmpty(curLabel) ? curLabel : "Text";
                                pill.append(" \u00B7 Media: ").append(fromM).append(" \u2192 ").append(toM);
                            }
                        }
                    }
                    builtRows.add(new PillRow(pill.toString()));
                    builtRows.add(new BubbleRow(msgObj));
                }

                if (mode != MODE_MESSAGES) {
                    loadReactions(account, builtReactions);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }

            final MessageObject finalCurrent = currentMsgObj;
            final int finalEditCount = builtEditCount;
            AndroidUtilities.runOnUIThread(() -> {
                if (isFinished || finishing) return;
                resolvedCurrentMessage = finalCurrent;
                editCount = finalEditCount;
                hasEditHistory = finalEditCount > 0;
                loaded = true;

                rows.clear();
                rows.addAll(builtRows);
                if (!builtReactions.isEmpty()) {
                    rows.add(new PillRow("Reaction History (" + builtReactions.size() + ")"));
                    Paint.FontMetricsInt fm = Theme.chat_actionTextPaint != null
                            ? Theme.chat_actionTextPaint.getFontMetricsInt()
                            : new Paint().getFontMetricsInt();
                    for (int i = 0; i < builtReactions.size(); i++) {
                        rows.add(new PillRow(formatReactionLine(builtReactions.get(i), fm)));
                    }
                }

                updateActionBarTitle(builtReactions.size());
                if (progressView != null) {
                    progressView.setVisibility(View.GONE);
                }
                if (adapter != null) {
                    adapter.notifyDataSetChanged();
                }
            });
        });
    }

    private void loadReactions(int account, ArrayList<ReactionItem> out) {
        List<VeyraEditHistoryManager.ReactionEntry> list =
                VeyraEditHistoryManager.getReactionHistory(account, dialogId, realMessageId);
        for (int i = 0; i < list.size(); i++) {
            VeyraEditHistoryManager.ReactionEntry e = list.get(i);
            if (TextUtils.isEmpty(e.reaction)) continue;
            String who = null;
            if (e.userId > 0) {
                TLGen_User u = org.veyra.client.VeyraScope.findUser(account, e.userId);
                if (u != null && UserObject.isUserSelf(u)) {
                    who = "You";
                } else {
                    who = (u != null ? UserObject.getUserName(u) : ("User " + e.userId));
                }
            } else if (e.userId < 0) {
                TLGen_Chat c = org.veyra.client.VeyraScope.findChat(account, -e.userId);
                who = c != null ? c.title : ("Chat " + (-e.userId));
            }
            out.add(new ReactionItem(who, e.reaction, Math.max(1, e.count), e.date, !"remove".equals(e.action)));
        }
    }

    private void updateActionBarTitle(int reactionCount) {
        if (actionBar == null) return;
        if (!hasEditHistory && reactionCount > 0) {
            actionBar.setTitle("Reaction History");
        } else {
            actionBar.setTitle(LocaleController.getString("EditHistory", R.string.EditHistory));
        }
        TLGen_Chat chat = dialogId < 0 ? getMessagesController().getChat(-dialogId) : null;
        TLGen_User user = dialogId > 0 ? getMessagesController().getUser(dialogId) : null;
        StringBuilder sub = new StringBuilder();
        if (user != null) {
            sub.append(UserObject.getUserName(user));
        } else if (chat != null) {
            String sender = getSenderName(chat);
            if (!TextUtils.isEmpty(sender)) {
                sub.append(sender).append(" \u00B7 ");
            }
            sub.append(chat.title);
        }
        if (hasEditHistory) {
            if (sub.length() > 0) sub.append(" \u00B7 ");
            sub.append(editCount == 1 ? "1 edit" : editCount + " edits");
        }
        if (sub.length() > 0) {
            actionBar.setSubtitle(sub.toString());
        }
    }

    private String getSenderName(TLGen_Chat chat) {
        MessageObject ref = resolvedCurrentMessage;
        if (ref == null) return null;
        long from = ref.getFromChatId();
        if (from > 0) {
            TLGen_User u = getMessagesController().getUser(from);
            if (u != null) {
                return UserObject.isUserSelf(u) ? "You" : UserObject.getUserName(u);
            }
        } else if (from < 0 && from != -chat.id) {
            TLGen_Chat c = getMessagesController().getChat(-from);
            if (c != null) return c.title;
        }
        return null;
    }

    private static String formatTimeDelta(int prevDate, int curDate) {
        if (prevDate <= 0 || curDate <= 0 || curDate <= prevDate) return "";
        int diff = curDate - prevDate;
        if (diff < 60) return "+" + diff + "s";
        if (diff < 3600) return "+" + (diff / 60) + "m";
        if (diff < 86400) return "+" + (diff / 3600) + "h";
        return "+" + (diff / 86400) + "d";
    }

    private static CharSequence formatReactionLine(ReactionItem r, Paint.FontMetricsInt fm) {
        long documentId = VeyraEditHistoryManager.customEmojiId(r.key);
        String emoji = documentId != 0 ? "x" : r.key;
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int emojiStart;
        if (r.who != null) {
            sb.append(r.who).append(r.added ? " reacted " : " removed ");
            emojiStart = sb.length();
            sb.append(emoji);
        } else if (r.count > 1) {
            sb.append(String.valueOf(r.count)).append(" \u00D7 ");
            emojiStart = sb.length();
            sb.append(emoji).append(r.added ? " added" : " removed");
        } else {
            emojiStart = 0;
            sb.append(emoji).append(r.added ? " added" : " removed");
        }
        if (r.date > 0) {
            sb.append(" \u00B7 ").append(LocaleController.formatDateTime(r.date, false));
        }
        CharSequence text = Emoji.replaceEmoji(sb, fm, false);
        if (documentId != 0 && text instanceof android.text.Spannable) {
            ((android.text.Spannable) text).setSpan(
                    new org.telegram.ui.Components.AnimatedEmojiSpan(documentId, fm),
                    emojiStart, emojiStart + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return text;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(LocaleController.getString("EditHistory", R.string.EditHistory));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_OPEN_IN_CHAT) {
                    VeyraChatHistoryHelper.openMessageInChat(
                            VeyraMessageHistoryActivity.this, currentAccount, dialogId, realMessageId, true);
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        if (dialogId != 0 && realMessageId > 0) {
            menu.addItem(MENU_OPEN_IN_CHAT, R.drawable.msg_message).setContentDescription("Open in Chat");
        }

        textSelectionHelper = new TextSelectionHelper.ChatListTextSelectionHelper();
        textSelectionHelper.setCallback(new TextSelectionHelper.Callback() {
            @Override
            public void onStateChanged(boolean isSelected) {
                if (!isSelected && menuOptions == null) {
                    clearMenuCell();
                }
            }

            @Override
            public void onTextCopied() {
                BulletinFactory.of(VeyraMessageHistoryActivity.this)
                        .createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            }
        });

        SizeNotifierFrameLayout chatCanvas = VeyraChatHistoryHelper.createWallpaperLayout(context, textSelectionHelper);
        fragmentView = chatCanvas;

        listView = new RecyclerListView(context) {
            @Override
            public boolean drawChild(Canvas canvas, View child, long drawingTime) {
                boolean result = super.drawChild(canvas, child, drawingTime);
                if (isGroupChat) {
                    VeyraChatHistoryHelper.drawMessageAvatar(canvas, child);
                }
                return result;
            }
        };
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(true);
        listView.setClipToPadding(false);
        listView.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(24));
        listView.setSelectorDrawableColor(0);

        messageDelegate = VeyraChatHistoryHelper.createDelegate(
                this, currentAccount, listView, textSelectionHelper, this::showBubbleMenu);
        adapter = new HistoryAdapter();
        listView.setAdapter(adapter);
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && textSelectionHelper != null) {
                    textSelectionHelper.stopScrolling();
                }
            }

            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                if (textSelectionHelper != null) {
                    textSelectionHelper.onParentScrolled();
                }
            }
        });
        chatCanvas.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        progressView = new RadialProgressView(context);
        progressView.setVisibility(loaded ? View.GONE : View.VISIBLE);
        chatCanvas.addView(progressView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

        View overlay = textSelectionHelper.getOverlayView(context);
        if (overlay != null) {
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
            chatCanvas.addView(overlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        }
        textSelectionHelper.setParentView(listView);

        updateActionBarTitle(0);
        return fragmentView;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()) {
            if (invoked) {
                textSelectionHelper.clear();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        if (textSelectionHelper != null) {
            textSelectionHelper.clear(true);
        }
    }

    private void clearMenuCell() {
        if (menuCell != null) {
            menuCell.setDrawSelectionBackground(false);
            menuCell = null;
        }
    }

    private void showBubbleMenu(ChatMessageCell cell) {
        if (getParentActivity() == null || cell == null || cell.getMessageObject() == null || menuOptions != null) {
            return;
        }
        if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()) {
            textSelectionHelper.clear();
        }
        clearMenuCell();
        ItemOptions options = ItemOptions.makeOptions(this, cell);
        if (dialogId != 0 && realMessageId > 0) {
            options.add(R.drawable.msg_message, "Open in Chat", () ->
                    VeyraChatHistoryHelper.openMessageInChat(this, currentAccount, dialogId, realMessageId, true));
        }
        VeyraChatHistoryHelper.addStandardMessageActions(this, currentAccount, options, cell, textSelectionHelper, () -> {
            clearMenuCell();
            menuCell = cell;
        });
        if (options.getItemsCount() == 0) {
            return;
        }
        menuCell = cell;
        cell.setDrawSelectionBackground(true);
        options.setOnDismiss(() -> {
            menuOptions = null;
            if (textSelectionHelper == null || !textSelectionHelper.isInSelectionMode()) {
                clearMenuCell();
            }
        });
        menuOptions = options;
        options.show();
    }

    // ---- Chat-style Adapter ----

    private static final int VIEW_PILL = 0;
    private static final int VIEW_BUBBLE = 1;

    private final class HistoryAdapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position) instanceof PillRow ? VIEW_PILL : VIEW_BUBBLE;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return false;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context ctx = parent.getContext();
            View view;
            if (viewType == VIEW_PILL) {
                ChatActionCell actionCell = new ChatActionCell(ctx);
                actionCell.setDelegate(new ChatActionCell.ChatActionCellDelegate() {});
                view = actionCell;
            } else {
                ChatMessageCell cell = new ChatMessageCell(ctx, currentAccount);
                cell.setDelegate(messageDelegate);
                view = cell;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Object row = rows.get(position);
            if (holder.getItemViewType() == VIEW_PILL) {
                ((ChatActionCell) holder.itemView).setCustomText(((PillRow) row).text);
            } else {
                BubbleRow br = (BubbleRow) row;
                ChatMessageCell cell = (ChatMessageCell) holder.itemView;
                cell.isChat = isGroupChat;
                cell.isMegagroup = false;
                cell.isForum = false;
                cell.setMessageObject(br.messageObject, null, false, false, false);
                cell.setHighlighted(false);
            }
        }
    }
}
