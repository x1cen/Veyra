package org.veyra.client;

import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;

import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.R;

import java.util.ArrayList;
import java.util.HashMap;

// Veyra: small per-chat indicators right after the mute icon, on the name line in the chat list and
// next to the title in the chat header: the other person deleted the chat for both sides (red trash),
// read receipts are hidden (ghost), deleted messages are kept (shield). Only used on the UI thread.
public final class VeyraChatBadges {

    private VeyraChatBadges() {
    }

    public static boolean isReadHidden(int account, long dialogId) {
        if (!VeyraGhost.ghostMode || !VeyraGhost.hideRead) {
            return false;
        }
        return DialogObject.isEncryptedDialog(dialogId)
                ? VeyraGhost.shouldHideSecretRead(account, dialogId)
                : VeyraGhost.shouldHideRead(account, dialogId);
    }

    public static boolean isKeepingDeleted(int account, long dialogId) {
        return VeyraUIConfig.isAntiDeleteInScope(account, dialogId);
    }

    // The other person deleted this private or secret chat for both sides and anti-delete kept it.
    public static boolean isDeletedByPeer(int account, long dialogId) {
        if (!VeyraUIConfig.markPeerDeletedChats || dialogId == 0) {
            return false;
        }
        if (dialogId < 0 && !DialogObject.isEncryptedDialog(dialogId)) {
            return false;
        }
        try {
            return VeyraAntiDelete.isChatDeleted(account, dialogId, null);
        } catch (Throwable ignore) {
            return false;
        }
    }

    // Hook for DialogCell (buildLayout): the icons that follow the mute icon in a chat list row, in
    // order: deleted for both sides (red), read receipts hidden, deleted messages kept. Null when none.
    public static Drawable[] listIcons(int account, long dialogId, int iconColor, int alertColor) {
        if (dialogId == 0) {
            return null;
        }
        ArrayList<Drawable> icons = new ArrayList<>(3);
        if (isDeletedByPeer(account, dialogId)) {
            add(icons, tinted(R.drawable.msg_delete, alertColor));
        }
        if (VeyraUIConfig.showChatFeatureBadges) {
            if (isReadHidden(account, dialogId)) {
                add(icons, tinted(R.drawable.ghost, iconColor));
            }
            if (isKeepingDeleted(account, dialogId)) {
                add(icons, tinted(R.drawable.outline_shield_check, iconColor));
            }
        }
        return icons.isEmpty() ? null : icons.toArray(new Drawable[0]);
    }

    private static void add(ArrayList<Drawable> list, Drawable d) {
        if (d != null) {
            list.add(d);
        }
    }

    private static int iconSize() {
        return AndroidUtilities.dp(15);
    }

    private static int gap() {
        return AndroidUtilities.dp(4);
    }

    // Width the icons take in the name line, including the gap before them.
    public static int listIconsWidth(Drawable[] icons) {
        if (icons == null || icons.length == 0) {
            return 0;
        }
        return AndroidUtilities.dp(6) + icons.length * iconSize() + (icons.length - 1) * gap();
    }

    // Hook for DialogCell (onDraw): draws the icons next to `edge`, the outer side of whatever ends the
    // name line (mute icon, verified/premium/scam mark, or the name itself), centered on centerY.
    public static void drawListIcons(Canvas canvas, Drawable[] icons, boolean rtl, float edge, float centerY) {
        if (icons == null || icons.length == 0) {
            return;
        }
        int size = iconSize();
        int top = Math.round(centerY - size / 2f);
        float x = rtl ? edge - AndroidUtilities.dp(6) - size : edge + AndroidUtilities.dp(6);
        for (Drawable d : icons) {
            int l = Math.round(x);
            d.setBounds(l, top, l + size, top + size);
            d.draw(canvas);
            x += rtl ? -(size + gap()) : size + gap();
        }
    }

    // Hook for ChatActivity.updateTitleIcons: the title's right icon slot holds the mute icon; this returns
    // the mute icon (may be null) followed by the Veyra icons, or the mute icon unchanged when there are none.
    public static Drawable headerIcons(int account, long dialogId, Drawable muteIcon, int iconColor, int alertColor) {
        Drawable[] icons = listIcons(account, dialogId, iconColor, alertColor);
        if (icons == null) {
            return muteIcon;
        }
        return new RowDrawable(muteIcon, icons, iconSize(), gap());
    }

    // The mute icon at its own size, then the icons as squares of `size`, all centered vertically.
    // The icons are shared with the chat list, so bounds and alpha are set only while drawing.
    private static final class RowDrawable extends Drawable {
        private final Drawable first;
        private final Drawable[] icons;
        private final int size;
        private final int gap;
        private int alpha = 255;

        RowDrawable(Drawable first, Drawable[] icons, int size, int gap) {
            this.first = first;
            this.icons = icons;
            this.size = size;
            this.gap = gap;
        }

        @Override
        public int getIntrinsicWidth() {
            int w = icons.length * size + (icons.length - 1) * gap;
            if (first != null) {
                w += Math.max(0, first.getIntrinsicWidth()) + gap;
            }
            return w;
        }

        @Override
        public int getIntrinsicHeight() {
            return first != null ? Math.max(size, first.getIntrinsicHeight()) : size;
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            int w = getIntrinsicWidth();
            int h = getIntrinsicHeight();
            if (w <= 0 || h <= 0 || b.width() <= 0 || b.height() <= 0) {
                return;
            }
            canvas.save();
            canvas.translate(b.left, b.top);
            canvas.scale(b.width() / (float) w, b.height() / (float) h);
            int x = 0;
            if (first != null) {
                int fw = Math.max(0, first.getIntrinsicWidth());
                int fh = Math.max(0, first.getIntrinsicHeight());
                int top = (h - fh) / 2;
                first.setBounds(x, top, x + fw, top + fh);
                first.setAlpha(alpha);
                first.draw(canvas);
                x += fw + gap;
            }
            int top = (h - size) / 2;
            for (Drawable d : icons) {
                d.setBounds(x, top, x + size, top + size);
                d.setAlpha(alpha);
                d.draw(canvas);
                d.setAlpha(255);
                x += size + gap;
            }
            canvas.restore();
        }

        @Override
        public void setAlpha(int alpha) {
            this.alpha = alpha;
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    // Tinted copies are cached per icon and color: chat list rows rebuild their layout often.
    private static final HashMap<Long, Drawable> tintedCache = new HashMap<>();

    private static Drawable tinted(int res, int color) {
        long key = ((long) res << 32) | (color & 0xffffffffL);
        Drawable cached = tintedCache.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            Drawable d = ContextCompat.getDrawable(ApplicationLoader.applicationContext, res);
            if (d == null) {
                return null;
            }
            d = d.mutate();
            d.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
            if (tintedCache.size() > 32) {
                tintedCache.clear(); // theme changes leave old colors behind
            }
            tintedCache.put(key, d);
            return d;
        } catch (Throwable ignore) {
            return null;
        }
    }
}
