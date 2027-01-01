package org.telegram.ui;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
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
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatActionCell;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Cells.TextSelectionHelper;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StickersAlert;
import org.veyra.client.VeyraEditHistoryManager;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class VeyraMessageHistoryActivity extends BaseFragment {

    public static final int MODE_MESSAGES = 0;
    public static final int MODE_REACTIONS = 1;
    public static final int MODE_ALL = 2;

    private final long dialogId;
    private MessageObject currentMessageObject;
    private final int mode;

    private RecyclerListView messagesListView;
    private TextSelectionHelper.ChatListTextSelectionHelper textSelectionHelper;
    // The message whose menu or text selection is open; drawn highlighted like a selected message in a chat.
    private ChatMessageCell menuCell;
    private ItemOptions menuOptions;

    public static class VersionEntry {
        public final int versionIndex;
        public final int totalVersions;
        public final int date;
        public final int prevDate;
        public final MessageObject messageObject;
        public final String rawText;
        public final boolean isOut;

        public VersionEntry(int versionIndex, int totalVersions, int date, int prevDate, MessageObject messageObject, String rawText) {
            this.versionIndex = versionIndex;
            this.totalVersions = totalVersions;
            this.date = date;
            this.prevDate = prevDate;
            this.messageObject = messageObject;
            this.rawText = rawText;
            this.isOut = messageObject != null ? messageObject.isOut() : false;
        }
    }

    private final ArrayList<VersionEntry> versionEntries = new ArrayList<>();

    // A reaction added or taken back, with the reactor's name resolved off the UI thread (null when unknown).
    private static class RemovedReaction {
        final String who;
        final String key;
        final int count;
        final int date;
        final boolean added;

        RemovedReaction(String who, String key, int count, int date, boolean added) {
            this.who = who;
            this.key = key;
            this.count = count;
            this.date = date;
            this.added = added;
        }
    }

    private final ArrayList<RemovedReaction> removedReactions = new ArrayList<>();
    private boolean hasEditHistory;

    public VeyraMessageHistoryActivity(long dialogId, MessageObject messageObject) {
        this(dialogId, messageObject, MODE_ALL);
    }

    public VeyraMessageHistoryActivity(long dialogId, MessageObject messageObject, int mode) {
        super();
        this.dialogId = dialogId;
        this.mode = mode;
        this.currentMessageObject = deepCopyMessageObject(messageObject);
    }

    private MessageObject deepCopyMessageObject(MessageObject src) {
        if (src == null) return null;
        if (src.messageOwner != null) {
            try {
                int size = src.messageOwner.getObjectSize();
                NativeByteBuffer buf = new NativeByteBuffer(size);
                src.messageOwner.serializeToStream(buf);
                buf.position(0);
                int constructor = buf.readInt32(false);
                TLRPC.Message copy = TLRPC.Message.TLdeserialize(buf, constructor, false);
                buf.reuse();
                if (copy != null) return new MessageObject(currentAccount, copy, true, false);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        TLRPC.TL_message fallback = new TLRPC.TL_message();
        if (src.messageOwner != null) {
            fallback.id = src.messageOwner.id;
            fallback.dialog_id = src.messageOwner.dialog_id;
            fallback.date = src.messageOwner.date;
            fallback.edit_date = src.messageOwner.edit_date;
            fallback.message = src.messageOwner.message;
            fallback.flags = src.messageOwner.flags;
            fallback.from_id = src.messageOwner.from_id;
            fallback.peer_id = src.messageOwner.peer_id;
            fallback.entities = src.messageOwner.entities;
            fallback.reply_markup = src.messageOwner.reply_markup;
        }
        return new MessageObject(currentAccount, fallback, true, false);
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        loadData();
        return true;
    }

    // SQLite reads run on globalQueue; results are swapped in on the UI thread.
    private void loadData() {
        if (currentMessageObject == null) return;
        final ArrayList<VersionEntry> versionEntries = new ArrayList<>();
        final ArrayList<RemovedReaction> reactions = new ArrayList<>();
        Utilities.globalQueue.postRunnable(() -> {
            try {
                loadDataInternal(versionEntries);
                if (mode != MODE_MESSAGES) {
                    loadReactions(reactions);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (isFinished || finishing) {
                    return;
                }
                this.versionEntries.clear();
                this.versionEntries.addAll(versionEntries);
                this.removedReactions.clear();
                this.removedReactions.addAll(reactions);
                hasEditHistory = versionEntries.size() > 1;
                if (actionBar != null && !hasEditHistory && !reactions.isEmpty()) {
                    actionBar.setTitle("Reaction History");
                }
                if (messagesListView != null && messagesListView.getAdapter() != null) {
                    messagesListView.getAdapter().notifyDataSetChanged();
                }
            });
        });
    }

    private void loadDataInternal(ArrayList<VersionEntry> versionEntries) {
        int messageId = currentMessageObject.getId();

        // 1. Load Edit History
        List<VeyraEditHistoryManager.EditEntry> history = VeyraEditHistoryManager.getHistory(currentAccount, dialogId, messageId);
        int totalVersions = (history != null ? history.size() : 0) + 1;

        int prevDate = 0;
        if (history != null && !history.isEmpty()) {
            for (int i = 0; i < history.size(); i++) {
                VeyraEditHistoryManager.EditEntry entry = history.get(i);
                MessageObject msgObj = deepCopyMessageObject(entry.toMessageObject(currentAccount));
                giveDisplayId(msgObj, i);
                versionEntries.add(new VersionEntry(i, totalVersions, entry.date, prevDate, msgObj, entry.text));
                prevDate = entry.date;
            }

            // Current Version
            int curDate = (currentMessageObject.messageOwner != null && currentMessageObject.messageOwner.edit_date > 0)
                    ? currentMessageObject.messageOwner.edit_date
                    : (currentMessageObject.messageOwner != null ? currentMessageObject.messageOwner.date : 0);
            String curText = currentMessageObject.messageOwner != null ? currentMessageObject.messageOwner.message : "";
            versionEntries.add(new VersionEntry(history.size(), totalVersions, curDate, prevDate, currentMessageObject, curText));
        } else {
            // No prior edits recorded — show current message as initial
            int date = currentMessageObject.messageOwner != null ? currentMessageObject.messageOwner.date : 0;
            String text = currentMessageObject.messageOwner != null ? currentMessageObject.messageOwner.message : "";
            versionEntries.add(new VersionEntry(0, 1, date, 0, currentMessageObject, text));
        }

        // Downloaded media shows as downloaded, as in the chat (the copies don't check it themselves).
        for (int i = 0; i < versionEntries.size(); i++) {
            MessageObject msg = versionEntries.get(i).messageObject;
            if (msg != null) {
                try {
                    msg.checkMediaExistance();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }

        // Highlight what each version changed compared with the one before it. The text is rendered by
        // ChatMessageCell exactly as in the chat, so the highlight is a span on the message's own text.
        for (int i = 1; i < versionEntries.size(); i++) {
            VersionEntry prev = versionEntries.get(i - 1);
            VersionEntry cur = versionEntries.get(i);
            applyChangeHighlight(cur.messageObject, prev.rawText, cur.rawText);
        }
    }

    // Every version has the message's id, but ChatMessageCell, the text selection and the media player tell
    // messages apart by id. Old versions get an id no real message uses; realId keeps the real one, which is
    // what file-reference refreshes ask the server for.
    private static void giveDisplayId(MessageObject msg, int versionIndex) {
        if (msg == null || msg.messageOwner == null) {
            return;
        }
        msg.messageOwner.realId = msg.messageOwner.id;
        msg.messageOwner.id = Integer.MAX_VALUE - 1 - versionIndex;
    }

    private void loadReactions(ArrayList<RemovedReaction> out) {
        List<VeyraEditHistoryManager.ReactionEntry> list = VeyraEditHistoryManager.getReactionHistory(currentAccount, dialogId, currentMessageObject.getId());
        for (int i = 0; i < list.size(); i++) {
            VeyraEditHistoryManager.ReactionEntry e = list.get(i);
            if (TextUtils.isEmpty(e.reaction)) {
                continue;
            }
            // The reactor's name and user id (also when the name is no longer known: the id still says who).
            String who = null;
            if (e.userId > 0) {
                TLGen_User u = org.veyra.client.VeyraScope.findUser(currentAccount, e.userId);
                if (u != null && UserObject.isUserSelf(u)) {
                    who = "You";
                } else {
                    who = (u != null ? UserObject.getUserName(u) + " " : "User ") + "(ID " + e.userId + ")";
                }
            } else if (e.userId < 0) {
                TLGen_Chat c = org.veyra.client.VeyraScope.findChat(currentAccount, -e.userId);
                who = (c != null ? c.title + " " : "Chat ") + "(ID " + (-e.userId) + ")";
            }
            out.add(new RemovedReaction(who, e.reaction, Math.max(1, e.count), e.date, !"remove".equals(e.action)));
        }
    }

    private static CharSequence reactionText(RemovedReaction r) {
        android.graphics.Paint.FontMetricsInt fm = Theme.chat_actionTextPaint != null ? Theme.chat_actionTextPaint.getFontMetricsInt() : null;
        long documentId = VeyraEditHistoryManager.customEmojiId(r.key);
        // Custom emoji: a plain placeholder that gets the animated emoji span after replaceEmoji.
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
            sb.append(emoji).append(r.added ? " was added" : " was removed");
        }
        if (r.date > 0) {
            sb.append(" \u2022 ").append(LocaleController.formatDateTime(r.date, false));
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

        TLGen_Chat chat = dialogId < 0 ? getMessagesController().getChat(-dialogId) : null;
        TLGen_User user = dialogId > 0 ? getMessagesController().getUser(dialogId) : null;
        String subtitle = "";
        if (user != null) {
            subtitle = UserObject.getUserName(user);
        } else if (chat != null) {
            String sender = getSenderName(chat);
            subtitle = sender != null ? sender + " \u2022 " + chat.title : chat.title;
        }
        if (!TextUtils.isEmpty(subtitle)) {
            actionBar.setSubtitle(subtitle);
        }

        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        hasOwnBackground = true;
        SizeNotifierFrameLayout contentView = new SizeNotifierFrameLayout(context) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                // A tap outside the selected text ends the selection, as in a chat.
                if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()
                        && textSelectionHelper.getOverlayView(getContext()).checkOnTap(ev)) {
                    ev.setAction(MotionEvent.ACTION_CANCEL);
                }
                return super.dispatchTouchEvent(ev);
            }

            @Override
            protected Drawable getNewDrawable() {
                return Theme.getCachedWallpaperNonBlocking();
            }

            @Override
            protected boolean isActionBarVisible() {
                return false;
            }

            @Override
            protected boolean isStatusBarVisible() {
                return false;
            }

            @Override
            protected boolean useRootView() {
                return false;
            }
        };
        contentView.setOccupyStatusBar(false);
        contentView.setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion());

        fragmentView = contentView;

        messagesListView = new RecyclerListView(context);
        messagesListView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        messagesListView.setAdapter(new VersionsAdapter());
        messagesListView.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(20));
        messagesListView.setClipToPadding(false);
        messagesListView.setSelectorDrawableColor(0);
        messagesListView.setOnItemLongClickListener((view, position) -> {
            if (view instanceof ChatMessageCell) {
                showMessageOptions((ChatMessageCell) view);
                return true;
            }
            return false;
        });
        messagesListView.addOnScrollListener(new RecyclerView.OnScrollListener() {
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

        contentView.addView(messagesListView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        // Text selection, as in a chat: handles, Copy / Select All, on the message picked with "Select Text".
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
                BulletinFactory.of(VeyraMessageHistoryActivity.this).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            }
        });
        View overlay = textSelectionHelper.getOverlayView(context);
        if (overlay != null) {
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
            contentView.addView(overlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        }
        textSelectionHelper.setParentView(messagesListView);
        return fragmentView;
    }

    // Who sent the message in a group: a person, "You", or the chat/channel it was posted as.
    private String getSenderName(TLGen_Chat chat) {
        if (currentMessageObject == null) {
            return null;
        }
        long from = currentMessageObject.getFromChatId();
        if (from > 0) {
            TLGen_User u = getMessagesController().getUser(from);
            if (u != null) {
                return UserObject.isUserSelf(u) ? "You" : UserObject.getUserName(u);
            }
        } else if (from < 0 && from != -chat.id) {
            TLGen_Chat c = getMessagesController().getChat(-from);
            if (c != null) {
                return c.title;
            }
        }
        return null;
    }

    private static String formatTimeDelta(int prevDate, int curDate) {
        if (prevDate <= 0 || curDate <= 0 || curDate <= prevDate) return "";
        int diff = curDate - prevDate;
        if (diff < 60) return "edited after " + diff + "s";
        if (diff < 3600) return "edited after " + (diff / 60) + "m";
        if (diff < 86400) return "edited after " + (diff / 3600) + "h";
        return "edited after " + (diff / 86400) + "d";
    }

    // Splits text into words (letters/digits runs) and single other characters.
    private static ArrayList<int[]> tokenize(String text) {
        ArrayList<int[]> tokens = new ArrayList<>();
        int i = 0;
        int n = text.length();
        while (i < n) {
            int start = i;
            if (Character.isLetterOrDigit(text.charAt(i))) {
                while (i < n && Character.isLetterOrDigit(text.charAt(i))) {
                    i++;
                }
            } else {
                i++;
            }
            tokens.add(new int[]{start, i});
        }
        return tokens;
    }

    // Character ranges of cur that are not in prev (word-level LCS diff). Falls back to a single
    // common-prefix/suffix range for very long texts.
    private static ArrayList<int[]> findChangedRanges(String prev, String cur) {
        ArrayList<int[]> ranges = new ArrayList<>();
        if (TextUtils.isEmpty(cur) || cur.equals(prev)) {
            return ranges;
        }
        if (TextUtils.isEmpty(prev)) {
            ranges.add(new int[]{0, cur.length()});
            return ranges;
        }
        ArrayList<int[]> a = tokenize(prev);
        ArrayList<int[]> b = tokenize(cur);
        int n = a.size();
        int m = b.size();
        if ((long) n * m > 4_000_000L) {
            int start = 0;
            int minLen = Math.min(prev.length(), cur.length());
            while (start < minLen && prev.charAt(start) == cur.charAt(start)) start++;
            int endPrev = prev.length();
            int endCur = cur.length();
            while (endCur > start && endPrev > start && prev.charAt(endPrev - 1) == cur.charAt(endCur - 1)) {
                endPrev--;
                endCur--;
            }
            if (start < endCur) ranges.add(new int[]{start, endCur});
            return ranges;
        }
        String[] at = new String[n];
        String[] bt = new String[m];
        for (int i = 0; i < n; i++) at[i] = prev.substring(a.get(i)[0], a.get(i)[1]);
        for (int j = 0; j < m; j++) bt[j] = cur.substring(b.get(j)[0], b.get(j)[1]);
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i][j] = at[i].equals(bt[j]) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        boolean[] changed = new boolean[m];
        int i = 0, j = 0;
        while (j < m) {
            if (i < n && at[i].equals(bt[j])) {
                i++;
                j++;
            } else if (i < n && lcs[i + 1][j] >= lcs[i][j + 1]) {
                i++;
            } else {
                changed[j] = true;
                j++;
            }
        }
        // Join changed words separated only by whitespace into one block; never highlight bare whitespace.
        for (int k = 0; k < m; k++) {
            if (!changed[k] || !bt[k].trim().isEmpty()) continue;
            changed[k] = false;
        }
        for (int k = 0; k < m; k++) {
            if (changed[k] || !bt[k].trim().isEmpty()) continue;
            int l = k - 1;
            int r = k + 1;
            while (r < m && !changed[r] && bt[r].trim().isEmpty()) r++;
            if (l >= 0 && changed[l] && r < m && changed[r]) {
                for (int x = k; x < r; x++) changed[x] = true;
                k = r - 1;
            }
        }
        int k = 0;
        while (k < m) {
            if (!changed[k]) {
                k++;
                continue;
            }
            int startToken = k;
            while (k < m && changed[k]) k++;
            ranges.add(new int[]{b.get(startToken)[0], b.get(k - 1)[1]});
        }
        return ranges;
    }

    private void applyChangeHighlight(MessageObject messageObject, String prevText, String curText) {
        if (messageObject == null || messageObject.messageOwner == null || curText == null) {
            return;
        }
        ArrayList<int[]> ranges = findChangedRanges(prevText != null ? prevText : "", curText);
        if (ranges.isEmpty()) {
            return;
        }
        int color = Theme.getColor(messageObject.isOutOwner() ? Theme.key_chat_outTextSelectionHighlight : Theme.key_chat_inTextSelectionHighlight);
        try {
            if (messageObject.type == MessageObject.TYPE_TEXT && curText.equals(messageObject.messageOwner.message)) {
                // Same path as a translated message: entities, emoji and layout are rebuilt by MessageObject.
                SpannableStringBuilder text = new SpannableStringBuilder(curText);
                addHighlightSpans(text, ranges, color);
                messageObject.applyNewText(text);
            } else if (messageObject.caption != null && curText.equals(messageObject.caption.toString())) {
                SpannableStringBuilder caption = new SpannableStringBuilder(messageObject.caption);
                addHighlightSpans(caption, ranges, color);
                messageObject.caption = caption;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void addHighlightSpans(SpannableStringBuilder text, ArrayList<int[]> ranges, int color) {
        for (int[] r : ranges) {
            int start = Math.max(0, Math.min(r[0], text.length()));
            int end = Math.max(start, Math.min(r[1], text.length()));
            if (start < end) {
                text.setSpan(new BackgroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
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

    // The message's text as shown (caption for media), or null.
    private static CharSequence shownText(ChatMessageCell cell) {
        MessageObject msg = cell.getMessageObject();
        if (msg == null) {
            return null;
        }
        if (cell.hasCaptionLayout() && cell.getCaptionLayout() != null) {
            return cell.getCaptionLayout().text;
        }
        if (msg.textLayoutBlocks != null && !msg.textLayoutBlocks.isEmpty()) {
            return msg.messageText;
        }
        return null;
    }

    // The downloaded file of a message's media, or null when there is none (yet).
    private File mediaFile(MessageObject msg) {
        if (msg == null || msg.messageOwner == null || msg.messageOwner.media == null) {
            return null;
        }
        if (!TextUtils.isEmpty(msg.messageOwner.attachPath)) {
            File f = new File(msg.messageOwner.attachPath);
            if (f.exists()) {
                return f;
            }
        }
        File f = FileLoader.getInstance(currentAccount).getPathToMessage(msg.messageOwner);
        return f != null && f.exists() ? f : null;
    }

    private static boolean isVisualMedia(MessageObject msg) {
        return msg.type == MessageObject.TYPE_PHOTO || msg.isVideo() || msg.isGif() || msg.isRoundVideo();
    }

    private void showMessageOptions(ChatMessageCell cell) {
        MessageObject msg = cell != null ? cell.getMessageObject() : null;
        if (getParentActivity() == null || msg == null || menuOptions != null) {
            return;
        }
        if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()) {
            textSelectionHelper.clear();
        }
        clearMenuCell();
        VersionEntry entry = findEntry(msg);
        final String plainText = entry != null && !TextUtils.isEmpty(entry.rawText) ? entry.rawText
                : (msg.messageOwner != null ? msg.messageOwner.message : null);
        final CharSequence shown = shownText(cell);
        final File file = mediaFile(msg);

        ItemOptions options = ItemOptions.makeOptions(this, cell);
        if (!TextUtils.isEmpty(plainText)) {
            options.add(R.drawable.msg_copy, LocaleController.getString(R.string.Copy), () -> {
                AndroidUtilities.addToClipboard(plainText);
                BulletinFactory.of(this).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            });
        }
        if (!TextUtils.isEmpty(shown) && textSelectionHelper != null) {
            options.add(R.drawable.msg_select, "Select Text", () -> AndroidUtilities.runOnUIThread(() -> selectText(cell)));
        }
        if (file != null) {
            boolean visual = isVisualMedia(msg);
            options.add(visual ? R.drawable.msg_gallery : R.drawable.msg_download,
                    LocaleController.getString(visual ? R.string.SaveToGallery : msg.isMusic() ? R.string.SaveToMusic : R.string.SaveToDownloads),
                    () -> saveMedia(msg, file));
            options.add(R.drawable.msg_shareout, LocaleController.getString(R.string.ShareFile), () -> shareFile(msg, file));
        }
        if (!TextUtils.isEmpty(plainText)) {
            options.add(R.drawable.msg_share, file != null ? "Share Text" : LocaleController.getString(R.string.ShareFile), () -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_SEND);
                    intent.setType("text/plain");
                    intent.putExtra(Intent.EXTRA_TEXT, plainText);
                    getParentActivity().startActivity(Intent.createChooser(intent, "Share"));
                } catch (Exception e) {
                    FileLog.e(e);
                }
            });
        }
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

    // Selects the whole text; the handles then narrow it down to a part.
    private void selectText(ChatMessageCell cell) {
        CharSequence text = shownText(cell);
        if (textSelectionHelper == null || TextUtils.isEmpty(text) || cell.getMessageObject() == null || !cell.isAttachedToWindow()) {
            return;
        }
        if (menuCell != cell) {
            clearMenuCell();
            menuCell = cell;
        }
        cell.setDrawSelectionBackground(true);
        textSelectionHelper.select(cell, 0, text.length());
    }

    private void saveMedia(MessageObject msg, File file) {
        if (getParentActivity() == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 23 && (Build.VERSION.SDK_INT <= 28 || BuildVars.NO_SCOPED_STORAGE)
                && getParentActivity().checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            getParentActivity().requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 4);
            return;
        }
        int type;
        BulletinFactory.FileType fileType;
        if (msg.type == MessageObject.TYPE_PHOTO) {
            type = 0;
            fileType = BulletinFactory.FileType.PHOTO;
        } else if (isVisualMedia(msg)) {
            type = 1;
            fileType = BulletinFactory.FileType.VIDEO;
        } else if (msg.isMusic()) {
            type = 3;
            fileType = BulletinFactory.FileType.AUDIO;
        } else {
            type = 2;
            fileType = BulletinFactory.FileType.UNKNOWN;
        }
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

    // Opens a version's media the way the chat does: photos and videos in the viewer, files in their app.
    private void openMedia(ChatMessageCell cell) {
        MessageObject msg = cell.getMessageObject();
        if (msg == null || getParentActivity() == null) {
            return;
        }
        if (msg.getInputStickerSet() != null) {
            showDialog(new StickersAlert(getParentActivity(), this, msg.getInputStickerSet(), null, null, false));
        } else if (msg.type == MessageObject.TYPE_PHOTO || msg.isVideo() || msg.isGif() || msg.type == MessageObject.TYPE_TEXT && !msg.isWebpageDocument()) {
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
            if (messagesListView == null || messageObject == null) {
                return null;
            }
            for (int a = 0; a < messagesListView.getChildCount(); a++) {
                View view = messagesListView.getChildAt(a);
                if (!(view instanceof ChatMessageCell)) {
                    continue;
                }
                ChatMessageCell cell = (ChatMessageCell) view;
                MessageObject message = cell.getMessageObject();
                if (message == null || message.getId() != messageObject.getId()) {
                    continue;
                }
                ImageReceiver imageReceiver = cell.getPhotoImage();
                int[] coords = new int[2];
                view.getLocationInWindow(coords);
                PhotoViewer.PlaceProviderObject object = new PhotoViewer.PlaceProviderObject();
                object.viewX = coords[0];
                object.viewY = coords[1];
                object.parentView = messagesListView;
                object.imageReceiver = imageReceiver;
                object.thumb = imageReceiver.getBitmapSafe();
                object.radius = imageReceiver.getRoundRadius(true);
                return object;
            }
            return null;
        }
    };

    // --- Versions adapter: each version is a service date pill plus the message drawn by Telegram's own
    // ChatMessageCell, so fonts, entities, emoji, media, buttons and bubbles look exactly as in the chat.
    private static final int VIEW_TYPE_DATE = 0;
    private static final int VIEW_TYPE_MESSAGE = 1;

    private class VersionsAdapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            return versionEntries.size() * 2 + (removedReactions.isEmpty() ? 0 : 1 + removedReactions.size());
        }

        @Override
        public int getItemViewType(int position) {
            if (position >= versionEntries.size() * 2) {
                return VIEW_TYPE_DATE;
            }
            return position % 2 == 0 ? VIEW_TYPE_DATE : VIEW_TYPE_MESSAGE;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == VIEW_TYPE_MESSAGE;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            View view;
            if (viewType == VIEW_TYPE_DATE) {
                ChatActionCell actionCell = new ChatActionCell(context);
                actionCell.setDelegate(new ChatActionCell.ChatActionCellDelegate() {});
                view = actionCell;
            } else {
                ChatMessageCell messageCell = new ChatMessageCell(context, currentAccount);
                messageCell.setDelegate(new ChatMessageCell.ChatMessageCellDelegate() {
                    // Without this the cell ignores every press: no download button, no opening media.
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
                        showMessageOptions(cell);
                    }

                    @Override
                    public void didPressOther(ChatMessageCell cell, float otherX, float otherY) {
                        showMessageOptions(cell);
                    }

                    @Override
                    public void didPressSideButton(ChatMessageCell cell) {
                        showMessageOptions(cell);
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
                        if (!(url instanceof URLSpan) || getParentActivity() == null) {
                            return;
                        }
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
                });
                view = messageCell;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            int reactionPos = position - versionEntries.size() * 2;
            if (reactionPos >= 0) {
                ChatActionCell actionCell = (ChatActionCell) holder.itemView;
                if (reactionPos == 0) {
                    actionCell.setCustomText("Reactions");
                } else {
                    actionCell.setCustomText(reactionText(removedReactions.get(reactionPos - 1)));
                }
                return;
            }
            VersionEntry entry = versionEntries.get(position / 2);
            if (holder.getItemViewType() == VIEW_TYPE_DATE) {
                ((ChatActionCell) holder.itemView).setCustomText(getVersionTitle(entry));
                return;
            }
            ChatMessageCell cell = (ChatMessageCell) holder.itemView;
            // Every version comes from the same sender, so groups use the private-chat layout: no avatar
            // and no name on each bubble. The sender is shown once in the action bar instead.
            cell.isChat = false;
            cell.isMegagroup = false;
            cell.isForum = false;
            if (entry.messageObject != null) {
                cell.setMessageObject(entry.messageObject, null, false, false, false);
            }
        }
    }

    private VersionEntry findEntry(MessageObject messageObject) {
        for (int i = 0; i < versionEntries.size(); i++) {
            if (versionEntries.get(i).messageObject == messageObject) {
                return versionEntries.get(i);
            }
        }
        return null;
    }

    private static String getVersionTitle(VersionEntry entry) {
        String time = entry.date > 0 ? LocaleController.formatDateTime(entry.date, false) : "";
        String label;
        if (entry.totalVersions == 1) {
            label = "Message";
        } else if (entry.versionIndex == 0) {
            label = LocaleController.getString(R.string.OriginalMessage);
        } else if (entry.versionIndex == entry.totalVersions - 1) {
            label = "Current Version";
        } else {
            String delta = formatTimeDelta(entry.prevDate, entry.date);
            label = "Edit #" + entry.versionIndex + (!TextUtils.isEmpty(delta) ? " (" + delta + ")" : "");
        }
        return TextUtils.isEmpty(time) ? label : label + " • " + time;
    }
}
