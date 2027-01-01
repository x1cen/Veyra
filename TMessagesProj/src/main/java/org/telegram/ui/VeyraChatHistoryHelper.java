package org.telegram.ui;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.text.style.CharacterStyle;
import android.text.style.URLSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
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

    /** Word-level LCS diff highlight applied onto an "After edit" MessageObject. */
    public static void applyDiffHighlight(MessageObject messageObject, String prevText, String curText) {
        if (messageObject == null || messageObject.messageOwner == null || TextUtils.isEmpty(curText)) {
            return;
        }
        ArrayList<int[]> ranges = findChangedRanges(prevText != null ? prevText : "", curText);
        if (ranges.isEmpty()) {
            return;
        }
        int color = Theme.getColor(messageObject.isOutOwner()
                ? Theme.key_chat_outTextSelectionHighlight
                : Theme.key_chat_inTextSelectionHighlight);
        try {
            if (messageObject.type == MessageObject.TYPE_TEXT && curText.equals(messageObject.messageOwner.message)) {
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

    private static ArrayList<int[]> tokenize(String text) {
        ArrayList<int[]> tokens = new ArrayList<>();
        int i = 0;
        int n = text.length();
        while (i < n) {
            int start = i;
            if (Character.isLetterOrDigit(text.charAt(i))) {
                while (i < n && Character.isLetterOrDigit(text.charAt(i))) i++;
            } else {
                i++;
            }
            tokens.add(new int[]{start, i});
        }
        return tokens;
    }

    private static ArrayList<int[]> findChangedRanges(String prev, String cur) {
        ArrayList<int[]> ranges = new ArrayList<>();
        if (TextUtils.isEmpty(cur) || cur.equals(prev)) return ranges;
        if (TextUtils.isEmpty(prev)) {
            ranges.add(new int[]{0, cur.length()});
            return ranges;
        }
        ArrayList<int[]> a = tokenize(prev);
        ArrayList<int[]> b = tokenize(cur);
        int n = a.size();
        int m = b.size();
        if ((long) n * m > 2_000_000L) {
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
        for (int k = 0; k < m; k++) {
            if (changed[k] && bt[k].trim().isEmpty()) changed[k] = false;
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

    private static void addHighlightSpans(SpannableStringBuilder text, ArrayList<int[]> ranges, int color) {
        for (int[] r : ranges) {
            int start = Math.max(0, Math.min(r[0], text.length()));
            int end = Math.max(start, Math.min(r[1], text.length()));
            if (start < end) {
                text.setSpan(new BackgroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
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
     * Structured frosted event header strip for Observation Messages tabs.
     * Visually distinct from centered Telegram date pills: inset rounded surface with a tinted
     * status pill ("Deleted", "Edited · 3x"), muted time/group metadata, optional right action chip
     * ("Original ▾" / "Hide ▴" / "In Chat ›"), and clear vertical separation between events.
     */
    public static final class EventHeaderCell extends FrameLayout {
        private final LinearLayout card;
        private final LinearLayout statusPill;
        private final View dotView;
        private final TextView badgeView;
        private final TextView metaView;
        private final TextView actionView;

        public EventHeaderCell(Context context) {
            super(context);
            boolean rtl = LocaleController.isRTL;

            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(7), AndroidUtilities.dp(10), AndroidUtilities.dp(7));

            statusPill = new LinearLayout(context);
            statusPill.setOrientation(LinearLayout.HORIZONTAL);
            statusPill.setGravity(Gravity.CENTER_VERTICAL);
            statusPill.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(9), AndroidUtilities.dp(3));

            dotView = new View(context);

            badgeView = new TextView(context);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            badgeView.setTypeface(AndroidUtilities.bold());
            badgeView.setSingleLine(true);

            if (rtl) {
                statusPill.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
                statusPill.addView(dotView, LayoutHelper.createLinear(6, 6, Gravity.CENTER_VERTICAL, 5, 0, 0, 0));
            } else {
                statusPill.addView(dotView, LayoutHelper.createLinear(6, 6, Gravity.CENTER_VERTICAL, 0, 0, 5, 0));
                statusPill.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            }

            metaView = new TextView(context);
            metaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            metaView.setSingleLine(true);
            metaView.setEllipsize(TextUtils.TruncateAt.END);
            metaView.setGravity((rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);

            actionView = new TextView(context);
            actionView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            actionView.setTypeface(AndroidUtilities.bold());
            actionView.setSingleLine(true);
            actionView.setPadding(AndroidUtilities.dp(9), AndroidUtilities.dp(4), AndroidUtilities.dp(9), AndroidUtilities.dp(4));

            if (rtl) {
                card.addView(actionView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
                card.addView(metaView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 8, 0, 8, 0));
                card.addView(statusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            } else {
                card.addView(statusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
                card.addView(metaView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 8, 0, 8, 0));
                card.addView(actionView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
            }

            addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.TOP, 12, 12, 12, 2));
        }

        public void set(int accentColor, String badge, String meta, String actionLabel,
                        boolean firstAfterDay, Runnable onHeaderClick, Runnable onActionClick) {
            int surface = Theme.getColor(Theme.key_windowBackgroundWhite);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);

            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setCornerRadius(AndroidUtilities.dp(12));
            cardBg.setColor(Theme.multAlpha(surface, 0.93f));
            cardBg.setStroke(AndroidUtilities.dp(0.75f), Theme.multAlpha(gray, 0.16f));
            card.setBackground(cardBg);

            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(accentColor);
            dotView.setBackground(dotBg);

            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setCornerRadius(AndroidUtilities.dp(10));
            pillBg.setColor(Theme.multAlpha(accentColor, Theme.isCurrentThemeDark() ? 0.22f : 0.13f));
            statusPill.setBackground(pillBg);

            badgeView.setTextColor(accentColor);
            badgeView.setText(badge != null ? badge : "");

            metaView.setTextColor(gray);
            if (!TextUtils.isEmpty(meta)) {
                metaView.setText(meta);
                metaView.setVisibility(VISIBLE);
            } else {
                metaView.setText("");
                metaView.setVisibility(INVISIBLE);
            }

            if (!TextUtils.isEmpty(actionLabel) && onActionClick != null) {
                actionView.setVisibility(VISIBLE);
                actionView.setText(actionLabel);
                actionView.setTextColor(blue);
                GradientDrawable actBg = new GradientDrawable();
                actBg.setCornerRadius(AndroidUtilities.dp(10));
                actBg.setColor(Theme.multAlpha(blue, Theme.isCurrentThemeDark() ? 0.18f : 0.10f));
                actionView.setBackground(actBg);
                actionView.setOnClickListener(v -> onActionClick.run());
            } else {
                actionView.setVisibility(GONE);
                actionView.setOnClickListener(null);
            }

            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
            lp.topMargin = AndroidUtilities.dp(firstAfterDay ? 5 : 14);
            lp.bottomMargin = AndroidUtilities.dp(3);
            card.setLayoutParams(lp);

            if (onHeaderClick != null) {
                card.setClickable(true);
                card.setOnClickListener(v -> onHeaderClick.run());
            } else {
                card.setClickable(false);
                card.setOnClickListener(null);
            }
        }
    }

    /**
     * Compact inline "Before edit" preview strip shown beneath an edited bubble when collapsed.
     * Lets the user immediately read what changed without doubling every bubble on screen;
     * tapping expands the full original {@link ChatMessageCell} inline.
     */
    public static final class EditPreviewCell extends FrameLayout {
        private final LinearLayout card;
        private final View accentBar;
        private final TextView labelView;
        private final TextView hintView;
        private final TextView textView;

        public EditPreviewCell(Context context) {
            super(context);
            boolean rtl = LocaleController.isRTL;

            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(12), AndroidUtilities.dp(8));

            accentBar = new View(context);

            LinearLayout body = new LinearLayout(context);
            body.setOrientation(LinearLayout.VERTICAL);

            LinearLayout topRow = new LinearLayout(context);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            labelView = new TextView(context);
            labelView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            labelView.setTypeface(AndroidUtilities.bold());
            labelView.setSingleLine(true);

            hintView = new TextView(context);
            hintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            hintView.setTypeface(AndroidUtilities.bold());
            hintView.setSingleLine(true);

            if (rtl) {
                topRow.addView(hintView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
                topRow.addView(labelView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            } else {
                topRow.addView(labelView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                topRow.addView(hintView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
            }

            textView = new TextView(context);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            textView.setMaxLines(2);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            textView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);

            body.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            body.addView(textView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

            if (rtl) {
                card.addView(body, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 9, 0));
                card.addView(accentBar, LayoutHelper.createLinear(3, LayoutHelper.MATCH_PARENT));
            } else {
                card.addView(accentBar, LayoutHelper.createLinear(3, LayoutHelper.MATCH_PARENT));
                card.addView(body, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 9, 0, 0, 0));
            }

            addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.TOP, 12, 3, 12, 2));
        }

        public void set(String beforeText, String hintLabel, Runnable onToggleExpand) {
            int surface = Theme.getColor(Theme.key_windowBackgroundWhite);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);

            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(10));
            bg.setColor(Theme.multAlpha(surface, 0.88f));
            bg.setStroke(AndroidUtilities.dp(0.75f), Theme.multAlpha(gray, 0.14f));
            card.setBackground(bg);

            GradientDrawable barBg = new GradientDrawable();
            barBg.setCornerRadius(AndroidUtilities.dp(2));
            barBg.setColor(COLOR_BEFORE);
            accentBar.setBackground(barBg);

            labelView.setTextColor(gray);
            labelView.setText("Before edit");
            labelView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);

            hintView.setTextColor(blue);
            hintView.setText(!TextUtils.isEmpty(hintLabel) ? hintLabel : "Show bubble \u25BE");

            textView.setTextColor(Theme.multAlpha(black, 0.82f));
            String preview = !TextUtils.isEmpty(beforeText)
                    ? beforeText.replace('\n', ' ').replace('\r', ' ').trim()
                    : "(media or empty)";
            textView.setText(org.telegram.messenger.Emoji.replaceEmoji(
                    preview, textView.getPaint().getFontMetricsInt(), false));

            if (onToggleExpand != null) {
                card.setClickable(true);
                card.setOnClickListener(v -> onToggleExpand.run());
            } else {
                card.setClickable(false);
                card.setOnClickListener(null);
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

    /** Opens VeyraMessageHistoryActivity for a message, restoring its real message id first. */
    public static void openEditHistory(BaseFragment fragment, int account, long dialogId, int realMid, byte[] currentOrFallbackBlob, String fallbackText, int fallbackDate, boolean fallbackOut) {
        if (fragment == null || fragment.getParentActivity() == null || dialogId == 0 || realMid <= 0) return;
        MessageObject msg = buildMessageObject(account, dialogId, realMid, realMid, currentOrFallbackBlob, fallbackText, fallbackDate, fallbackOut, 0, false, false);
        fragment.presentFragment(new VeyraMessageHistoryActivity(dialogId, msg, VeyraMessageHistoryActivity.MODE_ALL));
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
