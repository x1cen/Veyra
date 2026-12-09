package org.telegram.ui;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;
import org.veyra.client.VeyraActionWatch;
import org.veyra.client.VeyraRemovedChats;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.List;

// Veyra: the Settings tab of the Observation screens (a person, a group, a channel). Only what applies to this
// one chat lives here: the per-chat feature switches (the same overrides as Included Chats), watching the
// person, the chat's deleted messages and clearing its log. Settings for every chat stay in Veyra Settings,
// linked at the bottom. Drawn like the Veyra settings screens (rounded cards on the grey background).
public final class VeyraObservationSettings {

    private final BaseFragment fragment;
    private final long dialogId;
    // The person behind a private or secret chat (0 for groups and channels): Watch This Person.
    public long watchUserId;
    public Runnable onChanged;
    public Runnable onWatchRules;
    public Runnable onWatchChanged;
    public Runnable openDeleted;
    public Runnable clearLog;
    public String clearTitle = "Clear Log";
    public String logInfo;

    public final ScrollView view;
    private final LinearLayout layout;

    public VeyraObservationSettings(BaseFragment fragment, Context context, long dialogId) {
        this.fragment = fragment;
        this.dialogId = dialogId;
        view = new ScrollView(context);
        view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        view.setVerticalScrollBarEnabled(false);
        layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(4), AndroidUtilities.dp(14), AndroidUtilities.dp(20));
        view.addView(layout, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
    }

    private int account() {
        return fragment.getCurrentAccount();
    }

    private String watchState() {
        int mask = VeyraActionWatch.getMask(account(), watchUserId);
        if (mask == 0) {
            return "A notification for each new event";
        }
        if ((mask & VeyraActionWatch.WATCH_ALL) == VeyraActionWatch.WATCH_ALL) {
            return "On for every kind of event";
        }
        int n = Integer.bitCount(mask & VeyraActionWatch.WATCH_ALL);
        return "On for " + n + (n == 1 ? " kind of event" : " kinds of events");
    }

    private ArrayList<VeyraSettingsRow> rows() {
        final int account = account();
        ArrayList<VeyraSettingsRow> rows = new ArrayList<>();
        ArrayList<VeyraChatFeaturesSheet.Item> items = VeyraChatFeaturesSheet.items(account, dialogId);
        if (!items.isEmpty()) {
            rows.add(VeyraSettingsRow.header("Features in This Chat"));
            for (int i = 0; i < items.size(); i++) {
                final VeyraChatFeaturesSheet.Item item = items.get(i);
                rows.add(VeyraSettingsRow.toggle(item.title, VeyraChatFeaturesSheet.state(item.scope, account, dialogId),
                        () -> item.scope.isInScope(account, dialogId, true),
                        value -> item.scope.setIncluded(account, dialogId, value), true, this::changed));
            }
            rows.add(VeyraSettingsRow.info("These switches change only this chat. Every chat follows Chat Scopes in Veyra Settings."));
        }
        if (watchUserId > 0 && org.veyra.client.VeyraUIConfig.actionLogEnabled) {
            rows.add(VeyraSettingsRow.header("Notifications"));
            rows.add(VeyraSettingsRow.toggle("Watch This Person", watchState(),
                    () -> VeyraActionWatch.isWatched(account, watchUserId),
                    value -> VeyraActionWatch.setWatched(account, watchUserId, value), true, () -> {
                        if (onWatchChanged != null) {
                            onWatchChanged.run();
                        }
                        refresh();
                    }));
            if (onWatchRules != null) {
                rows.add(VeyraSettingsRow.detail("Notify Me About", this::watchKinds, true, onWatchRules)
                        .enabledWhen(() -> VeyraActionWatch.isWatched(account, watchUserId)));
            }
            rows.add(VeyraSettingsRow.info("A local notification for each new event of the kinds you pick."));
        }
        if (openDeleted != null || clearLog != null) {
            rows.add(VeyraSettingsRow.header("This Chat"));
            if (openDeleted != null) {
                rows.add(VeyraSettingsRow.category(0xFFF2636A, 0xFFD94350, R.drawable.msg_delete, "Deleted Messages", openDeleted));
            }
            if (clearLog != null) {
                rows.add(VeyraSettingsRow.button(clearTitle, true, true, clearLog));
            }
            String info = logInfo;
            if (VeyraRemovedChats.isKept(account, dialogId)) {
                info = (info != null ? info + "\n\n" : "") + "You're no longer in this chat; it stays here read-only.";
            }
            rows.add(info != null ? VeyraSettingsRow.info(info) : VeyraSettingsRow.shadow());
        }
        rows.add(VeyraSettingsRow.header("All Chats"));
        rows.add(VeyraSettingsRow.category(0xFF5BB3F0, 0xFF3A8FDB, R.drawable.msg_settings, "Observation Settings",
                () -> fragment.presentFragment(new VeyraSettingsActivity(VeyraSettingsActivity.SECTION_HISTORY))));
        rows.add(VeyraSettingsRow.category(0xFF9F7AEA, 0xFF7C5ACF, R.drawable.msg_folders, "Chat Scopes",
                () -> fragment.presentFragment(new VeyraScopesActivity())));
        rows.add(VeyraSettingsRow.info("These apply to every chat."));
        return rows;
    }

    private String watchKinds() {
        int mask = VeyraActionWatch.getMask(account(), watchUserId);
        if (mask == 0 || (mask & VeyraActionWatch.WATCH_ALL) == VeyraActionWatch.WATCH_ALL) {
            return "Everything";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < VeyraActionWatch.CATEGORIES.length; i++) {
            if ((mask & VeyraActionWatch.CATEGORIES[i]) != 0) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(VeyraActionWatch.CATEGORY_TITLES[i]);
            }
        }
        return sb.toString();
    }

    private void changed() {
        if (onChanged != null) {
            onChanged.run();
        }
        refresh();
    }

    // Rebuilds the rows (their states and subtitles), keeping the scroll position.
    public void refresh() {
        int scroll = view.getScrollY();
        layout.removeAllViews();
        render(layout, rows());
        view.post(() -> view.scrollTo(0, scroll));
    }

    private static boolean isBreak(VeyraSettingsRow row) {
        return row.type == VeyraSettingsRow.Type.HEADER || row.type == VeyraSettingsRow.Type.SHADOW || row.type == VeyraSettingsRow.Type.INFO;
    }

    // The same look as VeyraSettingsBaseActivity's rows, in a plain LinearLayout.
    static void render(LinearLayout into, List<VeyraSettingsRow> rows) {
        Context context = into.getContext();
        for (int i = 0; i < rows.size(); i++) {
            final VeyraSettingsRow row = rows.get(i);
            View cell;
            switch (row.type) {
                case HEADER: {
                    HeaderCell header = new HeaderCell(context);
                    header.setBackgroundColor(0);
                    header.setText(row.title);
                    cell = header;
                    break;
                }
                case INFO: {
                    TextInfoPrivacyCell info = new TextInfoPrivacyCell(context);
                    info.setBackgroundColor(0);
                    info.setText(row.title);
                    cell = info;
                    break;
                }
                case SHADOW: {
                    ShadowSectionCell shadow = new ShadowSectionCell(context);
                    shadow.setBackgroundColor(0);
                    cell = shadow;
                    break;
                }
                case TOGGLE: {
                    TextCheckCell check = new TextCheckCell(context);
                    boolean on = row.getter != null && row.getter.getAsBoolean();
                    if (row.subtitle != null) {
                        check.setTextAndValueAndCheck(row.title, row.subtitle, on, true, false);
                    } else {
                        check.setTextAndCheck(row.title, on, false);
                    }
                    check.setEnabled(row.isEnabled(), null);
                    check.setOnClickListener(v -> {
                        if (!row.isEnabled() || row.getter == null || row.setter == null) {
                            return;
                        }
                        row.setter.accept(!row.getter.getAsBoolean());
                        check.setChecked(row.getter.getAsBoolean());
                        if (row.onToggled != null) {
                            row.onToggled.run();
                        }
                    });
                    cell = check;
                    break;
                }
                case DETAIL: {
                    TextDetailSettingsCell detail = new TextDetailSettingsCell(context);
                    detail.setMultilineDetail(true);
                    detail.getValueTextView().setMaxLines(2);
                    detail.getValueTextView().setEllipsize(android.text.TextUtils.TruncateAt.END);
                    detail.setTextAndValue(row.title, row.valueSupplier != null ? row.valueSupplier.get() : row.subtitle, false);
                    boolean enabled = row.isEnabled();
                    detail.setEnabled(enabled);
                    detail.getTextView().setAlpha(enabled ? 1f : 0.5f);
                    detail.getValueTextView().setAlpha(enabled ? 1f : 0.5f);
                    cell = detail;
                    break;
                }
                case BUTTON: {
                    TextSettingsCell button = new TextSettingsCell(context);
                    button.setText(row.title, false);
                    button.setTextColor(Theme.getColor(row.redText ? Theme.key_text_RedRegular : Theme.key_windowBackgroundWhiteBlackText));
                    cell = button;
                    break;
                }
                case CATEGORY: {
                    VeyraSettingsBaseActivity.CategoryCell category = new VeyraSettingsBaseActivity.CategoryCell(context);
                    category.set(row.iconColorTop != 0 ? row.iconColorTop : 0xFF4F85F6, row.iconColorBottom != 0 ? row.iconColorBottom : 0xFF3568E8,
                            row.icon, row.title, row.subtitle, false);
                    cell = category;
                    break;
                }
                default:
                    continue;
            }
            if (!isBreak(row)) {
                boolean top = i == 0 || isBreak(rows.get(i - 1));
                boolean bottom = i == rows.size() - 1 || isBreak(rows.get(i + 1));
                cell.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_windowBackgroundWhite),
                        Theme.getColor(Theme.key_listSelector), top ? 14 : 0, bottom ? 14 : 0));
                if (row.type != VeyraSettingsRow.Type.TOGGLE && row.onClick != null) {
                    cell.setOnClickListener(v -> {
                        if (row.isEnabled()) {
                            row.onClick.run();
                        }
                    });
                }
            }
            into.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
    }
}
