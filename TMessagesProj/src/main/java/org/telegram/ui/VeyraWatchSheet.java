package org.telegram.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.NumberPicker;
import org.telegram.ui.Components.ScaleStateListAnimator;
import org.telegram.ui.Components.Switch;
import org.telegram.ui.Components.Text;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;
import org.veyra.client.VeyraActionWatch;
import org.veyra.client.VeyraScope;
import org.veyra.client.VeyraUIConfig;

import java.util.Calendar;
import java.util.Locale;

// Veyra: rich bottom sheet for configuring Watcher alerts for a person, plus global Quiet Hours
// and Pause controls. Changes persist immediately; the hero radar ring reflects live watch state.
public final class VeyraWatchSheet {

    private static final int[] CATEGORY_ICONS = {
            R.drawable.msg_delete,
            R.drawable.msg_reactions,
            R.drawable.msg_contact,
            R.drawable.msg_online,
            R.drawable.msg_recent,
            R.drawable.msg_edit,
            R.drawable.msg_message,
            R.drawable.msg_secret,
            R.drawable.msg_stories_saved,
            R.drawable.msg_info
    };

    private static final int[] CATEGORY_COLORS = {
            VeyraActionLogActivity.COLOR_RED,
            VeyraActionLogActivity.COLOR_PURPLE,
            VeyraActionLogActivity.COLOR_BLUE,
            VeyraActionLogActivity.COLOR_GREEN,
            VeyraActionLogActivity.COLOR_TEAL,
            VeyraActionLogActivity.COLOR_ORANGE,
            VeyraActionLogActivity.COLOR_ORANGE,
            VeyraActionLogActivity.COLOR_BLUE,
            VeyraActionLogActivity.COLOR_TEAL,
            VeyraActionLogActivity.COLOR_RED
    };

    private VeyraWatchSheet() {
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }

    private static GradientDrawable roundedBg(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(radiusDp));
        d.setColor(color);
        return d;
    }

    public static void show(BaseFragment fragment, long userId, Runnable onChanged) {
        Context context = fragment.getParentActivity();
        if (context == null || userId <= 0) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        final boolean rtl = LocaleController.isRTL;
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final BottomSheet sheet = new BottomSheet(context, false, rp);
        sheet.setBackgroundColorKey(Theme.key_windowBackgroundGray);
        sheet.setApplyBottomPadding(false);

        int bgCard = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int bgPage = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp);
        int dividerColor = Theme.getColor(Theme.key_divider, rp);
        sheet.fixNavigationBar(bgCard);

        TLGen_User u = MessagesController.getInstance(account).getUser(userId);
        if (u == null) {
            u = VeyraScope.findUser(account, userId);
        }
        final String displayName = u != null && !TextUtils.isEmpty(UserObject.getUserName(u))
                ? UserObject.getUserName(u) : ("User " + userId);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bgPage);

        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), Theme.getColor(Theme.key_sheet_scrollUp, rp)));
        root.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 6, 0, 4));

        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(14), dp(4), dp(14), dp(14));
        scroll.addView(content, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        // ---- Hero Radar Card ----
        LinearLayout hero = new LinearLayout(context);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setBackground(Theme.createRadSelectorDrawable(bgCard, Theme.getColor(Theme.key_listSelector, rp), 16, 16));
        hero.setPadding(dp(12), dp(12), dp(14), dp(12));

        RadarAvatarView radar = new RadarAvatarView(context);
        radar.setUser(account, userId, u, displayName);

        LinearLayout heroMeta = new LinearLayout(context);
        heroMeta.setOrientation(LinearLayout.VERTICAL);

        TextView heroName = new TextView(context);
        heroName.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        heroName.setTypeface(AndroidUtilities.bold());
        heroName.setTextColor(black);
        heroName.setSingleLine(true);
        heroName.setEllipsize(TextUtils.TruncateAt.END);
        heroName.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        heroName.setText(Emoji.replaceEmoji(displayName, heroName.getPaint().getFontMetricsInt(), false));
        heroMeta.addView(heroName, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView statusPill = new TextView(context);
        statusPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        statusPill.setTypeface(AndroidUtilities.bold());
        statusPill.setSingleLine(true);
        statusPill.setEllipsize(TextUtils.TruncateAt.END);
        statusPill.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable statusPillBg = new GradientDrawable();
        statusPillBg.setCornerRadius(dp(10));
        statusPill.setBackground(statusPillBg);
        heroMeta.addView(statusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                rtl ? Gravity.RIGHT : Gravity.LEFT, 0, 5, 0, 0));

        Switch masterSwitch = new Switch(context, rp);
        if (rtl) {
            hero.addView(masterSwitch, LayoutHelper.createLinear(37, 20, 0, 0, 10, 0));
            hero.addView(heroMeta, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 10, 0));
            hero.addView(radar, LayoutHelper.createLinear(68, 68));
        } else {
            hero.addView(radar, LayoutHelper.createLinear(68, 68, 0, 0, 10, 0));
            hero.addView(heroMeta, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 10, 0));
            hero.addView(masterSwitch, LayoutHelper.createLinear(37, 20));
        }
        content.addView(hero, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // ---- Notification Permission Banner ----
        if (!VeyraActionWatch.areNotificationsEnabled()) {
            content.addView(VeyraStatsViews.alertBanner(context, VeyraActionLogActivity.COLOR_ORANGE, R.drawable.msg_notifications,
                    "Notifications Disabled",
                    "Allow notifications in Android settings to receive Watcher alerts.",
                    "Open Settings", () -> openAppNotificationSettings(context)),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
        }

        // ---- Presets ----
        content.addView(sectionTitle(context, "Quick Presets", blue),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 6, 14, 6, 6));
        VeyraStatsViews.ChipsRow presetChips = new VeyraStatsViews.ChipsRow(context, rp);
        content.addView(presetChips, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36));

        // ---- Events Card ----
        content.addView(sectionTitle(context, "Events to Watch", blue),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 6, 14, 6, 6));
        LinearLayout eventsCard = new LinearLayout(context);
        eventsCard.setOrientation(LinearLayout.VERTICAL);
        eventsCard.setBackground(roundedBg(bgCard, 16));
        final Switch[] catSwitches = new Switch[VeyraActionWatch.ALL_CATEGORIES.length];
        final Runnable[] refreshRef = new Runnable[1];

        for (int i = 0; i < VeyraActionWatch.ALL_CATEGORIES.length; i++) {
            final int bit = VeyraActionWatch.ALL_CATEGORIES[i];
            String subtitle = VeyraActionWatch.ALL_CATEGORY_SUBTITLES[i];
            if ((bit == VeyraActionWatch.WATCH_ONLINE || bit == VeyraActionWatch.WATCH_OFFLINE) && !VeyraUIConfig.actionLogOnline) {
                subtitle = subtitle + " · watched-only tracking";
            } else if (bit == VeyraActionWatch.WATCH_TYPING && !VeyraUIConfig.actionLogTyping) {
                subtitle = subtitle + " · watched-only tracking";
            }
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(14), dp(10));
            row.setBackground(Theme.getSelectorDrawable(false));

            ImageView icon = new ImageView(context);
            GradientDrawable iconBg = new GradientDrawable();
            iconBg.setShape(GradientDrawable.OVAL);
            iconBg.setColor(Theme.multAlpha(CATEGORY_COLORS[i], 0.14f));
            icon.setBackground(iconBg);
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            icon.setPadding(dp(7), dp(7), dp(7), dp(7));
            icon.setImageResource(CATEGORY_ICONS[i]);
            icon.setColorFilter(CATEGORY_COLORS[i], PorterDuff.Mode.SRC_IN);

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView tView = new TextView(context);
            tView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            tView.setTypeface(AndroidUtilities.bold());
            tView.setTextColor(black);
            tView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            tView.setText(VeyraActionWatch.ALL_CATEGORY_TITLES[i]);
            TextView sView = new TextView(context);
            sView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            sView.setTextColor(gray);
            sView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            sView.setText(subtitle);
            texts.addView(tView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            texts.addView(sView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

            Switch sw = new Switch(context, rp);
            catSwitches[i] = sw;

            if (rtl) {
                row.addView(sw, LayoutHelper.createLinear(37, 20, 0, 0, 10, 0));
                row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 12, 0));
                row.addView(icon, LayoutHelper.createLinear(34, 34));
            } else {
                row.addView(icon, LayoutHelper.createLinear(34, 34, 0, 0, 12, 0));
                row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 10, 0));
                row.addView(sw, LayoutHelper.createLinear(37, 20));
            }
            row.setOnClickListener(v -> {
                int current = VeyraActionWatch.getMask(account, userId);
                int next = current == 0 ? bit : (current ^ bit);
                VeyraActionWatch.setMask(account, userId, next);
                refreshRef[0].run();
                if (onChanged != null) onChanged.run();
            });
            eventsCard.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            if (i < VeyraActionWatch.ALL_CATEGORIES.length - 1) {
                View div = new View(context);
                div.setBackgroundColor(dividerColor);
                eventsCard.addView(div, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, rtl ? 14 : 58, 0, rtl ? 58 : 14, 0));
                div.getLayoutParams().height = Math.max(1, dp(0.5f));
            }
        }
        content.addView(eventsCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // ---- Alert Behavior Card ----
        content.addView(sectionTitle(context, "Alert Behavior", blue),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 6, 16, 6, 6));
        LinearLayout behaviorCard = new LinearLayout(context);
        behaviorCard.setOrientation(LinearLayout.VERTICAL);
        behaviorCard.setBackground(roundedBg(bgCard, 16));
        behaviorCard.setPadding(dp(14), dp(12), dp(14), dp(12));

        // 1. Alert Priority
        behaviorCard.addView(fieldLabel(context, "Alert Style", gray), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        LinearLayout modeRow = new LinearLayout(context);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        final TextView[] modeBtns = new TextView[3];
        final int[] modeValues = {VeyraActionWatch.ALERT_URGENT, VeyraActionWatch.ALERT_DEFAULT, VeyraActionWatch.ALERT_SILENT};
        final String[] modeLabels = {"Urgent", "Default", "Silent"};
        final int[] modeAccents = {VeyraActionLogActivity.COLOR_RED, blue, gray};
        for (int i = 0; i < 3; i++) {
            final int modeVal = modeValues[i];
            TextView btn = segmentPill(context, modeLabels[i]);
            btn.setOnClickListener(v -> {
                VeyraActionWatch.setAlertMode(account, userId, modeVal);
                refreshRef[0].run();
                if (onChanged != null) onChanged.run();
            });
            modeBtns[i] = btn;
            modeRow.addView(btn, LayoutHelper.createLinear(0, 36, 1f, i == 0 ? 0 : 4, 0, i == 2 ? 0 : 4, 0));
        }
        behaviorCard.addView(modeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        // 2. Cooldown
        behaviorCard.addView(fieldLabel(context, "Alert Cooldown", gray),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 14, 0, 0));
        VeyraStatsViews.ChipsRow cooldownChips = new VeyraStatsViews.ChipsRow(context, rp);
        if (cooldownChips.getChildCount() > 0) {
            cooldownChips.getChildAt(0).setPadding(0, 0, 0, 0);
        }
        behaviorCard.addView(cooldownChips, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36, 0, 6, 0, 0));
        TextView cdHint = new TextView(context);
        cdHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        cdHint.setTextColor(gray);
        cdHint.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        cdHint.setText("Critical alerts (chat cleared or account deleted) always notify immediately.");
        behaviorCard.addView(cdHint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

        // 3. Tap Target
        behaviorCard.addView(fieldLabel(context, "When Notification Tapped", gray),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 14, 0, 0));
        LinearLayout tapRow = new LinearLayout(context);
        tapRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView tapObsBtn = segmentPill(context, "Open Observation");
        TextView tapChatBtn = segmentPill(context, "Open Chat");
        tapObsBtn.setOnClickListener(v -> {
            VeyraActionWatch.setTapTarget(account, userId, VeyraActionWatch.TAP_OBSERVATION);
            refreshRef[0].run();
            if (onChanged != null) onChanged.run();
        });
        tapChatBtn.setOnClickListener(v -> {
            VeyraActionWatch.setTapTarget(account, userId, VeyraActionWatch.TAP_CHAT);
            refreshRef[0].run();
            if (onChanged != null) onChanged.run();
        });
        tapRow.addView(tapObsBtn, LayoutHelper.createLinear(0, 36, 1f, 0, 0, 4, 0));
        tapRow.addView(tapChatBtn, LayoutHelper.createLinear(0, 36, 1f, 4, 0, 0, 0));
        behaviorCard.addView(tapRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        // 4. Snooze
        behaviorCard.addView(fieldLabel(context, "Snooze Alerts", gray),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 14, 0, 0));
        LinearLayout snoozeRow = new LinearLayout(context);
        snoozeRow.setOrientation(LinearLayout.HORIZONTAL);
        behaviorCard.addView(snoozeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        // 5. Custom Note / Label
        View noteDiv = new View(context);
        noteDiv.setBackgroundColor(dividerColor);
        behaviorCard.addView(noteDiv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 14, 0, 8));
        noteDiv.getLayoutParams().height = Math.max(1, dp(0.5f));

        LinearLayout noteRow = new LinearLayout(context);
        noteRow.setOrientation(LinearLayout.HORIZONTAL);
        noteRow.setGravity(Gravity.CENTER_VERTICAL);
        noteRow.setPadding(dp(4), dp(8), dp(4), dp(8));
        noteRow.setBackground(Theme.getSelectorDrawable(false));
        TextView noteLabel = new TextView(context);
        noteLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        noteLabel.setTextColor(black);
        noteLabel.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        noteLabel.setText("Tag / Note");
        TextView noteValue = new TextView(context);
        noteValue.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        noteValue.setSingleLine(true);
        noteValue.setEllipsize(TextUtils.TruncateAt.END);
        if (rtl) {
            noteRow.addView(noteValue, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
            noteRow.addView(noteLabel, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        } else {
            noteRow.addView(noteLabel, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            noteRow.addView(noteValue, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
        }
        noteRow.setOnClickListener(v -> showNoteDialog(fragment, account, userId, () -> {
            refreshRef[0].run();
            if (onChanged != null) onChanged.run();
        }));
        behaviorCard.addView(noteRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        content.addView(behaviorCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // ---- Sticky Footer Button ----
        View footerDivider = new View(context);
        footerDivider.setBackgroundColor(dividerColor);
        root.addView(footerDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
        footerDivider.getLayoutParams().height = Math.max(1, dp(0.5f));

        FrameLayout footer = new FrameLayout(context);
        footer.setBackgroundColor(bgCard);
        footer.setPadding(dp(16), dp(10), dp(16), dp(12));
        ButtonWithCounterView doneBtn = new ButtonWithCounterView(context, rp).setRound();
        footer.addView(doneBtn, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48));
        root.addView(footer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // ---- Live State Binder ----
        refreshRef[0] = () -> {
            int mask = VeyraActionWatch.getMask(account, userId);
            boolean active = mask != 0;
            boolean pausedGlobal = VeyraActionWatch.isGloballyPaused();
            long snoozeUntil = VeyraActionWatch.getSnoozeUntilMs(account, userId);
            boolean snoozed = snoozeUntil > 0;

            masterSwitch.setChecked(active, true);
            if (!active) {
                radar.setState(RadarAvatarView.STATE_OFF);
                statusPill.setText("Watcher Off");
                statusPill.setTextColor(gray);
                statusPillBg.setColor(Theme.multAlpha(gray, 0.14f));
            } else if (pausedGlobal) {
                radar.setState(RadarAvatarView.STATE_PAUSED);
                statusPill.setText("Paused globally · " + VeyraActionWatch.formatUntilTime(VeyraActionWatch.getGlobalPauseUntilMs()));
                statusPill.setTextColor(VeyraActionLogActivity.COLOR_ORANGE);
                statusPillBg.setColor(Theme.multAlpha(VeyraActionLogActivity.COLOR_ORANGE, 0.16f));
            } else if (snoozed) {
                radar.setState(RadarAvatarView.STATE_PAUSED);
                statusPill.setText("Snoozed · " + VeyraActionWatch.formatUntilTime(snoozeUntil));
                statusPill.setTextColor(VeyraActionLogActivity.COLOR_ORANGE);
                statusPillBg.setColor(Theme.multAlpha(VeyraActionLogActivity.COLOR_ORANGE, 0.16f));
            } else {
                radar.setState(RadarAvatarView.STATE_ACTIVE);
                int count = Integer.bitCount(mask & VeyraActionWatch.WATCH_ALL_EXTENDED);
                String note = VeyraActionWatch.getNote(account, userId);
                String pillText = "Watching · " + count + (count == 1 ? " rule" : " rules") + (TextUtils.isEmpty(note) ? "" : " · " + note);
                statusPill.setText(pillText);
                statusPill.setTextColor(VeyraActionLogActivity.COLOR_GREEN);
                statusPillBg.setColor(Theme.multAlpha(VeyraActionLogActivity.COLOR_GREEN, 0.16f));
            }

            // Presets
            presetChips.set(VeyraActionWatch.PRESET_MASKS, VeyraActionWatch.PRESET_NAMES, active ? mask : -1, presetMask -> {
                VeyraActionWatch.setMask(account, userId, presetMask);
                refreshRef[0].run();
                if (onChanged != null) onChanged.run();
            });

            // Category switches
            int displayMask = active ? mask : VeyraActionWatch.getSavedMask(account, userId);
            eventsCard.setAlpha(active ? 1f : 0.62f);
            for (int i = 0; i < catSwitches.length; i++) {
                catSwitches[i].setChecked((displayMask & VeyraActionWatch.ALL_CATEGORIES[i]) != 0, true);
            }

            // Alert style buttons
            behaviorCard.setAlpha(active ? 1f : 0.62f);
            int curMode = VeyraActionWatch.getAlertMode(account, userId);
            for (int i = 0; i < 3; i++) {
                styleSegmentPill(modeBtns[i], curMode == modeValues[i], modeAccents[i], black);
            }

            // Cooldown
            cooldownChips.set(VeyraActionWatch.COOLDOWN_OPTIONS, VeyraActionWatch.COOLDOWN_LABELS,
                    VeyraActionWatch.getCooldownSec(account, userId), sec -> {
                        VeyraActionWatch.setCooldownSec(account, userId, sec);
                        refreshRef[0].run();
                        if (onChanged != null) onChanged.run();
                    });

            // Tap target
            int tap = VeyraActionWatch.getTapTarget(account, userId);
            styleSegmentPill(tapObsBtn, tap == VeyraActionWatch.TAP_OBSERVATION, blue, black);
            styleSegmentPill(tapChatBtn, tap == VeyraActionWatch.TAP_CHAT, blue, black);

            // Snooze buttons
            snoozeRow.removeAllViews();
            if (snoozed) {
                TextView resumeBtn = segmentPill(context, "Resume Alerts");
                styleSegmentPill(resumeBtn, true, VeyraActionLogActivity.COLOR_GREEN, black);
                resumeBtn.setOnClickListener(v -> {
                    VeyraActionWatch.setSnoozeUntilMs(account, userId, 0);
                    refreshRef[0].run();
                    if (onChanged != null) onChanged.run();
                });
                snoozeRow.addView(resumeBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36));
            } else {
                String[] sLabels = {"1 hour", "4 hours", "Tomorrow"};
                long[] sTargets = {
                        System.currentTimeMillis() + 3_600_000L,
                        System.currentTimeMillis() + 4 * 3_600_000L,
                        tomorrowMorningMs()
                };
                for (int i = 0; i < 3; i++) {
                    final long until = sTargets[i];
                    TextView b = segmentPill(context, sLabels[i]);
                    styleSegmentPill(b, false, VeyraActionLogActivity.COLOR_ORANGE, black);
                    b.setOnClickListener(v -> {
                        if (!VeyraActionWatch.isWatched(account, userId)) {
                            VeyraActionWatch.setWatched(account, userId, true);
                        }
                        VeyraActionWatch.setSnoozeUntilMs(account, userId, until);
                        refreshRef[0].run();
                        if (onChanged != null) onChanged.run();
                    });
                    snoozeRow.addView(b, LayoutHelper.createLinear(0, 36, 1f, i == 0 ? 0 : 4, 0, i == 2 ? 0 : 4, 0));
                }
            }

            // Note
            String note = VeyraActionWatch.getNote(account, userId);
            if (TextUtils.isEmpty(note)) {
                noteValue.setText("Add tag…");
                noteValue.setTextColor(gray);
            } else {
                noteValue.setText(note);
                noteValue.setTextColor(blue);
            }

            doneBtn.setText(active ? LocaleController.getString(R.string.Done) : "Start Watching", true);
        };

        hero.setOnClickListener(v -> {
            VeyraActionWatch.setWatched(account, userId, !VeyraActionWatch.isWatched(account, userId));
            refreshRef[0].run();
            if (onChanged != null) onChanged.run();
        });

        doneBtn.setOnClickListener(v -> {
            if (!VeyraActionWatch.isWatched(account, userId)) {
                VeyraActionWatch.setWatched(account, userId, true);
                if (onChanged != null) onChanged.run();
            }
            sheet.dismiss();
        });

        refreshRef[0].run();
        sheet.setCustomView(root);
        fragment.showDialog(sheet);
    }

    // ---- Global Quiet Hours Bottom Sheet ----

    public static void showQuietHours(BaseFragment fragment, Runnable onChanged) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final boolean rtl = LocaleController.isRTL;
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final int bgColor = Theme.getColor(Theme.key_dialogBackground, rp);
        final int black = Theme.getColor(Theme.key_dialogTextBlack, rp);
        final int gray = Theme.getColor(Theme.key_dialogTextGray3, rp);
        final int blue = Theme.getColor(Theme.key_dialogTextBlue2, rp);

        final BottomSheet sheet = new BottomSheet(context, false, rp);
        sheet.fixNavigationBar(bgColor);

        final boolean[] enabled = {VeyraActionWatch.isQuietHoursEnabled()};
        final int[] startMin = {VeyraActionWatch.getQuietStartMinutes()};
        final int[] endMin = {VeyraActionWatch.getQuietEndMinutes()};
        final boolean[] silentMode = {VeyraActionWatch.isQuietDowngradeToSilent()};

        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);

        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), Theme.getColor(Theme.key_sheet_scrollUp, rp)));
        layout.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 2));

        FrameLayout header = new FrameLayout(context);
        TextView title = new TextView(context);
        title.setText("Quiet Hours");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(black);
        title.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        header.addView(title, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL, rtl ? 62 : 22, 0, rtl ? 22 : 62, 0));

        ImageView close = new ImageView(context);
        close.setImageResource(R.drawable.ic_layer_close);
        close.setColorFilter(gray);
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), Theme.RIPPLE_MASK_CIRCLE_20DP));
        close.setContentDescription(LocaleController.getString(R.string.Close));
        close.setOnClickListener(v -> sheet.dismiss());
        header.addView(close, LayoutHelper.createFrame(40, 40,
                (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 10, 0, 10, 0));
        layout.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));

        TextView sub = new TextView(context);
        sub.setText("Silence or suppress Watcher alerts during your quiet hours.");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        sub.setTextColor(gray);
        sub.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        layout.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 0, 22, 12));

        // Master enable row using Telegram's native TextCheckCell
        TextCheckCell toggleCell = new TextCheckCell(context, 16, true, rp);
        toggleCell.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(12), Theme.multAlpha(black, 0.05f), Theme.multAlpha(black, 0.11f)));
        toggleCell.setTextAndCheck("Enable Quiet Hours", enabled[0], false);
        layout.addView(toggleCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 0));

        // Time pickers
        layout.addView(fieldLabel(context, "Schedule", gray),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 14, 22, 6));
        LinearLayout timesRow = new LinearLayout(context);
        timesRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView fromBtn = segmentPill(context, "");
        TextView toBtn = segmentPill(context, "");
        timesRow.addView(fromBtn, LayoutHelper.createLinear(0, 42, 1f, 0, 0, 5, 0));
        timesRow.addView(toBtn, LayoutHelper.createLinear(0, 42, 1f, 5, 0, 0, 0));
        layout.addView(timesRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 0));

        // Behavior
        layout.addView(fieldLabel(context, "During Quiet Hours", gray),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 14, 22, 6));
        LinearLayout modeRow = new LinearLayout(context);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView silentBtn = segmentPill(context, "Deliver Silently");
        TextView suppressBtn = segmentPill(context, "Suppress Alerts");
        modeRow.addView(silentBtn, LayoutHelper.createLinear(0, 38, 1f, 0, 0, 5, 0));
        modeRow.addView(suppressBtn, LayoutHelper.createLinear(0, 38, 1f, 5, 0, 0, 0));
        layout.addView(modeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 0));

        Runnable[] bind = new Runnable[1];
        bind[0] = () -> {
            toggleCell.setChecked(enabled[0]);
            fromBtn.setText("From " + VeyraActionWatch.formatMinutes(startMin[0]));
            toBtn.setText("To " + VeyraActionWatch.formatMinutes(endMin[0]));
            styleSegmentPill(fromBtn, enabled[0], blue, black);
            styleSegmentPill(toBtn, enabled[0], blue, black);
            styleSegmentPill(silentBtn, silentMode[0], blue, black);
            styleSegmentPill(suppressBtn, !silentMode[0], VeyraActionLogActivity.COLOR_ORANGE, black);
            timesRow.setAlpha(enabled[0] ? 1f : 0.5f);
            modeRow.setAlpha(enabled[0] ? 1f : 0.5f);
        };

        toggleCell.setOnClickListener(v -> {
            enabled[0] = !enabled[0];
            bind[0].run();
        });
        fromBtn.setOnClickListener(v -> showTimePickerSheet(fragment, "Start Time", startMin[0], mins -> {
            enabled[0] = true;
            startMin[0] = mins;
            bind[0].run();
        }));
        toBtn.setOnClickListener(v -> showTimePickerSheet(fragment, "End Time", endMin[0], mins -> {
            enabled[0] = true;
            endMin[0] = mins;
            bind[0].run();
        }));
        silentBtn.setOnClickListener(v -> {
            silentMode[0] = true;
            bind[0].run();
        });
        suppressBtn.setOnClickListener(v -> {
            silentMode[0] = false;
            bind[0].run();
        });

        ButtonWithCounterView save = new ButtonWithCounterView(context, rp).setRound();
        save.setText(LocaleController.getString(R.string.Save), false);
        save.setOnClickListener(v -> {
            VeyraActionWatch.setQuietHours(enabled[0], startMin[0], endMin[0], silentMode[0]);
            if (onChanged != null) onChanged.run();
            sheet.dismiss();
        });
        layout.addView(save, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 18, 16, 12));

        bind[0].run();
        sheet.setCustomView(layout);
        fragment.showDialog(sheet);
    }

    // Native Telegram wheel time picker sheet using NumberPicker (matches AlertsCreator.createTimePickerDialog).
    private static void showTimePickerSheet(BaseFragment fragment, String title, int initialMinutes, java.util.function.IntConsumer onPicked) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final int bgColor = Theme.getColor(Theme.key_dialogBackground, rp);
        final int textColor = Theme.getColor(Theme.key_dialogTextBlack, rp);

        BottomSheet timeSheet = new BottomSheet(context, false, rp);
        timeSheet.setApplyBottomPadding(false);
        timeSheet.fixNavigationBar(bgColor);

        int clamped = Math.max(0, Math.min(23 * 60 + 59, initialMinutes));
        int initH = clamped / 60;
        int initM = clamped % 60;

        NumberPicker hourPicker = new NumberPicker(context, rp);
        hourPicker.setAllItemsCount(24);
        hourPicker.setItemCount(5);
        hourPicker.setMinValue(0);
        hourPicker.setMaxValue(23);
        hourPicker.setValue(initH);
        hourPicker.setWrapSelectorWheel(true);
        hourPicker.setTextColor(textColor);
        hourPicker.setGravity(Gravity.RIGHT);
        hourPicker.setTextOffset(-dp(12));
        hourPicker.setFormatter(value -> {
            if (LocaleController.is24HourFormat) {
                return String.format(Locale.US, "%02d", value);
            }
            int h = value % 12;
            if (h == 0) h = 12;
            return String.format(Locale.US, "%02d", h);
        });

        NumberPicker minutePicker = new NumberPicker(context, rp);
        minutePicker.setAllItemsCount(60);
        minutePicker.setItemCount(5);
        minutePicker.setMinValue(0);
        minutePicker.setMaxValue(59);
        minutePicker.setValue(initM);
        minutePicker.setWrapSelectorWheel(true);
        minutePicker.setTextColor(textColor);
        minutePicker.setGravity(Gravity.LEFT);
        minutePicker.setTextOffset(dp(12));
        minutePicker.setFormatter(value -> String.format(Locale.US, "%02d", value));

        LinearLayout wheels = new LinearLayout(context) {
            private final Text colon = new Text(":", 18);
            private boolean isAm;
            private Text ampm;

            @Override
            protected void dispatchDraw(Canvas canvas) {
                colon.draw(canvas, (getWidth() - colon.getCurrentWidth()) / 2f, getHeight() / 2f, textColor, 1f);
                if (!LocaleController.is24HourFormat) {
                    boolean am = (hourPicker.getValue() % 24) < 12;
                    if (ampm == null || isAm != am) {
                        isAm = am;
                        ampm = new Text(am ? "AM" : "PM", 18);
                    }
                    ampm.draw(canvas, getWidth() / 2f + dp(43), getHeight() / 2f + dp(1), textColor, 1f);
                }
                super.dispatchDraw(canvas);
            }
        };
        wheels.setOrientation(LinearLayout.HORIZONTAL);
        wheels.setWeightSum(1f);
        wheels.addView(hourPicker, LayoutHelper.createLinear(0, NumberPicker.DEFAULT_SIZE_PER_COUNT * 5, 0.5f));
        wheels.addView(minutePicker, LayoutHelper.createLinear(0, NumberPicker.DEFAULT_SIZE_PER_COUNT * 5, 0.5f));
        hourPicker.setOnValueChangedListener((picker, oldVal, newVal) -> wheels.invalidate());

        LinearLayout container = new LinearLayout(context) {
            boolean ignoreLayout;

            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                ignoreLayout = true;
                int count = AndroidUtilities.displaySize.x > AndroidUtilities.displaySize.y ? 3 : 5;
                hourPicker.setItemCount(count);
                minutePicker.setItemCount(count);
                hourPicker.getLayoutParams().height = dp(NumberPicker.DEFAULT_SIZE_PER_COUNT) * count;
                minutePicker.getLayoutParams().height = dp(NumberPicker.DEFAULT_SIZE_PER_COUNT) * count;
                ignoreLayout = false;
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }

            @Override
            public void requestLayout() {
                if (!ignoreLayout) {
                    super.requestLayout();
                }
            }
        };
        container.setOrientation(LinearLayout.VERTICAL);

        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), Theme.getColor(Theme.key_sheet_scrollUp, rp)));
        container.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 2));

        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextColor(textColor);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        container.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 8, 22, 4));
        container.addView(wheels, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 8));

        ButtonWithCounterView selectBtn = new ButtonWithCounterView(context, rp).setRound();
        selectBtn.setText(LocaleController.getString(R.string.Select), false);
        selectBtn.setOnClickListener(v -> {
            int mins = hourPicker.getValue() * 60 + minutePicker.getValue();
            timeSheet.dismiss();
            if (onPicked != null) {
                onPicked.accept(mins);
            }
        });
        container.addView(selectBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 8, 16, 12));

        timeSheet.setCustomView(container);
        timeSheet.show();
    }

    // ---- Global Pause / Resume Picker ----

    public static void showGlobalPausePicker(BaseFragment fragment, Runnable onChanged) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        if (VeyraActionWatch.isGloballyPaused()) {
            VeyraActionWatch.setGlobalPauseUntilMs(0);
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, "Watcher resumed", "Alerts for watched people are active again.").show();
            if (onChanged != null) onChanged.run();
            return;
        }
        String[] options = {"Pause for 1 hour", "Pause for 4 hours", "Pause until tomorrow", "Pause until I resume"};
        long[] targets = {
                System.currentTimeMillis() + 3_600_000L,
                System.currentTimeMillis() + 4 * 3_600_000L,
                tomorrowMorningMs(),
                Long.MAX_VALUE
        };
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle("Pause Watcher Alerts");
        builder.setItems(options, (d, which) -> {
            VeyraActionWatch.setGlobalPauseUntilMs(targets[which]);
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, "Watcher paused",
                    "All Watcher alerts muted " + VeyraActionWatch.formatUntilTime(targets[which]) + ".").show();
            if (onChanged != null) onChanged.run();
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    private static void showNoteDialog(BaseFragment fragment, int account, long userId, Runnable onSaved) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        String existing = VeyraActionWatch.getNote(account, userId);

        EditTextBoldCursor edit = new EditTextBoldCursor(context);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        edit.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        edit.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        edit.setHeaderHintColor(Theme.getColor(Theme.key_dialogTextBlue2, rp));
        edit.setTransformHintToHeader(true);
        edit.setSupportRtlHint(true);
        edit.setHintText("Tag or note (e.g. VIP, Work)");
        edit.setSingleLine(true);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        edit.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        edit.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(40)});
        edit.setBackground(null);
        edit.setLineColors(
                Theme.getColor(Theme.key_dialogInputField, rp),
                Theme.getColor(Theme.key_dialogInputFieldActivated, rp),
                Theme.getColor(Theme.key_text_RedBold, rp));
        edit.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        edit.setCursorSize(dp(20));
        edit.setCursorWidth(1.5f);
        edit.setPadding(0, 0, 0, 0);
        if (!TextUtils.isEmpty(existing)) {
            edit.setText(existing);
            edit.setSelection(existing.length());
        }

        FrameLayout wrap = new FrameLayout(context);
        wrap.addView(edit, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 60, Gravity.TOP, 24, 0, 24, 4));

        AlertDialog.Builder builder = new AlertDialog.Builder(context, rp);
        builder.setTitle("Watcher Tag");
        builder.setView(wrap);

        final AlertDialog[] dialogRef = new AlertDialog[1];
        Runnable save = () -> {
            String value = edit.getText() != null ? edit.getText().toString().trim() : "";
            VeyraActionWatch.setNote(account, userId, value);
            AndroidUtilities.hideKeyboard(edit);
            if (dialogRef[0] != null) {
                dialogRef[0].dismiss();
            }
            if (onSaved != null) onSaved.run();
        };

        edit.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                save.run();
                return true;
            }
            return false;
        });

        builder.setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> save.run());
        if (!TextUtils.isEmpty(existing)) {
            builder.setNeutralButton(LocaleController.getString(R.string.Clear), (d, w) -> {
                VeyraActionWatch.setNote(account, userId, "");
                if (onSaved != null) onSaved.run();
            });
        }
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);

        AlertDialog dialog = builder.create();
        dialogRef[0] = dialog;
        dialog.setOnShowListener(d -> {
            edit.requestFocus();
            edit.setSelection(edit.length());
            AndroidUtilities.showKeyboard(edit);
        });
        dialog.show();
    }

    private static long tomorrowMorningMs() {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, 1);
        c.set(Calendar.HOUR_OF_DAY, 8);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static void openAppNotificationSettings(Context context) {
        try {
            Intent intent = new Intent();
            if (Build.VERSION.SDK_INT >= 26) {
                intent.setAction(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
            } else {
                intent.setAction(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                intent.setData(Uri.fromParts("package", context.getPackageName(), null));
            }
            context.startActivity(intent);
        } catch (Throwable ignore) {
        }
    }

    private static TextView sectionTitle(Context context, String text, int color) {
        TextView tv = new TextView(context);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setTextColor(color);
        tv.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        tv.setText(text);
        return tv;
    }

    private static TextView fieldLabel(Context context, String text, int color) {
        TextView tv = new TextView(context);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setTextColor(color);
        tv.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        tv.setText(text);
        return tv;
    }

    private static TextView segmentPill(Context context, String text) {
        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(8), 0, dp(8), 0);
        ScaleStateListAnimator.apply(tv, 0.03f, 1.3f);
        return tv;
    }

    private static void styleSegmentPill(TextView tv, boolean selected, int accent, int textColor) {
        if (selected) {
            tv.setTextColor(accent);
            tv.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    dp(10), Theme.multAlpha(accent, 0.16f), Theme.multAlpha(accent, 0.28f)));
        } else {
            tv.setTextColor(textColor);
            tv.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    dp(10), Theme.multAlpha(textColor, 0.07f), Theme.multAlpha(textColor, 0.14f)));
        }
    }

    // Circular user avatar wrapped in an animated radar pulse when Watcher is live.
    private static final class RadarAvatarView extends FrameLayout {
        static final int STATE_OFF = 0;
        static final int STATE_ACTIVE = 1;
        static final int STATE_PAUSED = 2;

        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pulsePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private ValueAnimator animator;
        private float phase;
        private int state = STATE_OFF;

        RadarAvatarView(Context context) {
            super(context);
            setWillNotDraw(false);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(dp(2));
            pulsePaint.setStyle(Paint.Style.STROKE);
            pulsePaint.setStrokeWidth(dp(1.8f));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(23));
            addView(avatarView, LayoutHelper.createFrame(46, 46, Gravity.CENTER));
        }

        void setUser(int account, long uid, TLGen_User user, String fallback) {
            if (user != null) {
                avatarDrawable.setInfo(account, user);
                avatarView.setForUserOrChat(user, avatarDrawable);
            } else {
                avatarDrawable.setInfo(uid, fallback, null);
                avatarView.setImageDrawable(avatarDrawable);
            }
        }

        void setState(int newState) {
            state = newState;
            if (state == STATE_ACTIVE && isAttachedToWindow()) {
                startPulse();
            } else {
                stopPulse();
            }
            invalidate();
        }

        private void startPulse() {
            if (animator != null) {
                return;
            }
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(2200);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setInterpolator(new LinearInterpolator());
            animator.addUpdateListener(a -> {
                phase = (float) a.getAnimatedValue();
                invalidate();
            });
            animator.start();
        }

        private void stopPulse() {
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (state == STATE_ACTIVE) {
                startPulse();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            stopPulse();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float baseR = dp(25);
            float maxR = Math.min(cx, cy) - dp(1);
            int color = state == STATE_ACTIVE ? VeyraActionLogActivity.COLOR_GREEN
                    : state == STATE_PAUSED ? VeyraActionLogActivity.COLOR_ORANGE
                    : Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText), 0.35f);

            if (state == STATE_ACTIVE) {
                for (int i = 0; i < 2; i++) {
                    float t = (phase + i * 0.5f) % 1f;
                    float r = baseR + (maxR - baseR) * t;
                    float alpha = (1f - t) * 0.45f;
                    pulsePaint.setColor(Theme.multAlpha(color, alpha));
                    canvas.drawCircle(cx, cy, r, pulsePaint);
                }
            }
            ringPaint.setColor(color);
            canvas.drawCircle(cx, cy, baseR, ringPaint);
        }
    }
}
