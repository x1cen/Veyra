package org.telegram.ui;

import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.veyra.client.VeyraActionStats;
import org.veyra.client.VeyraChannelStats;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraScope;
import org.veyra.client.VeyraUIConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

// Veyra: Observation of a channel, opened from the channel's ⋮ > Observation. Veyra logs nothing for
// channels: General analyses the channel's posts as Telegram stored them on the device (VeyraChannelStats:
// views, forwards, reactions, comments, post types, posting times). Messages shows the channel's deleted
// posts (kept by anti-delete) and edited posts with their earlier versions (edit history), only while those
// features are on and a post exists; Settings holds this channel's switches. Same header as the other
// Observation screens (VeyraLogHeader + VeyraProfileCard).
public class VeyraChannelObservationActivity extends BaseFragment {

    private static final int MENU_OTHER = 1;
    private static final int MENU_SEARCH = 2;
    private static final int MENU_PERIOD = 3;
    private static final int MENU_DELETED = 4;
    private static final int MENU_SCOPES = 5;

    private static final int TAB_GENERAL = 0;
    private static final int TAB_MESSAGES = 1;
    private static final int TAB_SETTINGS = 100;

    private static final int[] RANGE_IDS = {VeyraPeriodSheet.ALL, VeyraPeriodSheet.TODAY, 7, 30, 90, 365, VeyraPeriodSheet.CUSTOM};
    private static final String[] RANGE_TITLES = {"All Time", "Today", "7 Days", "30 Days", "90 Days", "1 Year", "Custom…"};

    private static final int C_RED = VeyraActionLogActivity.COLOR_RED;
    private static final int C_ORANGE = VeyraActionLogActivity.COLOR_ORANGE;
    private static final int C_BLUE = VeyraActionLogActivity.COLOR_BLUE;
    private static final int C_GREEN = VeyraActionLogActivity.COLOR_GREEN;
    private static final int C_PURPLE = VeyraActionLogActivity.COLOR_PURPLE;
    private static final int C_TEAL = VeyraActionLogActivity.COLOR_TEAL;

    private final long chatId;
    private final long dialogId;
    private final Runnable onChanged;

    private VeyraLogHeader header;
    private VeyraProfileCard headerCard;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;
    private ScrollView generalScroll;
    private LinearLayout generalLayout;
    private ScrollView messagesScroll;
    private LinearLayout messagesLayout;
    private VeyraObservationSettings settingsPage;
    private ActionBarMenuItem searchItem;
    private ActionBarMenuItem otherItem;
    private ActionBarMenuItem periodItem;

    private int currentTab = TAB_GENERAL;
    private int rangePreset = VeyraPeriodSheet.ALL;
    private int rangeFrom;
    private int rangeTo;
    private String query;
    private int generation;
    private VeyraChannelStats.Result result;
    private LinkedHashMap<Integer, int[]> editedWithHistory = new LinkedHashMap<>();
    private boolean hasMessages;

    public VeyraChannelObservationActivity(long chatId, Runnable onChanged) {
        this.chatId = chatId;
        this.dialogId = -chatId;
        this.onChanged = onChanged;
    }

    private TLGen_Chat chat() {
        return getMessagesController().getChat(chatId);
    }

    private String title() {
        TLGen_Chat chat = chat();
        return chat != null ? chat.title : "Channel";
    }

    private boolean antiDelete() {
        return VeyraUIConfig.antiDeleteEnabled && !VeyraScope.ANTI_DELETE.isLockedType(currentAccount, dialogId);
    }

    @Override
    public ActionBar createActionBar(Context context) {
        ActionBar bar = super.createActionBar(context);
        bar.setAddToContainer(false); // VeyraLogHeader puts it over the channel's card
        return bar;
    }

    @Override
    public boolean isLightStatusBar() {
        return false;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Observation");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_PERIOD) {
                    showPeriodPicker();
                } else if (id == MENU_DELETED) {
                    openDeleted();
                } else if (id == MENU_SCOPES) {
                    presentFragment(new VeyraScopesActivity());
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search).setIsSearchField(true).setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchExpand() {
                header.setSearching(true);
                updateMenuItems(true);
            }

            @Override
            public void onSearchCollapse() {
                query = null;
                header.setSearching(false);
                rebuild();
                updateMenuItems(true);
            }

            @Override
            public void onTextChanged(EditText editText) {
                String text = editText.getText().toString().trim().toLowerCase();
                query = text.isEmpty() ? null : text;
                rebuild();
            }
        });
        searchItem.setSearchFieldHint("Search posts");
        VeyraLogHeader.styleSearchField(searchItem);
        periodItem = menu.addItem(MENU_PERIOD, R.drawable.msg_calendar2);
        periodItem.setContentDescription("Period");
        ActionBarMenuItem other = otherItem = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        if (antiDelete()) {
            other.addSubItem(MENU_DELETED, R.drawable.msg_delete, "Deleted Messages");
        }
        other.addSubItem(MENU_SCOPES, R.drawable.msg_folders, "Chat Scopes");

        headerCard = new VeyraProfileCard(context, this);
        header = new VeyraLogHeader(context, actionBar, headerCard);
        fragmentView = header.root;
        tabsCell = header.tabs;

        generalScroll = page(context);
        generalLayout = (LinearLayout) generalScroll.getChildAt(0);
        header.addPage(generalScroll);

        messagesScroll = page(context);
        messagesLayout = (LinearLayout) messagesScroll.getChildAt(0);
        messagesScroll.setVisibility(View.GONE);
        header.addPage(messagesScroll);

        settingsPage = new VeyraObservationSettings(this, context, dialogId);
        settingsPage.onChanged = () -> {
            if (onChanged != null) {
                onChanged.run();
            }
            load();
        };
        if (antiDelete()) {
            settingsPage.openDeleted = this::openDeleted;
        }
        settingsPage.view.setVisibility(View.GONE);
        header.addPage(settingsPage.view);
        header.setOnStuckChanged(stuck -> updateMenuItems(true));

        updateCard();
        updateMenuItems(false);
        setupTabs();
        load();
        return fragmentView;
    }

    private static ScrollView page(Context context) {
        ScrollView scroll = new ScrollView(context);
        scroll.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(0, AndroidUtilities.dp(12), 0, AndroidUtilities.dp(20));
        scroll.addView(layout, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private void updateCard() {
        TLGen_Chat chat = chat();
        TLGen_ChatFull full = getMessagesController().getChatFull(chatId);
        int subscribers = full != null && full.participants_count > 0 ? full.participants_count : chat != null ? chat.participants_count : 0;
        headerCard.setChat(currentAccount, chat, chatId, title(), subscribers);
        VeyraChannelStats.Result r = result;
        if (r != null) {
            headerCard.setStats(new String[]{String.valueOf(r.posts.size()), r.withViews > 0 ? compact(r.views / r.withViews) : "—",
                            compact(r.reactions), compact(r.forwards)},
                    new String[]{"Posts", "Avg views", "Reactions", "Forwards"});
        }
        header.onCardChanged();
    }

    private int earliestPostDate;

    private void load() {
        final int gen = ++generation;
        final int account = currentAccount;
        VeyraChannelStats.load(account, dialogId, rangeFrom, rangeTo, r -> {
            if (gen != generation || fragmentView == null) {
                return;
            }
            result = r;
            if (r != null && r.first > 0 && (earliestPostDate == 0 || r.first < earliestPostDate)) {
                earliestPostDate = r.first;
            }
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                LinkedHashMap<Integer, int[]> edited = VeyraEditHistoryManager.getEditedMessages(account, dialogId);
                AndroidUtilities.runOnUIThread(() -> {
                    if (gen != generation || fragmentView == null) {
                        return;
                    }
                    editedWithHistory = edited;
                    hasMessages = antiDelete() || !edited.isEmpty();
                    updateCard();
                    rebuild();
                });
            });
        });
    }

    // ---- tabs ----

    private void setupTabs() {
        if (tabsCell == null) {
            return;
        }
        if (!hasMessages && currentTab == TAB_MESSAGES) {
            currentTab = TAB_GENERAL;
        }
        ArrayList<Integer> ids = new ArrayList<>();
        ArrayList<String> titles = new ArrayList<>();
        ids.add(TAB_GENERAL);
        titles.add("General");
        if (hasMessages) {
            ids.add(TAB_MESSAGES);
            titles.add("Messages");
        }
        ids.add(TAB_SETTINGS);
        titles.add("Settings");
        int[] idArray = new int[ids.size()];
        for (int i = 0; i < idArray.length; i++) idArray[i] = ids.get(i);
        tabsCell.set(VeyraSettingsRow.tabs(idArray, titles.toArray(new String[0]), currentTab, id -> {
            currentTab = id;
            rebuild();
            header.resetScroll(activePage());
        }));
    }

    private View activePage() {
        return currentTab == TAB_SETTINGS ? settingsPage.view : currentTab == TAB_MESSAGES || query != null ? messagesScroll : generalScroll;
    }

    private void updateMenuItems(boolean animated) {
        boolean stuck = header == null || header.isStuck();
        // header.isSearching(), not isSearchFieldVisible(): the field still counts as visible while it fades out
        // after the X, which kept the calendar hidden.
        boolean searching = header != null ? header.isSearching() : searchItem != null && searchItem.isSearchFieldVisible();
        boolean settings = currentTab == TAB_SETTINGS;
        if (!searching) {
            VeyraLogHeader.showMenuItem(searchItem, stuck && !settings, animated);
        }
        // While searching the field takes the whole bar: calendar and ⋮ are gone, not just invisible.
        if (searching) {
            VeyraLogHeader.showWhileNotSearching(periodItem, true);
        } else {
            VeyraLogHeader.showMenuItem(periodItem, stuck && !settings, animated);
        }
        VeyraLogHeader.showWhileNotSearching(otherItem, searching);
    }

    private void rebuild() {
        if (fragmentView == null) {
            return;
        }
        setupTabs();
        boolean settings = currentTab == TAB_SETTINGS;
        if (settings && searchItem != null && searchItem.isSearchFieldVisible() && actionBar != null) {
            actionBar.closeSearchField();
            return;
        }
        boolean list = !settings && (currentTab == TAB_MESSAGES || query != null);
        generalScroll.setVisibility(!settings && !list ? View.VISIBLE : View.GONE);
        messagesScroll.setVisibility(list ? View.VISIBLE : View.GONE);
        settingsPage.view.setVisibility(settings ? View.VISIBLE : View.GONE);
        header.setActivePage(activePage());
        updateMenuItems(true);
        if (settings) {
            settingsPage.refresh();
        } else if (list) {
            buildList();
        } else {
            buildGeneral();
        }
    }

    // ---- period ----

    private void showPeriodPicker() {
        long min = earliestPostDate > 0 ? earliestPostDate * 1000L : (result != null && result.first > 0 ? result.first * 1000L : 0);
        VeyraPeriodSheet.show(this, rangePreset, rangeFrom, rangeTo, min, this::setPeriod);
    }

    private void setPeriod(int preset, int from, int to) {
        rangePreset = preset;
        rangeFrom = from;
        rangeTo = to;
        load();
    }

    // ---- actions ----

    private void openDeleted() {
        presentFragment(new VeyraDeletedMessagesActivity(dialogId, title()));
    }

    private void openPost(VeyraChannelStats.Post post) {
        Bundle args = new Bundle();
        args.putLong("chat_id", chatId);
        args.putInt("message_id", post.mid);
        if (getMessagesController().checkCanOpenChat(args, this)) {
            presentFragment(new ChatActivity(args));
        }
    }

    private void openHistory(VeyraChannelStats.Post post) {
        MessageObject object = new MessageObject(currentAccount, post.message, false, false);
        presentFragment(new VeyraMessageHistoryActivity(dialogId, object));
    }

    // ---- Messages tab (and search results) ----

    private void buildList() {
        Context context = messagesLayout.getContext();
        messagesLayout.removeAllViews();
        VeyraChannelStats.Result r = result;
        ArrayList<VeyraSettingsRow> rows = new ArrayList<>();
        if (query == null) {
            if (antiDelete()) {
                rows.add(VeyraSettingsRow.category(0xFFF2636A, 0xFFD94350, R.drawable.msg_delete, "Deleted Messages", this::openDeleted));
                rows.add(VeyraSettingsRow.info("Posts the channel deleted, as anti-delete kept them."));
            }
        }
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), 0);
        VeyraObservationSettings.render(top, rows);
        messagesLayout.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Edited posts with their earlier versions (edit history), or every post matching the search.
        ArrayList<VeyraChannelStats.Post> posts = new ArrayList<>();
        if (r != null) {
            for (int i = 0; i < r.posts.size(); i++) {
                VeyraChannelStats.Post p = r.posts.get(i);
                if (query != null ? p.preview != null && p.preview.toLowerCase().contains(query) : editedWithHistory.containsKey(p.mid)) {
                    posts.add(p);
                }
            }
        }
        if (!posts.isEmpty()) {
            sectionTitle(context, query != null ? (posts.size() == 1 ? "1 post" : posts.size() + " posts") : "Edited Posts");
            int limit = Math.min(posts.size(), 300);
            for (int i = 0; i < limit; i++) {
                messagesLayout.addView(postRow(context, posts.get(i), i == 0, i == limit - 1),
                        LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 14, 0, 14, 0));
            }
            if (query == null) {
                TextView info = new TextView(context);
                info.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                info.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
                info.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
                info.setText("Tap a post to see its earlier versions.");
                messagesLayout.addView(info, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 34, 8, 34, 0));
            }
        } else if (query != null || !antiDelete()) {
            TextView empty = new TextView(context);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            empty.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            empty.setGravity(Gravity.CENTER);
            empty.setText(query != null ? "Nothing found." : "No edited posts with earlier versions yet.");
            messagesLayout.addView(empty, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 48, 24, 48));
        }
    }

    private void sectionTitle(Context context, String text) {
        org.telegram.ui.Cells.HeaderCell header = new org.telegram.ui.Cells.HeaderCell(context);
        header.setBackgroundColor(0);
        header.setText(text);
        messagesLayout.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 14, 0, 14, 0));
    }

    // A post: its kind and text, then date, views and versions; rounded like the settings cards.
    private View postRow(Context context, VeyraChannelStats.Post p, boolean first, boolean last) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(10), AndroidUtilities.dp(16), last ? AndroidUtilities.dp(10) : 0);
        row.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_windowBackgroundWhite), Theme.getColor(Theme.key_listSelector), first ? 14 : 0, last ? 14 : 0));
        TextView text = new TextView(context);
        text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        text.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        text.setMaxLines(3);
        text.setEllipsize(TextUtils.TruncateAt.END);
        text.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        text.setText(VeyraActionLogActivity.messageText(p.preview, Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4), text.getPaint().getFontMetricsInt()));
        row.addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        TextView meta = new TextView(context);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        meta.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        meta.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        StringBuilder sb = new StringBuilder(VeyraActionLogActivity.dateTime(p.date));
        if (p.views > 0) sb.append("  ·  ").append(compact(p.views)).append(" views");
        int[] versions = editedWithHistory.get(p.mid);
        if (versions != null) sb.append("  ·  ").append(versions[0] == 1 ? "1 earlier version" : versions[0] + " earlier versions");
        meta.setText(sb);
        row.addView(meta, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, last ? 0 : 10));
        if (!last) {
            View line = new View(context);
            line.setBackgroundColor(Theme.getColor(Theme.key_divider));
            row.addView(line, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
            line.getLayoutParams().height = Math.max(1, AndroidUtilities.dp(0.5f));
        }
        row.setOnClickListener(v -> {
            if (editedWithHistory.containsKey(p.mid)) {
                openHistory(p);
            } else {
                openPost(p);
            }
        });
        row.setOnLongClickListener(v -> {
            openPost(p);
            return true;
        });
        return row;
    }

    // ---- General ----

    private static String compact(long n) {
        if (n >= 1_000_000) return String.format(java.util.Locale.US, "%.1fM", n / 1_000_000f);
        if (n >= 10_000) return String.format(java.util.Locale.US, "%.0fK", n / 1000f);
        if (n >= 1_000) return String.format(java.util.Locale.US, "%.1fK", n / 1000f);
        return String.valueOf(n);
    }

    private static String percent(long part, long total) {
        return total <= 0 ? "—" : String.format(java.util.Locale.US, total > 0 && part * 1000 / total < 100 ? "%.1f%%" : "%.0f%%", part * 100f / total);
    }

    private static String hour(int h) {
        return String.format(java.util.Locale.US, "%02d:00", h);
    }

    private static int peak(int[] values) {
        int best = -1;
        for (int i = 0; i < values.length; i++) {
            if (values[i] > 0 && (best < 0 || values[i] > values[best])) best = i;
        }
        return best;
    }

    private static <K> ArrayList<Map.Entry<K, int[]>> top(HashMap<K, int[]> counts, int limit) {
        ArrayList<Map.Entry<K, int[]>> list = new ArrayList<>(counts.entrySet());
        java.util.Collections.sort(list, (a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]));
        return list.size() > limit ? new ArrayList<>(list.subList(0, limit)) : list;
    }

    private void addChart(Context context, String title, String subtitle, View chart, String[] legend, int[] colors) {
        View content = chart;
        if (legend != null && legend.length > 1) {
            LinearLayout box = new LinearLayout(context);
            box.setOrientation(LinearLayout.VERTICAL);
            box.addView(chart, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            box.addView(VeyraStatsViews.legend(context, legend, colors), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
            content = box;
        }
        generalLayout.addView(VeyraStatsViews.chartCard(context, title, subtitle, content),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 12, 12, 0));
    }

    private void buildGeneral() {
        Context context = generalLayout.getContext();
        generalLayout.removeAllViews();
        VeyraStatsViews.ChipsRow chips = new VeyraStatsViews.ChipsRow(context);
        chips.set(RANGE_IDS, RANGE_TITLES, rangePreset, id -> {
            if (id == VeyraPeriodSheet.CUSTOM) {
                showPeriodPicker();
            } else {
                int[] r = VeyraPeriodSheet.range(id);
                setPeriod(id, r[0], r[1]);
            }
        });
        generalLayout.addView(chips, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        VeyraChannelStats.Result r = result;
        if (r == null || r.posts.isEmpty()) {
            TextView empty = new TextView(context);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            empty.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            empty.setGravity(Gravity.CENTER);
            empty.setText(r == null ? "Loading…" : rangePreset != VeyraPeriodSheet.ALL ? "No posts on this device in this period."
                    : "No posts on this device yet.\nScroll through the channel to load its posts; the numbers follow.");
            generalLayout.addView(empty, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 48, 24, 48));
            return;
        }
        int posts = r.posts.size();
        int now = (int) (System.currentTimeMillis() / 1000L);
        int start = rangeFrom > 0 ? rangeFrom : r.first;
        int end = rangeTo > 0 ? rangeTo : now;
        int days = Math.max(1, (end - start) / 86400 + 1);
        long interactions = r.reactions + r.forwards + r.replies;
        long avgViews = r.withViews > 0 ? r.views / r.withViews : 0;

        addHighlights(context, r, days, avgViews, interactions);

        VeyraStatsViews.KpiGrid kpis = new VeyraStatsViews.KpiGrid(context);
        kpis.add(String.valueOf(posts), "Posts", String.format(java.util.Locale.US, "%.1f a day  ·  %d active days", posts / (float) days, r.activeDays), C_BLUE);
        if (r.withViews > 0) {
            kpis.add(compact(avgViews), "Average views", "Median " + compact(r.medianViews) + "  ·  total " + compact(r.views), C_TEAL);
        }
        kpis.add(compact(r.reactions), "Reactions", String.format(java.util.Locale.US, "%.1f per post", r.reactions / (float) posts), C_PURPLE);
        kpis.add(compact(r.forwards), "Forwards", String.format(java.util.Locale.US, "%.1f per post", r.forwards / (float) posts), C_GREEN);
        if (r.replies > 0) {
            kpis.add(compact(r.replies), "Comments", String.format(java.util.Locale.US, "%.1f per post", r.replies / (float) posts), C_ORANGE);
        }
        if (r.views > 0) {
            kpis.add(percent(interactions, r.views), "Engagement", "Reactions, forwards and comments per view", C_RED);
        }
        int ph = peak(r.byHour), pd = peak(r.byDow);
        if (ph >= 0) kpis.add(hour(ph), "Busiest hour", r.byHour[ph] + " posts in that hour", C_ORANGE);
        if (pd >= 0) kpis.add(VeyraActionLogActivity.dayNames(true)[pd], "Busiest weekday", r.byDow[pd] + " posts", C_BLUE);
        if (r.averageGap > 0) {
            kpis.add(VeyraActionStats.formatDuration(r.averageGap), "Between posts", "Longest pause " + VeyraActionStats.formatDuration(r.longestGap), C_TEAL);
        }
        kpis.add(String.valueOf(r.edited), "Edited", percent(r.edited, posts) + " of posts" + (editedWithHistory.isEmpty() ? "" : "  ·  " + editedWithHistory.size() + " with history"), C_ORANGE);
        kpis.finish();
        generalLayout.addView(kpis, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 12, 12, 0));

        addCharts(context, r, start, end);

        TextView foot = new TextView(context);
        foot.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        foot.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        foot.setGravity(Gravity.CENTER);
        foot.setText("From the posts stored on this device, with views and reactions as Telegram last sent them. Veyra logs nothing for channels.");
        generalLayout.addView(foot, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 28, 16, 28, 0));
    }

    private void addHighlights(Context context, VeyraChannelStats.Result r, int days, long avgViews, long interactions) {
        ArrayList<CharSequence> lines = new ArrayList<>();
        ArrayList<Integer> colors = new ArrayList<>();
        ArrayList<Integer> icons = new ArrayList<>();
        int posts = r.posts.size();
        lines.add(VeyraStatsViews.bold("", posts == 1 ? "1 post" : posts + " posts", String.format(java.util.Locale.US, ", about %.1f a day.", posts / (float) days)));
        colors.add(C_BLUE);
        icons.add(R.drawable.msg_message);
        if (avgViews > 0) {
            VeyraChannelStats.Post best = null;
            for (int i = 0; i < r.posts.size(); i++) {
                if (best == null || r.posts.get(i).views > best.views) best = r.posts.get(i);
            }
            lines.add(VeyraStatsViews.bold("A post reaches ", compact(avgViews) + " views", best != null && best.views > avgViews * 2 ? " on average; the top one " + compact(best.views) + "." : " on average."));
            colors.add(C_TEAL);
            icons.add(R.drawable.msg_stats);
        }
        if (r.views > 0 && interactions > 0) {
            lines.add(VeyraStatsViews.bold("Engagement is ", percent(interactions, r.views), " of views (reactions, forwards and comments)."));
            colors.add(C_PURPLE);
            icons.add(R.drawable.msg_reactions);
        }
        int ph = peak(r.byHour), pd = peak(r.byDow);
        if (ph >= 0 && posts >= 10) {
            lines.add(VeyraStatsViews.bold("Most posts go out " + (pd >= 0 ? "on " + VeyraActionLogActivity.dayNames(true)[pd] + ", " : ""), "around " + hour(ph), "."));
            colors.add(C_ORANGE);
            icons.add(R.drawable.msg_recent);
        }
        // Views trend: average views of the newer half of the posts against the older half.
        if (r.withViews >= 10) {
            long older = 0, newer = 0;
            int olderCount = 0, newerCount = 0;
            int half = r.posts.size() / 2;
            for (int i = 0; i < r.posts.size(); i++) {
                VeyraChannelStats.Post p = r.posts.get(i);
                if (p.views <= 0) continue;
                if (i < half) {
                    newer += p.views;
                    newerCount++;
                } else {
                    older += p.views;
                    olderCount++;
                }
            }
            if (olderCount > 0 && newerCount > 0 && older > 0) {
                int change = Math.round((newer / (float) newerCount - older / (float) olderCount) * 100f / (older / (float) olderCount));
                if (Math.abs(change) >= 10) {
                    lines.add(VeyraStatsViews.bold("Views per post are ", (change > 0 ? "up " : "down ") + Math.abs(change) + "%", " in the newer half of the posts."));
                    colors.add(change > 0 ? C_GREEN : C_RED);
                    icons.add(R.drawable.msg2_trending);
                }
            }
        }
        ArrayList<Map.Entry<String, int[]>> kinds = top(r.kinds, 1);
        if (!kinds.isEmpty() && posts >= 5) {
            lines.add(VeyraStatsViews.bold("Most posts are ", kinds.get(0).getKey().toLowerCase(), " (" + percent(kinds.get(0).getValue()[0], posts) + ")."));
            colors.add(C_BLUE);
            icons.add(R.drawable.msg_photos);
        }
        ArrayList<Map.Entry<String, int[]>> reactions = top(r.reactionCounts, 1);
        if (!reactions.isEmpty() && r.reactions > 0) {
            lines.add(VeyraStatsViews.bold("The favourite reaction is ", reactions.get(0).getKey(), " (" + percent(reactions.get(0).getValue()[0], r.reactions) + ")."));
            colors.add(C_PURPLE);
            icons.add(R.drawable.msg_reactions);
        }
        if (r.edited > 0) {
            lines.add(VeyraStatsViews.bold("", r.edited == 1 ? "1 post" : r.edited + " posts", " edited after posting" + (editedWithHistory.isEmpty() ? "." : "; " + editedWithHistory.size() + " with earlier versions saved.")));
            colors.add(C_ORANGE);
            icons.add(R.drawable.msg_edit);
        }
        generalLayout.addView(VeyraStatsViews.chartCard(context, "Highlights", null, VeyraStatsViews.insights(context, lines, colors, icons)),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 8, 12, 0));
    }

    private void addCharts(Context context, VeyraChannelStats.Result r, int start, int end) {
        VeyraGroupLogActivity.Buckets b = VeyraGroupLogActivity.Buckets.from(start, rangeTo);
        int[] posts = new int[b.count];
        long[] views = new long[b.count];
        int[] viewed = new int[b.count];
        int[] reactions = new int[b.count], forwards = new int[b.count], replies = new int[b.count];
        for (int i = 0; i < r.posts.size(); i++) {
            VeyraChannelStats.Post p = r.posts.get(i);
            int index = b.index(p.date);
            posts[index]++;
            reactions[index] += p.reactions;
            forwards[index] += p.forwards;
            replies[index] += p.replies;
            if (p.views > 0) {
                views[index] += p.views;
                viewed[index]++;
            }
        }
        String tap = "  ·  tap for details";
        VeyraStatsViews.BarChartView postsChart = new VeyraStatsViews.BarChartView(context).withAverage();
        postsChart.set(b.labels, new int[][]{posts}, new int[]{C_BLUE}, new String[]{"Posts"}, null);
        addChart(context, "Posts", b.per() + tap, postsChart, null, null);

        if (r.withViews > 0) {
            int[] avg = new int[b.count];
            for (int i = 0; i < b.count; i++) avg[i] = viewed[i] > 0 ? (int) (views[i] / viewed[i]) : 0;
            VeyraStatsViews.LineChartView line = new VeyraStatsViews.LineChartView(context).fillAll();
            line.set(b.labels, new int[][]{avg}, new int[]{C_TEAL}, new String[]{"Views per post"}, null);
            addChart(context, "Views per post", "Average of the posts in each " + (b.step == 1 ? "day" : b.step == 7 ? "week" : "period") + tap, line, null, null);
        }
        if (r.reactions + r.forwards + r.replies > 0) {
            String[] names = r.replies > 0 ? new String[]{"Reactions", "Forwards", "Comments"} : new String[]{"Reactions", "Forwards"};
            int[] colors = r.replies > 0 ? new int[]{C_PURPLE, C_GREEN, C_ORANGE} : new int[]{C_PURPLE, C_GREEN};
            int[][] series = r.replies > 0 ? new int[][]{reactions, forwards, replies} : new int[][]{reactions, forwards};
            VeyraStatsViews.LineChartView line = new VeyraStatsViews.LineChartView(context);
            line.set(b.labels, series, colors, names, null);
            addChart(context, "Interactions", b.per() + tap, line, names, colors);
        }

        // Post types.
        ArrayList<Map.Entry<String, int[]>> kinds = top(r.kinds, 8);
        if (kinds.size() > 1) {
            String[] names = new String[kinds.size()];
            int[] values = new int[kinds.size()];
            int[] palette = {C_BLUE, C_TEAL, C_PURPLE, C_ORANGE, C_GREEN, C_RED, 0xFFF2C94C, 0xFF8D99AE};
            int[] colors = new int[kinds.size()];
            for (int i = 0; i < kinds.size(); i++) {
                names[i] = kinds.get(i).getKey();
                values[i] = kinds.get(i).getValue()[0];
                colors[i] = palette[i % palette.length];
            }
            VeyraStatsViews.DonutView donut = new VeyraStatsViews.DonutView(context);
            donut.set(names, values, colors, String.valueOf(r.posts.size()), "posts", null);
            addChart(context, "Post types", "Share of each kind of post" + tap, donut, null, null);
        }

        // Top posts by views.
        if (r.withViews > 0) {
            ArrayList<VeyraChannelStats.Post> sorted = new ArrayList<>(r.posts);
            java.util.Collections.sort(sorted, (x, y) -> Integer.compare(y.views, x.views));
            int n = Math.min(5, sorted.size());
            String[] labels = new String[n];
            int[] values = new int[n];
            for (int i = 0; i < n; i++) {
                String preview = sorted.get(i).preview != null ? sorted.get(i).preview : "";
                labels[i] = preview.length() > 28 ? preview.substring(0, 28) + "…" : preview.isEmpty() ? "Post " + sorted.get(i).mid : preview;
                values[i] = sorted.get(i).views;
            }
            VeyraStatsViews.HBarsView bars = new VeyraStatsViews.HBarsView(context);
            bars.set(labels, new int[][]{values}, new int[]{C_TEAL}, v -> compact(v));
            addChart(context, "Top posts", "By views", bars, null, null);
        }
        ArrayList<Map.Entry<String, int[]>> topReactions = top(r.reactionCounts, 6);
        if (!topReactions.isEmpty()) {
            String[] labels = new String[topReactions.size()];
            int[] values = new int[topReactions.size()];
            for (int i = 0; i < labels.length; i++) {
                labels[i] = topReactions.get(i).getKey();
                values[i] = topReactions.get(i).getValue()[0];
            }
            VeyraStatsViews.HBarsView bars = new VeyraStatsViews.HBarsView(context);
            bars.set(labels, new int[][]{values}, new int[]{C_PURPLE}, null);
            addChart(context, "Top reactions", "Across the posts", bars, null, null);
        }
        ArrayList<Map.Entry<String, int[]>> authors = top(r.authors, 6);
        if (authors.size() > 1) {
            String[] labels = new String[authors.size()];
            int[] values = new int[authors.size()];
            for (int i = 0; i < labels.length; i++) {
                labels[i] = authors.get(i).getKey();
                values[i] = authors.get(i).getValue()[0];
            }
            VeyraStatsViews.HBarsView bars = new VeyraStatsViews.HBarsView(context);
            bars.set(labels, new int[][]{values}, new int[]{C_BLUE}, null);
            addChart(context, "Authors", "Posts by signature", bars, null, null);
        }

        VeyraStatsViews.BarChartView hours = new VeyraStatsViews.BarChartView(context);
        String[] hourLabels = new String[24];
        for (int h = 0; h < 24; h++) hourLabels[h] = String.valueOf(h);
        hours.set(hourLabels, new int[][]{r.byHour}, new int[]{C_ORANGE}, new String[]{"Posts"}, null);
        addChart(context, "Posting hour", "When posts go out" + tap, hours, null, null);
        VeyraStatsViews.BarChartView weekdays = new VeyraStatsViews.BarChartView(context);
        weekdays.set(VeyraActionLogActivity.dayNames(false), new int[][]{r.byDow}, new int[]{C_BLUE}, new String[]{"Posts"}, null);
        addChart(context, "Day of the week", "Posts per weekday" + tap, weekdays, null, null);
        if (r.posts.size() >= 20) {
            VeyraStatsViews.HeatmapView heat = new VeyraStatsViews.HeatmapView(context);
            heat.set(r.heat, C_BLUE, "posts");
            addChart(context, "Weekday × hour", "Darker = more posts  ·  tap a cell", heat, null, null);
        }
    }
}
