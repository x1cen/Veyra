package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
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
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.RadioColorCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.List;
import org.telegram.tlgen.*;

// Veyra: shared base for all categorized Veyra Settings sub-screens
// (Chat List, Composing, Media, Privacy, About, etc). Subclasses only
// need to supply the row list; this class owns the RecyclerView/Adapter
// plumbing, click routing and cell binding so each section stays a
// small declarative list instead of hand-rolled adapter boilerplate.
public abstract class VeyraSettingsBaseActivity extends BaseFragment {

    protected RecyclerListView listView;
    protected RowAdapter listAdapter;
    protected List<VeyraSettingsRow> rows = new ArrayList<>();

    protected abstract String getScreenTitle();
    protected abstract List<VeyraSettingsRow> buildRows();

    protected void reloadRows() {
        rows = buildRows();
        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
    }

    // Native Telegram single-choice radio picker dialog (matches PrivacySettingsActivity).
    protected void showSingleChoiceDialog(String title, CharSequence[] labels, int selectedIndex, java.util.function.IntConsumer onSelected) {
        Context context = getParentActivity();
        if (context == null || labels == null || labels.length == 0) {
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        AlertDialog.Builder builder = new AlertDialog.Builder(context, rp);
        builder.setTitle(title);

        LinearLayout linearLayout = new LinearLayout(context);
        linearLayout.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            RadioColorCell cell = new RadioColorCell(context, rp);
            cell.setPadding(AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4), 0);
            cell.setBackground(Theme.getSelectorDrawable(false));
            cell.setCheckColor(Theme.getColor(Theme.key_dialogRadioBackground, rp), Theme.getColor(Theme.key_dialogRadioBackgroundChecked, rp));
            cell.setTextAndValue(labels[i], index == selectedIndex);
            cell.setOnClickListener(v -> {
                Runnable dismiss = builder.getDismissRunnable();
                if (dismiss != null) {
                    dismiss.run();
                }
                if (onSelected != null) {
                    onSelected.accept(index);
                }
            });
            linearLayout.addView(cell);
        }
        builder.setView(linearLayout);
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        rows = buildRows();
        return true;
    }

    @Override
    public void onResume() {
        super.onResume();
        // Veyra: rebuild rows whenever this screen becomes visible again,
        // e.g. after popping back from a sub-screen (Settings Lock setup,
        // online-mode picker, etc). Without this, rows that were built
        // once in onFragmentCreate() keep showing stale state (an applied
        // change is saved correctly but the row/label/button visibility
        // only catches up after fully leaving and re-entering Settings).
        reloadRows();
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(getScreenTitle());
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        fragmentView = new FrameLayout(context);
        FrameLayout frameLayout = (FrameLayout) fragmentView;
        frameLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        listView.setItemAnimator(new DefaultItemAnimator());
        listView.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), AndroidUtilities.dp(16));
        listView.setClipToPadding(false);
        frameLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listAdapter = new RowAdapter(context);
        listView.setAdapter(listAdapter);

        listView.setOnItemClickListener((view, position, x, y) -> {
            if (position < 0 || position >= rows.size()) {
                return;
            }
            VeyraSettingsRow row = rows.get(position);
            if (!row.isEnabled()) {
                return;
            }
            if (row.type == VeyraSettingsRow.Type.TOGGLE && row.getter != null && row.setter != null) {
                if (row.onClick != null) {
                    boolean isRightSide = LocaleController.isRTL ? x <= AndroidUtilities.dp(76) : x >= view.getMeasuredWidth() - AndroidUtilities.dp(76);
                    if (isRightSide) {
                        boolean newVal = !row.getter.getAsBoolean();
                        row.setter.accept(newVal);
                        if (view instanceof TextCheckCell) {
                            ((TextCheckCell) view).setChecked(row.getter.getAsBoolean());
                        }
                        if (row.onToggled != null) {
                            row.onToggled.run();
                        }
                    } else {
                        row.onClick.run();
                    }
                } else {
                    boolean newVal = !row.getter.getAsBoolean();
                    row.setter.accept(newVal);
                    if (view instanceof TextCheckCell) {
                        ((TextCheckCell) view).setChecked(row.getter.getAsBoolean());
                    }
                    if (row.onToggled != null) {
                        row.onToggled.run();
                    }
                }
            } else if (row.onClick != null) {
                row.onClick.run();
            }
        });

        return fragmentView;
    }

    private static boolean isSectionBreak(VeyraSettingsRow row) {
        return row.type == VeyraSettingsRow.Type.HEADER || row.type == VeyraSettingsRow.Type.SHADOW || row.type == VeyraSettingsRow.Type.INFO;
    }

    protected class RowAdapter extends RecyclerListView.SelectionAdapter {

        private final Context mContext;

        public RowAdapter(Context context) {
            mContext = context;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int position = holder.getAdapterPosition();
            if (position < 0 || position >= rows.size()) {
                return false;
            }
            VeyraSettingsRow r = rows.get(position);
            if (!r.isEnabled()) {
                return false;
            }
            VeyraSettingsRow.Type type = r.type;
            return type == VeyraSettingsRow.Type.TOGGLE || type == VeyraSettingsRow.Type.DETAIL ||
                    type == VeyraSettingsRow.Type.BUTTON || type == VeyraSettingsRow.Type.CATEGORY || type == VeyraSettingsRow.Type.CHAT;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Theme.ResourcesProvider rp = getResourceProvider();
            View view;
            switch (viewType) {
                case 1:
                    HeaderCell headerCell = new HeaderCell(mContext, rp);
                    headerCell.setBackgroundColor(0);
                    view = headerCell;
                    break;
                case 2:
                    view = new TextCheckCell(mContext, rp);
                    break;
                case 3:
                    view = new TextSettingsCell(mContext, rp);
                    break;
                case 4: {
                    // Long values wrap to a second line (ellipsized after that) instead of running past the edge.
                    TextDetailSettingsCell detail = new TextDetailSettingsCell(mContext);
                    detail.setMultilineDetail(true);
                    detail.getValueTextView().setMaxLines(2);
                    detail.getValueTextView().setEllipsize(android.text.TextUtils.TruncateAt.END);
                    view = detail;
                    break;
                }
                case 5:
                    view = new CategoryCell(mContext);
                    break;
                case 6:
                    view = new CacheControlActivity.UserCell(mContext, rp);
                    break;
                case 7:
                    view = new TabsCell(mContext);
                    break;
                case 8: {
                    TextInfoPrivacyCell infoCell = new TextInfoPrivacyCell(mContext, rp);
                    infoCell.setBackgroundColor(0);
                    view = infoCell;
                    break;
                }
                default:
                    view = new ShadowSectionCell(mContext, rp);
                    break;
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (position < 0 || position >= rows.size()) {
                return;
            }
            VeyraSettingsRow row = rows.get(position);

            if (row.type == VeyraSettingsRow.Type.INFO) {
                ((TextInfoPrivacyCell) holder.itemView).setText(row.title);
            } else if (row.type != VeyraSettingsRow.Type.HEADER && row.type != VeyraSettingsRow.Type.SHADOW) {
                boolean isTop = (position == 0 || isSectionBreak(rows.get(position - 1)));
                boolean isBottom = (position == rows.size() - 1 || isSectionBreak(rows.get(position + 1)));

                int topRad = isTop ? 14 : 0;
                int bottomRad = isBottom ? 14 : 0;
                boolean needDivider = false;

                int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite);
                int selColor = Theme.getColor(Theme.key_listSelector);
                holder.itemView.setBackground(Theme.createRadSelectorDrawable(bgColor, selColor, topRad, bottomRad));
                // Disabled rows look like Telegram's: only the content is dimmed (50%), never the card behind it.
                holder.itemView.setAlpha(1.0f);

                switch (holder.getItemViewType()) {
                    case 2: {
                        TextCheckCell checkCell = (TextCheckCell) holder.itemView;
                        boolean checked = row.getter != null && row.getter.getAsBoolean();
                        if (row.subtitle != null) {
                            checkCell.setTextAndValueAndCheck(row.title, row.subtitle, checked, true, needDivider);
                        } else {
                            checkCell.setTextAndCheck(row.title, checked, needDivider);
                        }
                        checkCell.setEnabled(row.isEnabled(), null);
                        break;
                    }
                    case 3: {
                        TextSettingsCell textCell = (TextSettingsCell) holder.itemView;
                        textCell.setText(row.title, needDivider);
                        boolean enabled = row.isEnabled();
                        textCell.setTextColor(Theme.getColor(row.redText ? Theme.key_text_RedRegular : Theme.key_windowBackgroundWhiteBlackText));
                        textCell.setEnabled(enabled, null);
                        break;
                    }
                    case 4: {
                        TextDetailSettingsCell detailCell = (TextDetailSettingsCell) holder.itemView;
                        String value = row.valueSupplier != null ? row.valueSupplier.get() : row.subtitle;
                        detailCell.setTextAndValue(row.title, value, needDivider);
                        boolean enabled = row.isEnabled();
                        detailCell.setEnabled(enabled);
                        detailCell.getTextView().setAlpha(enabled ? 1.0f : 0.5f);
                        detailCell.getValueTextView().setAlpha(enabled ? 1.0f : 0.5f);
                        break;
                    }
                    case 5: {
                        CategoryCell catCell = (CategoryCell) holder.itemView;
                        int cTop = row.iconColorTop != 0 ? row.iconColorTop : 0xFF4F85F6;
                        int cBot = row.iconColorBottom != 0 ? row.iconColorBottom : 0xFF3568E8;
                        catCell.set(cTop, cBot, row.icon, row.title, row.subtitle, needDivider);
                        boolean enabled = row.isEnabled();
                        catCell.setEnabled(enabled);
                        break;
                    }
                    case 6: {
                        CacheControlActivity.UserCell userCell = (CacheControlActivity.UserCell) holder.itemView;
                        org.telegram.ui.Components.BackupImageView imageView = userCell.getImageView();
                        if (row.chatObject != null) {
                            org.telegram.messenger.DialogObject.setDialogPhotoTitle(imageView, row.chatObject);
                        } else {
                            org.telegram.ui.Components.AvatarDrawable avatar = imageView.getAvatarDrawable();
                            avatar.setInfo(row.dialogId, row.title, null);
                            imageView.setForUserOrChat(null, avatar);
                        }
                        boolean forum = row.chatObject instanceof TLGen_Chat && ((TLGen_Chat) row.chatObject).forum;
                        imageView.setRoundRadius(AndroidUtilities.dp(forum ? 12 : 19));
                        userCell.setTextAndValue(row.title, row.subtitle, !isBottom);
                        userCell.setEnabled(row.isEnabled(), null);
                        break;
                    }
                    case 7: {
                        ((TabsCell) holder.itemView).set(row);
                        break;
                    }
                }
            } else if (holder.getItemViewType() == 1) {
                ((HeaderCell) holder.itemView).setText(row.title);
            }
        }

        @Override
        public int getItemViewType(int position) {
            if (position < 0 || position >= rows.size()) {
                return 0;
            }
            switch (rows.get(position).type) {
                case HEADER:
                    return 1;
                case TOGGLE:
                    return 2;
                case BUTTON:
                    return 3;
                case DETAIL:
                    return 4;
                case CATEGORY:
                    return 5;
                case CHAT:
                    return 6;
                case TABS:
                    return 7;
                case INFO:
                    return 8;
                default:
                    return 0;
            }
        }
    }

    // Telegram's own tab strip (as in Storage Usage), used standalone: it animates its indicator and reports
    // the tapped tab. Tabs are only rebuilt when the set of tabs changes, so the selection animation survives
    // the row rebind that follows a tab change.
    public static class TabsCell extends FrameLayout {
        private final org.telegram.ui.Components.ViewPagerFixed.TabsView tabsView;
        private final View divider;
        private String signature;
        private VeyraSettingsRow row;

        public TabsCell(Context context) {
            super(context);
            tabsView = new org.telegram.ui.Components.ViewPagerFixed.TabsView(context, true, 3, null);
            tabsView.setDelegate(new org.telegram.ui.Components.ViewPagerFixed.TabsView.TabsViewDelegate() {
                @Override
                public void onPageSelected(int page, boolean forward) {
                    int id = tabsView.getPageIdByPosition(page);
                    if (row != null && row.onTabSelected != null && id >= 0) {
                        row.selectedTab = id;
                        row.onTabSelected.accept(id);
                    }
                }
            });
            addView(tabsView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP));
            divider = new View(context);
            divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
            addView(divider, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 1f / AndroidUtilities.density, Gravity.BOTTOM));
        }

        public void set(VeyraSettingsRow row) {
            this.row = row;
            divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
            tabsView.updateColors();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < row.tabIds.length; i++) {
                sb.append(row.tabIds[i]).append(':').append(row.tabTitles[i]).append(';');
            }
            String sig = sb.toString();
            if (sig.equals(signature)) {
                return;
            }
            signature = sig;
            tabsView.removeTabs();
            for (int i = 0; i < row.tabIds.length; i++) {
                tabsView.addTab(row.tabIds[i], row.tabTitles[i]);
            }
            tabsView.finishAddingTabs();
            // Jump straight to the selected tab (progress 1 = no animation), e.g. after a tab disappeared.
            tabsView.selectTabWithId(row.selectedTab, 1f);
        }

        // Moves the selection without a tab click, e.g. when the screen switches tabs itself.
        public void select(int id) {
            if (row != null) {
                row.selectedTab = id;
            }
            tabsView.selectTabWithId(id, 1f);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(48), MeasureSpec.EXACTLY));
        }
    }

    public static class CategoryCell extends FrameLayout {
        private final FrameLayout iconLayout;
        private final SettingsActivity.SettingCell.Background iconBackground;
        private final ImageView iconView;
        private final LinearLayout textLayout;
        private final TextView titleView;
        private final TextView subtitleView;
        private final ImageView arrowView;
        private boolean needDivider;

        public CategoryCell(Context context) {
            super(context);

            // Same proportions as Telegram's own settings rows (SettingsActivity.SettingCell):
            // 28dp icon square at 18dp, regular 16dp title, 13dp subtitle, compact 50/58dp rows.
            iconLayout = new FrameLayout(context);
            iconLayout.setBackground(iconBackground = new SettingsActivity.SettingCell.Background());
            addView(iconLayout, LayoutHelper.createFrame(28, 28, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 18, 0, 18, 0));

            iconView = new ImageView(context);
            iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iconView.setColorFilter(new PorterDuffColorFilter(0xffffffff, PorterDuff.Mode.SRC_IN));
            iconLayout.addView(iconView, LayoutHelper.createFrame(24, 24, Gravity.CENTER));

            textLayout = new LinearLayout(context);
            textLayout.setOrientation(LinearLayout.VERTICAL);

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            textLayout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subtitleView = new TextView(context);
            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            subtitleView.setVisibility(GONE);
            // Long subtitles (narrow screens, live values like sizes) wrap to a second line at most and the
            // row grows with them, instead of running past the row's fixed height.
            subtitleView.setMaxLines(2);
            subtitleView.setEllipsize(TextUtils.TruncateAt.END);
            subtitleView.setLineSpacing(AndroidUtilities.dp(1), 1f);
            textLayout.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

            if (LocaleController.isRTL) {
                addView(textLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 44, 0, 64, 0));
            } else {
                addView(textLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 64, 0, 44, 0));
            }

            arrowView = new ImageView(context);
            arrowView.setImageResource(R.drawable.msg_arrowright);
            arrowView.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
            if (LocaleController.isRTL) {
                arrowView.setScaleX(-1.0f);
            }
            addView(arrowView, LayoutHelper.createFrame(24, 24, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 16, 0, 16, 0));

            setWillNotDraw(false);
        }

        public void set(int iconColorTop, int iconColorBottom, int icon, CharSequence title, CharSequence subtitle, boolean divider) {
            iconBackground.setColor(iconColorTop, iconColorBottom);
            iconBackground.setDrawBorder(Theme.isCurrentThemeDark());
            iconLayout.invalidate();
            iconLayout.setVisibility(icon != 0 ? VISIBLE : GONE);
            iconView.setImageResource(icon);
            // Rows without an icon start where Telegram's plain rows start.
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) textLayout.getLayoutParams();
            int start = AndroidUtilities.dp(icon != 0 ? 64 : 21);
            if (LocaleController.isRTL) {
                lp.rightMargin = start;
            } else {
                lp.leftMargin = start;
            }
            // Colors are read on every bind so the cell follows theme switches like Telegram's own cells.
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            arrowView.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));
            titleView.setText(title);
            if (!TextUtils.isEmpty(subtitle)) {
                subtitleView.setText(subtitle);
                subtitleView.setVisibility(VISIBLE);
            } else {
                subtitleView.setVisibility(GONE);
            }
            needDivider = divider;
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY);
            int minHeight = AndroidUtilities.dp(subtitleView.getVisibility() == VISIBLE ? 58 : 50);
            super.onMeasure(width, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            // At least the usual height; taller when the subtitle needs two lines (texts keep 10dp above and below).
            int height = Math.max(minHeight, getMeasuredHeight() + AndroidUtilities.dp(20));
            super.onMeasure(width, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        }

        // Same as Telegram's cells: icon, texts and arrow at 50%, background untouched.
        @Override
        public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            float a = enabled ? 1.0f : 0.5f;
            iconLayout.setAlpha(a);
            titleView.setAlpha(a);
            subtitleView.setAlpha(a);
            arrowView.setAlpha(a);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
        }
    }
}
