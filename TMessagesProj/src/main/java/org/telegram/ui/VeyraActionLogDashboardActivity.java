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
import org.telegram.ui.Components.TypefaceSpan;
import org.veyra.client.VeyraActionLog;
import org.veyra.client.VeyraActionWatch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;

// Veyra: the Action Log of everyone at once (Settings > Message History, or ⋮ in a person's log).
// Feed: the newest events of all people, grouped by day. People: a leaderboard (most events,
// deletions, edits, latest activity) with watched people marked. Search filters both; ⋮ exports all.
public class VeyraActionLogDashboardActivity extends BaseFragment implements VeyraActionLog.Listener {

    private static final int MENU_OTHER = 1;
    private static final int MENU_SEARCH = 2;
    private static final int MENU_EXPORT_CSV = 3;
    private static final int MENU_EXPORT_JSON = 4;
    private static final int MENU_SETTINGS = 5;

    private static final int TAB_FEED = 0;
    private static final int TAB_PEOPLE = 1;

    private static final int SORT_TOTAL = 0;
    private static final int SORT_DELETED = 1;
    private static final int SORT_EDITED = 2;
    private static final int SORT_RECENT = 3;

    private static final int FEED_LIMIT = 1000;

    private static final int VIEW_HEADER = 0;
    private static final int VIEW_FEED = 1;
    private static final int VIEW_PERSON = 2;
    private static final int VIEW_SORT = 3;

    private ArrayList<VeyraActionLog.Entry> feed = new ArrayList<>();
    private ArrayList<VeyraActionLog.PersonStats> people = new ArrayList<>();
    private final ArrayList<Object> rows = new ArrayList<>();
    private int currentTab = TAB_FEED;
    private int sort = SORT_TOTAL;
    private String query;
    private boolean feedLoaded;
    private boolean peopleLoaded;

    private RecyclerListView listView;
    private ListAdapter adapter;
    private EmptyTextProgressView emptyView;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;

    // Marker row for the sort chips of the People tab.
    private static final Object SORT_ROW = new Object();

    @Override
    public boolean onFragmentCreate() {
        VeyraActionLog.addListener(this);
        reload();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        VeyraActionLog.removeListener(this);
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

    private void rebuild() {
        rows.clear();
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
            boolean loaded = currentTab == TAB_FEED ? feedLoaded : peopleLoaded;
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
        searchItem.setSearchFieldHint("Search people and events");
        ActionBarMenuItem other = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        other.addSubItem(MENU_EXPORT_CSV, R.drawable.msg_download, "Export CSV");
        other.addSubItem(MENU_EXPORT_JSON, R.drawable.msg_download, "Export JSON");
        other.addSubItem(MENU_SETTINGS, R.drawable.msg_settings, "Settings");

        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = frame;

        tabsCell = new VeyraSettingsBaseActivity.TabsCell(context);
        tabsCell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        tabsCell.set(VeyraSettingsRow.tabs(new int[]{TAB_FEED, TAB_PEOPLE}, new String[]{"Feed", "People"}, currentTab, id -> {
            currentTab = id;
            rebuild();
        }));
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
                    : o instanceof VeyraActionLog.PersonStats ? ((VeyraActionLog.PersonStats) o).uid : 0;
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
            rebuild(); // watch marks may have changed in a person's log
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

    // Rank, avatar, name (with a bell when watched) and the person's counts.
    private final class PersonCell extends FrameLayout {
        private final TextView rankView;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView nameView;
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
            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            nameView.setTypeface(AndroidUtilities.bold());
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(nameView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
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
            String name = nameOf(p.uid) + (VeyraActionWatch.isWatched(currentAccount, p.uid) ? "  🔔" : "");
            nameView.setText(Emoji.replaceEmoji(name, nameView.getPaint().getFontMetricsInt(), false));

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
            if (o instanceof VeyraActionLog.Entry) return VIEW_FEED;
            if (o instanceof VeyraActionLog.PersonStats) return VIEW_PERSON;
            return VIEW_HEADER;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int type = holder.getItemViewType();
            return type == VIEW_FEED || type == VIEW_PERSON;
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
