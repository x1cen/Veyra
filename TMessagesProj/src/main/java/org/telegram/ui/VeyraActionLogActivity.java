package org.telegram.ui;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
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
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.TypefaceSpan;
import org.veyra.client.VeyraActionLog;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraUIConfig;

import java.util.ArrayList;
import java.util.Calendar;

// Veyra: Action Log of one private chat, opened from the icon next to ⋮ in the user's profile.
// A summary card on top, then a timeline grouped by day, newest first: each event has a tinted icon
// on a vertical line, its time, and a body that fits the event (quoted message, before/after of an
// edit, old → new of a profile field). Online/offline pairs are shown as one session.
public class VeyraActionLogActivity extends BaseFragment implements VeyraActionLog.Listener {

    private static final int MENU_OTHER = 1;
    private static final int MENU_SHARE = 2;
    private static final int MENU_COPY = 3;
    private static final int MENU_CLEAR = 4;
    private static final int MENU_SETTINGS = 5;

    private static final int VIEW_SUMMARY = 0;
    private static final int VIEW_DAY = 1;
    private static final int VIEW_ENTRY = 2;

    // Event colors: destructive, changes to messages, profile, presence.
    private static final int COLOR_RED = 0xFFE5534B;
    private static final int COLOR_ORANGE = 0xFFF09F1B;
    private static final int COLOR_BLUE = 0xFF4F85F6;
    private static final int COLOR_GREEN = 0xFF3FB950;
    private static final int COLOR_PURPLE = 0xFF8E7CF0;

    private final long userId;

    private RecyclerListView listView;
    private ListAdapter adapter;
    private EmptyTextProgressView emptyView;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;

    private ArrayList<VeyraActionLog.Entry> all = new ArrayList<>();
    // What the list shows: Summary, day headers (String) and Item.
    private final ArrayList<Object> rows = new ArrayList<>();
    private int currentTab = VeyraActionLog.GROUP_ALL;
    private boolean loaded;

    // One timeline row: a logged event, or an online session made of an "online" and the next "offline".
    private static final class Item {
        VeyraActionLog.Entry entry;
        int sessionStart; // > 0: an online session from sessionStart to entry.date
        boolean firstOfDay;
        boolean lastOfDay;

        int date() {
            return entry.date;
        }
    }

    private static final class Summary {
        int deleted;
        int edited;
        int reactions;
        int profile;
        int since;
        int total;
    }

    public VeyraActionLogActivity(long userId) {
        this.userId = userId;
    }

    // Private chats with people only: not your own profile, bots or Telegram's service accounts.
    public static boolean isAvailable(int account, long userId, boolean myProfile) {
        if (myProfile || userId <= 0 || userId == 777000 || userId == 42777 || userId == UserConfig.getInstance(account).getClientUserId()) {
            return false;
        }
        TLRPC.User user = org.telegram.messenger.MessagesController.getInstance(account).getUser(userId);
        return user == null || !user.bot;
    }

    @Override
    public boolean onFragmentCreate() {
        VeyraActionLog.addListener(this);
        reload();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        VeyraActionLog.removeListener(this);
        super.onFragmentDestroy();
    }

    @Override
    public void onActionLogChanged(int account, long uid) {
        if (account == currentAccount && (uid == userId || uid == 0)) {
            reload();
        }
    }

    private void reload() {
        VeyraActionLog.load(currentAccount, userId, list -> {
            all = list;
            loaded = true;
            rebuild();
        });
    }

    private TLRPC.User user() {
        return getMessagesController().getUser(userId);
    }

    private String userName() {
        TLRPC.User user = user();
        return user != null ? UserObject.getUserName(user) : "";
    }

    // ---- building the list ----

    // Newest first; an "offline" right after an "online" (in time) becomes one session row.
    private ArrayList<Item> buildItems() {
        ArrayList<Item> items = new ArrayList<>();
        boolean[] consumed = new boolean[all.size()];
        // Session rows by the index of their "offline" entry.
        android.util.SparseArray<Item> sessions = new android.util.SparseArray<>();
        int lastOffline = -1; // newest "offline" not yet matched, while walking from new to old
        for (int i = 0; i < all.size(); i++) {
            VeyraActionLog.Entry e = all.get(i);
            if (e.type != VeyraActionLog.TYPE_ONLINE) {
                continue;
            }
            if ("0".equals(e.newValue)) {
                lastOffline = i;
            } else if (lastOffline >= 0) {
                consumed[i] = true;
                consumed[lastOffline] = true;
                Item session = new Item();
                session.entry = all.get(lastOffline);
                session.sessionStart = e.date;
                sessions.put(lastOffline, session);
                lastOffline = -1;
            } else {
                lastOffline = -1;
            }
        }
        for (int i = 0; i < all.size(); i++) {
            Item session = sessions.get(i);
            if (session != null) {
                items.add(session);
                continue;
            }
            if (consumed[i]) {
                continue;
            }
            Item item = new Item();
            item.entry = all.get(i);
            items.add(item);
        }
        return items;
    }

    private Summary buildSummary() {
        Summary s = new Summary();
        for (int i = 0; i < all.size(); i++) {
            VeyraActionLog.Entry e = all.get(i);
            switch (e.type) {
                case VeyraActionLog.TYPE_MESSAGE_DELETED:
                    s.deleted++;
                    break;
                case VeyraActionLog.TYPE_MESSAGES_DELETED:
                    s.deleted += Math.max(1, e.extra);
                    break;
                case VeyraActionLog.TYPE_MESSAGE_EDITED:
                    s.edited++;
                    break;
                case VeyraActionLog.TYPE_REACTION_ADDED:
                case VeyraActionLog.TYPE_REACTION_REMOVED:
                    s.reactions++;
                    break;
                default:
                    if (VeyraActionLog.groupOf(e.type) == VeyraActionLog.GROUP_PROFILE) {
                        s.profile++;
                    }
                    break;
            }
            if (s.since == 0 || e.date < s.since) {
                s.since = e.date;
            }
        }
        s.total = all.size();
        return s;
    }

    private boolean hasActivity() {
        for (int i = 0; i < all.size(); i++) {
            if (VeyraActionLog.groupOf(all.get(i).type) == VeyraActionLog.GROUP_ACTIVITY) {
                return true;
            }
        }
        return false;
    }

    private void setupTabs() {
        if (tabsCell == null) {
            return;
        }
        boolean activity = VeyraUIConfig.actionLogOnline || hasActivity();
        if (!activity && currentTab == VeyraActionLog.GROUP_ACTIVITY) {
            currentTab = VeyraActionLog.GROUP_ALL;
        }
        int[] ids = activity
                ? new int[]{VeyraActionLog.GROUP_ALL, VeyraActionLog.GROUP_MESSAGES, VeyraActionLog.GROUP_PROFILE, VeyraActionLog.GROUP_ACTIVITY}
                : new int[]{VeyraActionLog.GROUP_ALL, VeyraActionLog.GROUP_MESSAGES, VeyraActionLog.GROUP_PROFILE};
        String[] titles = activity
                ? new String[]{"All", "Messages", "Profile", "Online"}
                : new String[]{"All", "Messages", "Profile"};
        tabsCell.set(VeyraSettingsRow.tabs(ids, titles, currentTab, id -> {
            currentTab = id;
            rebuild();
        }));
    }

    private void rebuild() {
        rows.clear();
        setupTabs();
        ArrayList<Item> items = buildItems();
        int shown = 0;
        long lastDay = -1;
        Item previous = null;
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            if (currentTab != VeyraActionLog.GROUP_ALL && VeyraActionLog.groupOf(item.entry.type) != currentTab) {
                continue;
            }
            long day = dayKey(item.date());
            if (day != lastDay) {
                if (previous != null) {
                    previous.lastOfDay = true;
                }
                rows.add(dayTitle(item.date()));
                item.firstOfDay = true;
                lastDay = day;
            }
            rows.add(item);
            previous = item;
            shown++;
        }
        if (previous != null) {
            previous.lastOfDay = true;
        }
        if (shown > 0 && currentTab == VeyraActionLog.GROUP_ALL) {
            rows.add(0, buildSummary());
        }
        if (emptyView != null) {
            if (!loaded) {
                emptyView.showProgress();
            } else {
                emptyView.showTextView();
                if (!VeyraUIConfig.actionLogEnabled) {
                    emptyView.setText("Action Log is off.\nTurn it on in Veyra Settings > Message History.");
                } else if (all.isEmpty()) {
                    emptyView.setText("Nothing logged yet.\nDeleted and edited messages and profile changes will show up here.");
                } else {
                    emptyView.setText("Nothing in this category yet.");
                }
            }
        }
        if (actionBar != null) {
            actionBar.setSubtitle(userName() + (loaded ? " • " + (all.size() == 1 ? "1 event" : all.size() + " events") : ""));
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private static long dayKey(int date) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(date * 1000L);
        return c.get(Calendar.YEAR) * 1000L + c.get(Calendar.DAY_OF_YEAR);
    }

    private static String dayTitle(int date) {
        long today = dayKey((int) (System.currentTimeMillis() / 1000));
        long day = dayKey(date);
        if (day == today) {
            return "Today";
        }
        if (day == dayKey((int) (System.currentTimeMillis() / 1000) - 86400)) {
            return "Yesterday";
        }
        return LocaleController.formatDateChat(date, true);
    }

    // ---- screen ----

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Action Log");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_SHARE) {
                    shareLog();
                } else if (id == MENU_COPY) {
                    AndroidUtilities.addToClipboard(buildText());
                    BulletinFactory.of(VeyraActionLogActivity.this).createCopyBulletin("Log copied").show();
                } else if (id == MENU_CLEAR) {
                    confirmClear();
                } else if (id == MENU_SETTINGS) {
                    presentFragment(new VeyraSettingsActivity(VeyraSettingsActivity.SECTION_HISTORY));
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem other = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        other.addSubItem(MENU_SHARE, R.drawable.msg_shareout, "Share Log");
        other.addSubItem(MENU_COPY, R.drawable.msg_copy, "Copy Log");
        other.addSubItem(MENU_SETTINGS, R.drawable.msg_settings, "Action Log Settings");
        other.addSubItem(MENU_CLEAR, R.drawable.msg_delete, "Clear Log");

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
            Item item = itemAt(position);
            if (item != null && item.entry.mid > 0 && item.sessionStart == 0) {
                Bundle args = new Bundle();
                args.putLong("user_id", userId);
                args.putInt("message_id", item.entry.mid);
                presentFragment(new ChatActivity(args));
            }
        });
        listView.setOnItemLongClickListener((view, position) -> {
            Item item = itemAt(position);
            if (item == null) {
                return false;
            }
            AndroidUtilities.addToClipboard(itemText(item));
            BulletinFactory.of(this).createCopyBulletin("Copied").show();
            return true;
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        rebuild();
        return fragmentView;
    }

    private Item itemAt(int position) {
        if (position < 0 || position >= rows.size() || !(rows.get(position) instanceof Item)) {
            return null;
        }
        return (Item) rows.get(position);
    }

    // ---- texts ----

    private static String reaction(String key) {
        if (key == null) return "";
        return VeyraEditHistoryManager.customEmojiId(key) != 0 ? "a custom emoji" : key;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    static String title(VeyraActionLog.Entry e) {
        switch (e.type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
                return e.extra == 1 ? "Deleted your message" : "Deleted their message";
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
                return "Deleted " + e.extra + " messages";
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
                return "Edited a message";
            case VeyraActionLog.TYPE_REACTION_ADDED:
                return "Reacted " + reaction(e.newValue);
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return "Took back " + reaction(e.newValue);
            case VeyraActionLog.TYPE_NAME:
                return "Changed name";
            case VeyraActionLog.TYPE_USERNAME:
                return isEmpty(e.newValue) ? "Removed username" : isEmpty(e.oldValue) ? "Set a username" : "Changed username";
            case VeyraActionLog.TYPE_PHOTO:
                return "0".equals(e.newValue) ? "Removed profile photo" : "0".equals(e.oldValue) ? "Set a profile photo" : "Changed profile photo";
            case VeyraActionLog.TYPE_PHONE:
                return "Changed phone number";
            case VeyraActionLog.TYPE_BIO:
                return isEmpty(e.newValue) ? "Removed bio" : isEmpty(e.oldValue) ? "Added a bio" : "Changed bio";
            case VeyraActionLog.TYPE_PREMIUM:
                return "1".equals(e.newValue) ? "Got Telegram Premium" : "Telegram Premium ended";
            case VeyraActionLog.TYPE_CONTACT:
                return "1".equals(e.newValue) ? "Added you to contacts" : "Removed you from contacts";
            case VeyraActionLog.TYPE_ONLINE:
                return "1".equals(e.newValue) ? "Came online" : "Went offline";
            case VeyraActionLog.TYPE_CHAT_WIPED:
                return "Deleted the chat for both sides";
            case VeyraActionLog.TYPE_ACCOUNT_DELETED:
                return "Deleted their Telegram account";
            default:
                return "Update";
        }
    }

    private static String sessionTitle(Item item) {
        return "Was online";
    }

    private static String sessionDetail(Item item) {
        int minutes = Math.max(0, (item.entry.date - item.sessionStart) / 60);
        String length;
        if (minutes < 1) {
            length = "under a minute";
        } else if (minutes < 60) {
            length = minutes + " min";
        } else {
            int h = minutes / 60;
            int m = minutes % 60;
            length = h + " h" + (m > 0 ? " " + m + " min" : "");
        }
        return time(item.sessionStart) + " – " + time(item.entry.date) + "  ·  " + length;
    }

    // Plain-text detail, for copying and sharing.
    static String detail(VeyraActionLog.Entry e) {
        switch (e.type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_REACTION_ADDED:
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return isEmpty(e.oldValue) ? null : e.oldValue;
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
                return deletedMine(e) > 0 ? deletedMine(e) + " of them were yours" : "All of them were theirs";
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
                return "Before: " + (isEmpty(e.oldValue) ? "(empty)" : e.oldValue) + "\nAfter: " + (isEmpty(e.newValue) ? "(empty)" : e.newValue);
            case VeyraActionLog.TYPE_NAME:
            case VeyraActionLog.TYPE_USERNAME:
            case VeyraActionLog.TYPE_PHONE:
            case VeyraActionLog.TYPE_BIO:
                if (isEmpty(e.oldValue)) return e.newValue;
                if (isEmpty(e.newValue)) return "Was: " + e.oldValue;
                return e.oldValue + "  →  " + e.newValue;
            default:
                return null;
        }
    }

    private static int deletedMine(VeyraActionLog.Entry e) {
        if (e.newValue == null) {
            return 0;
        }
        int i = e.newValue.indexOf(':');
        try {
            return i >= 0 ? Integer.parseInt(e.newValue.substring(i + 1)) : 0;
        } catch (NumberFormatException ignore) {
            return 0;
        }
    }

    private static int icon(int type) {
        switch (type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
                return R.drawable.msg_delete;
            case VeyraActionLog.TYPE_CHAT_WIPED:
                return R.drawable.msg_clear;
            case VeyraActionLog.TYPE_ACCOUNT_DELETED:
                return R.drawable.msg_user_remove;
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
                return R.drawable.msg_edit;
            case VeyraActionLog.TYPE_REACTION_ADDED:
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return R.drawable.msg_reactions2;
            case VeyraActionLog.TYPE_NAME:
                return R.drawable.msg_openprofile;
            case VeyraActionLog.TYPE_USERNAME:
                return R.drawable.msg_mention;
            case VeyraActionLog.TYPE_PHOTO:
                return R.drawable.msg_photos;
            case VeyraActionLog.TYPE_PHONE:
                return R.drawable.msg_calls;
            case VeyraActionLog.TYPE_BIO:
                return R.drawable.msg_info;
            case VeyraActionLog.TYPE_PREMIUM:
                return R.drawable.msg_premium_prolfilestar;
            case VeyraActionLog.TYPE_CONTACT:
                return R.drawable.msg_addcontact;
            case VeyraActionLog.TYPE_ONLINE:
                return R.drawable.msg_online;
            default:
                return R.drawable.msg_recent;
        }
    }

    private static int color(int type) {
        switch (type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
            case VeyraActionLog.TYPE_CHAT_WIPED:
            case VeyraActionLog.TYPE_ACCOUNT_DELETED:
                return COLOR_RED;
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
                return COLOR_ORANGE;
            case VeyraActionLog.TYPE_REACTION_ADDED:
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return COLOR_PURPLE;
            case VeyraActionLog.TYPE_ONLINE:
                return COLOR_GREEN;
            default:
                return COLOR_BLUE;
        }
    }

    private static String time(int date) {
        return LocaleController.getInstance().getFormatterDay().format(date * 1000L);
    }

    private static String itemText(Item item) {
        VeyraActionLog.Entry e = item.entry;
        if (item.sessionStart > 0) {
            return LocaleController.formatDateChat(e.date, true) + " — " + sessionTitle(item) + " " + sessionDetail(item);
        }
        String d = detail(e);
        return LocaleController.formatDateChat(e.date, true) + " " + time(e.date) + " — " + title(e)
                + (d != null ? "\n    " + d.replace("\n", "\n    ") : "");
    }

    private String buildText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Action Log — ").append(userName()).append('\n');
        for (int i = 0; i < rows.size(); i++) {
            Object o = rows.get(i);
            if (o instanceof Item) {
                sb.append('\n').append(itemText((Item) o));
            }
        }
        return sb.toString();
    }

    private void shareLog() {
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_TEXT, buildText());
            getParentActivity().startActivity(Intent.createChooser(intent, "Share Log"));
        } catch (Throwable ignore) {
        }
    }

    private void confirmClear() {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Clear Log");
        builder.setMessage("Delete the whole Action Log of " + userName() + "? This can't be undone.");
        builder.setPositiveButton("Clear", (dialog, which) -> VeyraActionLog.clear(currentAccount, userId, null));
        builder.setNegativeButton("Cancel", null);
        AlertDialog alert = builder.create();
        showDialog(alert);
        alert.redPositive();
    }

    // ---- views ----

    // Rounded block with a colored bar on the leading side, for quoted message text.
    private static final class QuoteDrawable extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        void setColor(int color) {
            fill.setColor(Theme.multAlpha(color, 0.10f));
            bar.setColor(color);
            invalidateSelf();
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect b = getBounds();
            float r = AndroidUtilities.dp(6);
            rect.set(b);
            canvas.drawRoundRect(rect, r, r, fill);
            canvas.save();
            canvas.clipRect(b);
            float w = AndroidUtilities.dp(3);
            if (LocaleController.isRTL) {
                rect.set(b.right - w * 2, b.top, b.right, b.bottom);
                canvas.clipRect(b.right - w, b.top, b.right, b.bottom);
            } else {
                rect.set(b.left, b.top, b.left + w * 2, b.bottom);
                canvas.clipRect(b.left, b.top, b.left + w, b.bottom);
            }
            canvas.drawRoundRect(rect, r, r, bar);
            canvas.restore();
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static TextView quoteView(Context context) {
        TextView view = new TextView(context);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        view.setMaxLines(6);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setLineSpacing(AndroidUtilities.dp(1), 1f);
        view.setBackground(new QuoteDrawable());
        if (LocaleController.isRTL) {
            view.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(6), AndroidUtilities.dp(11), AndroidUtilities.dp(7));
        } else {
            view.setPadding(AndroidUtilities.dp(11), AndroidUtilities.dp(6), AndroidUtilities.dp(8), AndroidUtilities.dp(7));
        }
        return view;
    }

    // Small bold colored label on its own line, then the text.
    private static CharSequence labeled(String label, int labelColor, CharSequence text, Paint.FontMetricsInt fm) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append(label);
        sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new ForegroundColorSpan(labelColor), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new RelativeSizeSpan(0.86f), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append('\n');
        sb.append(Emoji.replaceEmoji(text, fm, false));
        return sb;
    }

    private static final class SummaryCell extends FrameLayout {
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView nameView;
        private final TextView sinceView;
        private final LinearLayout statsLayout;
        private final TextView[] statViews = new TextView[4];

        SummaryCell(Context context) {
            super(context);
            setWillNotDraw(false);
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(26));
            addView(avatarView, LayoutHelper.createFrame(52, 52, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 18, 16, 18, 0));

            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            nameView.setTypeface(AndroidUtilities.bold());
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            addView(nameView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, LocaleController.isRTL ? 18 : 84, 21, LocaleController.isRTL ? 84 : 18, 0));

            sinceView = new TextView(context);
            sinceView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            sinceView.setSingleLine(true);
            sinceView.setEllipsize(TextUtils.TruncateAt.END);
            sinceView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            addView(sinceView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, LocaleController.isRTL ? 18 : 84, 45, LocaleController.isRTL ? 84 : 18, 0));

            statsLayout = new LinearLayout(context);
            statsLayout.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < statViews.length; i++) {
                TextView v = new TextView(context);
                v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                v.setGravity(Gravity.CENTER);
                v.setMaxLines(2);
                v.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4), AndroidUtilities.dp(8));
                statViews[i] = v;
                statsLayout.addView(v, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, i == 0 ? 0 : 4, 0, i == statViews.length - 1 ? 0 : 4, 0));
            }
            addView(statsLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 14, 82, 14, 14));
        }

        void set(TLRPC.User user, String name, Summary s) {
            if (user != null) {
                avatarDrawable.setInfo(user);
                avatarView.setForUserOrChat(user, avatarDrawable);
            } else {
                avatarView.setImageDrawable(avatarDrawable);
            }
            nameView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            sinceView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            nameView.setText(Emoji.replaceEmoji(name, nameView.getPaint().getFontMetricsInt(), false));
            sinceView.setText((s.total == 1 ? "1 event" : s.total + " events") + (s.since > 0 ? "  ·  since " + LocaleController.formatDateChat(s.since, true) : ""));
            setStat(0, s.deleted, "deleted", COLOR_RED);
            setStat(1, s.edited, "edited", COLOR_ORANGE);
            setStat(2, s.reactions, "reactions", COLOR_PURPLE);
            setStat(3, s.profile, "profile", COLOR_BLUE);
        }

        private void setStat(int index, int value, String label, int color) {
            TextView v = statViews[index];
            int shown = value > 0 ? color : Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            SpannableStringBuilder sb = new SpannableStringBuilder(String.valueOf(value));
            sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(1.4f), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new ForegroundColorSpan(shown), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append('\n').append(label);
            v.setText(sb);
            v.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(10));
            bg.setColor(Theme.multAlpha(shown, value > 0 ? 0.10f : 0.06f));
            v.setBackground(bg);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            // A divider separates the card from the timeline below it.
            canvas.drawLine(0, getMeasuredHeight() - 1, getMeasuredWidth(), getMeasuredHeight() - 1, Theme.dividerPaint);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }
    }

    private static final class DayCell extends FrameLayout {
        private final TextView textView;

        DayCell(Context context) {
            super(context);
            textView = new TextView(context);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            textView.setTypeface(AndroidUtilities.bold());
            textView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 20, 18, 20, 6));
        }

        void set(String text) {
            textView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
            textView.setText(text);
        }
    }

    // A timeline row: icon on the line, title and time, then the body that fits the event.
    private static final class EntryCell extends FrameLayout {
        private static final int LINE_X = 36;
        private static final int ICON_SIZE = 32;
        private static final int ICON_TOP = 10;

        private final ImageView iconView;
        private final TextView titleView;
        private final TextView timeView;
        private final TextView bodyView;
        private final TextView quoteView;
        private final TextView quote2View;
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean lineAbove;
        private boolean lineBelow;

        EntryCell(Context context) {
            super(context);
            setWillNotDraw(false);

            iconView = new ImageView(context);
            iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iconView.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6));
            addView(iconView, LayoutHelper.createFrame(ICON_SIZE, ICON_SIZE, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LINE_X - ICON_SIZE / 2, ICON_TOP, LINE_X - ICON_SIZE / 2, 0));

            LinearLayout content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(context);
            top.setOrientation(LinearLayout.HORIZONTAL);
            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setMaxLines(2);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            timeView.setSingleLine(true);
            if (LocaleController.isRTL) {
                top.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 8, 0));
                top.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            } else {
                top.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                top.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 2, 0, 0));
            }
            content.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            bodyView = new TextView(context);
            bodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            bodyView.setMaxLines(6);
            bodyView.setEllipsize(TextUtils.TruncateAt.END);
            bodyView.setLineSpacing(AndroidUtilities.dp(1), 1f);
            bodyView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(bodyView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

            quoteView = quoteView(context);
            content.addView(quoteView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
            quote2View = quoteView(context);
            content.addView(quote2View, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

            addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP,
                    LocaleController.isRTL ? 18 : LINE_X + ICON_SIZE / 2 + 14, 15, LocaleController.isRTL ? LINE_X + ICON_SIZE / 2 + 14 : 18, 12));
        }

        void set(Item item) {
            VeyraActionLog.Entry e = item.entry;
            boolean session = item.sessionStart > 0;
            int color = color(e.type);

            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(Theme.multAlpha(color, 0.15f));
            iconView.setBackground(bg);
            iconView.setImageResource(icon(e.type));
            iconView.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));

            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            titleView.setTextColor(black);
            timeView.setTextColor(gray);
            bodyView.setTextColor(gray);
            quoteView.setTextColor(black);
            quote2View.setTextColor(black);
            linePaint.setColor(Theme.multAlpha(gray, 0.3f));
            linePaint.setStrokeWidth(AndroidUtilities.dp(2));

            Paint.FontMetricsInt fm = quoteView.getPaint().getFontMetricsInt();
            titleView.setText(Emoji.replaceEmoji(session ? sessionTitle(item) : title(e), titleView.getPaint().getFontMetricsInt(), false));
            timeView.setText(session ? "" : time(e.date));
            timeView.setVisibility(session ? GONE : VISIBLE);

            CharSequence body = null;
            CharSequence quote = null;
            int quoteColor = color;
            CharSequence quote2 = null;
            int quote2Color = color;
            if (session) {
                body = sessionDetail(item);
            } else {
                switch (e.type) {
                    case VeyraActionLog.TYPE_MESSAGE_DELETED:
                        if (!isEmpty(e.oldValue)) {
                            quote = Emoji.replaceEmoji(e.oldValue, fm, false);
                        } else {
                            body = "The text was not available";
                        }
                        break;
                    case VeyraActionLog.TYPE_MESSAGES_DELETED: {
                        int mine = deletedMine(e);
                        body = mine > 0 ? (mine == e.extra ? "All of them were yours" : mine + " of them were yours, " + (e.extra - mine) + " theirs") : "All of them were theirs";
                        break;
                    }
                    case VeyraActionLog.TYPE_MESSAGE_EDITED:
                        quote = labeled("Before", COLOR_RED, isEmpty(e.oldValue) ? "(empty)" : e.oldValue, fm);
                        quoteColor = COLOR_RED;
                        quote2 = labeled("After", COLOR_GREEN, isEmpty(e.newValue) ? "(empty)" : e.newValue, fm);
                        quote2Color = COLOR_GREEN;
                        break;
                    case VeyraActionLog.TYPE_REACTION_ADDED:
                    case VeyraActionLog.TYPE_REACTION_REMOVED:
                        if (!isEmpty(e.oldValue)) {
                            quote = Emoji.replaceEmoji(e.oldValue, fm, false);
                            quoteColor = gray;
                        }
                        break;
                    case VeyraActionLog.TYPE_NAME:
                    case VeyraActionLog.TYPE_USERNAME:
                    case VeyraActionLog.TYPE_PHONE:
                    case VeyraActionLog.TYPE_BIO:
                        body = change(e.oldValue, e.newValue, gray, black, bodyView.getPaint().getFontMetricsInt());
                        break;
                    case VeyraActionLog.TYPE_CHAT_WIPED:
                        body = "Messages Veyra kept are still in the chat";
                        break;
                    case VeyraActionLog.TYPE_ACCOUNT_DELETED:
                        body = "Veyra keeps their last name, username and photo, this log and kept messages until you delete the chat";
                        break;
                }
            }
            show(bodyView, body);
            show(quoteView, quote);
            show(quote2View, quote2);
            ((QuoteDrawable) quoteView.getBackground()).setColor(quoteColor);
            ((QuoteDrawable) quote2View.getBackground()).setColor(quote2Color);

            lineAbove = !item.firstOfDay;
            lineBelow = !item.lastOfDay;
            invalidate();
        }

        private static void show(TextView view, CharSequence text) {
            if (TextUtils.isEmpty(text)) {
                view.setVisibility(GONE);
            } else {
                view.setVisibility(VISIBLE);
                view.setText(text);
            }
        }

        // "old" struck through and dimmed, then "new" on the next line.
        private static CharSequence change(String oldValue, String newValue, int oldColor, int newColor, Paint.FontMetricsInt fm) {
            SpannableStringBuilder sb = new SpannableStringBuilder();
            if (!isEmpty(oldValue)) {
                sb.append(Emoji.replaceEmoji(oldValue, fm, false));
                sb.setSpan(new StrikethroughSpan(), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(oldColor), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (!isEmpty(newValue)) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                int start = sb.length();
                sb.append(Emoji.replaceEmoji(newValue, fm, false));
                sb.setSpan(new ForegroundColorSpan(newColor), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            return sb;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int min = AndroidUtilities.dp(ICON_TOP + ICON_SIZE + 12);
            if (getMeasuredHeight() < min) {
                setMeasuredDimension(getMeasuredWidth(), min);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float x = LocaleController.isRTL ? getMeasuredWidth() - AndroidUtilities.dp(LINE_X) : AndroidUtilities.dp(LINE_X);
            float gap = AndroidUtilities.dp(4);
            float iconTop = AndroidUtilities.dp(ICON_TOP);
            float iconBottom = iconTop + AndroidUtilities.dp(ICON_SIZE);
            if (lineAbove) {
                canvas.drawLine(x, 0, x, iconTop - gap, linePaint);
            }
            if (lineBelow) {
                canvas.drawLine(x, iconBottom + gap, x, getMeasuredHeight(), linePaint);
            }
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
            return o instanceof Item ? VIEW_ENTRY : o instanceof Summary ? VIEW_SUMMARY : VIEW_DAY;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == VIEW_ENTRY;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == VIEW_ENTRY) {
                view = new EntryCell(context);
                view.setBackground(Theme.getSelectorDrawable(false));
            } else if (viewType == VIEW_SUMMARY) {
                view = new SummaryCell(context);
            } else {
                view = new DayCell(context);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Object o = rows.get(position);
            int type = holder.getItemViewType();
            if (type == VIEW_ENTRY) {
                ((EntryCell) holder.itemView).set((Item) o);
            } else if (type == VIEW_SUMMARY) {
                ((SummaryCell) holder.itemView).set(user(), userName(), (Summary) o);
            } else {
                ((DayCell) holder.itemView).set((String) o);
            }
        }
    }
}
