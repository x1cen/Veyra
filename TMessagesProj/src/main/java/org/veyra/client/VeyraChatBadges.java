package org.veyra.client;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ReplacementSpan;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.R;

import java.util.ArrayList;

// Veyra: small per-chat indicators.
// - Chat header: which Veyra features are active in the open chat (read receipts hidden,
//   deleted messages kept) and whether the other person deleted the chat for both sides.
// - Chat list: the "deleted for both sides" mark in front of the chat name.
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

    // Hook for ChatActivity.updateTitleIcons: the icons to show left of the title, after any icon
    // Telegram already puts there (secret chat lock, bot verification).
    public static Drawable headerIcons(int account, long dialogId, Drawable existing, int iconColor, int alertColor) {
        ArrayList<Drawable> icons = new ArrayList<>();
        if (existing != null) {
            icons.add(existing);
        }
        int before = icons.size();
        if (isDeletedByPeer(account, dialogId)) {
            icons.add(tinted(R.drawable.msg_delete, alertColor));
        }
        if (VeyraUIConfig.showChatFeatureBadges) {
            if (isReadHidden(account, dialogId)) {
                icons.add(tinted(R.drawable.ghost, iconColor));
            }
            if (isKeepingDeleted(account, dialogId)) {
                icons.add(tinted(R.drawable.outline_shield_check, iconColor));
            }
        }
        if (icons.size() == before) {
            return existing;
        }
        return new RowDrawable(icons, AndroidUtilities.dp(15), AndroidUtilities.dp(3));
    }

    // Hook for DialogCell: puts the "deleted for both sides" mark in front of the chat name.
    public static CharSequence decorateDialogName(int account, long dialogId, CharSequence name, int alertColor) {
        if (name == null || !isDeletedByPeer(account, dialogId)) {
            return name;
        }
        Drawable icon = tinted(R.drawable.msg_delete, alertColor);
        if (icon == null) {
            return name;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder("x ");
        sb.setSpan(new IconSpan(icon, AndroidUtilities.dp(16)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append(name);
        return sb;
    }

    private static Drawable tinted(int res, int color) {
        try {
            Drawable d = ContextCompat.getDrawable(ApplicationLoader.applicationContext, res);
            if (d == null) {
                return null;
            }
            d = d.mutate();
            d.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
            return d;
        } catch (Throwable ignore) {
            return null;
        }
    }

    // Draws icons side by side, each scaled into a square of the given size.
    private static final class RowDrawable extends Drawable {
        private final ArrayList<Drawable> icons = new ArrayList<>();
        private final int size;
        private final int gap;

        RowDrawable(ArrayList<Drawable> list, int size, int gap) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) != null) {
                    icons.add(list.get(i));
                }
            }
            this.size = size;
            this.gap = gap;
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            android.graphics.Rect b = getBounds();
            int x = b.left;
            int cy = b.centerY();
            for (int i = 0; i < icons.size(); i++) {
                Drawable d = icons.get(i);
                int w = d.getIntrinsicWidth();
                int h = d.getIntrinsicHeight();
                if (w > size || h > size || w <= 0 || h <= 0) {
                    w = h = size;
                }
                d.setBounds(x, cy - h / 2, x + w, cy - h / 2 + h);
                d.draw(canvas);
                x += w + gap;
            }
        }

        @Override
        public int getIntrinsicWidth() {
            int w = 0;
            for (int i = 0; i < icons.size(); i++) {
                Drawable d = icons.get(i);
                int iw = d.getIntrinsicWidth();
                w += (iw > size || iw <= 0) ? size : iw;
            }
            return w + Math.max(0, icons.size() - 1) * gap;
        }

        @Override
        public int getIntrinsicHeight() {
            return size;
        }

        @Override
        public void setAlpha(int alpha) {
            for (int i = 0; i < icons.size(); i++) {
                icons.get(i).setAlpha(alpha);
            }
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSPARENT;
        }
    }

    // An icon that takes the place of one character, centered on the text line.
    private static final class IconSpan extends ReplacementSpan {
        private final Drawable drawable;
        private final int size;

        IconSpan(Drawable drawable, int size) {
            this.drawable = drawable;
            this.size = size;
        }

        @Override
        public int getSize(@NonNull Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            return size;
        }

        @Override
        public void draw(@NonNull Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, @NonNull Paint paint) {
            Paint.FontMetricsInt fm = paint.getFontMetricsInt();
            int textCenter = y + (fm.descent + fm.ascent) / 2;
            int l = (int) x;
            int t = textCenter - size / 2;
            drawable.setBounds(l, t, l + size, t + size);
            drawable.draw(canvas);
        }
    }
}
