package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserObject;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.TypefaceSpan;

// Veyra: the header card of the Observation screens and the Group Action Log, drawn like
// Telegram's profile header: the peer's profile colours as a radial gradient (the collectible gift's colours
// when it wears one, otherwise its avatar colour), a large avatar, the name, status and the user id, and a
// strip of numbers for the chosen period. The id, username and phone chips copy themselves when tapped.
// The screens use it as their header (setHeaderMode, see VeyraLogHeader); setCollapse moves the photo and the
// name into the action bar while it scrolls away, as Telegram's profile does.
public class VeyraProfileCard extends FrameLayout {

    private final BaseFragment fragment;
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final FrameLayout ring;
    // The photo is drawn on its own layer over the whole screen (VeyraLogHeader adds it), so it can leave the
    // card upwards and melt into the top of the screen (or the camera cutout) as in Telegram's profile.
    private final org.telegram.ui.Components.ProfileGooeyView avatarLayer;
    private final View ringSpace;
    private final BackupImageView avatarView;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private final TextView nameView;
    private final TextView statusView;
    private final ChipFlow chips;
    private final LinearLayout statsRow;
    private final LinearLayout content;
    private int color1 = 0xFF5288C1;
    private int color2 = 0xFF3A6A9E;
    private int shaderWidth;
    private int shaderHeight;
    // Header mode: full width, square, under a transparent action bar (topInset = its height).
    private boolean header;
    private int topInset;
    private int bottomOverlap;
    private float collapseFade = 1f;

    public VeyraProfileCard(Context context, BaseFragment fragment) {
        super(context);
        this.fragment = fragment;
        setWillNotDraw(false);

        content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 0, 22, 0, 12));

        ring = new FrameLayout(context);
        GradientDrawable ringBg = new GradientDrawable();
        ringBg.setShape(GradientDrawable.OVAL);
        ringBg.setColor(0x1FFFFFFF);
        ringBg.setStroke(AndroidUtilities.dp(2), 0x59FFFFFF);
        ring.setBackground(ringBg);
        avatarView = new BackupImageView(context);
        avatarView.setRoundRadius(AndroidUtilities.dp(42));
        ring.addView(avatarView, LayoutHelper.createFrame(84, 84, Gravity.CENTER));
        avatarLayer = new org.telegram.ui.Components.ProfileGooeyView(context);
        avatarLayer.addView(ring, LayoutHelper.createFrame(94, 94, Gravity.TOP | Gravity.LEFT));
        ringSpace = new View(context);
        content.addView(ringSpace, LayoutHelper.createLinear(94, 94, Gravity.CENTER_HORIZONTAL));
        // The name and status move up into the action bar, out of the content's and the card's bounds.
        content.setClipChildren(false);
        setClipChildren(false);

        nameView = new TextView(context);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 21);
        nameView.setTypeface(AndroidUtilities.bold());
        nameView.setTextColor(Color.WHITE);
        nameView.setGravity(Gravity.CENTER);
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(nameView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 12, 20, 0));

        statusView = new TextView(context);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        statusView.setTextColor(0xC8FFFFFF);
        statusView.setGravity(Gravity.CENTER);
        statusView.setSingleLine(true);
        statusView.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(statusView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 3, 20, 0));

        chips = new ChipFlow(context);
        content.addView(chips, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 14, 12, 14, 0));

        statsRow = new LinearLayout(context);
        statsRow.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable statsBg = new GradientDrawable();
        statsBg.setCornerRadius(AndroidUtilities.dp(14));
        statsBg.setColor(0x24000000);
        statsRow.setBackground(statsBg);
        statsRow.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10));
        content.addView(statsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 16, 12, 0));
    }

    // The layer the photo is drawn on: added by the header over the whole screen, above the card.
    public View getAvatarLayer() {
        return avatarLayer;
    }

    private String watchLabel;
    private int watchDotColor;
    private boolean watchActive;
    private Runnable watchOnClick;

    public void setWatchAction(String label, int dotColor, boolean active, Runnable onClick) {
        this.watchLabel = label;
        this.watchDotColor = dotColor;
        this.watchActive = active;
        this.watchOnClick = onClick;
        rebuildWatchChip();
    }

    private void rebuildWatchChip() {
        View existing = chips.findViewWithTag("veyra_watch_chip");
        if (existing != null) {
            chips.removeView(existing);
        }
        if (TextUtils.isEmpty(watchLabel) || watchOnClick == null) {
            return;
        }
        TextView chip = new TextView(getContext());
        chip.setTag("veyra_watch_chip");
        SpannableStringBuilder sb = new SpannableStringBuilder("● ");
        sb.setSpan(new android.text.style.ForegroundColorSpan(watchDotColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append(watchLabel);
        chip.setText(sb);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        chip.setTypeface(AndroidUtilities.bold());
        chip.setTextColor(Color.WHITE);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setMaxWidth(AndroidUtilities.dp(240));
        chip.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(5), AndroidUtilities.dp(12), AndroidUtilities.dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(AndroidUtilities.dp(14));
        bg.setColor(watchActive ? 0x42FFFFFF : 0x26FFFFFF);
        if (watchActive) {
            bg.setStroke(AndroidUtilities.dp(1), 0x66FFFFFF);
        }
        chip.setBackground(bg);
        chip.setOnClickListener(v -> watchOnClick.run());
        org.telegram.ui.Components.ScaleStateListAnimator.apply(chip, 0.03f, 1.3f);
        chips.addView(chip);
    }

    public void setUser(int account, long userId, TLGen_User user, String fallbackName) {
        MessagesController.PeerColor peerColor = null;
        if (user != null) {
            peerColor = MessagesController.PeerColor.fromCollectible(user.emoji_status);
            if (peerColor == null) {
                MessagesController.PeerColors colors = MessagesController.getInstance(account).profilePeerColors;
                peerColor = colors != null ? colors.getColor(UserObject.getProfileColorId(user)) : null;
            }
            avatarDrawable.setInfo(account, user);
            avatarView.setForUserOrChat(user, avatarDrawable);
        } else {
            avatarDrawable.setInfo(userId, fallbackName, null);
            avatarView.setImageDrawable(avatarDrawable);
        }
        setColors(peerColor, userId);
        String name = user != null ? UserObject.getUserName(user) : fallbackName;
        nameView.setText(Emoji.replaceEmoji(name != null ? name : "", nameView.getPaint().getFontMetricsInt(), false));
        String status = null;
        if (user != null) {
            try {
                status = LocaleController.formatUserStatus(account, user);
            } catch (Exception ignore) {
            }
        }
        statusView.setText(status != null ? status : "");
        statusView.setVisibility(TextUtils.isEmpty(status) ? GONE : VISIBLE);

        chips.removeAllViews();
        addChip("ID " + userId, String.valueOf(userId), "ID copied to clipboard");
        String username = user != null ? UserObject.getPublicUsername(user) : null;
        if (!TextUtils.isEmpty(username)) {
            addChip("@" + username, "@" + username, "Username copied to clipboard");
        }
        if (user != null && !TextUtils.isEmpty(user.phone) && !org.veyra.client.VeyraUIConfig.hidePhoneNumber) {
            String phone = "+" + user.phone;
            addChip(phone, phone, "Phone number copied to clipboard");
        }
        rebuildWatchChip();
    }

    public void setChat(int account, TLGen_Chat chat, long chatId, String fallbackName, int members) {
        MessagesController.PeerColor peerColor = null;
        if (chat != null) {
            peerColor = MessagesController.PeerColor.fromCollectible(chat.emoji_status);
            if (peerColor == null) {
                MessagesController.PeerColors colors = MessagesController.getInstance(account).profilePeerColors;
                peerColor = colors != null ? colors.getColor(ChatObject.getProfileColorId(chat)) : null;
            }
            avatarDrawable.setInfo(account, chat);
            avatarView.setForUserOrChat(chat, avatarDrawable);
        } else {
            avatarDrawable.setInfo(-chatId, fallbackName, null);
            avatarView.setImageDrawable(avatarDrawable);
        }
        setColors(peerColor, chatId);
        String name = chat != null ? chat.title : fallbackName;
        nameView.setText(Emoji.replaceEmoji(name != null ? name : "", nameView.getPaint().getFontMetricsInt(), false));
        boolean channel = chat != null && ChatObject.isChannelAndNotMegaGroup(chat);
        String status = members > 0 ? members + (channel ? (members == 1 ? " subscriber" : " subscribers") : (members == 1 ? " member" : " members")) : null;
        statusView.setText(status != null ? status : "");
        statusView.setVisibility(status == null ? GONE : VISIBLE);

        chips.removeAllViews();
        addChip("ID " + chatId, String.valueOf(chatId), "ID copied to clipboard");
        String username = chat != null ? ChatObject.getPublicUsername(chat) : null;
        if (!TextUtils.isEmpty(username)) {
            addChip("@" + username, "@" + username, "Username copied to clipboard");
        }
    }

    // The numbers strip: values[i] over labels[i], evenly spaced.
    public void setStats(String[] values, String[] labels) {
        statsRow.removeAllViews();
        for (int i = 0; i < values.length; i++) {
            TextView v = new TextView(getContext());
            v.setGravity(Gravity.CENTER);
            v.setMaxLines(2);
            SpannableStringBuilder sb = new SpannableStringBuilder(values[i]);
            sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.RelativeSizeSpan(1.35f), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append('\n');
            int labelStart = sb.length();
            sb.append(labels[i]);
            sb.setSpan(new android.text.style.ForegroundColorSpan(0xB8FFFFFF), labelStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            v.setText(sb);
            v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            v.setTextColor(Color.WHITE);
            statsRow.addView(v, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        }
        statsRow.setAlpha(collapseFade);
        statsRow.setVisibility(values.length == 0 ? GONE : (collapseFade <= 0.01f ? INVISIBLE : VISIBLE));
    }

    private void addChip(String text, String copy, String copied) {
        TextView chip = new TextView(getContext());
        chip.setText(text);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        chip.setTextColor(Color.WHITE);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setMaxWidth(AndroidUtilities.dp(220));
        chip.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(5), AndroidUtilities.dp(12), AndroidUtilities.dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(AndroidUtilities.dp(14));
        bg.setColor(0x2EFFFFFF);
        chip.setBackground(bg);
        chip.setOnClickListener(v -> {
            AndroidUtilities.addToClipboard(copy);
            if (fragment != null) {
                BulletinFactory.of(fragment).createCopyBulletin(copied).show();
            }
        });
        chips.addView(chip);
    }

    private void setColors(MessagesController.PeerColor peerColor, long id) {
        boolean dark = Theme.isCurrentThemeDark();
        if (peerColor != null) {
            color1 = peerColor.getBgColor1(dark);
            color2 = peerColor.getBgColor2(dark);
        } else {
            int base = AvatarDrawable.getColorForId(id);
            color1 = ColorUtils.blendARGB(base, Color.WHITE, dark ? 0.0f : 0.12f);
            color2 = ColorUtils.blendARGB(base, Color.BLACK, dark ? 0.45f : 0.25f);
        }
        shaderWidth = 0;
        invalidate();
    }

    // Turns the card into a screen header: full width, no rounded corners, its content below the action bar
    // (topInset) and above the tab sheet that overlaps its bottom by bottomOverlap.
    public void setHeaderMode(int topInset, int bottomOverlap) {
        if (header && this.topInset == topInset && this.bottomOverlap == bottomOverlap) {
            return;
        }
        header = true;
        this.topInset = topInset;
        this.bottomOverlap = bottomOverlap;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) content.getLayoutParams();
        lp.topMargin = topInset + AndroidUtilities.dp(4);
        lp.bottomMargin = bottomOverlap + AndroidUtilities.dp(14);
        content.setLayoutParams(lp);
        shaderWidth = 0;
        invalidate();
    }

    private final android.graphics.Rect nameClip = new android.graphics.Rect();
    private final android.graphics.Rect statusClip = new android.graphics.Rect();

    // Telegram's profile collapse. progress 0 = open, 1 = the card has slid away (cardOffset = how far it moved
    // up). The photo rises and shrinks into the top of the screen (the camera cutout when there is a round
    // one), melting into it like a drop, and disappears. The name and the status move up into the action bar
    // and stay centred there, between the back button (leftLimit) and the menu icons (rightLimit); a long name
    // moves left as far as it must and is cut only when it can't fit. Chips and numbers fade out first.
    // While searching, the name and status leave the bar to the search field.
    public void setCollapse(float progress, int cardOffset, int statusBar, int barHeight, int leftLimit, int rightLimit, boolean searching) {
        if (ringSpace.getWidth() == 0 || nameView.getWidth() == 0) {
            return;
        }
        float p = Math.max(0f, Math.min(1f, progress));
        float fade = Math.max(0f, 1f - p * 2.2f);
        collapseFade = fade;
        chips.setAlpha(fade);
        statsRow.setAlpha(fade);
        chips.setVisibility(fade <= 0.01f ? INVISIBLE : VISIBLE);
        statsRow.setVisibility(statsRow.getChildCount() == 0 ? GONE : (fade <= 0.01f ? INVISIBLE : VISIBLE));
        float barAlpha = searching ? Math.max(0f, 1f - p * 1.5f) : 1f;

        // Photo, in screen coordinates (the layer covers the screen from its top): from its place in the open
        // card (which starts at the top) up into the top edge, shrinking to Telegram's hidden size.
        int baseX = content.getLeft();
        int baseY = content.getTop();
        float size = ringSpace.getWidth();
        float startCx = baseX + ringSpace.getLeft() + size / 2f;
        float startCy = baseY + ringSpace.getTop() + size / 2f;
        float endSize = AndroidUtilities.dp(avatarLayer.getHiddenAvatarSizeDp());
        float endCx = avatarLayer.notchInfo != null && avatarLayer.notchInfo.isLikelyCircle ? avatarLayer.notchInfo.bounds.centerX() : startCx;
        float endCy = avatarLayer.getHiddenAvatarCenterY(-endSize / 2f - AndroidUtilities.dp(5));
        float now = AndroidUtilities.lerp(size, endSize, p);
        float cx = AndroidUtilities.lerp(startCx, endCx, p);
        float cy = AndroidUtilities.lerp(startCy, endCy, p);
        ring.setPivotX(0);
        ring.setPivotY(0);
        ring.setScaleX(now / size);
        ring.setScaleY(now / size);
        ring.setTranslationX(cx - now / 2f);
        ring.setTranslationY(cy - now / 2f);
        avatarLayer.setHideProgress(p);
        avatarLayer.setAlpha(barAlpha);

        // Name and status: centred text in the card, centred in the bar at the end.
        boolean hasStatus = statusView.getVisibility() == VISIBLE;
        float nameEnd = 18f / 21f;
        float statusEnd = 13.5f / 14f;
        float nameH = nameView.getHeight() * nameEnd;
        float statusH = hasStatus ? statusView.getHeight() * statusEnd : 0;
        float blockTop = statusBar + (barHeight - nameH - statusH) / 2f;
        moveText(nameView, nameClip, baseX, baseY, blockTop, 1f + (nameEnd - 1f) * p, nameEnd, p, cardOffset, leftLimit, rightLimit);
        nameView.setAlpha(barAlpha);
        if (hasStatus) {
            moveText(statusView, statusClip, baseX, baseY, blockTop + nameH, 1f + (statusEnd - 1f) * p, statusEnd, p, cardOffset, leftLimit, rightLimit);
            statusView.setAlpha(barAlpha * (1f - 0.15f * p));
        }
    }

    // Moves a centred single-line text from its place in the card to targetY, centred between leftLimit and
    // rightLimit (as close to the screen's centre as it fits), scaled, and cut cleanly at the trailing edge if too long.
    private void moveText(TextView view, android.graphics.Rect clip, int baseX, int baseY, float targetY, float scale, float endScale,
                          float p, int cardOffset, int leftLimit, int rightLimit) {
        int w = view.getWidth();
        CharSequence text = view.getText();
        float textWidth = Math.min(w - view.getPaddingLeft() - view.getPaddingRight(), text == null ? 0 : view.getPaint().measureText(text, 0, text.length()));
        float textLeft = (w - textWidth) / 2f;
        float x = baseX + view.getLeft();
        float y = baseY + view.getTop();
        float available = Math.max(AndroidUtilities.dp(40), rightLimit - leftLimit);
        float endWidth = Math.min(textWidth * endScale, available);
        float endX = getWidth() / 2f - endWidth / 2f;
        endX = Math.max(leftLimit, Math.min(endX, rightLimit - endWidth));
        float startX = x + textLeft;
        float wantedX = startX + (endX - startX) * p;
        float wantedY = y + (targetY - y) * p;
        view.setPivotX(0);
        view.setPivotY(0);
        view.setScaleX(scale);
        view.setScaleY(scale);
        if (LocaleController.isRTL && p > 0.5f && textWidth * scale > available) {
            // Keep the leading (right) side of RTL text anchored at endX + endWidth and clip the trailing left overflow.
            float cut = available / scale;
            float rightAnchor = endX + endWidth;
            view.setTranslationX(rightAnchor - x - (textLeft + textWidth) * scale);
            clip.set((int) (textLeft + textWidth - cut), 0, (int) (textLeft + textWidth), view.getHeight());
            view.setClipBounds(clip);
        } else {
            view.setTranslationX(wantedX - x - textLeft * scale);
            if (p > 0.5f && textWidth * scale > available) {
                int cut = (int) (available / scale);
                clip.set((int) textLeft, 0, (int) textLeft + cut, view.getHeight());
                view.setClipBounds(clip);
            } else {
                view.setClipBounds(null);
            }
        }
        view.setTranslationY(wantedY - y + cardOffset);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getMeasuredWidth();
        int h = getMeasuredHeight();
        if (shaderWidth != w || shaderHeight != h) {
            shaderWidth = w;
            shaderHeight = h;
            // Lighter behind the avatar, darker towards the edges, as Telegram's profile header.
            float cy = (header ? topInset + AndroidUtilities.dp(4) : AndroidUtilities.dp(22)) + AndroidUtilities.dp(47);
            bgPaint.setShader(new RadialGradient(w / 2f, cy, Math.max(w, h) * 0.75f, new int[]{color1, color2}, new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        }
        rect.set(0, 0, w, h);
        if (header) {
            canvas.drawRect(rect, bgPaint);
            return;
        }
        float r = AndroidUtilities.dp(18);
        canvas.drawRoundRect(rect, r, r, bgPaint);
    }

    // Chips on as many centered lines as they need.
    private static final class ChipFlow extends ViewGroup {
        private final int gap = AndroidUtilities.dp(6);

        ChipFlow(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int x = 0;
            int y = 0;
            int lineHeight = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                child.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int cw = child.getMeasuredWidth();
                if (x > 0 && x + cw > width) {
                    x = 0;
                    y += lineHeight + gap;
                    lineHeight = 0;
                }
                x += cw + gap;
                lineHeight = Math.max(lineHeight, child.getMeasuredHeight());
            }
            setMeasuredDimension(width, getChildCount() == 0 ? 0 : y + lineHeight);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int width = r - l;
            int i = 0;
            int y = 0;
            while (i < getChildCount()) {
                // One line: as many chips as fit, then centred.
                int start = i;
                int lineWidth = 0;
                int lineHeight = 0;
                while (i < getChildCount()) {
                    View child = getChildAt(i);
                    int add = child.getMeasuredWidth() + (i > start ? gap : 0);
                    if (i > start && lineWidth + add > width) {
                        break;
                    }
                    lineWidth += add;
                    lineHeight = Math.max(lineHeight, child.getMeasuredHeight());
                    i++;
                }
                int x = Math.max(0, (width - lineWidth) / 2);
                for (int k = start; k < i; k++) {
                    View child = getChildAt(k);
                    child.layout(x, y, x + child.getMeasuredWidth(), y + child.getMeasuredHeight());
                    x += child.getMeasuredWidth() + gap;
                }
                y += lineHeight + gap;
            }
        }
    }
}
