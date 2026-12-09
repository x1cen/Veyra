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
import org.telegram.tgnet.TLRPC;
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
        content.addView(ring, LayoutHelper.createLinear(94, 94, Gravity.CENTER_HORIZONTAL));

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

    public void setUser(int account, long userId, TLRPC.User user, String fallbackName) {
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
        if (user != null && !TextUtils.isEmpty(user.phone)) {
            String phone = "+" + user.phone;
            addChip(phone, phone, "Phone number copied to clipboard");
        }
    }

    public void setChat(int account, TLRPC.Chat chat, long chatId, String fallbackName, int members) {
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
        statsRow.setVisibility(values.length == 0 ? GONE : VISIBLE);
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
        if (header && this.topInset == topInset) {
            return;
        }
        header = true;
        this.topInset = topInset;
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
    // up). The photo shrinks into the action bar next to the back button, the name and the status move to the
    // bar's title place (cut at titleRight, where the menu icons start), chips and numbers fade out first.
    // While searching, the photo and the name leave the bar to the search field.
    public void setCollapse(float progress, int cardOffset, int statusBar, int barHeight, int titleRight, boolean searching) {
        if (ring.getWidth() == 0 || nameView.getWidth() == 0) {
            return;
        }
        float p = Math.max(0f, Math.min(1f, progress));
        float fade = Math.max(0f, 1f - p * 2.2f);
        chips.setAlpha(fade);
        statsRow.setAlpha(fade);
        chips.setVisibility(fade <= 0.01f ? INVISIBLE : VISIBLE);
        statsRow.setVisibility(fade <= 0.01f || statsRow.getChildCount() == 0 ? (statsRow.getChildCount() == 0 ? GONE : INVISIBLE) : VISIBLE);
        float barAlpha = searching ? Math.max(0f, 1f - p * 1.5f) : 1f;

        // Photo: from its place in the card to a 40dp circle after the back button.
        int baseX = content.getLeft();
        int baseY = content.getTop();
        float ringSize = ring.getWidth();
        float small = AndroidUtilities.dp(40) / (float) AndroidUtilities.dp(84); // the photo ends 40dp wide
        float smallRing = ringSize * small;
        float ringScale = 1f + (small - 1f) * p;
        float ringX = baseX + ring.getLeft();
        float ringY = baseY + ring.getTop();
        float ringTargetX = LocaleController.isRTL ? getWidth() - AndroidUtilities.dp(52) - smallRing : AndroidUtilities.dp(52);
        float ringTargetY = statusBar + (barHeight - smallRing) / 2f;
        ring.setPivotX(0);
        ring.setPivotY(0);
        ring.setScaleX(ringScale);
        ring.setScaleY(ringScale);
        ring.setTranslationX((ringTargetX - ringX) * p);
        ring.setTranslationY((ringTargetY - ringY) * p + cardOffset);
        ring.setAlpha(barAlpha);

        // Name and status: centred text in the card, the bar's title at the end.
        float textX = LocaleController.isRTL ? ringTargetX - AndroidUtilities.dp(12) : ringTargetX + smallRing + AndroidUtilities.dp(12);
        boolean hasStatus = statusView.getVisibility() == VISIBLE;
        float nameScale = 1f + (18f / 21f - 1f) * p;
        float statusScale = 1f + (13.5f / 14f - 1f) * p;
        float nameH = nameView.getHeight() * (18f / 21f);
        float statusH = hasStatus ? statusView.getHeight() * (13.5f / 14f) : 0;
        float blockTop = statusBar + (barHeight - nameH - statusH) / 2f;
        float available = Math.max(AndroidUtilities.dp(40), (LocaleController.isRTL ? textX : titleRight - textX));
        moveText(nameView, nameClip, baseX, baseY, textX, blockTop, nameScale, p, cardOffset, available);
        nameView.setAlpha(barAlpha);
        if (hasStatus) {
            moveText(statusView, statusClip, baseX, baseY, textX, blockTop + nameH, statusScale, p, cardOffset, available);
            statusView.setAlpha(barAlpha * (1f - 0.2f * p));
        }
    }

    // Moves a centred single-line text from its place to (targetX, targetY) on screen, scaled, cut at available.
    private void moveText(TextView view, android.graphics.Rect clip, int baseX, int baseY, float targetX, float targetY, float scale, float p, int cardOffset, float available) {
        int w = view.getWidth();
        CharSequence text = view.getText();
        float textWidth = Math.min(w - view.getPaddingLeft() - view.getPaddingRight(), text == null ? 0 : view.getPaint().measureText(text, 0, text.length()));
        float textLeft = (w - textWidth) / 2f;
        float x = baseX + view.getLeft();
        float y = baseY + view.getTop();
        float startX = x + textLeft;
        float endX = LocaleController.isRTL ? targetX - textWidth * scale : targetX;
        float wantedX = startX + (endX - startX) * p;
        float wantedY = y + (targetY - y) * p;
        view.setPivotX(0);
        view.setPivotY(0);
        view.setScaleX(scale);
        view.setScaleY(scale);
        view.setTranslationX(wantedX - x - textLeft * scale);
        view.setTranslationY(wantedY - y + cardOffset);
        // Only cut once the text has reached the bar (the menu icons are on its right).
        if (p > 0.5f && textWidth * scale > available) {
            int cut = (int) (available / scale);
            if (LocaleController.isRTL) {
                clip.set((int) (textLeft + textWidth - cut), 0, (int) (textLeft + textWidth), view.getHeight());
            } else {
                clip.set((int) textLeft, 0, (int) textLeft + cut, view.getHeight());
            }
            view.setClipBounds(clip);
        } else {
            view.setClipBounds(null);
        }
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
