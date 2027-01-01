package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ScaleStateListAnimator;
import org.telegram.ui.Components.TypefaceSpan;
import org.veyra.client.VeyraActionLog;
import org.veyra.client.VeyraActionWatch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;

// Veyra: the Action Log of everyone at once (Settings > Message History, or ⋮ in a person's log).
// Feed: the newest events of all people, grouped by day. Watchlist: Watch Center with global pause,
// quiet hours and every watched person (including people with 0 events yet). People: a leaderboard
// (most events, deletions, edits, latest activity) with watch status badges. Search filters all tabs.
public class VeyraActionLogDashboardActivity extends BaseFragment implements VeyraActionLog.Listener, VeyraActionWatch.Listener {

    private static final int MENU_OTHER = 1;
    private static final int MENU_SEARCH = 2;
    private static final int MENU_EXPORT_CSV = 3;
    private static final int MENU_EXPORT_JSON = 4;
    private static final int MENU_SETTINGS = 5;

    public static final int TAB_FEED = 0;
    public static final int TAB_WATCHLIST = 1;
    public static final int TAB_PEOPLE = 2;

    private static final int SORT_TOTAL = 0;
    private static final int SORT_DELETED = 1;
    private static final int SORT_EDITED = 2;
    private static final int SORT_RECENT = 3;

    private static final int FEED_LIMIT = 1000;

    private static final int VIEW_HEADER = 0;
    private static final int VIEW_FEED = 1;
    private static final int VIEW_PERSON = 2;
    private static final int VIEW_SORT = 3;
    private static final int VIEW_WATCH_CONTROL = 4;
    private static final int VIEW_WATCHED = 5;
    private static final int VIEW_WATCH_EMPTY = 6;

    private ArrayList<VeyraActionLog.Entry> feed = new ArrayList<>();
    private ArrayList<VeyraActionLog.PersonStats> people = new ArrayList<>();
    private final ArrayList<Object> rows = new ArrayList<>();
    private int currentTab;
    private int sort = SORT_TOTAL;
    private String query;
    private boolean feedLoaded;
    private boolean peopleLoaded;

    private RecyclerListView listView;
    private ListAdapter adapter;
    private EmptyTextProgressView emptyView;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;

    // Marker rows.
    private static final Object SORT_ROW = new Object();
    private static final Object WATCH_CONTROL_ROW = new Object();
    private static final Object WATCH_EMPTY_ROW = new Object();

    private static final class WatchedItem {
        final long uid;
        final VeyraActionLog.PersonStats stats;

        WatchedItem(long uid, VeyraActionLog.PersonStats stats) {
            this.uid = uid;
            this.stats = stats;
        }
    }

    public VeyraActionLogDashboardActivity() {
        this(TAB_FEED);
    }

    public VeyraActionLogDashboardActivity(int initialTab) {
        this.currentTab = initialTab == TAB_WATCHLIST || initialTab == TAB_PEOPLE ? initialTab : TAB_FEED;
    }

    @Override
    public boolean onFragmentCreate() {
        VeyraActionLog.addListener(this);
        VeyraActionWatch.addListener(this);
        reload();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        VeyraActionLog.removeListener(this);
        VeyraActionWatch.removeListener(this);
        if (reloadRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(reloadRunnable);
            reloadRunnable = null;
        }
        reloadPending = false;
        super.onFragmentDestroy();
    }

    private boolean reloadPending;
    private Runnable reloadRunnable;

    @Override
    public void onWatchChanged(int account, long uid) {
        if (account == -1 || account == currentAccount) {
            rebuild();
        }
    }

    @Override
    public void onActionLogChanged(int account, long uid) {
        // Many events can arrive at once (a deletion of 10 messages): reload once.
        if (account != currentAccount || reloadPending) {
            return;
        }
        reloadPending = true;
        reloadRunnable = () -> {
            reloadPending = false;
            reloadRunnable = null;
            if (fragmentView != null) {
                reload();
            }
        };
        AndroidUtilities.runOnUIThread(reloadRunnable, 500);
    }

    private void reload() {
        VeyraActionLog.loadRecent(currentAccount, FEED_LIMIT, list -> {
            feed = list;
            feedLoaded = true;
            rebuild();
        });
        VeyraActionLog.loadPeople(currentAccount, list -> {
            people = list;
            peopleLoaded = true;
            rebuild();
        });
    }

    private String nameOf(long uid) {
        TLGen_User user = getMessagesController().getUser(uid);
        if (user == null) {
            user = org.veyra.client.VeyraScope.findUser(currentAccount, uid);
        }
        String name = user != null ? UserObject.getUserName(user) : null;
        return TextUtils.isEmpty(name) ? "User " + uid : name;
    }

    private boolean matches(VeyraActionLog.Entry e) {
        if (query == null) {
            return true;
        }
        String detail = VeyraActionLogActivity.detail(e);
        return nameOf(e.uid).toLowerCase().contains(query)
                || VeyraActionLogActivity.title(e).toLowerCase().contains(query)
                || detail != null && detail.toLowerCase().contains(query);
    }

    private void updateTabs() {
        if (tabsCell == null) {
            return;
        }
        int watchedCount = VeyraActionWatch.count(currentAccount);
        String watchTitle = watchedCount > 0 ? "Watchlist · " + watchedCount : "Watchlist";
        tabsCell.set(VeyraSettingsRow.tabs(
                new int[]{TAB_FEED, TAB_WATCHLIST, TAB_PEOPLE},
                new String[]{"Feed", watchTitle, "People"},
                currentTab,
                id -> {
                    currentTab = id;
                    rebuild();
                }));
    }

    private void rebuild() {
        rows.clear();
        updateTabs();
        if (currentTab == TAB_FEED) {
            long lastDay = -1;
            for (int i = 0; i < feed.size(); i++) {
                VeyraActionLog.Entry e = feed.get(i);
                if (!matches(e)) {
                    continue;
                }
                long day = VeyraActionLogActivity.dayKey(e.date);
                if (day != lastDay) {
                    rows.add(VeyraActionLogActivity.dayTitle(e.date));
                    lastDay = day;
                }
                rows.add(e);
            }
        } else if (currentTab == TAB_WATCHLIST) {
            if (query == null) {
                rows.add(WATCH_CONTROL_ROW);
            }
            HashMap<Long, VeyraActionLog.PersonStats> byUid = new HashMap<>();
            for (int i = 0; i < people.size(); i++) {
                VeyraActionLog.PersonStats p = people.get(i);
                byUid.put(p.uid, p);
            }
            ArrayList<Long> watchedUids = VeyraActionWatch.watchedUsers(currentAccount);
            ArrayList<WatchedItem> items = new ArrayList<>();
            for (int i = 0; i < watchedUids.size(); i++) {
                long uid = watchedUids.get(i);
                if (query != null) {
                    String n = nameOf(uid).toLowerCase();
                    String note = VeyraActionWatch.getNote(currentAccount, uid).toLowerCase();
                    if (!n.contains(query) && !note.contains(query)) {
                        continue;
                    }
                }
                items.add(new WatchedItem(uid, byUid.get(uid)));
            }
            Collections.sort(items, (a, b) -> {
                boolean aUrg = VeyraActionWatch.getAlertMode(currentAccount, a.uid) == VeyraActionWatch.ALERT_URGENT;
                boolean bUrg = VeyraActionWatch.getAlertMode(currentAccount, b.uid) == VeyraActionWatch.ALERT_URGENT;
                if (aUrg != bUrg) return aUrg ? -1 : 1;
                int aLast = a.stats != null ? a.stats.last : 0;
                int bLast = b.stats != null ? b.stats.last : 0;
                int c = Integer.compare(bLast, aLast);
                return c != 0 ? c : nameOf(a.uid).compareToIgnoreCase(nameOf(b.uid));
            });
            if (items.isEmpty()) {
                if (query == null) {
                    rows.add(WATCH_EMPTY_ROW);
                }
            } else {
                rows.addAll(items);
            }
        } else {
            ArrayList<VeyraActionLog.PersonStats> list = new ArrayList<>();
            for (int i = 0; i < people.size(); i++) {
                VeyraActionLog.PersonStats p = people.get(i);
                if (query == null || nameOf(p.uid).toLowerCase().contains(query)) {
                    list.add(p);
                }
            }
            Collections.sort(list, (a, b) -> {
                int c;
                switch (sort) {
                    case SORT_DELETED: c = Integer.compare(b.deleted, a.deleted); break;
                    case SORT_EDITED: c = Integer.compare(b.edited, a.edited); break;
                    case SORT_RECENT: c = Integer.compare(b.last, a.last); break;
                    default: c = Integer.compare(b.total, a.total); break;
                }
                return c != 0 ? c : Integer.compare(b.last, a.last);
            });
            if (!list.isEmpty()) {
                rows.add(SORT_ROW);
            }
            rows.addAll(list);
        }
        if (emptyView != null) {
            boolean loaded = currentTab == TAB_FEED ? feedLoaded : (currentTab == TAB_WATCHLIST || peopleLoaded);
            if (!loaded) {
                emptyView.showProgress();
            } else {
                emptyView.showTextView();
                emptyView.setText(query != null ? "Nothing found." : "Nothing logged yet.\nEvents of the people you chat with will show up here.");
            }
        }
        if (actionBar != null) {
            int events = 0;
            for (int i = 0; i < people.size(); i++) events += people.get(i).total;
            int watched = VeyraActionWatch.count(currentAccount);
            actionBar.setSubtitle(peopleLoaded
                    ? (people.size() == 1 ? "1 person" : people.size() + " people") + " • " + (events == 1 ? "1 event" : events + " events")
                    + (watched > 0 ? " • " + watched + " watched" : "")
                    : "");
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void exportAll(boolean json) {
        VeyraActionLog.loadAll(currentAccount, list -> {
            HashMap<Long, String> names = new HashMap<>();
            for (int i = 0; i < list.size(); i++) {
                long uid = list.get(i).uid;
                if (!names.containsKey(uid)) {
                    names.put(uid, nameOf(uid));
                }
            }
            VeyraActionExport.share(this, list, names, json, "all");
        });
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Everyone's Action Log");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_EXPORT_CSV || id == MENU_EXPORT_JSON) {
                    exportAll(id == MENU_EXPORT_JSON);
                } else if (id == MENU_SETTINGS) {
                    presentFragment(new VeyraSettingsActivity(VeyraSettingsActivity.SECTION_HISTORY));
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search).setIsSearchField(true).setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchCollapse() {
                query = null;
                rebuild();
            }

            @Override
            public void onTextChanged(EditText editText) {
                String text = editText.getText().toString().trim().toLowerCase();
                query = text.isEmpty() ? null : text;
                rebuild();
            }
        });
        searchItem.setSearchFieldHint("Search people, tags, events");
        ActionBarMenuItem other = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        other.addSubItem(MENU_EXPORT_CSV, R.drawable.msg_download, "Export CSV");
        other.addSubItem(MENU_EXPORT_JSON, R.drawable.msg_download, "Export JSON");
        other.addSubItem(MENU_SETTINGS, R.drawable.msg_settings, "Settings");

        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = frame;

        tabsCell = new VeyraSettingsBaseActivity.TabsCell(context);
        tabsCell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        frame.addView(tabsCell, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP));

        emptyView = new EmptyTextProgressView(context);
        frame.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(true);
        listView.setClipToPadding(false);
        listView.setPadding(0, 0, 0, AndroidUtilities.dp(16));
        listView.setEmptyView(emptyView);
        adapter = new ListAdapter(context);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rows.size()) {
                return;
            }
            Object o = rows.get(position);
            long uid = o instanceof VeyraActionLog.Entry ? ((VeyraActionLog.Entry) o).uid
                    : o instanceof VeyraActionLog.PersonStats ? ((VeyraActionLog.PersonStats) o).uid
                    : o instanceof WatchedItem ? ((WatchedItem) o).uid : 0;
            if (uid > 0 && VeyraActionLogActivity.isAvailable(currentAccount, uid, false)) {
                presentFragment(new VeyraActionLogActivity(uid));
            }
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        rebuild();
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (adapter != null) {
            rebuild(); // watch rules/state may have changed
        }
    }

    // ---- cells ----

    private static final class HeaderCell extends FrameLayout {
        private final TextView textView;

        HeaderCell(Context context) {
            super(context);
            textView = new TextView(context);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            textView.setTypeface(AndroidUtilities.bold());
            textView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 20, 16, 20, 6));
        }

        void set(String text) {
            textView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
            textView.setText(text);
        }
    }

    // Top of Watchlist: Global status + Pause / Resume + Quiet Hours controls.
    private final class WatchControlCell extends LinearLayout {
        private final LinearLayout card;
        private final TextView statusTitle;
        private final TextView statusSub;
        private final TextView pauseBtn;
        private final TextView quietBtn;

        WatchControlCell(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(12), AndroidUtilities.dp(14), AndroidUtilities.dp(8));

            card = new LinearLayout(context);
            card.setOrientation(VERTICAL);
            card.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(12), AndroidUtilities.dp(14), AndroidUtilities.dp(12));

            statusTitle = new TextView(context);
            statusTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            statusTitle.setTypeface(AndroidUtilities.bold());
            statusTitle.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            card.addView(statusTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            statusSub = new TextView(context);
            statusSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            statusSub.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            card.addView(statusSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 10));

            LinearLayout btns = new LinearLayout(context);
            btns.setOrientation(HORIZONTAL);
            pauseBtn = actionPill(context);
            quietBtn = actionPill(context);
            pauseBtn.setOnClickListener(v -> VeyraWatchSheet.showGlobalPausePicker(VeyraActionLogDashboardActivity.this, VeyraActionLogDashboardActivity.this::rebuild));
            quietBtn.setOnClickListener(v -> VeyraWatchSheet.showQuietHours(VeyraActionLogDashboardActivity.this, VeyraActionLogDashboardActivity.this::rebuild));
            btns.addView(pauseBtn, LayoutHelper.createLinear(0, 36, 1f, 0, 0, 5, 0));
            btns.addView(quietBtn, LayoutHelper.createLinear(0, 36, 1f, 5, 0, 0, 0));
            card.addView(btns, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        private TextView actionPill(Context context) {
            TextView tv = new TextView(context);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setPadding(AndroidUtilities.dp(10), 0, AndroidUtilities.dp(10), 0);
            ScaleStateListAnimator.apply(tv, 0.03f, 1.3f);
            return tv;
        }

        void bind() {
            int count = VeyraActionWatch.count(currentAccount);
            boolean paused = VeyraActionWatch.isGloballyPaused();
            boolean quietOn = VeyraActionWatch.isQuietHoursEnabled();
            int accent = paused ? VeyraActionLogActivity.COLOR_ORANGE : VeyraActionLogActivity.COLOR_GREEN;
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);

            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(14));
            bg.setColor(Theme.multAlpha(count > 0 ? accent : blue, 0.10f));
            bg.setStroke(Math.max(1, AndroidUtilities.dp(1)), Theme.multAlpha(count > 0 ? accent : blue, 0.22f));
            card.setBackground(bg);

            statusTitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            statusSub.setTextColor(gray);
            if (paused) {
                statusTitle.setText("Watcher Paused");
                statusSub.setText("All alerts muted " + VeyraActionWatch.formatUntilTime(VeyraActionWatch.getGlobalPauseUntilMs()));
            } else {
                statusTitle.setText(count == 0 ? "Watch Center" : "Watching " + count + (count == 1 ? " person" : " people"));
                String qStr = quietOn
                        ? "Quiet hours " + VeyraActionWatch.formatMinutes(VeyraActionWatch.getQuietStartMinutes())
                                + "–" + VeyraActionWatch.formatMinutes(VeyraActionWatch.getQuietEndMinutes())
                                + (VeyraActionWatch.isQuietDowngradeToSilent() ? " (silent)" : " (suppressed)")
                        : "Quiet hours off · Alerts deliver immediately";
                if (!VeyraActionWatch.areNotificationsEnabled()) {
                    qStr = "Android notifications are disabled for Veyra";
                }
                statusSub.setText(qStr);
            }

            int blackText = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            pauseBtn.setText(paused ? "Resume All" : "Pause All");
            pauseBtn.setTextColor(paused ? 0xFFFFFFFF : blackText);
            pauseBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    AndroidUtilities.dp(10),
                    paused ? VeyraActionLogActivity.COLOR_GREEN : Theme.multAlpha(blackText, 0.08f),
                    paused ? Theme.multAlpha(0xFF000000, 0.16f) : Theme.multAlpha(blackText, 0.15f)));

            quietBtn.setText(quietOn
                    ? "Quiet " + VeyraActionWatch.formatMinutes(VeyraActionWatch.getQuietStartMinutes()) + "–" + VeyraActionWatch.formatMinutes(VeyraActionWatch.getQuietEndMinutes())
                    : "Quiet Hours");
            quietBtn.setTextColor(quietOn ? blue : blackText);
            quietBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    AndroidUtilities.dp(10),
                    quietOn ? Theme.multAlpha(blue, 0.15f) : Theme.multAlpha(blackText, 0.08f),
                    quietOn ? Theme.multAlpha(blue, 0.25f) : Theme.multAlpha(blackText, 0.15f)));
        }
    }

    private static final class WatchEmptyCell extends FrameLayout {
        private final TextView textView;

        WatchEmptyCell(Context context) {
            super(context);
            textView = new TextView(context);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            textView.setGravity(Gravity.CENTER);
            textView.setLineSpacing(AndroidUtilities.dp(2), 1f);
            textView.setText("No one is watched yet.\n\nOpen any private chat → ⋮ > Observation → Watch to get instant alerts for deleted messages, edits, reactions, profile changes, or live presence.");
            addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 28, 36, 28, 36));
        }

        void bind() {
            textView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        }
    }

    // One watched person card in Watchlist: avatar with live status dot, name, note/mode pills, summary, tune button.
    private final class WatchedCell extends FrameLayout {
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final View statusDot;
        private final GradientDrawable dotBg = new GradientDrawable();
        private final TextView nameView;
        private final TextView badgeView;
        private final GradientDrawable badgeBg = new GradientDrawable();
        private final TextView summaryView;
        private final TextView metaView;
        private final ImageView tuneBtn;

        WatchedCell(Context context) {
            super(context);
            setWillNotDraw(false);
            boolean rtl = LocaleController.isRTL;

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(22));
            addView(avatarView, LayoutHelper.createFrame(44, 44, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 16, 0, 16, 0));

            statusDot = new View(context);
            dotBg.setShape(GradientDrawable.OVAL);
            statusDot.setBackground(dotBg);
            addView(statusDot, LayoutHelper.createFrame(14, 14, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 46, 40, 46, 0));

            tuneBtn = new ImageView(context);
            tuneBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            tuneBtn.setImageResource(R.drawable.msg_settings);
            tuneBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));
            addView(tuneBtn, LayoutHelper.createFrame(40, 40, (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 10, 0, 10, 0));

            LinearLayout content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(context);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            nameView.setTypeface(AndroidUtilities.bold());
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);

            badgeView = new TextView(context);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            badgeView.setTypeface(AndroidUtilities.bold());
            badgeView.setSingleLine(true);
            badgeView.setPadding(AndroidUtilities.dp(7), AndroidUtilities.dp(2), AndroidUtilities.dp(7), AndroidUtilities.dp(2));
            badgeBg.setCornerRadius(AndroidUtilities.dp(8));
            badgeView.setBackground(badgeBg);

            if (rtl) {
                top.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
                top.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            } else {
                top.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                top.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));
            }
            content.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            summaryView = new TextView(context);
            summaryView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            summaryView.setSingleLine(true);
            summaryView.setEllipsize(TextUtils.TruncateAt.END);
            summaryView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(summaryView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            metaView = new TextView(context);
            metaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            metaView.setSingleLine(true);
            metaView.setEllipsize(TextUtils.TruncateAt.END);
            metaView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(metaView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL,
                    rtl ? 56 : 74, 10, rtl ? 74 : 56, 10));
        }

        void set(WatchedItem item) {
            final long uid = item.uid;
            TLGen_User user = getMessagesController().getUser(uid);
            if (user == null) {
                user = org.veyra.client.VeyraScope.findUser(currentAccount, uid);
            }
            if (user != null) {
                avatarDrawable.setInfo(user);
                avatarView.setForUserOrChat(user, avatarDrawable);
            } else {
                avatarDrawable.setInfo(uid, nameOf(uid), null);
                avatarView.setImageDrawable(avatarDrawable);
            }

            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int bg = Theme.getColor(Theme.key_windowBackgroundWhite);
            boolean paused = VeyraActionWatch.isGloballyPaused() || VeyraActionWatch.isSnoozed(currentAccount, uid);
            int dotColor = paused ? VeyraActionLogActivity.COLOR_ORANGE : VeyraActionLogActivity.COLOR_GREEN;
            dotBg.setColor(dotColor);
            dotBg.setStroke(AndroidUtilities.dp(2), bg);

            nameView.setTextColor(black);
            nameView.setText(Emoji.replaceEmoji(nameOf(uid), nameView.getPaint().getFontMetricsInt(), false));

            String note = VeyraActionWatch.getNote(currentAccount, uid);
            int mode = VeyraActionWatch.getAlertMode(currentAccount, uid);
            String pillText = !TextUtils.isEmpty(note) ? note
                    : (mode == VeyraActionWatch.ALERT_URGENT ? "Urgent" : mode == VeyraActionWatch.ALERT_SILENT ? "Silent" : null);
            if (!TextUtils.isEmpty(pillText)) {
                int pillColor = mode == VeyraActionWatch.ALERT_URGENT ? VeyraActionLogActivity.COLOR_RED
                        : (!TextUtils.isEmpty(note) ? Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader) : gray);
                badgeView.setText(pillText);
                badgeView.setTextColor(pillColor);
                badgeBg.setColor(Theme.multAlpha(pillColor, 0.14f));
                badgeView.setVisibility(VISIBLE);
            } else {
                badgeView.setVisibility(GONE);
            }

            summaryView.setTextColor(paused ? VeyraActionLogActivity.COLOR_ORANGE : gray);
            summaryView.setText(VeyraActionWatch.summary(currentAccount, uid));

            metaView.setTextColor(gray);
            if (item.stats != null && item.stats.total > 0) {
                metaView.setText(item.stats.total + (item.stats.total == 1 ? " event" : " events")
                        + "  ·  Last: " + VeyraActionLogActivity.dateTime(item.stats.last));
                metaView.setVisibility(VISIBLE);
            } else {
                metaView.setText("No events logged yet");
                metaView.setVisibility(VISIBLE);
            }

            tuneBtn.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader), PorterDuff.Mode.SRC_IN));
            tuneBtn.setOnClickListener(v -> VeyraWatchSheet.show(VeyraActionLogDashboardActivity.this, uid, VeyraActionLogDashboardActivity.this::rebuild));
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int min = AndroidUtilities.dp(72);
            if (getMeasuredHeight() < min) {
                setMeasuredDimension(getMeasuredWidth(), min);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float left = LocaleController.isRTL ? 0 : AndroidUtilities.dp(74);
            float right = getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(74) : 0);
            canvas.drawLine(left, getMeasuredHeight() - 1, right, getMeasuredHeight() - 1, Theme.dividerPaint);
        }
    }

    // Avatar with the event's icon as a badge; name and time; the event; its detail.
    private final class FeedCell extends FrameLayout {
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final ImageView badgeView;
        private final TextView nameView;
        private final TextView timeView;
        private final TextView titleView;
        private final TextView detailView;

        FeedCell(Context context) {
            super(context);
            setWillNotDraw(false);
            boolean rtl = LocaleController.isRTL;
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(22));
            addView(avatarView, LayoutHelper.createFrame(44, 44, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 16, 10, 16, 0));

            badgeView = new ImageView(context);
            badgeView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            badgeView.setPadding(AndroidUtilities.dp(3), AndroidUtilities.dp(3), AndroidUtilities.dp(3), AndroidUtilities.dp(3));
            addView(badgeView, LayoutHelper.createFrame(22, 22, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 44, 36, 44, 0));

            LinearLayout content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);
            LinearLayout top = new LinearLayout(context);
            top.setOrientation(LinearLayout.HORIZONTAL);
            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            nameView.setTypeface(AndroidUtilities.bold());
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            timeView.setSingleLine(true);
            if (rtl) {
                top.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 8, 0));
                top.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            } else {
                top.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                top.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 2, 0, 0));
            }
            content.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            titleView.setMaxLines(2);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            detailView = new TextView(context);
            detailView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            detailView.setMaxLines(2);
            detailView.setEllipsize(TextUtils.TruncateAt.END);
            detailView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(detailView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, rtl ? 16 : 74, 10, rtl ? 74 : 16, 10));
        }

        void set(VeyraActionLog.Entry e) {
            TLGen_User user = getMessagesController().getUser(e.uid);
            if (user == null) {
                user = org.veyra.client.VeyraScope.findUser(currentAccount, e.uid);
            }
            if (user != null) {
                avatarDrawable.setInfo(user);
                avatarView.setForUserOrChat(user, avatarDrawable);
            } else {
                avatarDrawable.setInfo(e.uid, nameOf(e.uid), null);
                avatarView.setImageDrawable(avatarDrawable);
            }
            int color = VeyraActionLogActivity.color(e.type);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(color);
            bg.setStroke(AndroidUtilities.dp(2), Theme.getColor(Theme.key_windowBackgroundWhite));
            badgeView.setBackground(bg);
            badgeView.setImageResource(VeyraActionLogActivity.icon(e.type));
            badgeView.setColorFilter(new PorterDuffColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN));

            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            nameView.setTextColor(black);
            timeView.setTextColor(gray);
            titleView.setTextColor(black);
            detailView.setTextColor(gray);
            nameView.setText(Emoji.replaceEmoji(nameOf(e.uid), nameView.getPaint().getFontMetricsInt(), false));
            timeView.setText(VeyraActionLogActivity.time(e.date));
            titleView.setText(Emoji.replaceEmoji(VeyraActionLogActivity.title(e), titleView.getPaint().getFontMetricsInt(), false));
            String detail = VeyraActionLogActivity.detail(e);
            if (TextUtils.isEmpty(detail)) {
                detailView.setVisibility(GONE);
            } else {
                detailView.setVisibility(VISIBLE);
                detailView.setText(Emoji.replaceEmoji(detail.replace('\n', ' '), detailView.getPaint().getFontMetricsInt(), false));
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int min = AndroidUtilities.dp(66);
            if (getMeasuredHeight() < min) {
                setMeasuredDimension(getMeasuredWidth(), min);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float left = LocaleController.isRTL ? 0 : AndroidUtilities.dp(74);
            float right = getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(74) : 0);
            canvas.drawLine(left, getMeasuredHeight() - 1, right, getMeasuredHeight() - 1, Theme.dividerPaint);
        }
    }

    // Rank, avatar, name (with a clean Watch status pill when watched) and the person's counts.
    private final class PersonCell extends FrameLayout {
        private final TextView rankView;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView nameView;
        private final TextView watchPill;
        private final GradientDrawable watchPillBg = new GradientDrawable();
        private final TextView statsView;

        PersonCell(Context context) {
            super(context);
            setWillNotDraw(false);
            boolean rtl = LocaleController.isRTL;
            rankView = new TextView(context);
            rankView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            rankView.setTypeface(AndroidUtilities.bold());
            rankView.setGravity(Gravity.CENTER);
            addView(rankView, LayoutHelper.createFrame(32, LayoutHelper.MATCH_PARENT, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 8, 0, 8, 0));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(22));
            addView(avatarView, LayoutHelper.createFrame(44, 44, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 42, 0, 42, 0));

            LinearLayout content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);

            LinearLayout nameRow = new LinearLayout(context);
            nameRow.setOrientation(LinearLayout.HORIZONTAL);
            nameRow.setGravity(Gravity.CENTER_VERTICAL);

            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            nameView.setTypeface(AndroidUtilities.bold());
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);

            watchPill = new TextView(context);
            watchPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            watchPill.setTypeface(AndroidUtilities.bold());
            watchPill.setSingleLine(true);
            watchPill.setPadding(AndroidUtilities.dp(7), AndroidUtilities.dp(2), AndroidUtilities.dp(7), AndroidUtilities.dp(2));
            watchPillBg.setCornerRadius(AndroidUtilities.dp(8));
            watchPill.setBackground(watchPillBg);
            watchPill.setVisibility(GONE);

            if (rtl) {
                nameRow.addView(watchPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
                nameRow.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            } else {
                nameRow.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                nameRow.addView(watchPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
            }
            content.addView(nameRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            statsView = new TextView(context);
            statsView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            statsView.setMaxLines(3);
            statsView.setEllipsize(TextUtils.TruncateAt.END);
            statsView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(statsView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, rtl ? 16 : 98, 10, rtl ? 98 : 16, 10));
        }

        void set(VeyraActionLog.PersonStats p, int rank) {
            TLGen_User user = getMessagesController().getUser(p.uid);
            if (user == null) {
                user = org.veyra.client.VeyraScope.findUser(currentAccount, p.uid);
            }
            if (user != null) {
                avatarDrawable.setInfo(user);
                avatarView.setForUserOrChat(user, avatarDrawable);
            } else {
                avatarDrawable.setInfo(p.uid, nameOf(p.uid), null);
                avatarView.setImageDrawable(avatarDrawable);
            }
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            rankView.setTextColor(rank <= 3 ? Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader) : gray);
            rankView.setText(String.valueOf(rank));
            nameView.setTextColor(black);
            nameView.setText(Emoji.replaceEmoji(nameOf(p.uid), nameView.getPaint().getFontMetricsInt(), false));

            if (VeyraActionWatch.isWatched(currentAccount, p.uid)) {
                boolean paused = VeyraActionWatch.isGloballyPaused() || VeyraActionWatch.isSnoozed(currentAccount, p.uid);
                int c = paused ? VeyraActionLogActivity.COLOR_ORANGE : VeyraActionLogActivity.COLOR_GREEN;
                watchPill.setText(paused ? "Snoozed" : "Watching");
                watchPill.setTextColor(c);
                watchPillBg.setColor(Theme.multAlpha(c, 0.14f));
                watchPill.setVisibility(VISIBLE);
            } else {
                watchPill.setVisibility(GONE);
            }

            SpannableStringBuilder sb = new SpannableStringBuilder();
            appendStat(sb, p.total, p.total == 1 ? "event" : "events", black);
            appendStat(sb, p.deleted, "deleted", VeyraActionLogActivity.COLOR_RED);
            appendStat(sb, p.edited, "edited", VeyraActionLogActivity.COLOR_ORANGE);
            appendStat(sb, p.reactions, p.reactions == 1 ? "reaction" : "reactions", VeyraActionLogActivity.COLOR_PURPLE);
            appendStat(sb, p.profile, "profile", VeyraActionLogActivity.COLOR_BLUE);
            sb.append("\nLast: ").append(VeyraActionLogActivity.dateTime(p.last));
            statsView.setTextColor(gray);
            statsView.setText(sb);
        }

        private void appendStat(SpannableStringBuilder sb, int value, String label, int color) {
            if (value <= 0) {
                return;
            }
            if (sb.length() > 0) {
                sb.append("  ·  ");
            }
            int start = sb.length();
            sb.append(String.valueOf(value));
            sb.setSpan(new ForegroundColorSpan(color), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(' ').append(label);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int min = AndroidUtilities.dp(68);
            if (getMeasuredHeight() < min) {
                setMeasuredDimension(getMeasuredWidth(), min);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float left = LocaleController.isRTL ? 0 : AndroidUtilities.dp(98);
            float right = getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(98) : 0);
            canvas.drawLine(left, getMeasuredHeight() - 1, right, getMeasuredHeight() - 1, Theme.dividerPaint);
        }
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        ListAdapter(Context context) {
            this.context = context;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public int getItemViewType(int position) {
            Object o = rows.get(position);
            if (o == SORT_ROW) return VIEW_SORT;
            if (o == WATCH_CONTROL_ROW) return VIEW_WATCH_CONTROL;
            if (o == WATCH_EMPTY_ROW) return VIEW_WATCH_EMPTY;
            if (o instanceof WatchedItem) return VIEW_WATCHED;
            if (o instanceof VeyraActionLog.Entry) return VIEW_FEED;
            if (o instanceof VeyraActionLog.PersonStats) return VIEW_PERSON;
            return VIEW_HEADER;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int type = holder.getItemViewType();
            return type == VIEW_FEED || type == VIEW_PERSON || type == VIEW_WATCHED;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == VIEW_FEED) {
                view = new FeedCell(context);
                view.setBackground(Theme.getSelectorDrawable(false));
            } else if (viewType == VIEW_PERSON) {
                view = new PersonCell(context);
                view.setBackground(Theme.getSelectorDrawable(false));
            } else if (viewType == VIEW_WATCHED) {
                view = new WatchedCell(context);
                view.setBackground(Theme.getSelectorDrawable(false));
            } else if (viewType == VIEW_WATCH_CONTROL) {
                view = new WatchControlCell(context);
            } else if (viewType == VIEW_WATCH_EMPTY) {
                view = new WatchEmptyCell(context);
            } else if (viewType == VIEW_SORT) {
                VeyraStatsViews.ChipsRow chips = new VeyraStatsViews.ChipsRow(context);
                chips.setPadding(0, AndroidUtilities.dp(10), 0, AndroidUtilities.dp(6));
                view = chips;
            } else {
                view = new HeaderCell(context);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Object o = rows.get(position);
            int type = holder.getItemViewType();
            if (type == VIEW_FEED) {
                ((FeedCell) holder.itemView).set((VeyraActionLog.Entry) o);
            } else if (type == VIEW_PERSON) {
                int rank = rows.get(0) == SORT_ROW ? position : position + 1;
                ((PersonCell) holder.itemView).set((VeyraActionLog.PersonStats) o, rank);
            } else if (type == VIEW_WATCHED) {
                ((WatchedCell) holder.itemView).set((WatchedItem) o);
            } else if (type == VIEW_WATCH_CONTROL) {
                ((WatchControlCell) holder.itemView).bind();
            } else if (type == VIEW_WATCH_EMPTY) {
                ((WatchEmptyCell) holder.itemView).bind();
            } else if (type == VIEW_SORT) {
                ((VeyraStatsViews.ChipsRow) holder.itemView).set(
                        new int[]{SORT_TOTAL, SORT_DELETED, SORT_EDITED, SORT_RECENT},
                        new String[]{"Most active", "Most deletions", "Most edits", "Latest"},
                        sort, id -> {
                            sort = id;
                            rebuild();
                        });
            } else {
                ((HeaderCell) holder.itemView).set((String) o);
            }
        }
    }
}
