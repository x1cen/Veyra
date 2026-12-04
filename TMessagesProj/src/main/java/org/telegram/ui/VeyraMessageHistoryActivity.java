package org.telegram.ui;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
import android.text.style.CharacterStyle;
import android.text.style.URLSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatActionCell;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.veyra.client.VeyraEditHistoryManager;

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

    // A removed reaction, with the reactor's name resolved off the UI thread (null when unknown).
    private static class RemovedReaction {
        final String who;
        final String key;
        final int count;
        final int date;

        RemovedReaction(String who, String key, int count, int date) {
            this.who = who;
            this.key = key;
            this.count = count;
            this.date = date;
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

        // Highlight what each version changed compared with the one before it. The text is rendered by
        // ChatMessageCell exactly as in the chat, so the highlight is a span on the message's own text.
        for (int i = 1; i < versionEntries.size(); i++) {
            VersionEntry prev = versionEntries.get(i - 1);
            VersionEntry cur = versionEntries.get(i);
            applyChangeHighlight(cur.messageObject, prev.rawText, cur.rawText);
        }
    }

    private void loadReactions(ArrayList<RemovedReaction> out) {
        List<VeyraEditHistoryManager.ReactionEntry> list = VeyraEditHistoryManager.getReactionHistory(currentAccount, dialogId, currentMessageObject.getId());
        for (int i = 0; i < list.size(); i++) {
            VeyraEditHistoryManager.ReactionEntry e = list.get(i);
            if (!"remove".equals(e.action) || TextUtils.isEmpty(e.reaction)) {
                continue;
            }
            String who = null;
            if (e.userId > 0) {
                TLRPC.User u = org.veyra.client.VeyraScope.findUser(currentAccount, e.userId);
                if (u != null) {
                    who = UserObject.isUserSelf(u) ? "You" : UserObject.getUserName(u);
                }
            } else if (e.userId < 0) {
                TLRPC.Chat c = org.veyra.client.VeyraScope.findChat(currentAccount, -e.userId);
                if (c != null) {
                    who = c.title;
                }
            }
            out.add(new RemovedReaction(who, e.reaction, Math.max(1, e.count), e.date));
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
            sb.append(r.who).append(" removed ");
            emojiStart = sb.length();
            sb.append(emoji);
        } else if (r.count > 1) {
            sb.append(String.valueOf(r.count)).append(" \u00D7 ");
            emojiStart = sb.length();
            sb.append(emoji).append(" removed");
        } else {
            emojiStart = 0;
            sb.append(emoji).append(" was removed");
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

        TLRPC.Chat chat = dialogId < 0 ? getMessagesController().getChat(-dialogId) : null;
        TLRPC.User user = dialogId > 0 ? getMessagesController().getUser(dialogId) : null;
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

        contentView.addView(messagesListView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        return fragmentView;
    }

    // Who sent the message in a group: a person, "You", or the chat/channel it was posted as.
    private String getSenderName(TLRPC.Chat chat) {
        if (currentMessageObject == null) {
            return null;
        }
        long from = currentMessageObject.getFromChatId();
        if (from > 0) {
            TLRPC.User u = getMessagesController().getUser(from);
            if (u != null) {
                return UserObject.isUserSelf(u) ? "You" : UserObject.getUserName(u);
            }
        } else if (from < 0 && from != -chat.id) {
            TLRPC.Chat c = getMessagesController().getChat(-from);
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

    private void showMessageOptions(MessageObject msg, String plainText) {
        if (getParentActivity() == null || msg == null) return;
        ItemOptions options = ItemOptions.makeOptions(this, messagesListView);
        options.add(R.drawable.msg_copy, LocaleController.getString("Copy", R.string.Copy), () -> {
            CharSequence text = !TextUtils.isEmpty(plainText) ? plainText : msg.messageText;
            if (TextUtils.isEmpty(text) && msg.messageOwner != null) {
                text = msg.messageOwner.message;
            }
            if (!TextUtils.isEmpty(text)) {
                AndroidUtilities.addToClipboard(text.toString());
                BulletinFactory.of(this).createCopyBulletin(LocaleController.getString("TextCopied", R.string.TextCopied)).show();
            }
        });
        options.add(R.drawable.msg_share, LocaleController.getString("ShareFile", R.string.ShareFile), () -> {
            try {
                android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_SEND);
                intent.setType("text/plain");
                intent.putExtra(android.content.Intent.EXTRA_TEXT, !TextUtils.isEmpty(plainText) ? plainText : msg.messageText);
                getParentActivity().startActivity(android.content.Intent.createChooser(intent, "Share"));
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
        options.show();
    }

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
            return false;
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
                    @Override
                    public void didLongPress(ChatMessageCell cell, float x, float y) {
                        MessageObject message = cell.getMessageObject();
                        VersionEntry entry = findEntry(message);
                        showMessageOptions(message, entry != null ? entry.rawText : null);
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
                    actionCell.setCustomText("Removed Reactions");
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
