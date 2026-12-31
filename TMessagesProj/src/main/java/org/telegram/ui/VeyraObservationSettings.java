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
            return "Local notifications for chosen events";
        }
        return VeyraActionWatch.summary(account(), watchUserId);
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
            rows.add(VeyraSettingsRow.header("Watcher & Alerts"));
            rows.add(VeyraSettingsRow.toggle("Watch This Person", watchState(),
                    () -> VeyraActionWatch.isWatched(account, watchUserId),
                    value -> VeyraActionWatch.setWatched(account, watchUserId, value), true, () -> {
                        if (onWatchChanged != null) {
                            onWatchChanged.run();
                        }
                        refresh();
                    }));
            if (onWatchRules != null) {
                rows.add(VeyraSettingsRow.detail("Watcher Rules & Alerts", this::watchKinds, true, onWatchRules));
            }
            rows.add(VeyraSettingsRow.info("Choose presets, alert priority, cooldown, snooze, live typing and quiet hours."));
        }
        boolean keptRemoved = VeyraRemovedChats.isKept(account, dialogId);
        if (openDeleted != null || clearLog != null || keptRemoved) {
            if (openDeleted != null || clearLog != null) {
                rows.add(VeyraSettingsRow.header("This Chat"));
                if (openDeleted != null) {
                    rows.add(VeyraSettingsRow.category(0xFFF2636A, 0xFFD94350, R.drawable.msg_delete, "Deleted Messages", openDeleted));
                }
                if (clearLog != null) {
                    rows.add(VeyraSettingsRow.button(clearTitle, true, true, clearLog));
                }
            }
            String info = logInfo;
            if (keptRemoved) {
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
        int account = account();
        int mask = VeyraActionWatch.getMask(account, watchUserId);
        if (mask == 0) {
            return "Configure rules, presets & alert style";
        }
        String preset = VeyraActionWatch.presetName(mask);
        StringBuilder sb = new StringBuilder(preset);
        int mode = VeyraActionWatch.getAlertMode(account, watchUserId);
        if (mode != VeyraActionWatch.ALERT_DEFAULT) {
            sb.append(" · ").append(VeyraActionWatch.alertModeLabel(mode));
        }
        int cd = VeyraActionWatch.getCooldownSec(account, watchUserId);
        if (cd > 0) {
            sb.append(" · ").append(VeyraActionWatch.formatCooldown(cd));
        }
        String note = VeyraActionWatch.getNote(account, watchUserId);
        if (!android.text.TextUtils.isEmpty(note)) {
            sb.append(" · ").append(note);
        }
        return sb.toString();
    }

    private void changed() {
        if (onChanged != null) {
            onChanged.run();
        }
        refresh();
    }

    private List<VeyraSettingsRow> renderedRows;

    // Updates row states/subtitles in place when structure is unchanged (preserving switch animations
    // and scroll position), and rebuilds views only when rows are added or removed.
    public void refresh() {
        ArrayList<VeyraSettingsRow> next = rows();
        if (renderedRows != null && renderedRows.size() == next.size() && layout.getChildCount() == next.size()) {
            boolean sameStructure = true;
            for (int i = 0; i < next.size(); i++) {
                if (renderedRows.get(i).type != next.get(i).type) {
                    sameStructure = false;
                    break;
                }
            }
            if (sameStructure) {
                List<VeyraSettingsRow> prev = renderedRows;
                renderedRows = next;
                updateInPlace(layout, prev, next);
                return;
            }
        }
        int scroll = view.getScrollY();
        renderedRows = next;
        layout.removeAllViews();
        render(layout, next);
        view.post(() -> view.scrollTo(0, scroll));
    }

    private static boolean isBreak(VeyraSettingsRow row) {
        return row.type == VeyraSettingsRow.Type.HEADER || row.type == VeyraSettingsRow.Type.SHADOW || row.type == VeyraSettingsRow.Type.INFO;
    }

    private static void updateInPlace(LinearLayout into, List<VeyraSettingsRow> prevRows, List<VeyraSettingsRow> rows) {
        for (int i = 0; i < rows.size(); i++) {
            final VeyraSettingsRow row = rows.get(i);
            final VeyraSettingsRow prev = prevRows != null && i < prevRows.size() ? prevRows.get(i) : null;
            View cell = into.getChildAt(i);
            boolean bottom = i == rows.size() - 1 || isBreak(rows.get(i + 1));
            boolean divider = !isBreak(row) && !bottom;
            switch (row.type) {
                case HEADER:
                    if (cell instanceof HeaderCell) ((HeaderCell) cell).setText(row.title);
                    break;
                case INFO:
                    if (cell instanceof TextInfoPrivacyCell) ((TextInfoPrivacyCell) cell).setText(row.title);
                    break;
                case TOGGLE:
                    if (cell instanceof TextCheckCell) {
                        TextCheckCell check = (TextCheckCell) cell;
                        boolean on = row.getter != null && row.getter.getAsBoolean();
                        boolean sameLayout = prev != null
                                && android.text.TextUtils.equals(prev.title, row.title)
                                && ((prev.subtitle == null) == (row.subtitle == null));
                        if (sameLayout) {
                            if (row.subtitle != null) {
                                check.getValueTextView().setText(row.subtitle);
                            }
                            if (check.isChecked() != on) {
                                check.setChecked(on);
                            }
                        } else if (row.subtitle != null) {
                            check.setTextAndValueAndCheck(row.title, row.subtitle, on, true, divider);
                        } else {
                            check.setTextAndCheck(row.title, on, divider);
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
                    }
                    break;
                case DETAIL:
                    if (cell instanceof TextDetailSettingsCell) {
                        TextDetailSettingsCell detail = (TextDetailSettingsCell) cell;
                        detail.setTextAndValue(row.title, row.valueSupplier != null ? row.valueSupplier.get() : row.subtitle, divider);
                        boolean enabled = row.isEnabled();
                        detail.setEnabled(enabled);
                        detail.getTextView().setAlpha(enabled ? 1f : 0.5f);
                        detail.getValueTextView().setAlpha(enabled ? 1f : 0.5f);
                        if (row.onClick != null) {
                            detail.setOnClickListener(v -> {
                                if (row.isEnabled()) row.onClick.run();
                            });
                        }
                    }
                    break;
                case BUTTON:
                    if (cell instanceof TextSettingsCell) {
                        TextSettingsCell button = (TextSettingsCell) cell;
                        button.setText(row.title, divider);
                        button.setTextColor(Theme.getColor(row.redText ? Theme.key_text_RedRegular : Theme.key_windowBackgroundWhiteBlackText));
                        if (row.onClick != null) {
                            button.setOnClickListener(v -> {
                                if (row.isEnabled()) row.onClick.run();
                            });
                        }
                    }
                    break;
                case CATEGORY:
                    if (cell instanceof VeyraSettingsBaseActivity.CategoryCell) {
                        ((VeyraSettingsBaseActivity.CategoryCell) cell).set(
                                row.iconColorTop != 0 ? row.iconColorTop : 0xFF4F85F6,
                                row.iconColorBottom != 0 ? row.iconColorBottom : 0xFF3568E8,
                                row.icon, row.title, row.subtitle, divider);
                        if (row.onClick != null) {
                            cell.setOnClickListener(v -> {
                                if (row.isEnabled()) row.onClick.run();
                            });
                        }
                    }
                    break;
                default:
                    break;
            }
        }
    }

    // The same look as VeyraSettingsBaseActivity's rows, in a plain LinearLayout.
    static void render(LinearLayout into, List<VeyraSettingsRow> rows) {
        Context context = into.getContext();
        for (int i = 0; i < rows.size(); i++) {
            final VeyraSettingsRow row = rows.get(i);
            boolean top = !isBreak(row) && (i == 0 || isBreak(rows.get(i - 1)));
            boolean bottom = !isBreak(row) && (i == rows.size() - 1 || isBreak(rows.get(i + 1)));
            boolean divider = !isBreak(row) && !bottom;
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
                        check.setTextAndValueAndCheck(row.title, row.subtitle, on, true, divider);
                    } else {
                        check.setTextAndCheck(row.title, on, divider);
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
                    detail.setTextAndValue(row.title, row.valueSupplier != null ? row.valueSupplier.get() : row.subtitle, divider);
                    boolean enabled = row.isEnabled();
                    detail.setEnabled(enabled);
                    detail.getTextView().setAlpha(enabled ? 1f : 0.5f);
                    detail.getValueTextView().setAlpha(enabled ? 1f : 0.5f);
                    cell = detail;
                    break;
                }
                case BUTTON: {
                    TextSettingsCell button = new TextSettingsCell(context);
                    button.setText(row.title, divider);
                    button.setTextColor(Theme.getColor(row.redText ? Theme.key_text_RedRegular : Theme.key_windowBackgroundWhiteBlackText));
                    cell = button;
                    break;
                }
                case CATEGORY: {
                    VeyraSettingsBaseActivity.CategoryCell category = new VeyraSettingsBaseActivity.CategoryCell(context);
                    category.set(row.iconColorTop != 0 ? row.iconColorTop : 0xFF4F85F6, row.iconColorBottom != 0 ? row.iconColorBottom : 0xFF3568E8,
                            row.icon, row.title, row.subtitle, divider);
                    cell = category;
                    break;
                }
                default:
                    continue;
            }
            if (!isBreak(row)) {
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
