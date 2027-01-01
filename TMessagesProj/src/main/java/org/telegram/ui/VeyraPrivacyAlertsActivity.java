package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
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
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.veyra.client.VeyraPrivacyRadar;

import java.util.ArrayList;
import java.util.List;

/**
 * Telegram-native Security & Privacy Alerts feed showing detected exposures of the user's
 * phone number, numeric ID, mentions, forwarded messages, login/phishing risks, and custom
 * watched keywords, with one-tap jump-to-message, dismiss, and ignore actions.
 */
public class VeyraPrivacyAlertsActivity extends BaseFragment implements VeyraPrivacyRadar.Listener {

    private static final int MENU_SETTINGS = 1;
    private static final int MENU_MORE = 2;
    private static final int SUB_MARK_ALL_READ = 10;
    private static final int SUB_CLEAR_ALL = 11;

    private static final int FILTER_ALL = 0;
    private static final int FILTER_HIGH = 1;
    private static final int FILTER_UNREAD = 2;

    private RecyclerListView listView;
    private Adapter adapter;
    private final List<VeyraPrivacyRadar.AlertEntry> allAlerts = new ArrayList<>();
    private final List<VeyraPrivacyRadar.AlertEntry> visibleAlerts = new ArrayList<>();
    private int activeFilter = FILTER_ALL;

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        VeyraPrivacyRadar.addListener(this);
        reloadAlerts();
        return true;
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        VeyraPrivacyRadar.removeListener(this);
    }

    @Override
    public void onResume() {
        super.onResume();
        reloadAlerts();
    }

    @Override
    public void onPrivacyAlertsChanged(int account) {
        if (account == currentAccount) {
            reloadAlerts();
        }
    }

    private void reloadAlerts() {
        VeyraPrivacyRadar.loadAlerts(currentAccount, list -> {
            allAlerts.clear();
            allAlerts.addAll(list);
            applyFilter();
        });
    }

    private void applyFilter() {
        visibleAlerts.clear();
        for (int i = 0; i < allAlerts.size(); i++) {
            VeyraPrivacyRadar.AlertEntry e = allAlerts.get(i);
            if (activeFilter == FILTER_HIGH && e.severity < VeyraPrivacyRadar.SEVERITY_HIGH) {
                continue;
            }
            if (activeFilter == FILTER_UNREAD && e.read) {
                continue;
            }
            visibleAlerts.add(e);
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Security & Privacy Alerts");

        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem settingsItem = menu.addItem(MENU_SETTINGS, R.drawable.msg_settings);
        settingsItem.setContentDescription("Alert Rules & Ignore List");

        ActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other);
        moreItem.addSubItem(SUB_MARK_ALL_READ, R.drawable.msg_markread, "Mark All Reviewed");
        moreItem.addSubItem(SUB_CLEAR_ALL, R.drawable.msg_delete, "Clear Alert History");

        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_SETTINGS) {
                    presentFragment(new VeyraPrivacyAlertSettingsActivity());
                } else if (id == SUB_MARK_ALL_READ) {
                    VeyraPrivacyRadar.markAllRead(currentAccount);
                    BulletinFactory.of(VeyraPrivacyAlertsActivity.this)
                            .createSimpleBulletin(R.raw.contact_check, "All alerts marked reviewed")
                            .show();
                } else if (id == SUB_CLEAR_ALL) {
                    confirmClearAll();
                }
            }
        });

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        fragmentView = root;

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        root.addView(container, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        // Filter chip bar
        LinearLayout filterBar = new LinearLayout(context);
        filterBar.setOrientation(LinearLayout.HORIZONTAL);
        filterBar.setGravity(Gravity.CENTER_VERTICAL);
        filterBar.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(8));
        filterBar.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        TextView[] chips = new TextView[3];
        String[] chipLabels = {"All", "High Risk", "Unread"};
        Runnable refreshChips = () -> {
            for (int i = 0; i < chips.length; i++) {
                boolean selected = activeFilter == i;
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(AndroidUtilities.dp(16));
                bg.setColor(selected
                        ? Theme.getColor(Theme.key_featuredStickers_addButton)
                        : Theme.getColor(Theme.key_windowBackgroundGray));
                chips[i].setBackground(bg);
                chips[i].setTextColor(selected
                        ? Theme.getColor(Theme.key_featuredStickers_buttonText)
                        : Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            }
        };
        for (int i = 0; i < 3; i++) {
            final int filterId = i;
            TextView chip = new TextView(context);
            chip.setText(chipLabels[i]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            chip.setTypeface(AndroidUtilities.bold());
            chip.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(6), AndroidUtilities.dp(14), AndroidUtilities.dp(6));
            chip.setOnClickListener(v -> {
                activeFilter = filterId;
                refreshChips.run();
                applyFilter();
            });
            chips[i] = chip;
            filterBar.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
        }
        refreshChips.run();
        container.addView(filterBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(adapter = new Adapter(context));
        listView.setOnItemClickListener((view, position) -> {
            if (visibleAlerts.isEmpty()) {
                if (position == 1) {
                    presentFragment(new VeyraPrivacyAlertSettingsActivity());
                }
                return;
            }
            if (position >= 0 && position < visibleAlerts.size()) {
                showAlertActions(visibleAlerts.get(position));
            }
        });
        container.addView(listView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        return fragmentView;
    }

    private void confirmClearAll() {
        if (getParentActivity() == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(getParentActivity());
        b.setTitle("Clear Alert History");
        b.setMessage("Remove all recorded privacy and security alerts for this account?");
        b.setPositiveButton(LocaleController.getString(R.string.Clear), (d, w) -> {
            VeyraPrivacyRadar.clearAllAlerts(currentAccount);
            BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Alert history cleared").show();
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = b.create();
        showDialog(dialog);
        TextView btn = (TextView) dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        if (btn != null) {
            btn.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    private void showAlertActions(VeyraPrivacyRadar.AlertEntry entry) {
        if (getParentActivity() == null || entry == null) return;
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        if (entry.dialogId != 0) {
            labels.add("Open Message in Chat");
            actions.add(() -> openAlertInChat(entry));
        }
        if (!entry.read) {
            labels.add("Mark as Reviewed");
            actions.add(() -> VeyraPrivacyRadar.markRead(currentAccount, entry.id));
        }
        labels.add("Dismiss Alert");
        actions.add(() -> VeyraPrivacyRadar.dismissAlert(currentAccount, entry.id));

        if (entry.dialogId != 0) {
            labels.add("Ignore This Chat");
            actions.add(() -> {
                VeyraPrivacyRadar.setChatIgnored(currentAccount, entry.dialogId, true);
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Chat added to ignore list").show();
            });
        }
        if (entry.senderId > 0) {
            labels.add("Ignore This Sender");
            actions.add(() -> {
                VeyraPrivacyRadar.setSenderIgnored(currentAccount, entry.senderId, true);
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Sender added to ignore list").show();
            });
        }
        labels.add("Mute \"" + VeyraPrivacyRadar.typeDisplayName(entry.type) + "\"");
        actions.add(() -> {
            VeyraPrivacyRadar.setTypeEnabled(currentAccount, entry.type, false);
            VeyraPrivacyRadar.markRead(currentAccount, entry.id);
            BulletinFactory.of(this)
                    .createSimpleBulletin(R.raw.info, VeyraPrivacyRadar.typeDisplayName(entry.type) + " muted")
                    .show();
        });

        AlertDialog.Builder b = new AlertDialog.Builder(getParentActivity());
        b.setTitle(entry.title);
        b.setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
            if (which >= 0 && which < actions.size()) {
                actions.get(which).run();
            }
        });
        showDialog(b.create());
    }

    private void openAlertInChat(VeyraPrivacyRadar.AlertEntry entry) {
        VeyraPrivacyRadar.markRead(currentAccount, entry.id);
        Bundle args = new Bundle();
        if (DialogObject.isUserDialog(entry.dialogId)) {
            args.putLong("user_id", entry.dialogId);
        } else if (DialogObject.isChatDialog(entry.dialogId)) {
            args.putLong("chat_id", -entry.dialogId);
        } else {
            return;
        }
        if (entry.messageId > 0) {
            args.putInt("message_id", entry.messageId);
        }
        presentFragment(new ChatActivity(args));
    }

    private static String formatRelativeTime(int dateSec) {
        long diff = Math.max(0L, System.currentTimeMillis() / 1000L - dateSec);
        if (diff < 60) return "just now";
        if (diff < 3600) return (diff / 60) + "m ago";
        if (diff < 86400) return (diff / 3600) + "h ago";
        return LocaleController.getInstance().getFormatterDayMonth().format(new java.util.Date(dateSec * 1000L));
    }

    private class Adapter extends RecyclerListView.SelectionAdapter {
        private static final int TYPE_ALERT = 0;
        private static final int TYPE_EMPTY = 1;
        private static final int TYPE_RULES_BTN = 2;
        private static final int TYPE_SHADOW = 3;

        private final Context context;

        Adapter(Context context) {
            this.context = context;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int t = holder.getItemViewType();
            return t == TYPE_ALERT || t == TYPE_RULES_BTN;
        }

        @Override
        public int getItemCount() {
            if (visibleAlerts.isEmpty()) {
                return 3; // Empty state + Configure Rules button + bottom shadow
            }
            return visibleAlerts.size() + 1;
        }

        @Override
        public int getItemViewType(int position) {
            if (visibleAlerts.isEmpty()) {
                if (position == 0) return TYPE_EMPTY;
                if (position == 1) return TYPE_RULES_BTN;
                return TYPE_SHADOW;
            }
            return position < visibleAlerts.size() ? TYPE_ALERT : TYPE_SHADOW;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v;
            if (viewType == TYPE_ALERT) {
                v = new AlertRowCell(context);
            } else if (viewType == TYPE_EMPTY) {
                v = buildEmptyState(context);
            } else if (viewType == TYPE_RULES_BTN) {
                TextSettingsCell cell = new TextSettingsCell(context);
                cell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                cell.setText("Configure Alert Rules & Ignore List", false);
                cell.getTextView().setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
                v = cell;
            } else {
                v = new ShadowSectionCell(context);
            }
            v.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (holder.getItemViewType() == TYPE_ALERT && position < visibleAlerts.size()) {
                AlertRowCell cell = (AlertRowCell) holder.itemView;
                cell.bind(visibleAlerts.get(position), position < visibleAlerts.size() - 1);
            }
        }
    }

    private View buildEmptyState(Context context) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        box.setPadding(AndroidUtilities.dp(28), AndroidUtilities.dp(36), AndroidUtilities.dp(28), AndroidUtilities.dp(28));

        ImageView icon = new ImageView(context);
        icon.setImageResource(R.drawable.outline_shield_check);
        icon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGreenText), PorterDuff.Mode.SRC_IN));
        box.addView(icon, LayoutHelper.createLinear(56, 56, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        TextView title = new TextView(context);
        title.setText(activeFilter == FILTER_ALL ? "No Security Alerts" : "No Matching Alerts");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        box.addView(title, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 6));

        TextView sub = new TextView(context);
        sub.setText("Veyra automatically watches for exposed phone numbers, User IDs, mentions, forwarded messages, and phishing risks. The top-bar alert icon stays hidden until something needs your attention.");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        sub.setGravity(Gravity.CENTER);
        sub.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        box.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        return box;
    }

    private static final class AlertRowCell extends FrameLayout {
        private final ImageView iconView;
        private final TextView titleView;
        private final TextView timeView;
        private final TextView detailView;
        private final TextView snippetView;
        private final View unreadDot;
        private final Paint dividerPaint = new Paint();
        private boolean needDivider;

        AlertRowCell(Context context) {
            super(context);
            setWillNotDraw(false);
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            setForeground(Theme.getSelectorDrawable(false));
            setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));
            dividerPaint.setColor(Theme.getColor(Theme.key_divider));

            iconView = new ImageView(context);
            iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            addView(iconView, LayoutHelper.createFrame(36, 36, Gravity.LEFT | Gravity.TOP, 0, 2, 0, 0));

            unreadDot = new View(context);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(0xFFE53935);
            unreadDot.setBackground(dotBg);
            addView(unreadDot, LayoutHelper.createFrame(8, 8, Gravity.LEFT | Gravity.TOP, 30, 2, 0, 0));

            LinearLayout col = new LinearLayout(context);
            col.setOrientation(LinearLayout.VERTICAL);
            addView(col, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 48, 0, 0, 0));

            LinearLayout topRow = new LinearLayout(context);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            col.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            topRow.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            timeView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            topRow.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            detailView = new TextView(context);
            detailView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            detailView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            detailView.setMaxLines(2);
            detailView.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(detailView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            snippetView = new TextView(context);
            snippetView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            snippetView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            snippetView.setMaxLines(2);
            snippetView.setEllipsize(TextUtils.TruncateAt.END);
            snippetView.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(6), AndroidUtilities.dp(10), AndroidUtilities.dp(6));
            GradientDrawable snipBg = new GradientDrawable();
            snipBg.setCornerRadius(AndroidUtilities.dp(8));
            snipBg.setColor(Theme.getColor(Theme.key_windowBackgroundGray));
            snippetView.setBackground(snipBg);
            col.addView(snippetView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }

        void bind(VeyraPrivacyRadar.AlertEntry e, boolean divider) {
            this.needDivider = divider;
            boolean high = e.severity >= VeyraPrivacyRadar.SEVERITY_HIGH;
            int accent = high ? 0xFFE53935 : 0xFFF59E0B;

            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor((accent & 0x00FFFFFF) | 0x22000000);
            iconView.setBackground(circle);
            iconView.setImageResource(high ? R.drawable.msg_warning : R.drawable.msg_info);
            iconView.setPadding(AndroidUtilities.dp(7), AndroidUtilities.dp(7), AndroidUtilities.dp(7), AndroidUtilities.dp(7));
            iconView.setColorFilter(new PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_IN));

            unreadDot.setVisibility(e.read ? GONE : VISIBLE);
            titleView.setText(e.title);
            timeView.setText(formatRelativeTime(e.date));
            detailView.setText(e.detail);
            if (!TextUtils.isEmpty(e.snippet)) {
                snippetView.setVisibility(VISIBLE);
                snippetView.setText(e.snippet);
            } else {
                snippetView.setVisibility(GONE);
            }
            setAlpha(e.read ? 0.72f : 1.0f);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (needDivider) {
                canvas.drawLine(AndroidUtilities.dp(64), getMeasuredHeight() - 1, getMeasuredWidth(), getMeasuredHeight() - 1, dividerPaint);
            }
        }
    }
}
