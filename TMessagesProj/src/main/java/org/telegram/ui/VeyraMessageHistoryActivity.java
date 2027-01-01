package org.telegram.ui;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.CharacterStyle;
import android.text.style.URLSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Cells.TextSelectionHelper;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickersAlert;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraEditHistoryManager;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

// Veyra: structured Edit & Reaction History screen with authoritative Current Version resolution
// and a Diff Timeline layout marking word-level additions (green) and removals (red strikethrough).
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
    private ChatMessageCell menuCell;
    private ItemOptions menuOptions;
    private boolean loaded;

    private static final class VersionStep {
        final int versionIndex;       // 0 = Original, ..., totalVersions - 1 = Current Version
        final int totalVersions;
        final boolean isCurrent;
        final int date;
        final int prevDate;
        final MessageObject messageObject;
        final String rawText;
        final String mediaLabel;
        final String prevMediaLabel;
        final boolean mediaChanged;
        final VeyraChatHistoryHelper.DiffResult diffFromPrev; // null for Original (index 0)

        VersionStep(int versionIndex, int totalVersions, boolean isCurrent, int date, int prevDate,
                    MessageObject messageObject, String rawText,
                    String mediaLabel, String prevMediaLabel, boolean mediaChanged,
                    VeyraChatHistoryHelper.DiffResult diffFromPrev) {
            this.versionIndex = versionIndex;
            this.totalVersions = totalVersions;
            this.isCurrent = isCurrent;
            this.date = date;
            this.prevDate = prevDate;
            this.messageObject = messageObject;
            this.rawText = rawText != null ? rawText : "";
            this.mediaLabel = mediaLabel;
            this.prevMediaLabel = prevMediaLabel;
            this.mediaChanged = mediaChanged;
            this.diffFromPrev = diffFromPrev;
        }
    }

    private static final class SectionHeaderRow {
        final String title;
        final String trailing;

        SectionHeaderRow(String title, String trailing) {
            this.title = title;
            this.trailing = trailing;
        }
    }

    private static final class TimelineRow {
        final VersionStep step;
        final boolean isFirst;
        final boolean isLast;

        TimelineRow(VersionStep step, boolean isFirst, boolean isLast) {
            this.step = step;
            this.isFirst = isFirst;
            this.isLast = isLast;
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

    private static final class ReactionsCardRow {
        final ArrayList<ReactionItem> items;

        ReactionsCardRow(ArrayList<ReactionItem> items) {
            this.items = items;
        }
    }

    private final ArrayList<Object> rows = new ArrayList<>();
    private final ArrayList<VersionStep> allSteps = new ArrayList<>();
    private boolean hasEditHistory;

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
        // Prefer the candidate that carries richer fields (entities/media/from_id).
        boolean aRich = (a.entities != null && !a.entities.isEmpty()) || a.media != null || a.from_id != null;
        boolean bRich = (b.entities != null && !b.entities.isEmpty()) || b.media != null || b.from_id != null;
        if (bRich && !aRich) return b;
        return a;
    }

    private MessageObject buildVersionMessageObject(int account, TLRPC.Message msg, int displayId,
                                                    String fallbackText, int fbDate, boolean fbOut, long fbSenderId) {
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
        if (msg.date == 0 && fbDate > 0) {
            msg.date = fbDate;
        }
        msg.realId = realMessageId > 0 ? realMessageId : msg.id;
        msg.id = displayId;
        MessageObject obj = new MessageObject(account, msg, true, false);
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
            final ArrayList<VersionStep> builtSteps = new ArrayList<>();
            final ArrayList<ReactionItem> builtReactions = new ArrayList<>();
            MessageObject currentMsgObj = null;
            try {
                // 1. Resolve the authoritative Current Version from all sources:
                //    live messages_v2, caller-supplied live snapshot, Veyra deleted backup, and edit_current.
                TLRPC.Message bestCurrent = null;
                try {
                    java.util.HashMap<Integer, byte[]> storageMap = VeyraChatHistoryHelper.loadStorageBlobsForDialog(
                            storage.getDatabase(), dialogId, java.util.Collections.singletonList(realMessageId));
                    byte[] storageBlob = storageMap.get(realMessageId);
                    TLRPC.Message storageMsg = deserializeMessage(account, storageBlob, null);
                    if (storageMsg != null) {
                        bestCurrent = pickNewerMessage(bestCurrent, storageMsg);
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                }

                TLRPC.Message initialMsg = deserializeMessage(account, initialCurrentBlob, initialAttachPath);
                if (initialMsg != null) {
                    bestCurrent = pickNewerMessage(bestCurrent, initialMsg);
                }

                byte[] deletedBlob = VeyraDatabase.getInstance(account).loadDeletedMessageBlob(dialogId, realMessageId);
                TLRPC.Message deletedMsg = deserializeMessage(account, deletedBlob, null);
                if (deletedMsg != null) {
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

                // Load saved prior versions (oldest -> newest).
                List<VeyraEditHistoryManager.EditEntry> rawHistory =
                        VeyraEditHistoryManager.getHistory(account, dialogId, realMessageId);

                // Infer sender/out metadata from the newest saved version if current is synthetic.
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

                currentMsgObj = buildVersionMessageObject(
                        account, bestCurrent, realMessageId,
                        curFallbackText, curFallbackDate, resolvedOut, resolvedSender);

                String curText = currentMsgObj.messageOwner != null && currentMsgObj.messageOwner.message != null
                        ? currentMsgObj.messageOwner.message : "";
                long curMediaKey = currentMsgObj.messageOwner != null
                        ? VeyraEditHistoryManager.mediaKey(currentMsgObj.messageOwner) : 0L;
                String curMediaLabel = currentMsgObj.messageOwner != null
                        ? VeyraDeletedMessagesActivity.mediaLabel(currentMsgObj.messageOwner) : null;
                int curDate = currentMsgObj.messageOwner != null
                        ? (currentMsgObj.messageOwner.edit_date > 0 ? currentMsgObj.messageOwner.edit_date : currentMsgObj.messageOwner.date)
                        : curFallbackDate;

                // Clean & deduplicate prior versions so identical copies (or a trailing copy equal to
                // Current Version) never render twice.
                ArrayList<TLRPC.Message> cleanPriorMsgs = new ArrayList<>();
                ArrayList<String> cleanPriorTexts = new ArrayList<>();
                ArrayList<Integer> cleanPriorDates = new ArrayList<>();
                ArrayList<Long> cleanPriorMediaKeys = new ArrayList<>();
                ArrayList<String> cleanPriorMediaLabels = new ArrayList<>();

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

                        if (!cleanPriorTexts.isEmpty()) {
                            int lastIdx = cleanPriorTexts.size() - 1;
                            if (txt.equals(cleanPriorTexts.get(lastIdx)) && mKey == cleanPriorMediaKeys.get(lastIdx)) {
                                continue;
                            }
                        }
                        cleanPriorMsgs.add(oldMsg);
                        cleanPriorTexts.add(txt);
                        cleanPriorDates.add(d);
                        cleanPriorMediaKeys.add(mKey);
                        cleanPriorMediaLabels.add(mLabel);
                    }
                }

                // Drop trailing history copy if it already equals the resolved Current Version.
                while (!cleanPriorTexts.isEmpty()) {
                    int lastIdx = cleanPriorTexts.size() - 1;
                    if (curText.equals(cleanPriorTexts.get(lastIdx)) && curMediaKey == cleanPriorMediaKeys.get(lastIdx)) {
                        cleanPriorMsgs.remove(lastIdx);
                        cleanPriorTexts.remove(lastIdx);
                        cleanPriorDates.remove(lastIdx);
                        cleanPriorMediaKeys.remove(lastIdx);
                        cleanPriorMediaLabels.remove(lastIdx);
                    } else {
                        break;
                    }
                }

                int totalVersions = cleanPriorTexts.size() + 1;
                int prevDate = 0;
                String prevText = null;
                long prevMediaKey = 0L;
                String prevMediaLabel = null;

                for (int i = 0; i < cleanPriorTexts.size(); i++) {
                    TLRPC.Message oldMsg = cleanPriorMsgs.get(i);
                    String txt = cleanPriorTexts.get(i);
                    int d = cleanPriorDates.get(i);
                    long mKey = cleanPriorMediaKeys.get(i);
                    String mLabel = cleanPriorMediaLabels.get(i);
                    MessageObject msgObj = buildVersionMessageObject(
                            account, oldMsg, Integer.MAX_VALUE - 1 - i,
                            txt, d, resolvedOut, resolvedSender);
                    VeyraChatHistoryHelper.DiffResult diff = i > 0
                            ? VeyraChatHistoryHelper.computeWordDiff(prevText, txt)
                            : null;
                    boolean mChanged = i > 0 && (mKey != prevMediaKey || !TextUtils.equals(mLabel, prevMediaLabel));
                    builtSteps.add(new VersionStep(
                            i, totalVersions, false, d, prevDate,
                            msgObj, txt, mLabel, prevMediaLabel, mChanged, diff));
                    prevDate = d;
                    prevText = txt;
                    prevMediaKey = mKey;
                    prevMediaLabel = mLabel;
                }

                VeyraChatHistoryHelper.DiffResult currentDiff = !cleanPriorTexts.isEmpty()
                        ? VeyraChatHistoryHelper.computeWordDiff(prevText, curText)
                        : null;
                boolean curMediaChanged = !cleanPriorTexts.isEmpty()
                        && (curMediaKey != prevMediaKey || !TextUtils.equals(curMediaLabel, prevMediaLabel));
                builtSteps.add(new VersionStep(
                        cleanPriorTexts.size(), totalVersions, true, curDate, prevDate,
                        currentMsgObj, curText, curMediaLabel, prevMediaLabel, curMediaChanged, currentDiff));

                if (mode != MODE_MESSAGES) {
                    loadReactions(account, builtReactions);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }

            final MessageObject finalCurrent = currentMsgObj;
            AndroidUtilities.runOnUIThread(() -> {
                if (isFinished || finishing) return;
                resolvedCurrentMessage = finalCurrent;
                allSteps.clear();
                allSteps.addAll(builtSteps);
                hasEditHistory = builtSteps.size() > 1;
                loaded = true;

                rows.clear();
                if (!builtSteps.isEmpty()) {
                    // Top card: Current Version (with word-level diff vs the immediately preceding version).
                    VersionStep currentStep = builtSteps.get(builtSteps.size() - 1);
                    rows.add(currentStep);

                    // Previous edits timeline below Current Version (most recent prior edit -> Original).
                    int priorCount = builtSteps.size() - 1;
                    if (priorCount > 0) {
                        rows.add(new SectionHeaderRow(
                                priorCount == 1 ? "Before Current Version" : "Previous Edits (" + priorCount + ")",
                                "Newest first"));
                        for (int i = priorCount - 1; i >= 0; i--) {
                            rows.add(new TimelineRow(builtSteps.get(i), i == priorCount - 1, i == 0));
                        }
                    }
                }
                if (!builtReactions.isEmpty()) {
                    rows.add(new SectionHeaderRow(
                            "Reaction History (" + builtReactions.size() + ")",
                            null));
                    rows.add(new ReactionsCardRow(builtReactions));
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
            int edits = allSteps.size() - 1;
            if (sub.length() > 0) sub.append(" \u00B7 ");
            sub.append(edits == 1 ? "1 edit" : edits + " edits");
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

    private static boolean hasRichBubbleContent(MessageObject msg) {
        if (msg == null || msg.messageOwner == null) return false;
        TLRPC.Message m = msg.messageOwner;
        if (m.reply_markup != null) return true;
        return m.media != null
                && !(m.media instanceof TLRPC.TL_messageMediaEmpty)
                && !(m.media instanceof TLRPC.TL_messageMediaWebPage);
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
            ((android.text.Spannable) text).setSpan(new org.telegram.ui.Components.AnimatedEmojiSpan(documentId, fm),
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
                    VeyraChatHistoryHelper.openMessageInChat(VeyraMessageHistoryActivity.this, currentAccount, dialogId, realMessageId, true);
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        if (dialogId != 0 && realMessageId > 0) {
            menu.addItem(MENU_OPEN_IN_CHAT, R.drawable.msg_message).setContentDescription("Open in Chat");
        }

        hasOwnBackground = true;
        FrameLayout root = new FrameLayout(context) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()
                        && textSelectionHelper.getOverlayView(getContext()).checkOnTap(ev)) {
                    ev.setAction(MotionEvent.ACTION_CANCEL);
                }
                return super.dispatchTouchEvent(ev);
            }
        };
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        fragmentView = root;

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setPadding(0, AndroidUtilities.dp(10), 0, AndroidUtilities.dp(24));
        listView.setClipToPadding(false);
        listView.setSelectorDrawableColor(0);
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
        root.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        progressView = new RadialProgressView(context);
        progressView.setVisibility(loaded ? View.GONE : View.VISIBLE);
        root.addView(progressView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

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
        View overlay = textSelectionHelper.getOverlayView(context);
        if (overlay != null) {
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
            root.addView(overlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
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

    private void copyVersionText(String text) {
        if (TextUtils.isEmpty(text)) return;
        AndroidUtilities.addToClipboard(text);
        BulletinFactory.of(this).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
    }

    private void shareText(String text) {
        if (TextUtils.isEmpty(text) || getParentActivity() == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_TEXT, text);
            getParentActivity().startActivity(Intent.createChooser(intent, "Share"));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void showStepMenu(View anchor, VersionStep step, ChatMessageCell cell) {
        if (getParentActivity() == null || step == null || menuOptions != null) return;
        if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()) {
            textSelectionHelper.clear();
        }
        clearMenuCell();
        ItemOptions options = ItemOptions.makeOptions(this, anchor);
        if (!TextUtils.isEmpty(step.rawText)) {
            options.add(R.drawable.msg_copy, LocaleController.getString(R.string.Copy), () -> copyVersionText(step.rawText));
        }
        if (cell != null && cell.getMessageObject() != null) {
            CharSequence shown = VeyraChatHistoryHelper.shownText(cell);
            if (!TextUtils.isEmpty(shown) && textSelectionHelper != null) {
                options.add(R.drawable.msg_select, "Select Text", () -> AndroidUtilities.runOnUIThread(() -> {
                    if (cell.getMessageObject() == null || !cell.isAttachedToWindow()) return;
                    clearMenuCell();
                    menuCell = cell;
                    cell.setDrawSelectionBackground(true);
                    textSelectionHelper.select(cell, 0, shown.length());
                }));
            }
            File file = VeyraChatHistoryHelper.mediaFile(currentAccount, cell.getMessageObject());
            if (file != null) {
                MessageObject msg = cell.getMessageObject();
                boolean visual = msg.type == MessageObject.TYPE_PHOTO || msg.isVideo() || msg.isGif() || msg.isRoundVideo();
                options.add(visual ? R.drawable.msg_gallery : R.drawable.msg_download,
                        LocaleController.getString(visual ? R.string.SaveToGallery : msg.isMusic() ? R.string.SaveToMusic : R.string.SaveToDownloads),
                        () -> saveMedia(msg, file));
                options.add(R.drawable.msg_shareout, LocaleController.getString(R.string.ShareFile), () -> shareFile(msg, file));
            }
        }
        if (!TextUtils.isEmpty(step.rawText)) {
            options.add(R.drawable.msg_share, "Share Text", () -> shareText(step.rawText));
        }
        if (options.getItemsCount() == 0) return;
        if (cell != null) {
            menuCell = cell;
            cell.setDrawSelectionBackground(true);
        }
        options.setOnDismiss(() -> {
            menuOptions = null;
            if (textSelectionHelper == null || !textSelectionHelper.isInSelectionMode()) {
                clearMenuCell();
            }
        });
        menuOptions = options;
        options.show();
    }

    private void saveMedia(MessageObject msg, File file) {
        if (getParentActivity() == null) return;
        if (Build.VERSION.SDK_INT >= 23 && (Build.VERSION.SDK_INT <= 28 || BuildVars.NO_SCOPED_STORAGE)
                && getParentActivity().checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            getParentActivity().requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 4);
            return;
        }
        boolean visual = msg.type == MessageObject.TYPE_PHOTO || msg.isVideo() || msg.isGif() || msg.isRoundVideo();
        int type = msg.type == MessageObject.TYPE_PHOTO ? 0 : (visual ? 1 : (msg.isMusic() ? 3 : 2));
        BulletinFactory.FileType fileType = type == 0 ? BulletinFactory.FileType.PHOTO
                : (type == 1 ? BulletinFactory.FileType.VIDEO
                : (type == 3 ? BulletinFactory.FileType.AUDIO : BulletinFactory.FileType.UNKNOWN));
        String name = type >= 2 ? FileLoader.getDocumentFileName(msg.getDocument()) : null;
        String mime = type >= 2 && msg.getDocument() != null ? msg.getDocument().mime_type : null;
        MediaController.saveFile(file.getAbsolutePath(), getParentActivity(), type, name, mime, uri -> {
            if (getParentActivity() != null && fragmentView != null) {
                BulletinFactory.of(this).createDownloadBulletin(fileType).show();
            }
        }, true, () -> {
            if (getParentActivity() != null && fragmentView != null) {
                BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
            }
        });
    }

    private void shareFile(MessageObject msg, File file) {
        if (getParentActivity() == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            String mime = msg.getDocument() != null && !TextUtils.isEmpty(msg.getDocument().mime_type) ? msg.getDocument().mime_type
                    : msg.type == MessageObject.TYPE_PHOTO ? "image/jpeg" : "application/octet-stream";
            intent.setType(mime);
            intent.putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(getParentActivity(), ApplicationLoader.getApplicationId() + ".provider", file));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getParentActivity().startActivity(Intent.createChooser(intent, LocaleController.getString(R.string.ShareFile)));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void openMedia(ChatMessageCell cell) {
        MessageObject msg = cell != null ? cell.getMessageObject() : null;
        if (msg == null || getParentActivity() == null) return;
        if (msg.getInputStickerSet() != null) {
            showDialog(new StickersAlert(getParentActivity(), this, msg.getInputStickerSet(), null, null, false));
        } else if (msg.type == MessageObject.TYPE_PHOTO || msg.isVideo() || msg.isGif()
                || (msg.type == MessageObject.TYPE_TEXT && !msg.isWebpageDocument())) {
            PhotoViewer.getInstance().setParentActivity(this);
            PhotoViewer.getInstance().openPhoto(msg, null, 0, 0, 0, photoViewerProvider);
        } else {
            try {
                AndroidUtilities.openForView(msg, getParentActivity(), null, false);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    private final PhotoViewer.PhotoViewerProvider photoViewerProvider = new PhotoViewer.EmptyPhotoViewerProvider() {
        @Override
        public PhotoViewer.PlaceProviderObject getPlaceForPhoto(MessageObject messageObject, TLRPC.FileLocation fileLocation, int index, boolean needPreview, boolean closing) {
            if (listView == null || messageObject == null) return null;
            ChatMessageCell match = findBubbleCell(listView, messageObject.getId());
            if (match == null) return null;
            ImageReceiver imageReceiver = match.getPhotoImage();
            int[] coords = new int[2];
            match.getLocationInWindow(coords);
            PhotoViewer.PlaceProviderObject object = new PhotoViewer.PlaceProviderObject();
            object.viewX = coords[0];
            object.viewY = coords[1];
            object.parentView = listView;
            object.imageReceiver = imageReceiver;
            object.thumb = imageReceiver.getBitmapSafe();
            object.radius = imageReceiver.getRoundRadius(true);
            return object;
        }
    };

    private static ChatMessageCell findBubbleCell(ViewGroup root, int msgId) {
        if (root == null) return null;
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof ChatMessageCell) {
                MessageObject m = ((ChatMessageCell) child).getMessageObject();
                if (m != null && m.getId() == msgId) return (ChatMessageCell) child;
            } else if (child instanceof ViewGroup) {
                ChatMessageCell found = findBubbleCell((ViewGroup) child, msgId);
                if (found != null) return found;
            }
        }
        return null;
    }

    private ChatMessageCell.ChatMessageCellDelegate createEmbeddedCellDelegate(VersionStep step) {
        return new ChatMessageCell.ChatMessageCellDelegate() {
            @Override
            public boolean canPerformActions() {
                return true;
            }

            @Override
            public boolean canPerformReply() {
                return false;
            }

            @Override
            public TextSelectionHelper.ChatListTextSelectionHelper getTextSelectionHelper() {
                return textSelectionHelper;
            }

            @Override
            public void didLongPress(ChatMessageCell cell, float x, float y) {
                showStepMenu(cell, step, cell);
            }

            @Override
            public void didPressOther(ChatMessageCell cell, float otherX, float otherY) {
                showStepMenu(cell, step, cell);
            }

            @Override
            public void didPressSideButton(ChatMessageCell cell) {
                showStepMenu(cell, step, cell);
            }

            @Override
            public void didPressImage(ChatMessageCell cell, float x, float y, boolean fullPreview) {
                openMedia(cell);
            }

            @Override
            public boolean needPlayMessage(ChatMessageCell cell, MessageObject messageObject, boolean muted) {
                if (messageObject.isVoice() || messageObject.isRoundVideo()) {
                    boolean result = MediaController.getInstance().playMessage(messageObject, muted);
                    MediaController.getInstance().setVoiceMessagesPlaylist(null, false);
                    return result;
                } else if (messageObject.isMusic()) {
                    ArrayList<MessageObject> list = new ArrayList<>();
                    list.add(messageObject);
                    return MediaController.getInstance().setPlaylist(list, messageObject, 0);
                }
                return false;
            }

            @Override
            public void didPressUrl(ChatMessageCell cell, CharacterStyle url, boolean longPress) {
                if (!(url instanceof URLSpan) || getParentActivity() == null) return;
                String link = ((URLSpan) url).getURL();
                if (longPress) {
                    AndroidUtilities.addToClipboard(link);
                    BulletinFactory.of(VeyraMessageHistoryActivity.this).createCopyLinkBulletin().show();
                } else {
                    Browser.openUrl(getParentActivity(), link);
                }
            }

            @Override
            public void didPressBotButton(ChatMessageCell cell, TL_keyboard.KeyboardButtonProto button) {
                if (button instanceof TL_keyboard.KeyboardInlineButton && getParentActivity() != null) {
                    TL_keyboard.KeyboardInlineButton inline = (TL_keyboard.KeyboardInlineButton) button;
                    if (inline.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                        Browser.openUrl(getParentActivity(), ((TL_keyboard.TL_inlineButtonTypeUrl) inline.type).url);
                    }
                }
            }
        };
    }

    // ---- Adapter & Diff Timeline Views ----

    private static final int VIEW_CURRENT = 0;
    private static final int VIEW_SECTION = 1;
    private static final int VIEW_TIMELINE = 2;
    private static final int VIEW_REACTIONS = 3;

    private final class HistoryAdapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public int getItemViewType(int position) {
            Object row = rows.get(position);
            if (row instanceof VersionStep) return VIEW_CURRENT;
            if (row instanceof SectionHeaderRow) return VIEW_SECTION;
            if (row instanceof TimelineRow) return VIEW_TIMELINE;
            return VIEW_REACTIONS;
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
            if (viewType == VIEW_CURRENT) {
                view = new CurrentVersionCard(ctx);
            } else if (viewType == VIEW_SECTION) {
                view = new SectionHeaderView(ctx);
            } else if (viewType == VIEW_TIMELINE) {
                view = new TimelineVersionCard(ctx);
            } else {
                view = new ReactionsCardView(ctx);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Object row = rows.get(position);
            int type = holder.getItemViewType();
            if (type == VIEW_CURRENT) {
                ((CurrentVersionCard) holder.itemView).bind((VersionStep) row);
            } else if (type == VIEW_SECTION) {
                SectionHeaderRow sh = (SectionHeaderRow) row;
                ((SectionHeaderView) holder.itemView).bind(sh.title, sh.trailing);
            } else if (type == VIEW_TIMELINE) {
                TimelineRow tr = (TimelineRow) row;
                ((TimelineVersionCard) holder.itemView).bind(tr.step, tr.isFirst, tr.isLast);
            } else {
                ((ReactionsCardView) holder.itemView).bind(((ReactionsCardRow) row).items);
            }
        }
    }

    private static TextView createStatPill(Context ctx, String text, int fg, int bg) {
        TextView tv = new TextView(ctx);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setSingleLine(true);
        tv.setTextColor(fg);
        tv.setText(text);
        tv.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(2), AndroidUtilities.dp(6), AndroidUtilities.dp(2));
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(AndroidUtilities.dp(8));
        d.setColor(bg);
        tv.setBackground(d);
        return tv;
    }

    private static void populateDiffBadges(LinearLayout container, VeyraChatHistoryHelper.DiffResult diff) {
        container.removeAllViews();
        if (diff == null || !diff.hasChanges()) {
            container.setVisibility(View.GONE);
            return;
        }
        boolean dark = Theme.isCurrentThemeDark();
        Context ctx = container.getContext();
        if (diff.addedWords > 0) {
            TextView add = createStatPill(ctx, "+" + diff.addedWords,
                    dark ? 0xFF81C784 : 0xFF1B5E20,
                    dark ? 0x334CAF50 : 0x222E7D32);
            container.addView(add, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        }
        if (diff.removedWords > 0) {
            TextView rem = createStatPill(ctx, "-" + diff.removedWords,
                    dark ? 0xFFFF8A80 : 0xFFC62828,
                    dark ? 0x33FF5252 : 0x22E53935);
            container.addView(rem, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    diff.addedWords > 0 ? 5 : 0, 0, 0, 0));
        }
        container.setVisibility(container.getChildCount() > 0 ? View.VISIBLE : View.GONE);
    }

    private static void configureReadableTextView(TextView tv) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        tv.setLineSpacing(AndroidUtilities.dp(3), 1f);
        tv.setTextDirection(View.TEXT_DIRECTION_ANY_RTL);
        tv.setTextIsSelectable(true);
        tv.setLinksClickable(true);
    }

    /** Top highlighted card showing the authoritative Current Version and its marked changes vs the previous edit. */
    private final class CurrentVersionCard extends FrameLayout {
        private final LinearLayout card;
        private final LinearLayout badgePill;
        private final View badgeDot;
        private final TextView badgeLabel;
        private final TextView timeView;
        private final LinearLayout statsRow;
        private final ImageView copyBtn;
        private final FrameLayout bubbleHost;
        private final TextView bodyText;
        private final TextView mediaChangeBadge;
        private final View diffDivider;
        private final LinearLayout diffSection;
        private final TextView diffTitle;
        private final TextView diffBody;

        CurrentVersionCard(Context context) {
            super(context);
            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(12), AndroidUtilities.dp(14), AndroidUtilities.dp(14));

            LinearLayout header = new LinearLayout(context);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);

            badgePill = new LinearLayout(context);
            badgePill.setOrientation(LinearLayout.HORIZONTAL);
            badgePill.setGravity(Gravity.CENTER_VERTICAL);
            badgePill.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3.5f), AndroidUtilities.dp(9), AndroidUtilities.dp(3.5f));

            badgeDot = new View(context);
            badgePill.addView(badgeDot, LayoutHelper.createLinear(6, 6, Gravity.CENTER_VERTICAL, 0, 0, 5, 0));

            badgeLabel = new TextView(context);
            badgeLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            badgeLabel.setTypeface(AndroidUtilities.bold());
            badgeLabel.setSingleLine(true);
            badgePill.addView(badgeLabel, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            header.addView(badgePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            timeView.setSingleLine(true);
            timeView.setEllipsize(TextUtils.TruncateAt.END);
            header.addView(timeView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 8, 0, 6, 0));

            statsRow = new LinearLayout(context);
            statsRow.setOrientation(LinearLayout.HORIZONTAL);
            statsRow.setGravity(Gravity.CENTER_VERTICAL);
            header.addView(statsRow, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

            copyBtn = new ImageView(context);
            copyBtn.setScaleType(ImageView.ScaleType.CENTER);
            copyBtn.setImageResource(R.drawable.msg_copy);
            copyBtn.setContentDescription("Copy");
            header.addView(copyBtn, LayoutHelper.createLinear(28, 28));

            card.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            bubbleHost = new FrameLayout(context);
            bubbleHost.setVisibility(GONE);
            card.addView(bubbleHost, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));

            bodyText = new TextView(context);
            configureReadableTextView(bodyText);
            card.addView(bodyText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));

            mediaChangeBadge = new TextView(context);
            mediaChangeBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            mediaChangeBadge.setTypeface(AndroidUtilities.bold());
            mediaChangeBadge.setPadding(AndroidUtilities.dp(9), AndroidUtilities.dp(4), AndroidUtilities.dp(9), AndroidUtilities.dp(4));
            mediaChangeBadge.setVisibility(GONE);
            card.addView(mediaChangeBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

            diffDivider = new View(context);
            diffDivider.setVisibility(GONE);
            card.addView(diffDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 12, 0, 10));

            diffSection = new LinearLayout(context);
            diffSection.setOrientation(LinearLayout.VERTICAL);
            diffSection.setVisibility(GONE);

            diffTitle = new TextView(context);
            diffTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            diffTitle.setTypeface(AndroidUtilities.bold());
            diffSection.addView(diffTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            diffBody = new TextView(context);
            configureReadableTextView(diffBody);
            diffBody.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            diffSection.addView(diffBody, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            card.addView(diffSection, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.TOP, 12, 4, 12, 6));
        }

        void bind(VersionStep step) {
            boolean dark = Theme.isCurrentThemeDark();
            int surface = Theme.getColor(Theme.key_windowBackgroundWhite);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int accent = VeyraChatHistoryHelper.COLOR_AFTER;

            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(14));
            bg.setColor(surface);
            bg.setStroke(AndroidUtilities.dp(1.25f), Theme.multAlpha(accent, dark ? 0.55f : 0.40f));
            card.setBackground(bg);

            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(accent);
            badgeDot.setBackground(dotBg);

            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setCornerRadius(AndroidUtilities.dp(10));
            pillBg.setColor(Theme.multAlpha(accent, dark ? 0.24f : 0.14f));
            badgePill.setBackground(pillBg);

            badgeLabel.setTextColor(dark ? 0xFF81C784 : 0xFF2E7D32);
            badgeLabel.setText(step.totalVersions > 1 ? "Current Version" : "Message");

            timeView.setTextColor(gray);
            String dateStr = step.date > 0 ? LocaleController.formatDateTime(step.date, false) : "";
            String delta = step.totalVersions > 1 ? formatTimeDelta(step.prevDate, step.date) : "";
            timeView.setText(!TextUtils.isEmpty(delta) ? (dateStr + " (" + delta + ")") : dateStr);

            populateDiffBadges(statsRow, step.diffFromPrev);

            copyBtn.setColorFilter(new PorterDuffColorFilter(gray, PorterDuff.Mode.SRC_IN));
            copyBtn.setBackground(Theme.createSelectorDrawable(Theme.multAlpha(gray, 0.16f), Theme.RIPPLE_MASK_CIRCLE_20DP));
            copyBtn.setVisibility(TextUtils.isEmpty(step.rawText) ? GONE : VISIBLE);
            copyBtn.setOnClickListener(v -> copyVersionText(step.rawText));

            boolean rich = hasRichBubbleContent(step.messageObject);
            bubbleHost.removeAllViews();
            if (rich && step.messageObject != null) {
                ChatMessageCell cell = new ChatMessageCell(getContext(), currentAccount);
                cell.setDelegate(createEmbeddedCellDelegate(step));
                cell.isChat = false;
                cell.isMegagroup = false;
                cell.isForum = false;
                cell.setMessageObject(step.messageObject, null, false, false, false);
                bubbleHost.addView(cell, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                bubbleHost.setVisibility(VISIBLE);
                bodyText.setVisibility(GONE);
            } else {
                bubbleHost.setVisibility(GONE);
                bodyText.setVisibility(VISIBLE);
                bodyText.setTextColor(black);
                if (!TextUtils.isEmpty(step.rawText)) {
                    bodyText.setText(Emoji.replaceEmoji(step.rawText, bodyText.getPaint().getFontMetricsInt(), false));
                } else {
                    bodyText.setTextColor(gray);
                    bodyText.setText("(empty message)");
                }
                bodyText.setOnLongClickListener(v -> {
                    showStepMenu(v, step, null);
                    return true;
                });
            }

            if (step.mediaChanged) {
                String fromM = !TextUtils.isEmpty(step.prevMediaLabel) ? step.prevMediaLabel : "Text only";
                String toM = !TextUtils.isEmpty(step.mediaLabel) ? step.mediaLabel : "Text only";
                mediaChangeBadge.setText("Media changed: " + fromM + " \u2192 " + toM);
                mediaChangeBadge.setTextColor(dark ? 0xFFFFB74D : 0xFFE65100);
                GradientDrawable mb = new GradientDrawable();
                mb.setCornerRadius(AndroidUtilities.dp(8));
                mb.setColor(Theme.multAlpha(VeyraChatHistoryHelper.COLOR_EDITED, dark ? 0.22f : 0.14f));
                mediaChangeBadge.setBackground(mb);
                mediaChangeBadge.setVisibility(VISIBLE);
            } else {
                mediaChangeBadge.setVisibility(GONE);
            }

            if (step.diffFromPrev != null && step.diffFromPrev.hasChanges()) {
                diffDivider.setBackgroundColor(Theme.multAlpha(gray, 0.18f));
                diffDivider.setVisibility(VISIBLE);
                diffSection.setVisibility(VISIBLE);
                diffTitle.setTextColor(gray);
                diffTitle.setText("Changes in this edit");
                diffBody.setTextColor(black);
                diffBody.setText(VeyraChatHistoryHelper.buildMarkedDiffSpan(
                        step.diffFromPrev, dark, diffBody.getPaint().getFontMetricsInt()));
                diffBody.setOnLongClickListener(v -> {
                    showStepMenu(v, step, null);
                    return true;
                });
            } else {
                diffDivider.setVisibility(GONE);
                diffSection.setVisibility(GONE);
            }
        }
    }

    /** Section divider title ("Previous Edits (3)" / "Reaction History"). */
    private static final class SectionHeaderView extends LinearLayout {
        private final TextView titleView;
        private final TextView trailingView;

        SectionHeaderView(Context context) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(12), AndroidUtilities.dp(18), AndroidUtilities.dp(6));

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            titleView.setTypeface(AndroidUtilities.bold());
            addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            trailingView = new TextView(context);
            trailingView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            addView(trailingView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        }

        void bind(String title, String trailing) {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
            titleView.setText(title);
            if (!TextUtils.isEmpty(trailing)) {
                trailingView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
                trailingView.setText(trailing);
                trailingView.setVisibility(VISIBLE);
            } else {
                trailingView.setVisibility(GONE);
            }
        }
    }

    /** Previous version timeline card with vertical rail, colored step dot, and marked inline diff. */
    private final class TimelineVersionCard extends FrameLayout {
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean drawTopLine;
        private boolean drawBottomLine;
        private int dotColor;

        private final LinearLayout card;
        private final TextView versionBadge;
        private final TextView timeView;
        private final LinearLayout statsRow;
        private final ImageView copyBtn;
        private final FrameLayout bubbleHost;
        private final TextView bodyText;
        private final TextView mediaChangeBadge;

        TimelineVersionCard(Context context) {
            super(context);
            setWillNotDraw(false);
            linePaint.setStrokeWidth(AndroidUtilities.dp(2));

            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(AndroidUtilities.dp(13), AndroidUtilities.dp(11), AndroidUtilities.dp(13), AndroidUtilities.dp(12));

            LinearLayout header = new LinearLayout(context);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);

            versionBadge = new TextView(context);
            versionBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            versionBadge.setTypeface(AndroidUtilities.bold());
            versionBadge.setSingleLine(true);
            versionBadge.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(8), AndroidUtilities.dp(3));
            header.addView(versionBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            timeView.setSingleLine(true);
            timeView.setEllipsize(TextUtils.TruncateAt.END);
            header.addView(timeView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 8, 0, 6, 0));

            statsRow = new LinearLayout(context);
            statsRow.setOrientation(LinearLayout.HORIZONTAL);
            statsRow.setGravity(Gravity.CENTER_VERTICAL);
            header.addView(statsRow, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 4, 0));

            copyBtn = new ImageView(context);
            copyBtn.setScaleType(ImageView.ScaleType.CENTER);
            copyBtn.setImageResource(R.drawable.msg_copy);
            copyBtn.setContentDescription("Copy");
            header.addView(copyBtn, LayoutHelper.createLinear(26, 26));

            card.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            bubbleHost = new FrameLayout(context);
            bubbleHost.setVisibility(GONE);
            card.addView(bubbleHost, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

            bodyText = new TextView(context);
            configureReadableTextView(bodyText);
            bodyText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            card.addView(bodyText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

            mediaChangeBadge = new TextView(context);
            mediaChangeBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            mediaChangeBadge.setTypeface(AndroidUtilities.bold());
            mediaChangeBadge.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(8), AndroidUtilities.dp(3));
            mediaChangeBadge.setVisibility(GONE);
            card.addView(mediaChangeBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

            // Leave a clean 30dp left timeline rail for the connecting line and milestone dot.
            addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.TOP, 34, 4, 12, 6));
        }

        void bind(VersionStep step, boolean isFirst, boolean isLast) {
            boolean dark = Theme.isCurrentThemeDark();
            int surface = Theme.getColor(Theme.key_windowBackgroundWhite);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);

            boolean isOriginal = step.versionIndex == 0;
            dotColor = isOriginal ? VeyraChatHistoryHelper.COLOR_INFO : VeyraChatHistoryHelper.COLOR_EDITED;
            drawTopLine = !isFirst;
            drawBottomLine = !isLast;
            linePaint.setColor(Theme.multAlpha(gray, 0.28f));
            dotPaint.setColor(dotColor);

            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setCornerRadius(AndroidUtilities.dp(13));
            cardBg.setColor(surface);
            cardBg.setStroke(AndroidUtilities.dp(0.75f), Theme.multAlpha(gray, 0.16f));
            card.setBackground(cardBg);

            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setCornerRadius(AndroidUtilities.dp(9));
            badgeBg.setColor(Theme.multAlpha(dotColor, dark ? 0.24f : 0.13f));
            versionBadge.setBackground(badgeBg);
            versionBadge.setTextColor(isOriginal
                    ? (dark ? 0xFF64B5F6 : 0xFF1565C0)
                    : (dark ? 0xFFFFB74D : 0xFFE65100));
            versionBadge.setText(isOriginal
                    ? LocaleController.getString(R.string.OriginalMessage)
                    : ("Edit #" + step.versionIndex));

            timeView.setTextColor(gray);
            String dateStr = step.date > 0 ? LocaleController.formatDateTime(step.date, false) : "";
            String delta = !isOriginal ? formatTimeDelta(step.prevDate, step.date) : "";
            timeView.setText(!TextUtils.isEmpty(delta) ? (dateStr + " (" + delta + ")") : dateStr);

            populateDiffBadges(statsRow, step.diffFromPrev);

            copyBtn.setColorFilter(new PorterDuffColorFilter(gray, PorterDuff.Mode.SRC_IN));
            copyBtn.setBackground(Theme.createSelectorDrawable(Theme.multAlpha(gray, 0.16f), Theme.RIPPLE_MASK_CIRCLE_20DP));
            copyBtn.setVisibility(TextUtils.isEmpty(step.rawText) ? GONE : VISIBLE);
            copyBtn.setOnClickListener(v -> copyVersionText(step.rawText));

            boolean rich = hasRichBubbleContent(step.messageObject);
            bubbleHost.removeAllViews();
            if (rich && step.messageObject != null) {
                ChatMessageCell cell = new ChatMessageCell(getContext(), currentAccount);
                cell.setDelegate(createEmbeddedCellDelegate(step));
                cell.isChat = false;
                cell.isMegagroup = false;
                cell.isForum = false;
                cell.setMessageObject(step.messageObject, null, false, false, false);
                bubbleHost.addView(cell, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                bubbleHost.setVisibility(VISIBLE);
            } else {
                bubbleHost.setVisibility(GONE);
            }

            // Show marked word-level diff on intermediate edits; show clean verbatim text on Original.
            if (!isOriginal && step.diffFromPrev != null && step.diffFromPrev.hasChanges()) {
                bodyText.setVisibility(VISIBLE);
                bodyText.setTextColor(black);
                bodyText.setText(VeyraChatHistoryHelper.buildMarkedDiffSpan(
                        step.diffFromPrev, dark, bodyText.getPaint().getFontMetricsInt()));
            } else if (!rich) {
                bodyText.setVisibility(VISIBLE);
                bodyText.setTextColor(black);
                if (!TextUtils.isEmpty(step.rawText)) {
                    bodyText.setText(Emoji.replaceEmoji(step.rawText, bodyText.getPaint().getFontMetricsInt(), false));
                } else {
                    bodyText.setTextColor(gray);
                    bodyText.setText("(empty message)");
                }
            } else {
                bodyText.setVisibility(GONE);
            }
            bodyText.setOnLongClickListener(v -> {
                showStepMenu(v, step, null);
                return true;
            });

            if (step.mediaChanged) {
                String fromM = !TextUtils.isEmpty(step.prevMediaLabel) ? step.prevMediaLabel : "Text only";
                String toM = !TextUtils.isEmpty(step.mediaLabel) ? step.mediaLabel : "Text only";
                mediaChangeBadge.setText("Media: " + fromM + " \u2192 " + toM);
                mediaChangeBadge.setTextColor(dark ? 0xFFFFB74D : 0xFFE65100);
                GradientDrawable mb = new GradientDrawable();
                mb.setCornerRadius(AndroidUtilities.dp(8));
                mb.setColor(Theme.multAlpha(VeyraChatHistoryHelper.COLOR_EDITED, dark ? 0.22f : 0.14f));
                mediaChangeBadge.setBackground(mb);
                mediaChangeBadge.setVisibility(VISIBLE);
            } else {
                mediaChangeBadge.setVisibility(GONE);
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float railX = AndroidUtilities.dp(19);
            float dotY = AndroidUtilities.dp(24);
            float dotR = AndroidUtilities.dpf2(4.5f);
            float gap = AndroidUtilities.dp(4);
            if (drawTopLine) {
                canvas.drawLine(railX, 0, railX, dotY - dotR - gap, linePaint);
            }
            if (drawBottomLine) {
                canvas.drawLine(railX, dotY + dotR + gap, railX, getHeight(), linePaint);
            }
            canvas.drawCircle(railX, dotY, dotR, dotPaint);
        }
    }

    /** Rounded card rendering reaction add/remove history cleanly below edits. */
    private static final class ReactionsCardView extends FrameLayout {
        private final LinearLayout list;

        ReactionsCardView(Context context) {
            super(context);
            list = new LinearLayout(context);
            list.setOrientation(LinearLayout.VERTICAL);
            list.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(10));
            addView(list, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.TOP, 12, 2, 12, 8));
        }

        void bind(ArrayList<ReactionItem> items) {
            int surface = Theme.getColor(Theme.key_windowBackgroundWhite);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);

            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(14));
            bg.setColor(surface);
            bg.setStroke(AndroidUtilities.dp(0.75f), Theme.multAlpha(gray, 0.16f));
            list.setBackground(bg);

            list.removeAllViews();
            Context ctx = getContext();
            for (int i = 0; i < items.size(); i++) {
                ReactionItem r = items.get(i);
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));

                View dot = new View(ctx);
                GradientDrawable dotBg = new GradientDrawable();
                dotBg.setShape(GradientDrawable.OVAL);
                dotBg.setColor(r.added ? VeyraChatHistoryHelper.COLOR_AFTER : VeyraChatHistoryHelper.COLOR_DELETED);
                dot.setBackground(dotBg);
                row.addView(dot, LayoutHelper.createLinear(7, 7, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

                TextView tv = new TextView(ctx);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
                tv.setTextColor(black);
                tv.setText(formatReactionLine(r, tv.getPaint().getFontMetricsInt()));
                row.addView(tv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                list.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                if (i + 1 < items.size()) {
                    View div = new View(ctx);
                    div.setBackgroundColor(Theme.multAlpha(gray, 0.14f));
                    list.addView(div, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 17, 0, 0, 0));
                }
            }
        }
    }
}
