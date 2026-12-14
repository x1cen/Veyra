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

// Veyra: small per-chat indicators in the chat header, right after the mute icon next to the title:
// the person deleted their account (red person-off mark), the other person deleted the chat for
// both sides (red trash), read receipts are hidden (ghost), deleted messages are kept (shield).
// The chat list shows only the deleted-account mark; the others made rows busy.
// Only used on the UI thread.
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
        if (!VeyraUIConfig.markPeerDeletedChats || dialogId == 0 || VeyraProtection.isProtectedDialog(account, dialogId)) {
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

    // Hook: ProfileActivity, the name's second right icon (the verified / scam slot, unused otherwise).
    // A deleted account keeps its own mark; a person who deleted the chat for both sides gets a red
    // round badge with a trash glyph, readable on any profile colour. Null when neither applies.
    public static Drawable profileIcon(int account, org.telegram.tgnet.TLRPC.User user, long dialogId, int nameColor) {
        if (user == null) {
            return null;
        }
        Drawable deleted = VeyraDeletedAccounts.profileIcon(user, nameColor);
        if (deleted != null) {
            return deleted;
        }
        if (user.self || user.bot) {
            return null;
        }
        if (isDeletedByPeer(account, user.id) || dialogId != user.id && DialogObject.isEncryptedDialog(dialogId) && isDeletedByPeer(account, dialogId)) {
            if (peerDeletedBadge == null) {
                peerDeletedBadge = new BadgeDrawable(R.drawable.msg_delete, 0xFFE5484D, AndroidUtilities.dp(20));
            }
            return peerDeletedBadge;
        }
        return null;
    }

    private static BadgeDrawable peerDeletedBadge;

    // A filled circle with a white glyph in it.
    private static final class BadgeDrawable extends Drawable {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final Drawable glyph;
        private final int size;
        private int alpha = 255;

        BadgeDrawable(int glyphRes, int color, int size) {
            this.size = size;
            paint.setColor(color);
            Drawable g = null;
            try {
                g = ContextCompat.getDrawable(ApplicationLoader.applicationContext, glyphRes);
                if (g != null) {
                    g = g.mutate();
                    g.setColorFilter(new PorterDuffColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN));
                }
            } catch (Throwable ignore) {
            }
            glyph = g;
        }

        @Override
        public int getIntrinsicWidth() {
            return size;
        }

        @Override
        public int getIntrinsicHeight() {
            return size;
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float r = Math.min(b.width(), b.height()) / 2f;
            paint.setAlpha(alpha);
            canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), r, paint);
            if (glyph != null) {
                int inset = Math.round(r * 0.36f);
                glyph.setBounds(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
                glyph.setAlpha(alpha);
                glyph.draw(canvas);
            }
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

    // The icons in order: deleted for both sides (red), read receipts hidden, deleted messages kept. Null when none.
    private static Drawable[] icons(int account, long dialogId, int iconColor, int alertColor) {
        if (dialogId == 0 || dialogId == org.telegram.messenger.UserConfig.getInstance(account).getClientUserId()) {
            return null; // Saved Messages: no Veyra marks
        }
        ArrayList<Drawable> icons = new ArrayList<>(4);
        if (VeyraDeletedAccounts.isDeletedAccountDialog(account, dialogId)) {
            add(icons, tinted(R.drawable.msg_user_remove, alertColor));
        }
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

    // Hook for DialogCell (buildLayout): the chat list shows one mark only, for a deleted account
    // (the feature icons stay in the chat header). Null when the chat isn't with a deleted account.
    public static Drawable listIcon(int account, long dialogId, int alertColor) {
        if (!VeyraDeletedAccounts.isDeletedAccountDialog(account, dialogId)) {
            return null;
        }
        return tinted(R.drawable.msg_user_remove, alertColor);
    }

    // Width the mark takes in the name line, including the gap before it.
    public static int listIconWidth() {
        return AndroidUtilities.dp(6) + iconSize();
    }

    // Hook for DialogCell (onDraw): draws the mark next to `edge`, the outer side of whatever ends the
    // name line (mute icon, verified/premium/scam mark, or the name itself), centered on centerY.
    public static void drawListIcon(Canvas canvas, Drawable icon, boolean rtl, float edge, float centerY) {
        if (icon == null) {
            return;
        }
        int size = iconSize();
        int top = Math.round(centerY - size / 2f);
        int left = Math.round(rtl ? edge - AndroidUtilities.dp(6) - size : edge + AndroidUtilities.dp(6));
        icon.setBounds(left, top, left + size, top + size);
        icon.setAlpha(255);
        icon.draw(canvas);
    }

    // Hook for ChatActivity.updateTitleIcons: the title's right icon slot holds the mute icon; this returns
    // the mute icon (may be null) followed by the Veyra icons, or the mute icon unchanged when there are none.
    public static Drawable headerIcons(int account, long dialogId, Drawable muteIcon, int iconColor, int alertColor) {
        Drawable[] icons = icons(account, dialogId, iconColor, alertColor);
        if (icons == null) {
            return muteIcon;
        }
        return new RowDrawable(muteIcon, icons, iconSize(), gap());
    }

    // The mute icon at its own size, then the icons as squares of `size`, all centered vertically.
    // The tinted icons are cached and shared, so bounds and alpha are set only while drawing.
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

    // Tinted copies are cached per icon and color: the title icons are rebuilt often.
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
