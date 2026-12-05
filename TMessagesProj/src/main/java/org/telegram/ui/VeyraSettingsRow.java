package org.telegram.ui;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

// Veyra: generic row model used by VeyraSettingsBaseActivity to render
// categorized, richly-described settings screens without duplicating
// RecyclerView/Adapter boilerplate in every section activity.
public class VeyraSettingsRow {

    public enum Type { HEADER, TOGGLE, DETAIL, BUTTON, SHADOW, CATEGORY, CHAT, TABS, INFO }

    public Type type;
    public String title;
    public String subtitle;
    public Supplier<String> valueSupplier;
    public BooleanSupplier getter;
    public Consumer<Boolean> setter;
    public Runnable onToggled;
    public Runnable onClick;
    public boolean needDivider = true;
    public boolean redText = false;
    public int icon;
    public int iconColorTop;
    public int iconColorBottom;
    public BooleanSupplier enabledSupplier;
    // CHAT rows: avatar + name + value on the right, like Telegram's Storage Usage chat list.
    public long dialogId;
    public org.telegram.tgnet.TLObject chatObject;
    // TABS rows: a Telegram tab strip; onTabSelected gets the id of the tapped tab.
    public int[] tabIds;
    public String[] tabTitles;
    public int selectedTab;
    public java.util.function.IntConsumer onTabSelected;

    public boolean isEnabled() {
        return enabledSupplier == null || enabledSupplier.getAsBoolean();
    }

    // Row stays visible but greyed out and unclickable while the supplier returns false.
    public VeyraSettingsRow enabledWhen(BooleanSupplier supplier) {
        enabledSupplier = supplier;
        return this;
    }

    public static VeyraSettingsRow header(String title) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.HEADER;
        row.title = title;
        return row;
    }

    public static VeyraSettingsRow toggle(String title, String subtitle, BooleanSupplier getter, Consumer<Boolean> setter, boolean divider) {
        return toggle(title, subtitle, getter, setter, divider, null);
    }

    public static VeyraSettingsRow toggle(String title, String subtitle, BooleanSupplier getter, Consumer<Boolean> setter, boolean divider, Runnable onToggled) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.TOGGLE;
        row.title = title;
        row.subtitle = subtitle;
        row.getter = getter;
        row.setter = setter;
        row.needDivider = divider;
        row.onToggled = onToggled;
        return row;
    }

    public static VeyraSettingsRow detail(String title, Supplier<String> valueSupplier, boolean divider, Runnable onClick) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.DETAIL;
        row.title = title;
        row.valueSupplier = valueSupplier;
        row.needDivider = divider;
        row.onClick = onClick;
        return row;
    }

    public static VeyraSettingsRow detail(String title, String value, boolean divider) {
        return detail(title, () -> value, divider, null);
    }

    public static VeyraSettingsRow button(String title, boolean redText, boolean divider, Runnable onClick) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.BUTTON;
        row.title = title;
        row.redText = redText;
        row.needDivider = divider;
        row.onClick = onClick;
        return row;
    }

    // A clickable row that opens a sub-section (used on the main Veyra Settings hub).
    public static VeyraSettingsRow category(int iconColorTop, int iconColorBottom, int icon, String title, Runnable onClick) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.CATEGORY;
        row.iconColorTop = iconColorTop;
        row.iconColorBottom = iconColorBottom;
        row.icon = icon;
        row.title = title;
        row.needDivider = true;
        row.onClick = onClick;
        return row;
    }

    public static VeyraSettingsRow category(int icon, String title, Runnable onClick) {
        return category(0xFF4F85F6, 0xFF3568E8, icon, title, onClick);
    }

    public static VeyraSettingsRow category(String title, String subtitle, Runnable onClick) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.CATEGORY;
        row.title = title;
        row.subtitle = subtitle;
        row.needDivider = true;
        row.onClick = onClick;
        return row;
    }

    public static VeyraSettingsRow toggleWithAction(String title, String subtitle, BooleanSupplier getter, Consumer<Boolean> setter, boolean divider, Runnable onClick) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.TOGGLE;
        row.title = title;
        row.subtitle = subtitle;
        row.getter = getter;
        row.setter = setter;
        row.needDivider = divider;
        row.onClick = onClick;
        return row;
    }

    public static VeyraSettingsRow chat(long dialogId, org.telegram.tgnet.TLObject chatObject, String title, String value, Runnable onClick) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.CHAT;
        row.dialogId = dialogId;
        row.chatObject = chatObject;
        row.title = title;
        row.subtitle = value;
        row.onClick = onClick;
        return row;
    }

    public static VeyraSettingsRow tabs(int[] ids, String[] titles, int selected, java.util.function.IntConsumer onTabSelected) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.TABS;
        row.tabIds = ids;
        row.tabTitles = titles;
        row.selectedTab = selected;
        row.onTabSelected = onTabSelected;
        return row;
    }

    // Grey explanation under a section, as Telegram puts it below a group of settings. Ends the section like shadow().
    public static VeyraSettingsRow info(String text) {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.INFO;
        row.title = text;
        return row;
    }

    public static VeyraSettingsRow shadow() {
        VeyraSettingsRow row = new VeyraSettingsRow();
        row.type = Type.SHADOW;
        return row;
    }
}
