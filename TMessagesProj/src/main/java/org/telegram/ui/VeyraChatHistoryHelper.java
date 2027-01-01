package org.telegram.ui;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.text.style.CharacterStyle;
import android.text.style.ForegroundColorSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.URLSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Cells.TextSelectionHelper;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StickersAlert;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraScope;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

// Veyra: shared Telegram chat-style history helpers used by Deleted & Edited Messages and Observation
// Messages tabs (ChatMessageCell bubbles with sender avatars, entities, inline buttons, media,
// Group-History-style event pills, text selection, and self-healing Open in Chat).
public final class VeyraChatHistoryHelper {

    public static final int COLOR_DELETED = 0xFFE53935;
    public static final int COLOR_EDITED = 0xFFFF9800;
    public static final int COLOR_BEFORE = 0xFF8E99A8;
    public static final int COLOR_AFTER = 0xFF4CAF50;
    public static final int COLOR_INFO = 0xFF4EA4F6;

    public interface MessageMenuHandler {
        void onShowMenu(ChatMessageCell cell);
    }

    private VeyraChatHistoryHelper() {
    }

    /**
     * Builds a full-fidelity MessageObject from serialized TL bytes (or a text fallback) ready for
     * ChatMessageCell rendering, preserving formatting entities, inline keyboard buttons (reply_markup),
     * media, replies and sender profile avatar.
     */
    public static MessageObject buildMessageObject(int account, long dialogId, int realMid, int displayId,
                                                   byte[] blob, String fallbackText, int fallbackDate,
                                                   boolean fallbackOut, long fallbackSenderId,
                                                   boolean markDeleted, boolean forceAvatar) {
        return buildMessageObject(account, dialogId, realMid, displayId, blob, fallbackText, fallbackDate,
                fallbackOut, fallbackSenderId, markDeleted, false, forceAvatar);
    }

    /**
     * Builds a full-fidelity MessageObject with explicit {@code markDeleted} and {@code markEdited} flags
     * so Telegram's built-in bottom-right corner status ("deleted", "edited", "deleted, edited") renders reliably.
     */
    public static MessageObject buildMessageObject(int account, long dialogId, int realMid, int displayId,
                                                   byte[] blob, String fallbackText, int fallbackDate,
                                                   boolean fallbackOut, long fallbackSenderId,
                                                   boolean markDeleted, boolean markEdited, boolean forceAvatar) {
        TLRPC.Message msg = null;
        if (blob != null && blob.length > 0) {
            NativeByteBuffer buf = null;
            try {
                buf = new NativeByteBuffer(blob.length);
                buf.writeBytes(blob);
                buf.position(0);
                int constructor = buf.readInt32(false);
                msg = TLRPC.Message.TLdeserialize(buf, constructor, false);
                if (msg != null) {
                    try {
                        msg.readAttachPath(buf, UserConfig.getInstance(account).clientUserId);
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (buf != null) buf.reuse();
            }
        }
        if (msg == null || msg instanceof TLRPC.TL_messageEmpty) {
            TLRPC.TL_message synthetic = new TLRPC.TL_message();
            synthetic.id = realMid;
            synthetic.date = fallbackDate;
            synthetic.out = fallbackOut;
            synthetic.message = fallbackText != null ? fallbackText : "";
            msg = synthetic;
        }

        msg.dialog_id = dialogId;
        if (msg.peer_id == null) {
            msg.peer_id = peerForDialog(account, dialogId);
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (msg.from_id == null) {
            long senderId = fallbackSenderId;
            if (senderId == 0) {
                if (msg.out) {
                    senderId = selfId;
                } else if (DialogObject.isEncryptedDialog(dialogId)) {
                    TLRPC.EncryptedChat enc = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
                    senderId = enc != null ? enc.user_id : 0;
                } else {
                    senderId = dialogId;
                }
            }
            if (senderId != 0) {
                msg.from_id = peerForId(account, senderId);
            }
        }
        if (fallbackDate > 0 && msg.date == 0) {
            msg.date = fallbackDate;
        }
        // Assign a unique display id so multiple versions (Before/After) or identical mids across
        // different chats never collide in ChatMessageCell, TextSelectionHelper or MediaController.
        msg.realId = realMid > 0 ? realMid : msg.id;
        msg.id = displayId;
        msg.isDeleted = markDeleted;
        if (markEdited) {
            msg.flags |= TLRPC.MESSAGE_FLAG_EDITED;
            msg.edit_hide = false;
            if (msg.edit_date == 0) {
                msg.edit_date = fallbackDate > 0 ? fallbackDate : msg.date;
            }
        }

        MessageObject obj = new MessageObject(account, msg, true, true);
        obj.deleted = markDeleted;
        obj.forceAvatar = forceAvatar && !obj.isOutOwner();
        return obj;
    }

    public static TLGen_Peer peerForDialog(int account, long dialogId) {
        if (DialogObject.isEncryptedDialog(dialogId)) {
            TLRPC.EncryptedChat enc = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
            TLGen_Peer_peerUser u = new TLGen_Peer_peerUser();
            u.user_id = enc != null ? enc.user_id : 0;
            return u;
        }
        return peerForId(account, dialogId);
    }

    public static TLGen_Peer peerForId(int account, long id) {
        if (id >= 0) {
            TLGen_Peer_peerUser u = new TLGen_Peer_peerUser();
            u.user_id = id;
            return u;
        }
        TLGen_Chat chat = VeyraScope.findChat(account, -id);
        if (chat != null && ChatObject.isChannel(chat)) {
            TLGen_Peer_peerChannel ch = new TLGen_Peer_peerChannel();
            ch.channel_id = -id;
            return ch;
        }
        TLGen_Peer_peerChat c = new TLGen_Peer_peerChat();
        c.chat_id = -id;
        return c;
    }

    /** Batch-reads current serialized TL blobs from Telegram's messages_v2 for one dialog. */
    public static HashMap<Integer, byte[]> loadStorageBlobsForDialog(SQLiteDatabase db, long dialogId, List<Integer> mids) {
        HashMap<Integer, byte[]> out = new HashMap<>();
        if (db == null || dialogId == 0 || mids == null || mids.isEmpty()) return out;
        for (int start = 0; start < mids.size(); start += 400) {
            String ids = TextUtils.join(",", mids.subList(start, Math.min(mids.size(), start + 400)));
            SQLiteCursor c = null;
            try {
                String sql = dialogId < 0
                        ? String.format(Locale.US, "SELECT mid, uid, data FROM messages_v2 WHERE mid IN (%s) AND (uid = %d OR uid = %d)", ids, dialogId, -dialogId)
                        : String.format(Locale.US, "SELECT mid, uid, data FROM messages_v2 WHERE mid IN (%s) AND uid = %d", ids, dialogId);
                c = db.queryFinalized(sql);
                while (c.next()) {
                    int mid = c.intValue(0);
                    long rowUid = c.longValue(1);
                    NativeByteBuffer data = c.byteBufferValue(2);
                    if (data != null) {
                        try {
                            if (data.limit() > 0 && (rowUid == dialogId || !out.containsKey(mid))) {
                                byte[] bytes = new byte[data.limit()];
                                data.readBytes(bytes, false);
                                out.put(mid, bytes);
                            }
                        } finally {
                            data.reuse();
                        }
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (c != null) c.dispose();
            }
        }
        return out;
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c)
                || c == '\u200C'
                || c == '\u200D'
                || Character.getType(c) == Character.NON_SPACING_MARK;
    }

    private static ArrayList<int[]> tokenize(String text) {
        ArrayList<int[]> tokens = new ArrayList<>();
        int i = 0;
        int n = text.length();
        while (i < n) {
            int start = i;
            if (isWordChar(text.charAt(i))) {
                while (i < n && isWordChar(text.charAt(i))) i++;
            } else {
                i++;
            }
            tokens.add(new int[]{start, i});
        }
        return tokens;
    }

    public static final int DIFF_EQUAL = 0;
    public static final int DIFF_REMOVED = 1;
    public static final int DIFF_ADDED = 2;

    public static final class DiffSegment {
        public final int op;
        public final String text;

        public DiffSegment(int op, String text) {
            this.op = op;
            this.text = text;
        }
    }

    public static final class DiffResult {
        public final ArrayList<DiffSegment> segments = new ArrayList<>();
        public int addedWords;
        public int removedWords;

        public boolean hasChanges() {
            return addedWords > 0 || removedWords > 0 || hasNonEqualSegment();
        }

        private boolean hasNonEqualSegment() {
            for (int i = 0; i < segments.size(); i++) {
                if (segments.get(i).op != DIFF_EQUAL) return true;
            }
            return false;
        }
    }

    private static void appendDiffSegment(DiffResult res, int op, String text) {
        if (TextUtils.isEmpty(text)) return;
        if (!res.segments.isEmpty()) {
            DiffSegment last = res.segments.get(res.segments.size() - 1);
            if (last.op == op) {
                res.segments.set(res.segments.size() - 1, new DiffSegment(op, last.text + text));
                return;
            }
        }
        res.segments.add(new DiffSegment(op, text));
    }

    private static int countWords(String s) {
        if (TextUtils.isEmpty(s)) return 0;
        int count = 0;
        boolean inWord = false;
        for (int i = 0; i < s.length(); i++) {
            boolean w = isWordChar(s.charAt(i));
            if (w && !inWord) count++;
            inWord = w;
        }
        if (count == 0 && !s.trim().isEmpty()) return 1;
        return count;
    }

    /** Computes a word-level inline diff between {@code prev} and {@code cur}, preserving Persian ZWNJ words. */
    public static DiffResult computeWordDiff(String prev, String cur) {
        DiffResult res = new DiffResult();
        String aStr = prev != null ? prev : "";
        String bStr = cur != null ? cur : "";
        if (aStr.equals(bStr)) {
            if (!aStr.isEmpty()) appendDiffSegment(res, DIFF_EQUAL, aStr);
            return res;
        }
        if (aStr.isEmpty()) {
            appendDiffSegment(res, DIFF_ADDED, bStr);
            res.addedWords = countWords(bStr);
            return res;
        }
        if (bStr.isEmpty()) {
            appendDiffSegment(res, DIFF_REMOVED, aStr);
            res.removedWords = countWords(aStr);
            return res;
        }

        ArrayList<int[]> a = tokenize(aStr);
        ArrayList<int[]> b = tokenize(bStr);
        int n = a.size();
        int m = b.size();
        if ((long) n * m > 2_000_000L) {
            int start = 0;
            int minLen = Math.min(aStr.length(), bStr.length());
            while (start < minLen && aStr.charAt(start) == bStr.charAt(start)) start++;
            int endA = aStr.length();
            int endB = bStr.length();
            while (endA > start && endB > start && aStr.charAt(endA - 1) == bStr.charAt(endB - 1)) {
                endA--;
                endB--;
            }
            if (start > 0) appendDiffSegment(res, DIFF_EQUAL, aStr.substring(0, start));
            if (start < endA) {
                String rem = aStr.substring(start, endA);
                appendDiffSegment(res, DIFF_REMOVED, rem);
                res.removedWords += countWords(rem);
            }
            if (start < endB) {
                String add = bStr.substring(start, endB);
                appendDiffSegment(res, DIFF_ADDED, add);
                res.addedWords += countWords(add);
            }
            if (endB < bStr.length()) appendDiffSegment(res, DIFF_EQUAL, bStr.substring(endB));
            return res;
        }

        String[] at = new String[n];
        String[] bt = new String[m];
        for (int i = 0; i < n; i++) at[i] = aStr.substring(a.get(i)[0], a.get(i)[1]);
        for (int j = 0; j < m; j++) bt[j] = bStr.substring(b.get(j)[0], b.get(j)[1]);

        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i][j] = at[i].equals(bt[j]) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }

        int i = 0, j = 0;
        while (i < n || j < m) {
            if (i < n && j < m && at[i].equals(bt[j])) {
                appendDiffSegment(res, DIFF_EQUAL, bt[j]);
                i++;
                j++;
            } else if (i < n && (j == m || lcs[i + 1][j] >= lcs[i][j + 1])) {
                appendDiffSegment(res, DIFF_REMOVED, at[i]);
                if (!at[i].trim().isEmpty()) res.removedWords++;
                i++;
            } else {
                appendDiffSegment(res, DIFF_ADDED, bt[j]);
                if (!bt[j].trim().isEmpty()) res.addedWords++;
                j++;
            }
        }
        return res;
    }

    /** Formats a {@link DiffResult} as rich styled text: green highlight for added words, red strikethrough for removed words. */
    public static CharSequence buildMarkedDiffSpan(DiffResult diff, boolean isDark, Paint.FontMetricsInt fm) {
        if (diff == null || diff.segments.isEmpty()) return "";
        int remBg = isDark ? 0x48FF5252 : 0x2CE53935;
        int remFg = isDark ? 0xFFFF8A80 : 0xFFC62828;
        int addBg = isDark ? 0x424CAF50 : 0x2A2E7D32;
        int addFg = isDark ? 0xFF81C784 : 0xFF1B5E20;

        SpannableStringBuilder sb = new SpannableStringBuilder();
        int prevOp = DIFF_EQUAL;
        for (int i = 0; i < diff.segments.size(); i++) {
            DiffSegment seg = diff.segments.get(i);
            String txt = seg.text;
            if (TextUtils.isEmpty(txt)) continue;
            // Insert a tiny visual gap between immediately adjacent removed and added blocks.
            if ((prevOp == DIFF_REMOVED && seg.op == DIFF_ADDED) || (prevOp == DIFF_ADDED && seg.op == DIFF_REMOVED)) {
                if (sb.length() > 0 && !Character.isWhitespace(sb.charAt(sb.length() - 1)) && !Character.isWhitespace(txt.charAt(0))) {
                    sb.append(' ');
                }
            }
            int start = sb.length();
            sb.append(txt);
            int end = sb.length();
            if (seg.op == DIFF_REMOVED && !txt.trim().isEmpty()) {
                sb.setSpan(new BackgroundColorSpan(remBg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(remFg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (seg.op == DIFF_ADDED && !txt.trim().isEmpty()) {
                sb.setSpan(new BackgroundColorSpan(addBg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(addFg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            prevOp = seg.op;
        }
        return Emoji.replaceEmoji(sb, fm, false);
    }

    /**
     * Highlights edited words directly inside a real {@link MessageObject} bubble (both text messages
     * and media captions) while preserving Telegram formatting entities:
     * - Words added/changed relative to {@code prevText} get a warm amber highlight (high contrast on
     *   white incoming, green outgoing, and dark chat bubbles).
     * - Words removed/replaced relative to {@code nextText} get a soft red highlight + strikethrough.
     */
    public static void applyBubbleDiffHighlights(MessageObject obj, String prevText, String curText, String nextText) {
        if (obj == null || obj.messageOwner == null || TextUtils.isEmpty(curText)) {
            return;
        }
        ArrayList<int[]> addedRanges = new ArrayList<>();
        if (prevText != null && !prevText.equals(curText)) {
            DiffResult diffPrev = computeWordDiff(prevText, curText);
            int pos = 0;
            for (int i = 0; i < diffPrev.segments.size(); i++) {
                DiffSegment seg = diffPrev.segments.get(i);
                int len = seg.text.length();
                if (seg.op == DIFF_EQUAL) {
                    pos += len;
                } else if (seg.op == DIFF_ADDED) {
                    if (!seg.text.trim().isEmpty()) {
                        addedRanges.add(new int[]{pos, pos + len});
                    }
                    pos += len;
                }
            }
        }

        ArrayList<int[]> removedRanges = new ArrayList<>();
        if (nextText != null && !nextText.equals(curText)) {
            DiffResult diffNext = computeWordDiff(curText, nextText);
            int pos = 0;
            for (int i = 0; i < diffNext.segments.size(); i++) {
                DiffSegment seg = diffNext.segments.get(i);
                int len = seg.text.length();
                if (seg.op == DIFF_EQUAL) {
                    pos += len;
                } else if (seg.op == DIFF_REMOVED) {
                    if (!seg.text.trim().isEmpty()) {
                        removedRanges.add(new int[]{pos, pos + len});
                    }
                    pos += len;
                }
            }
        }

        if (addedRanges.isEmpty() && removedRanges.isEmpty()) {
            return;
        }

        boolean dark = Theme.isCurrentThemeDark();
        int addBg = dark ? 0x4CFFB300 : 0x5CFFCA28;
        int remBg = dark ? 0x52FF5252 : 0x3CE53935;

        try {
            if ((obj.type == MessageObject.TYPE_TEXT || obj.type == MessageObject.TYPE_EMOJIS)
                    && curText.equals(obj.messageOwner.message)) {
                SpannableStringBuilder sb = new SpannableStringBuilder(curText);
                applyDiffSpansToBuilder(sb, addedRanges, removedRanges, addBg, remBg);
                obj.applyNewText(sb);
            } else if (obj.caption != null && curText.equals(obj.caption.toString())) {
                SpannableStringBuilder sb = new SpannableStringBuilder(obj.caption);
                applyDiffSpansToBuilder(sb, addedRanges, removedRanges, addBg, remBg);
                obj.caption = sb;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void applyDiffSpansToBuilder(SpannableStringBuilder sb,
                                                ArrayList<int[]> addedRanges,
                                                ArrayList<int[]> removedRanges,
                                                int addBg, int remBg) {
        int len = sb.length();
        boolean[] coveredByAdded = new boolean[len];
        for (int i = 0; i < addedRanges.size(); i++) {
            int s = Math.max(0, Math.min(len, addedRanges.get(i)[0]));
            int e = Math.max(0, Math.min(len, addedRanges.get(i)[1]));
            if (e <= s) continue;
            sb.setSpan(new BackgroundColorSpan(addBg), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            for (int k = s; k < e; k++) coveredByAdded[k] = true;
        }
        for (int i = 0; i < removedRanges.size(); i++) {
            int s = Math.max(0, Math.min(len, removedRanges.get(i)[0]));
            int e = Math.max(0, Math.min(len, removedRanges.get(i)[1]));
            if (e <= s) continue;
            int runStart = -1;
            for (int k = s; k <= e; k++) {
                boolean apply = k < e && !coveredByAdded[k];
                if (apply && runStart < 0) {
                    runStart = k;
                } else if (!apply && runStart >= 0) {
                    sb.setSpan(new BackgroundColorSpan(remBg), runStart, k, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    sb.setSpan(new StrikethroughSpan(), runStart, k, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    runStart = -1;
                }
            }
        }
    }

    /** Creates a Telegram chat-wallpaper container with tap-outside text-selection dismissal. */
    public static SizeNotifierFrameLayout createWallpaperLayout(Context context,
                                                                TextSelectionHelper.ChatListTextSelectionHelper selectionHelper) {
        SizeNotifierFrameLayout layout = new SizeNotifierFrameLayout(context) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                if (selectionHelper != null && selectionHelper.isInSelectionMode()
                        && selectionHelper.getOverlayView(getContext()).checkOnTap(ev)) {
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
        layout.setOccupyStatusBar(false);
        layout.setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion());
        return layout;
    }

    /**
     * Draws Telegram's current chat wallpaper directly behind a View (e.g. an Observation
     * RecyclerListView on its Messages tab) with proper center-crop scaling.
     */
    public static void drawChatWallpaper(Canvas canvas, View view) {
        drawChatWallpaper(canvas, view, false);
    }

    /**
     * Draws Telegram's current chat wallpaper directly behind a View with optional soft contrast
     * veil so structured Observation event cards and bubbles remain crisp on busy wallpapers.
     */
    public static void drawChatWallpaper(Canvas canvas, View view, boolean softScrim) {
        if (canvas == null || view == null) return;
        int w = view.getWidth();
        int h = view.getHeight();
        if (w <= 0 || h <= 0) return;
        Drawable d = Theme.getCachedWallpaper();
        if (d == null) {
            canvas.drawColor(Theme.getColor(Theme.key_windowBackgroundGray));
            return;
        }
        canvas.save();
        canvas.clipRect(0, 0, w, h);
        int iw = d.getIntrinsicWidth();
        int ih = d.getIntrinsicHeight();
        if (iw > 0 && ih > 0) {
            float scale = Math.max((float) w / iw, (float) h / ih);
            int dw = (int) Math.ceil(iw * scale);
            int dh = (int) Math.ceil(ih * scale);
            int dx = (w - dw) / 2;
            int dy = (h - dh) / 2;
            d.setBounds(dx, dy, dx + dw, dy + dh);
        } else {
            d.setBounds(0, 0, w, h);
        }
        d.draw(canvas);
        if (softScrim) {
            int bg = Theme.getColor(Theme.key_windowBackgroundGray);
            canvas.drawColor(Theme.multAlpha(bg, Theme.isCurrentThemeDark() ? 0.24f : 0.16f));
        }
        canvas.restore();
    }

    /**
     * Draws a ChatMessageCell's round sender avatar onto the parent RecyclerListView canvas,
     * matching Telegram's ChatActivity.drawChild positioning so group and multi-chat history
     * bubbles render sender profile avatars beside incoming messages.
     */
    public static void drawMessageAvatar(Canvas canvas, View child) {
        if (!(child instanceof ChatMessageCell)) {
            return;
        }
        ChatMessageCell cell = (ChatMessageCell) child;
        ImageReceiver imageReceiver = cell.getAvatarImage();
        if (imageReceiver == null) {
            return;
        }
        int top = (int) child.getY() + child.getPaddingTop();
        int y = top + cell.getLayoutHeight();
        int minY = top + AndroidUtilities.dp(48);
        if (y < minY) {
            y = minY;
        }
        int cellBottom = (int) (child.getY() + child.getMeasuredHeight());
        if (y > cellBottom) {
            y = cellBottom;
        }
        canvas.save();
        float tx = cell.getSlidingOffsetX() + cell.getCheckBoxTranslation();
        if (tx != 0) {
            canvas.translate(tx, 0);
        }
        if (imageReceiver.getImageWidth() <= 0) {
            imageReceiver.setImageCoords(AndroidUtilities.dp(6), y - AndroidUtilities.dp(44), AndroidUtilities.dp(42), AndroidUtilities.dp(42));
        } else {
            imageReceiver.setImageY(y - AndroidUtilities.dp(44));
        }
        imageReceiver.setAlpha(cell.getAlpha());
        imageReceiver.setVisible(true, false);
        imageReceiver.draw(canvas);
        canvas.restore();
    }

    /** Serializes a TLRPC.Message into bytes so buildMessageObject can clone it without mutating the original. */
    public static byte[] serializeMessage(TLRPC.Message msg) {
        if (msg == null) return null;
        NativeByteBuffer buf = null;
        try {
            buf = new NativeByteBuffer(msg.getObjectSize());
            msg.serializeToStream(buf);
            byte[] out = new byte[buf.length()];
            buf.buffer.position(0);
            buf.buffer.get(out);
            return out;
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        } finally {
            if (buf != null) buf.reuse();
        }
    }

    /** Picks the saved EditEntry blob matching an edit event's old text or timestamp. */
    public static byte[] findMatchingEditBlob(ArrayList<org.veyra.client.VeyraEditHistoryManager.EditEntry> entries, String oldText, int eventDate) {
        if (entries == null || entries.isEmpty()) return null;
        if (!TextUtils.isEmpty(oldText)) {
            for (int i = entries.size() - 1; i >= 0; i--) {
                org.veyra.client.VeyraEditHistoryManager.EditEntry e = entries.get(i);
                if (e.data != null && oldText.equals(e.text)) {
                    return e.data;
                }
            }
        }
        byte[] best = null;
        for (int i = entries.size() - 1; i >= 0; i--) {
            org.veyra.client.VeyraEditHistoryManager.EditEntry e = entries.get(i);
            if (e.data == null) continue;
            if (best == null) best = e.data;
            if (eventDate <= 0 || e.date <= eventDate) {
                return e.data;
            }
        }
        return best;
    }

    /**
     * Telegram Group-History-style frosted event pill drawn over the chat wallpaper.
     * Shows a colored status dot, bold action label ("Deleted", "Edited", "Before edit", "After edit"),
     * optional chat/time details, and supports tapping to open chat or edit history.
     */
    public static final class EventLabelCell extends FrameLayout {
        private final PillContainer pill;
        private final DotView dot;
        private final TextView badgeView;
        private final TextView metaView;

        public EventLabelCell(Context context) {
            super(context);
            pill = new PillContainer(context);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(11), AndroidUtilities.dp(4));

            dot = new DotView(context);
            pill.addView(dot, LayoutHelper.createLinear(7, 7, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

            badgeView = new TextView(context);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            badgeView.setTypeface(AndroidUtilities.bold());
            badgeView.setSingleLine(true);
            pill.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            metaView = new TextView(context);
            metaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            metaView.setSingleLine(true);
            metaView.setEllipsize(TextUtils.TruncateAt.END);
            pill.addView(metaView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 5, 0, 0, 0));

            addView(pill, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL, 16, 7, 16, 2));
        }

        public void set(int dotColor, String badge, String meta, boolean compact, Runnable onClick) {
            dot.setColor(dotColor);
            int serviceText = Theme.getColor(Theme.key_chat_serviceText);
            if (serviceText == 0) serviceText = 0xFFFFFFFF;
            badgeView.setTextColor(serviceText);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, compact ? 11.5f : 12.5f);
            badgeView.setText(badge != null ? badge : "");

            metaView.setTextColor(Theme.multAlpha(serviceText, 0.85f));
            metaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, compact ? 11f : 12f);
            if (!TextUtils.isEmpty(meta)) {
                metaView.setText("\u2022 " + meta);
                metaView.setVisibility(VISIBLE);
            } else {
                metaView.setVisibility(GONE);
            }

            pill.setCompact(compact);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pill.getLayoutParams();
            lp.topMargin = AndroidUtilities.dp(compact ? 2 : 8);
            lp.bottomMargin = AndroidUtilities.dp(compact ? 1 : 2);
            pill.setLayoutParams(lp);
            pill.setPadding(
                    AndroidUtilities.dp(compact ? 9 : 11),
                    AndroidUtilities.dp(compact ? 2.5f : 4.5f),
                    AndroidUtilities.dp(compact ? 10 : 12),
                    AndroidUtilities.dp(compact ? 2.5f : 4.5f));

            if (onClick != null) {
                pill.setClickable(true);
                pill.setOnClickListener(v -> onClick.run());
            } else {
                pill.setClickable(false);
                pill.setOnClickListener(null);
            }
        }

        private static final class DotView extends View {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

            DotView(Context context) {
                super(context);
            }

            void setColor(int color) {
                paint.setColor(color);
                invalidate();
            }

            @Override
            protected void onDraw(Canvas canvas) {
                float r = Math.min(getWidth(), getHeight()) / 2f;
                canvas.drawCircle(getWidth() / 2f, getHeight() / 2f, r, paint);
            }
        }

        private static final class PillContainer extends LinearLayout {
            private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF rect = new RectF();
            private boolean compact;

            PillContainer(Context context) {
                super(context);
                setWillNotDraw(false);
            }

            void setCompact(boolean compact) {
                this.compact = compact;
                invalidate();
            }

            @Override
            protected void onDraw(Canvas canvas) {
                int bg = Theme.getColor(Theme.key_chat_serviceBackground);
                if (bg == 0) bg = 0x77000000;
                bgPaint.setColor(compact ? Theme.multAlpha(bg, 0.72f) : bg);
                rect.set(0, 0, getWidth(), getHeight());
                float r = getHeight() / 2f;
                canvas.drawRoundRect(rect, r, r, bgPaint);
                super.onDraw(canvas);
            }
        }
    }

    /**
     * Compact unified top filter & archive bar for Observation Messages tabs.
     * Replaces stacked full-width "Deleted & Edited Messages" banners + separate filter bars
     * with one crisp frosted strip of filter pills and an optional "Archive ›" shortcut.
     */
    public static final class MessagesTopBarCell extends FrameLayout {
        private final LinearLayout row;
        private final Paint dividerPaint = new Paint();

        public MessagesTopBarCell(Context context) {
            super(context);
            setWillNotDraw(false);
            HorizontalScrollView scroll = new HorizontalScrollView(context);
            scroll.setHorizontalScrollBarEnabled(false);
            scroll.setClipToPadding(false);
            scroll.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(12), AndroidUtilities.dp(8));

            row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            scroll.addView(row, new HorizontalScrollView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            addView(scroll, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        public void set(int[] ids, String[] titles, int selectedId,
                        java.util.function.IntConsumer onSelect,
                        String archiveLabel, Runnable onOpenArchive) {
            int surface = Theme.getColor(Theme.key_windowBackgroundWhite);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);
            int accentBg = Theme.getColor(Theme.key_featuredStickers_addButton);
            int accentText = Theme.getColor(Theme.key_featuredStickers_buttonText);

            setBackgroundColor(Theme.multAlpha(surface, 0.94f));
            dividerPaint.setColor(Theme.multAlpha(gray, 0.16f));

            row.removeAllViews();
            Context ctx = getContext();
            if (ids != null && titles != null) {
                for (int i = 0; i < ids.length && i < titles.length; i++) {
                    final int chipId = ids[i];
                    boolean active = chipId == selectedId;
                    TextView chip = new TextView(ctx);
                    chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
                    chip.setTypeface(AndroidUtilities.bold());
                    chip.setSingleLine(true);
                    chip.setText(titles[i]);
                    chip.setTextColor(active ? accentText : black);
                    chip.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(6), AndroidUtilities.dp(12), AndroidUtilities.dp(6));

                    GradientDrawable bg = new GradientDrawable();
                    bg.setCornerRadius(AndroidUtilities.dp(16));
                    bg.setColor(active ? accentBg : Theme.multAlpha(gray, Theme.isCurrentThemeDark() ? 0.18f : 0.11f));
                    chip.setBackground(bg);

                    chip.setOnClickListener(v -> {
                        if (onSelect != null) {
                            onSelect.accept(chipId);
                        }
                    });
                    row.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                            i == 0 ? 0 : 7, 0, 0, 0));
                }
            }

            if (!TextUtils.isEmpty(archiveLabel) && onOpenArchive != null) {
                View sep = new View(ctx);
                sep.setBackgroundColor(Theme.multAlpha(gray, 0.22f));
                row.addView(sep, LayoutHelper.createLinear(1, 18, Gravity.CENTER_VERTICAL, 10, 0, 10, 0));

                TextView archiveBtn = new TextView(ctx);
                archiveBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
                archiveBtn.setTypeface(AndroidUtilities.bold());
                archiveBtn.setSingleLine(true);
                archiveBtn.setText(archiveLabel);
                archiveBtn.setTextColor(blue);
                archiveBtn.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(6), AndroidUtilities.dp(12), AndroidUtilities.dp(6));

                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(AndroidUtilities.dp(16));
                bg.setColor(Theme.multAlpha(blue, Theme.isCurrentThemeDark() ? 0.18f : 0.10f));
                archiveBtn.setBackground(bg);

                archiveBtn.setOnClickListener(v -> onOpenArchive.run());
                row.addView(archiveBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawLine(0, getMeasuredHeight() - 1, getMeasuredWidth(), getMeasuredHeight() - 1, dividerPaint);
        }
    }

    /**
     * Native {@link ChatMessageCell} subclass for Observation Messages tabs and Deleted & Edited Messages.
     * Relies on Telegram's built-in bottom-right bubble status ("edited" / "deleted") instead of external
     * footer labels, and draws a crisp frosted side button right beside edited bubbles to open the full
     * chat-style Edit History screen.
     */
    public static class HistoryMessageCell extends ChatMessageCell {
        private final RectF editBtnRect = new RectF();
        private final Paint editBtnBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.text.TextPaint badgeTextPaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
        private Drawable editIcon;
        private int editHistoryCount;
        private Runnable onOpenEditHistory;
        private boolean editBtnPressed;

        public HistoryMessageCell(Context context, int currentAccount) {
            super(context, currentAccount);
            badgeTextPaint.setTextSize(AndroidUtilities.dp(9.5f));
            badgeTextPaint.setTypeface(AndroidUtilities.bold());
            badgeTextPaint.setTextAlign(Paint.Align.CENTER);
        }

        public void setEditHistoryAction(int editCount, Runnable onOpenEditHistory) {
            this.editHistoryCount = Math.max(0, editCount);
            this.onOpenEditHistory = onOpenEditHistory;
            this.editBtnPressed = false;
            invalidate();
        }

        @Override
        public void drawSideButton(Canvas canvas, boolean fromQuickShare) {
            if (onOpenEditHistory != null) {
                return;
            }
            super.drawSideButton(canvas, fromQuickShare);
        }

        private boolean computeEditBtnRect() {
            MessageObject msg = getMessageObject();
            if (onOpenEditHistory == null || msg == null || getMeasuredWidth() <= 0 || getLayoutHeight() <= 0) {
                return false;
            }
            int size = AndroidUtilities.dp(32);
            float tx = getSlidingOffsetX() + getCheckBoxTranslation();
            boolean out = msg.isOutOwner();
            float left = out
                    ? (getBackgroundDrawableLeft() - AndroidUtilities.dp(8) - size)
                    : (getBackgroundDrawableRight() + AndroidUtilities.dp(8));
            left += tx;
            left = Math.max(AndroidUtilities.dp(6), Math.min(getMeasuredWidth() - AndroidUtilities.dp(6) - size, left));
            int lh = getLayoutHeight();
            float top = getPaddingTop() + Math.max((lh - size) / 2f, lh - size - AndroidUtilities.dp(6));
            editBtnRect.set(left, top, left + size, top + size);
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!computeEditBtnRect()) {
                return;
            }
            int serviceBg = Theme.getColor(Theme.key_chat_serviceBackground);
            if (serviceBg == 0) serviceBg = 0x77000000;
            int serviceText = Theme.getColor(Theme.key_chat_serviceText);
            if (serviceText == 0) serviceText = 0xFFFFFFFF;

            float cx = editBtnRect.centerX();
            float cy = editBtnRect.centerY();
            float r = editBtnRect.width() / 2f;

            canvas.save();
            if (editBtnPressed) {
                canvas.scale(0.92f, 0.92f, cx, cy);
            }
            editBtnBgPaint.setColor(serviceBg);
            canvas.drawCircle(cx, cy, r, editBtnBgPaint);
            if (editBtnPressed) {
                editBtnBgPaint.setColor(0x28FFFFFF);
                canvas.drawCircle(cx, cy, r, editBtnBgPaint);
            }

            if (editIcon == null) {
                Drawable d = getResources().getDrawable(R.drawable.msg_edit);
                if (d != null) {
                    editIcon = d.mutate();
                }
            }
            if (editIcon != null) {
                editIcon.setColorFilter(new PorterDuffColorFilter(serviceText, PorterDuff.Mode.SRC_IN));
                int iconSize = AndroidUtilities.dp(17);
                int ix = Math.round(cx - iconSize / 2f);
                int iy = Math.round(cy - iconSize / 2f);
                editIcon.setBounds(ix, iy, ix + iconSize, iy + iconSize);
                editIcon.draw(canvas);
            }

            if (editHistoryCount > 1) {
                String countStr = editHistoryCount > 9 ? "9+" : String.valueOf(editHistoryCount);
                int accentBg = Theme.getColor(Theme.key_featuredStickers_addButton);
                if (accentBg == 0) accentBg = 0xFF3390EC;
                int accentFg = Theme.getColor(Theme.key_featuredStickers_buttonText);
                if (accentFg == 0) accentFg = 0xFFFFFFFF;
                badgeBgPaint.setColor(accentBg);
                badgeTextPaint.setColor(accentFg);

                float badgeH = AndroidUtilities.dp(14.5f);
                float textW = badgeTextPaint.measureText(countStr);
                float badgeW = Math.max(badgeH, textW + AndroidUtilities.dp(7));
                float bx = editBtnRect.right - badgeW * 0.45f;
                float by = editBtnRect.top - badgeH * 0.18f;
                if (bx + badgeW > getMeasuredWidth() - AndroidUtilities.dp(2)) {
                    bx = getMeasuredWidth() - AndroidUtilities.dp(2) - badgeW;
                }
                if (by < AndroidUtilities.dp(1)) {
                    by = AndroidUtilities.dp(1);
                }
                RectF badgeRect = new RectF(bx, by, bx + badgeW, by + badgeH);
                canvas.drawRoundRect(badgeRect, badgeH / 2f, badgeH / 2f, badgeBgPaint);
                Paint.FontMetrics fm = badgeTextPaint.getFontMetrics();
                float baseline = badgeRect.centerY() - (fm.ascent + fm.descent) / 2f;
                canvas.drawText(countStr, badgeRect.centerX(), baseline, badgeTextPaint);
            }
            canvas.restore();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (onOpenEditHistory != null && computeEditBtnRect()) {
                float slop = AndroidUtilities.dp(8);
                float x = event.getX();
                float y = event.getY();
                boolean inside = x >= editBtnRect.left - slop && x <= editBtnRect.right + slop
                        && y >= editBtnRect.top - slop && y <= editBtnRect.bottom + slop;
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    if (inside) {
                        editBtnPressed = true;
                        invalidate();
                        return true;
                    }
                } else if (action == MotionEvent.ACTION_MOVE) {
                    if (editBtnPressed) {
                        if (!inside) {
                            editBtnPressed = false;
                            invalidate();
                        }
                        return true;
                    }
                } else if (action == MotionEvent.ACTION_UP) {
                    if (editBtnPressed) {
                        editBtnPressed = false;
                        invalidate();
                        playSoundEffect(android.view.SoundEffectConstants.CLICK);
                        Runnable cb = onOpenEditHistory;
                        if (cb != null) {
                            cb.run();
                        }
                        return true;
                    }
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    if (editBtnPressed) {
                        editBtnPressed = false;
                        invalidate();
                        return true;
                    }
                }
            }
            return super.onTouchEvent(event);
        }
    }

    /** Creates a full-featured ChatMessageCellDelegate for archived/history messages. */
    public static ChatMessageCell.ChatMessageCellDelegate createDelegate(
            BaseFragment fragment,
            int account,
            RecyclerListView listView,
            TextSelectionHelper.ChatListTextSelectionHelper textSelectionHelper,
            MessageMenuHandler menuHandler) {

        final PhotoViewer.PhotoViewerProvider photoViewerProvider = new PhotoViewer.EmptyPhotoViewerProvider() {
            @Override
            public PhotoViewer.PlaceProviderObject getPlaceForPhoto(MessageObject messageObject, TLRPC.FileLocation fileLocation, int index, boolean needPreview, boolean closing) {
                if (listView == null || messageObject == null) return null;
                for (int a = 0; a < listView.getChildCount(); a++) {
                    View view = listView.getChildAt(a);
                    if (!(view instanceof ChatMessageCell)) continue;
                    ChatMessageCell cell = (ChatMessageCell) view;
                    MessageObject message = cell.getMessageObject();
                    if (message == null || message.getId() != messageObject.getId()) continue;
                    ImageReceiver imageReceiver = cell.getPhotoImage();
                    int[] coords = new int[2];
                    view.getLocationInWindow(coords);
                    PhotoViewer.PlaceProviderObject object = new PhotoViewer.PlaceProviderObject();
                    object.viewX = coords[0];
                    object.viewY = coords[1];
                    object.parentView = listView;
                    object.imageReceiver = imageReceiver;
                    object.thumb = imageReceiver.getBitmapSafe();
                    object.radius = imageReceiver.getRoundRadius(true);
                    return object;
                }
                return null;
            }
        };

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
                if (menuHandler != null) menuHandler.onShowMenu(cell);
            }

            @Override
            public void didPressOther(ChatMessageCell cell, float otherX, float otherY) {
                if (menuHandler != null) menuHandler.onShowMenu(cell);
            }

            @Override
            public void didPressSideButton(ChatMessageCell cell) {
                if (menuHandler != null) menuHandler.onShowMenu(cell);
            }

            @Override
            public void didPressUserAvatar(ChatMessageCell cell, TLGen_User user, float touchX, float touchY, boolean asForward) {
                if (user != null && user.id != 0) {
                    openPeerProfile(fragment, user.id);
                }
            }

            @Override
            public void didPressChannelAvatar(ChatMessageCell cell, TLGen_Chat chat, int postId, float touchX, float touchY, boolean asForward) {
                if (chat != null && chat.id != 0) {
                    openPeerProfile(fragment, -chat.id);
                }
            }

            @Override
            public void didPressImage(ChatMessageCell cell, float x, float y, boolean fullPreview) {
                MessageObject msg = cell != null ? cell.getMessageObject() : null;
                if (msg == null || fragment.getParentActivity() == null) return;
                if (msg.getInputStickerSet() != null) {
                    fragment.showDialog(new StickersAlert(fragment.getParentActivity(), fragment, msg.getInputStickerSet(), null, null, false));
                } else if (msg.type == MessageObject.TYPE_PHOTO || msg.isVideo() || msg.isGif()
                        || (msg.type == MessageObject.TYPE_TEXT && !msg.isWebpageDocument())) {
                    PhotoViewer.getInstance().setParentActivity(fragment);
                    PhotoViewer.getInstance().openPhoto(msg, null, 0, 0, 0, photoViewerProvider);
                } else {
                    try {
                        AndroidUtilities.openForView(msg, fragment.getParentActivity(), null, false);
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                }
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
                if (!(url instanceof URLSpan) || fragment.getParentActivity() == null) return;
                String link = ((URLSpan) url).getURL();
                if (longPress) {
                    AndroidUtilities.addToClipboard(link);
                    BulletinFactory.of(fragment).createCopyLinkBulletin().show();
                } else {
                    Browser.openUrl(fragment.getParentActivity(), link);
                }
            }

            @Override
            public void didPressBotButton(ChatMessageCell cell, TL_keyboard.KeyboardButtonProto button) {
                if (fragment.getParentActivity() == null) return;
                if (button instanceof TL_keyboard.KeyboardInlineButton) {
                    TL_keyboard.KeyboardInlineButton inline = (TL_keyboard.KeyboardInlineButton) button;
                    if (inline.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                        Browser.openUrl(fragment.getParentActivity(), ((TL_keyboard.TL_inlineButtonTypeUrl) inline.type).url);
                        return;
                    }
                }
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, "Archived button",
                        "Interactive bot callbacks can't be triggered from archived history.").show();
            }
        };
    }

    /**
     * Opens a message in its chat, self-healing kept deleted messages back into Telegram's messages_v2
     * on demand so Reset Chats or channel history reloads never block navigation.
     */
    public static void openMessageInChat(BaseFragment fragment, int account, long dialogId, int mid, boolean tryRestoreDeleted) {
        if (fragment == null || fragment.getParentActivity() == null || dialogId == 0) return;
        MessagesStorage storage = MessagesStorage.getInstance(account);
        if (mid <= 0 || storage == null) {
            presentChat(fragment, account, dialogId, mid);
            return;
        }
        storage.getStorageQueue().postRunnable(() -> {
            boolean restoredOrExists = true;
            if (tryRestoreDeleted) {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    restoredOrExists = VeyraDatabase.getInstance(account)
                            .restoreSingleDeletedMessageToStorage(account, db, dialogId, mid);
                }
            }
            final boolean hasRow = restoredOrExists;
            AndroidUtilities.runOnUIThread(() -> {
                if (fragment.getParentActivity() == null) return;
                if (!hasRow && tryRestoreDeleted) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, "Message copy not found",
                            "Opening the chat without jumping to that message.").show();
                    presentChat(fragment, account, dialogId, 0);
                } else {
                    presentChat(fragment, account, dialogId, mid);
                }
            });
        });
    }

    private static void presentChat(BaseFragment fragment, int account, long dialogId, int mid) {
        Bundle args = new Bundle();
        if (DialogObject.isEncryptedDialog(dialogId)) {
            args.putInt("enc_id", DialogObject.getEncryptedChatId(dialogId));
        } else if (dialogId > 0) {
            args.putLong("user_id", dialogId);
        } else {
            args.putLong("chat_id", -dialogId);
        }
        if (mid > 0) {
            args.putInt("message_id", mid);
        }
        if (MessagesController.getInstance(account).checkCanOpenChat(args, fragment)) {
            fragment.presentFragment(new ChatActivity(args));
        }
    }

    /** Opens ProfileActivity for a user (>0) or chat/channel (<0). */
    public static void openPeerProfile(BaseFragment fragment, long peerId) {
        if (fragment == null || fragment.getParentActivity() == null || peerId == 0) return;
        Bundle args = new Bundle();
        if (peerId > 0) {
            args.putLong("user_id", peerId);
        } else {
            args.putLong("chat_id", -peerId);
        }
        fragment.presentFragment(new ProfileActivity(args));
    }

    /** Opens VeyraMessageHistoryActivity for a message, letting it resolve the authoritative Current Version. */
    public static void openEditHistory(BaseFragment fragment, int account, long dialogId, int realMid, byte[] currentBlob, String fallbackCurrentText, int fallbackDate, boolean fallbackOut) {
        openEditHistory(fragment, account, dialogId, realMid, currentBlob, fallbackCurrentText, fallbackDate, fallbackOut, 0);
    }

    /** Opens VeyraMessageHistoryActivity with explicit sender fallback and nullable current blob (never pass an old pre-edit blob here). */
    public static void openEditHistory(BaseFragment fragment, int account, long dialogId, int realMid, byte[] currentBlob, String fallbackCurrentText, int fallbackDate, boolean fallbackOut, long fallbackSenderId) {
        if (fragment == null || fragment.getParentActivity() == null || dialogId == 0 || realMid <= 0) return;
        fragment.presentFragment(new VeyraMessageHistoryActivity(
                dialogId, realMid, currentBlob, fallbackCurrentText, fallbackDate, fallbackOut, fallbackSenderId, VeyraMessageHistoryActivity.MODE_ALL));
    }

    public static CharSequence shownText(ChatMessageCell cell) {
        if (cell == null) return null;
        MessageObject msg = cell.getMessageObject();
        if (msg == null) return null;
        if (cell.hasCaptionLayout() && cell.getCaptionLayout() != null) {
            return cell.getCaptionLayout().text;
        }
        if (msg.textLayoutBlocks != null && !msg.textLayoutBlocks.isEmpty()) {
            return msg.messageText;
        }
        return null;
    }

    public static File mediaFile(int account, MessageObject msg) {
        if (msg == null || msg.messageOwner == null || msg.messageOwner.media == null) return null;
        if (!TextUtils.isEmpty(msg.messageOwner.attachPath)) {
            File f = new File(msg.messageOwner.attachPath);
            if (f.exists()) return f;
        }
        File f = FileLoader.getInstance(account).getPathToMessage(msg.messageOwner);
        return f != null && f.exists() ? f : null;
    }

    private static boolean isVisualMedia(MessageObject msg) {
        return msg.type == MessageObject.TYPE_PHOTO || msg.isVideo() || msg.isGif() || msg.isRoundVideo();
    }

    /** Adds standard Copy / Select Text / Save Media / Share items to an ItemOptions menu. */
    public static void addStandardMessageActions(BaseFragment fragment, int account, ItemOptions options,
                                                 ChatMessageCell cell,
                                                 TextSelectionHelper.ChatListTextSelectionHelper textSelectionHelper,
                                                 Runnable onSelectStarted) {
        MessageObject msg = cell != null ? cell.getMessageObject() : null;
        if (fragment == null || fragment.getParentActivity() == null || options == null || msg == null) return;
        final String plainText = msg.messageOwner != null ? msg.messageOwner.message : null;
        final CharSequence shown = shownText(cell);
        final File file = mediaFile(account, msg);

        if (!TextUtils.isEmpty(plainText)) {
            options.add(R.drawable.msg_copy, LocaleController.getString(R.string.Copy), () -> {
                AndroidUtilities.addToClipboard(plainText);
                BulletinFactory.of(fragment).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            });
        }
        if (!TextUtils.isEmpty(shown) && textSelectionHelper != null) {
            options.add(R.drawable.msg_select, "Select Text", () -> AndroidUtilities.runOnUIThread(() -> {
                if (cell.getMessageObject() == null || !cell.isAttachedToWindow()) return;
                if (onSelectStarted != null) onSelectStarted.run();
                cell.setDrawSelectionBackground(true);
                textSelectionHelper.select(cell, 0, shown.length());
            }));
        }
        if (file != null) {
            boolean visual = isVisualMedia(msg);
            options.add(visual ? R.drawable.msg_gallery : R.drawable.msg_download,
                    LocaleController.getString(visual ? R.string.SaveToGallery : msg.isMusic() ? R.string.SaveToMusic : R.string.SaveToDownloads),
                    () -> saveMedia(fragment, msg, file));
            options.add(R.drawable.msg_shareout, LocaleController.getString(R.string.ShareFile), () -> shareFile(fragment, msg, file));
        }
        if (!TextUtils.isEmpty(plainText)) {
            options.add(R.drawable.msg_share, file != null ? "Share Text" : LocaleController.getString(R.string.ShareFile), () -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_SEND);
                    intent.setType("text/plain");
                    intent.putExtra(Intent.EXTRA_TEXT, plainText);
                    fragment.getParentActivity().startActivity(Intent.createChooser(intent, "Share"));
                } catch (Exception e) {
                    FileLog.e(e);
                }
            });
        }
    }

    private static void saveMedia(BaseFragment fragment, MessageObject msg, File file) {
        if (fragment.getParentActivity() == null) return;
        if (Build.VERSION.SDK_INT >= 23 && (Build.VERSION.SDK_INT <= 28 || BuildVars.NO_SCOPED_STORAGE)
                && fragment.getParentActivity().checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            fragment.getParentActivity().requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 4);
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
        MediaController.saveFile(file.getAbsolutePath(), fragment.getParentActivity(), type, name, mime, uri -> {
            if (fragment.getParentActivity() != null && fragment.getFragmentView() != null) {
                BulletinFactory.of(fragment).createDownloadBulletin(fileType).show();
            }
        }, true, () -> {
            if (fragment.getParentActivity() != null && fragment.getFragmentView() != null) {
                BulletinFactory.of(fragment).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
            }
        });
    }

    private static void shareFile(BaseFragment fragment, MessageObject msg, File file) {
        if (fragment.getParentActivity() == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            String mime = msg.getDocument() != null && !TextUtils.isEmpty(msg.getDocument().mime_type) ? msg.getDocument().mime_type
                    : msg.type == MessageObject.TYPE_PHOTO ? "image/jpeg" : "application/octet-stream";
            intent.setType(mime);
            intent.putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(fragment.getParentActivity(), ApplicationLoader.getApplicationId() + ".provider", file));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            fragment.getParentActivity().startActivity(Intent.createChooser(intent, LocaleController.getString(R.string.ShareFile)));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
