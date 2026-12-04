package org.telegram.ui;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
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
import org.telegram.ui.Cells.GraySectionCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.veyra.client.VeyraActionLog;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraUIConfig;

import java.util.ArrayList;
import java.util.Calendar;

// Veyra: Action Log of one private chat, opened from the icon next to ⋮ in the user's profile.
// Newest events first, grouped by day, with tabs for messages, profile changes and activity.
public class VeyraActionLogActivity extends BaseFragment implements VeyraActionLog.Listener {

    private static final int MENU_OTHER = 1;
    private static final int MENU_SHARE = 2;
    private static final int MENU_COPY = 3;
    private static final int MENU_CLEAR = 4;
    private static final int MENU_SETTINGS = 5;

    private final long userId;

    private RecyclerListView listView;
    private ListAdapter adapter;
    private EmptyTextProgressView emptyView;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;

    private ArrayList<VeyraActionLog.Entry> all = new ArrayList<>();
    // Day headers (String) and entries, as shown.
    private final ArrayList<Object> rows = new ArrayList<>();
    private int currentTab = VeyraActionLog.GROUP_ALL;
    private boolean loaded;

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

    private String userName() {
        TLRPC.User user = getMessagesController().getUser(userId);
        return user != null ? UserObject.getUserName(user) : "";
    }

    private void rebuild() {
        rows.clear();
        long lastDay = -1;
        for (int i = 0; i < all.size(); i++) {
            VeyraActionLog.Entry e = all.get(i);
            if (currentTab != VeyraActionLog.GROUP_ALL && VeyraActionLog.groupOf(e.type) != currentTab) {
                continue;
            }
            long day = dayKey(e.date);
            if (day != lastDay) {
                rows.add(LocaleController.formatDateChat(e.date, true));
                lastDay = day;
            }
            rows.add(e);
        }
        if (emptyView != null) {
            if (!loaded) {
                emptyView.showProgress();
            } else {
                emptyView.showTextView();
                emptyView.setText(VeyraUIConfig.actionLogEnabled
                        ? "Nothing logged yet.\nChanges and deletions will show up here."
                        : "Action Log is off.\nTurn it on in Veyra Settings > Message History.");
            }
        }
        if (actionBar != null) {
            int n = 0;
            for (int i = 0; i < rows.size(); i++) {
                if (rows.get(i) instanceof VeyraActionLog.Entry) n++;
            }
            actionBar.setSubtitle(userName() + (loaded ? " • " + (n == 1 ? "1 event" : n + " events") : ""));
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
        tabsCell.set(VeyraSettingsRow.tabs(
                new int[]{VeyraActionLog.GROUP_ALL, VeyraActionLog.GROUP_MESSAGES, VeyraActionLog.GROUP_PROFILE, VeyraActionLog.GROUP_ACTIVITY},
                new String[]{"All", "Messages", "Profile", "Activity"},
                currentTab,
                id -> {
                    currentTab = id;
                    rebuild();
                }));

        emptyView = new EmptyTextProgressView(context);
        frame.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(true);
        listView.setEmptyView(emptyView);
        adapter = new ListAdapter(context);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rows.size() || !(rows.get(position) instanceof VeyraActionLog.Entry)) {
                return;
            }
            VeyraActionLog.Entry e = (VeyraActionLog.Entry) rows.get(position);
            if (e.mid > 0) {
                Bundle args = new Bundle();
                args.putLong("user_id", userId);
                args.putInt("message_id", e.mid);
                presentFragment(new ChatActivity(args));
            }
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (position < 0 || position >= rows.size() || !(rows.get(position) instanceof VeyraActionLog.Entry)) {
                return false;
            }
            VeyraActionLog.Entry e = (VeyraActionLog.Entry) rows.get(position);
            AndroidUtilities.addToClipboard(entryText(e));
            BulletinFactory.of(this).createCopyBulletin("Copied").show();
            return true;
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        rebuild();
        return fragmentView;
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
                return e.extra == 1 ? "Deleted your message" : "Deleted a message";
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
                return "Deleted " + e.extra + " messages";
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
                return "Edited a message";
            case VeyraActionLog.TYPE_REACTION_ADDED:
                return "Reacted with " + reaction(e.newValue);
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return "Removed reaction " + reaction(e.newValue);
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
                return "1".equals(e.newValue) ? "Subscribed to Telegram Premium" : "Telegram Premium ended";
            case VeyraActionLog.TYPE_CONTACT:
                return "1".equals(e.newValue) ? "Added you to contacts" : "Removed you from contacts";
            case VeyraActionLog.TYPE_ONLINE:
                return "1".equals(e.newValue) ? "Came online" : "Went offline";
            case VeyraActionLog.TYPE_READ:
                return "Read your messages";
            case VeyraActionLog.TYPE_CHAT_WIPED:
                return "Deleted the chat for both sides";
            default:
                return "Update";
        }
    }

    static String detail(VeyraActionLog.Entry e) {
        switch (e.type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_REACTION_ADDED:
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return isEmpty(e.oldValue) ? null : e.oldValue;
            case VeyraActionLog.TYPE_MESSAGES_DELETED: {
                int mine = 0;
                if (e.newValue != null) {
                    int i = e.newValue.indexOf(':');
                    try {
                        mine = i >= 0 ? Integer.parseInt(e.newValue.substring(i + 1)) : 0;
                    } catch (NumberFormatException ignore) {
                    }
                }
                return mine > 0 ? mine + " of them were yours" : "All of them were theirs";
            }
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
                return "Before: " + (isEmpty(e.oldValue) ? "(empty)" : e.oldValue) + "\nAfter: " + (isEmpty(e.newValue) ? "(empty)" : e.newValue);
            case VeyraActionLog.TYPE_NAME:
            case VeyraActionLog.TYPE_USERNAME:
            case VeyraActionLog.TYPE_PHONE:
            case VeyraActionLog.TYPE_BIO:
                if (isEmpty(e.oldValue)) return e.newValue;
                if (isEmpty(e.newValue)) return "Was: " + e.oldValue;
                return e.oldValue + "  →  " + e.newValue;
            case VeyraActionLog.TYPE_READ:
                return "Up to message #" + e.mid;
            default:
                return null;
        }
    }

    private static int icon(int type) {
        switch (type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
                return R.drawable.msg_delete;
            case VeyraActionLog.TYPE_CHAT_WIPED:
                return R.drawable.msg_clear;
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
            case VeyraActionLog.TYPE_READ:
                return R.drawable.msg_seen;
            default:
                return R.drawable.msg_recent;
        }
    }

    private static int iconColor(int type) {
        switch (type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
            case VeyraActionLog.TYPE_CHAT_WIPED:
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return 0xFFE5534B;
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
            case VeyraActionLog.TYPE_REACTION_ADDED:
                return 0xFFF09F1B;
            case VeyraActionLog.TYPE_ONLINE:
            case VeyraActionLog.TYPE_READ:
                return 0xFF3FB950;
            default:
                return 0xFF4F85F6;
        }
    }

    private static String time(int date) {
        return LocaleController.getInstance().getFormatterDay().format(date * 1000L);
    }

    private static String entryText(VeyraActionLog.Entry e) {
        String d = detail(e);
        return LocaleController.formatDateChat(e.date, true) + " " + time(e.date) + " — " + title(e)
                + (d != null ? "\n    " + d.replace("\n", "\n    ") : "");
    }

    private String buildText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Action Log — ").append(userName()).append('\n');
        for (int i = 0; i < rows.size(); i++) {
            Object o = rows.get(i);
            if (o instanceof VeyraActionLog.Entry) {
                sb.append('\n').append(entryText((VeyraActionLog.Entry) o));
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

    // ---- list ----

    private static class EntryCell extends FrameLayout {
        private final ImageView iconView;
        private final TextView titleView;
        private final TextView detailView;
        private final TextView timeView;
        private boolean needDivider;

        EntryCell(Context context) {
            super(context);
            iconView = new ImageView(context);
            iconView.setScaleType(ImageView.ScaleType.CENTER);
            addView(iconView, LayoutHelper.createFrame(36, 36, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 16, 10, 16, 0));

            LinearLayout text = new LinearLayout(context);
            text.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(context);
            top.setOrientation(LinearLayout.HORIZONTAL);
            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            top.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
            text.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            detailView = new TextView(context);
            detailView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            detailView.setMaxLines(8);
            detailView.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(detailView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            addView(text, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP,
                    LocaleController.isRTL ? 16 : 68, 10, LocaleController.isRTL ? 68 : 16, 10));
            setWillNotDraw(false);
        }

        void set(VeyraActionLog.Entry e, boolean divider) {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(iconColor(e.type));
            iconView.setBackground(bg);
            iconView.setImageResource(icon(e.type));
            iconView.setColorFilter(new PorterDuffColorFilter(0xffffffff, PorterDuff.Mode.SRC_IN));
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            detailView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            timeView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            titleView.setText(title(e));
            timeView.setText(time(e.date));
            String d = detail(e);
            if (TextUtils.isEmpty(d)) {
                detailView.setVisibility(GONE);
            } else {
                detailView.setVisibility(VISIBLE);
                detailView.setText(d);
            }
            needDivider = divider;
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int min = AndroidUtilities.dp(56);
            if (getMeasuredHeight() < min) {
                setMeasuredDimension(getMeasuredWidth(), min);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (needDivider) {
                canvas.drawLine(LocaleController.isRTL ? 0 : AndroidUtilities.dp(68), getMeasuredHeight() - 1,
                        getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(68) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);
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
            return rows.get(position) instanceof VeyraActionLog.Entry ? 1 : 0;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == 1;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == 1) {
                view = new EntryCell(context);
                view.setBackground(Theme.getSelectorDrawable(false));
            } else {
                view = new GraySectionCell(context);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Object o = rows.get(position);
            if (holder.getItemViewType() == 1) {
                boolean divider = position + 1 < rows.size() && rows.get(position + 1) instanceof VeyraActionLog.Entry;
                ((EntryCell) holder.itemView).set((VeyraActionLog.Entry) o, divider);
            } else {
                ((GraySectionCell) holder.itemView).setText((String) o);
            }
        }
    }
}
