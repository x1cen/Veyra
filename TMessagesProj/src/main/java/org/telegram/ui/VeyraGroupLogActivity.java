package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLObject;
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
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.veyra.client.VeyraActionStats;
import org.veyra.client.VeyraGroupLog;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

// Veyra: Group Action Log (VeyraGroupLog) of one group, or of every logged group (gid 0). Opened from
// the clock icon in a group's profile, or Settings > Message History > Group Action Log. Day-grouped
// timeline with tabs (All / Members / Messages / Group), search, a period and a filter for one person.
public class VeyraGroupLogActivity extends BaseFragment implements VeyraGroupLog.Listener {

    private static final int MENU_OTHER = 1;
    private static final int MENU_SEARCH = 2;
    private static final int MENU_PERIOD = 3;
    private static final int MENU_BY_PERSON = 4;
    private static final int MENU_CLEAR_FILTERS = 5;
    private static final int MENU_SCOPE = 6;
    private static final int MENU_CLEAR_LOG = 7;
    private static final int MENU_ALL_GROUPS = 8;

    private static final int RANGE_ALL = 0;
    private static final int RANGE_TODAY = 1;
    private static final int RANGE_7 = 2;
    private static final int RANGE_30 = 3;
    private static final int[] RANGE_IDS = {RANGE_ALL, RANGE_TODAY, RANGE_7, RANGE_30};
    private static final String[] RANGE_TITLES = {"All Time", "Today", "Last 7 Days", "Last 30 Days"};

    private static final int LOAD_LIMIT = 3000;

    private static final int VIEW_HEADER = 0;
    private static final int VIEW_ITEM = 1;

    private final long gid;
    private ArrayList<VeyraGroupLog.Entry> all = new ArrayList<>();
    private final ArrayList<Object> rows = new ArrayList<>();
    private final HashMap<Long, String> groupNames = new HashMap<>();
    private boolean loaded;
    private int currentTab = VeyraGroupLog.GROUP_ALL;
    private String query;
    private int rangePreset = RANGE_ALL;
    private int rangeFrom;
    private long filterPerson;
    private String filterName;
    private boolean reloadPending;

    private ListAdapter adapter;
    private EmptyTextProgressView emptyView;

    // gid: the group's dialog id (negative), or 0 for every group.
    public VeyraGroupLogActivity(long gid) {
        this.gid = gid;
    }

    // Clock icon in a group's profile: the log is on and the group is one it covers (or has entries).
    public static boolean isAvailable(int account, long chatId) {
        if (!VeyraGroupLog.isEnabled() || chatId == 0) {
            return false;
        }
        TLRPC.Chat chat = org.telegram.messenger.MessagesController.getInstance(account).getChat(chatId);
        if (chat == null || ChatObject.isChannelAndNotMegaGroup(chat)) {
            return false;
        }
        return VeyraGroupLog.isInScope(account, -chatId);
    }

    @Override
    public boolean onFragmentCreate() {
        VeyraGroupLog.addListener(this);
        load();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        VeyraGroupLog.removeListener(this);
        super.onFragmentDestroy();
    }

    @Override
    public void onGroupLogChanged(int account, long changedGid) {
        if (account != currentAccount || gid != 0 && changedGid != 0 && changedGid != gid || reloadPending) {
            return;
        }
        reloadPending = true;
        AndroidUtilities.runOnUIThread(() -> {
            reloadPending = false;
            load();
        }, 1000);
    }

    private void load() {
        final int account = currentAccount;
        Utilities.globalQueue.postRunnable(() -> {
            ArrayList<VeyraGroupLog.Entry> list = VeyraGroupLog.load(account, gid, VeyraGroupLog.GROUP_ALL, 0, 0, LOAD_LIMIT);
            HashMap<Long, String> names = new HashMap<>();
            for (int i = 0; i < list.size(); i++) {
                long g = list.get(i).gid;
                if (!names.containsKey(g)) {
                    TLRPC.Chat chat = VeyraScope.findChat(account, -g);
                    names.put(g, chat != null ? chat.title : "Group " + (-g));
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                all = list;
                groupNames.clear();
                groupNames.putAll(names);
                loaded = true;
                rebuild();
            });
        });
    }

    // ---- text ----

    private String actorName(VeyraGroupLog.Entry e) {
        return personName(e.actor, e.actorName);
    }

    private String personName(long id, String saved) {
        if (id == 0) {
            return "Someone";
        }
        if (id == UserConfig.getInstance(currentAccount).getClientUserId()) {
            return "You";
        }
        if (id > 0) {
            TLRPC.User u = getMessagesController().getUser(id);
            if (u != null) return UserObject.getUserName(u);
        } else {
            TLRPC.Chat c = getMessagesController().getChat(-id);
            if (c != null) return c.title;
        }
        return !TextUtils.isEmpty(saved) ? saved : (id > 0 ? "User " + id : "Chat " + (-id));
    }

    // What happened, without the actor's name.
    private String action(VeyraGroupLog.Entry e) {
        switch (e.type) {
            case VeyraGroupLog.TYPE_JOINED:
                return e.extra == 1 ? "joined via invite link" : e.extra == 2 ? "joined (request approved)" : "joined the group";
            case VeyraGroupLog.TYPE_ADDED:
                return "added " + personName(e.target, e.targetName);
            case VeyraGroupLog.TYPE_LEFT:
                return "left the group";
            case VeyraGroupLog.TYPE_REMOVED:
                return "removed " + personName(e.target, e.targetName);
            case VeyraGroupLog.TYPE_TITLE:
                return TextUtils.isEmpty(e.oldValue)
                        ? "renamed the group to “" + nz(e.newValue) + "”"
                        : "renamed the group: “" + e.oldValue + "” → “" + nz(e.newValue) + "”";
            case VeyraGroupLog.TYPE_PHOTO:
                return e.extra == 1 ? "removed the group photo" : "changed the group photo";
            case VeyraGroupLog.TYPE_PINNED:
                return "pinned a message";
            case VeyraGroupLog.TYPE_MESSAGE_DELETED:
                return e.extra == 1 ? "your message was deleted" : "message was deleted";
            case VeyraGroupLog.TYPE_MESSAGES_DELETED: {
                String[] parts = e.newValue != null ? e.newValue.split(":") : new String[0];
                String senders = parts.length > 1 ? parts[1] : "?";
                return e.extra + " messages were deleted (from " + senders + ("1".equals(senders) ? " person)" : " people)");
            }
            case VeyraGroupLog.TYPE_MESSAGE_EDITED:
                return "edited a message";
            default:
                return "did something";
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private String headline(VeyraGroupLog.Entry e) {
        if (e.type == VeyraGroupLog.TYPE_MESSAGES_DELETED) {
            return capitalize(action(e));
        }
        if (e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED) {
            return (e.extra == 1 ? "Your message" : actorName(e) + "'s message") + " was deleted";
        }
        return actorName(e) + " " + action(e);
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    // Quoted text below the headline, or null.
    private static String body(VeyraGroupLog.Entry e) {
        if (e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED) {
            return TextUtils.isEmpty(e.oldValue) ? null : e.oldValue;
        }
        if (e.type == VeyraGroupLog.TYPE_MESSAGE_EDITED) {
            return "Before: " + (TextUtils.isEmpty(e.oldValue) ? "(empty)" : e.oldValue) + "\nAfter: " + (TextUtils.isEmpty(e.newValue) ? "(empty)" : e.newValue);
        }
        return null;
    }

    // ---- filtering ----

    private boolean matchesTab(VeyraGroupLog.Entry e) {
        switch (currentTab) {
            case VeyraGroupLog.GROUP_MEMBERS: return VeyraGroupLog.isMemberType(e.type);
            case VeyraGroupLog.GROUP_MESSAGES: return VeyraGroupLog.isMessageType(e.type);
            case VeyraGroupLog.GROUP_CHAT: return !VeyraGroupLog.isMemberType(e.type) && !VeyraGroupLog.isMessageType(e.type);
            default: return true;
        }
    }

    private boolean matches(VeyraGroupLog.Entry e) {
        if (!matchesTab(e)) return false;
        if (filterPerson != 0 && e.actor != filterPerson && e.target != filterPerson) return false;
        if (rangePreset != RANGE_ALL && e.date < rangeFrom) return false;
        if (query == null) return true;
        String body = body(e);
        String group = groupNames.get(e.gid);
        return headline(e).toLowerCase().contains(query)
                || body != null && body.toLowerCase().contains(query)
                || gid == 0 && group != null && group.toLowerCase().contains(query);
    }

    private void rebuild() {
        rows.clear();
        long lastDay = -1;
        int count = 0;
        for (int i = 0; i < all.size(); i++) {
            VeyraGroupLog.Entry e = all.get(i);
            if (!matches(e)) continue;
            long day = VeyraActionLogActivity.dayKey(e.date);
            if (day != lastDay) {
                rows.add(VeyraActionLogActivity.dayTitle(e.date));
                lastDay = day;
            }
            rows.add(e);
            count++;
        }
        if (actionBar != null) {
            StringBuilder sub = new StringBuilder();
            if (loaded) {
                sub.append(count == 1 ? "1 event" : count + " events");
                if (filterName != null) sub.append(" • ").append(filterName);
                if (rangePreset != RANGE_ALL) sub.append(" • ").append(RANGE_TITLES[rangePreset]);
            }
            actionBar.setSubtitle(sub.toString());
        }
        if (emptyView != null) {
            if (!loaded) {
                emptyView.showProgress();
            } else {
                emptyView.showTextView();
                boolean filtered = query != null || filterPerson != 0 || rangePreset != RANGE_ALL || currentTab != VeyraGroupLog.GROUP_ALL;
                emptyView.setText(filtered ? "Nothing found." : !VeyraGroupLog.isEnabled()
                        ? "Group Action Log is off.\nTurn it on in Settings > Veyra > Message History."
                        : "Nothing logged yet.\nJoins, leaves, renames, pins, deleted and edited messages show up here.");
            }
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void showPeriodPicker() {
        if (getParentActivity() == null) return;
        CharSequence[] items = new CharSequence[RANGE_TITLES.length];
        for (int i = 0; i < items.length; i++) {
            items[i] = (RANGE_IDS[i] == rangePreset ? "✓  " : "") + RANGE_TITLES[i];
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Period");
        builder.setItems(items, (dialog, which) -> {
            int today = (int) VeyraActionStats.dayStart((int) (System.currentTimeMillis() / 1000L));
            rangePreset = RANGE_IDS[which];
            switch (rangePreset) {
                case RANGE_TODAY: rangeFrom = today; break;
                case RANGE_7: rangeFrom = today - 6 * 86400; break;
                case RANGE_30: rangeFrom = today - 29 * 86400; break;
                default: rangeFrom = 0; break;
            }
            rebuild();
        });
        showDialog(builder.create());
    }

    private void showPersonPicker() {
        if (getParentActivity() == null || all.isEmpty()) return;
        HashMap<Long, int[]> counts = new HashMap<>();
        HashMap<Long, String> names = new HashMap<>();
        for (int i = 0; i < all.size(); i++) {
            VeyraGroupLog.Entry e = all.get(i);
            if (e.actor == 0) continue;
            int[] c = counts.get(e.actor);
            if (c == null) counts.put(e.actor, c = new int[1]);
            c[0]++;
            names.put(e.actor, actorName(e));
        }
        ArrayList<Map.Entry<Long, int[]>> entries = new ArrayList<>(counts.entrySet());
        java.util.Collections.sort(entries, (a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]));
        CharSequence[] items = new CharSequence[entries.size() + 1];
        items[0] = "Everyone";
        for (int i = 0; i < entries.size(); i++) {
            Map.Entry<Long, int[]> en = entries.get(i);
            items[i + 1] = names.get(en.getKey()) + "  (" + en.getValue()[0] + ")";
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Filter by Person");
        builder.setItems(items, (dialog, which) -> {
            if (which == 0) {
                filterPerson = 0;
                filterName = null;
            } else {
                filterPerson = entries.get(which - 1).getKey();
                filterName = names.get(filterPerson);
            }
            rebuild();
        });
        showDialog(builder.create());
    }

    private void confirmClear() {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(gid != 0 ? "Clear This Log" : "Clear All Group Logs");
        builder.setMessage(gid != 0 ? "Delete everything logged for this group on this device?" : "Delete the logs of every group on this device?");
        builder.setPositiveButton("Clear", (d, w) -> VeyraGroupLog.clear(currentAccount, gid, this::load));
        builder.setNegativeButton("Cancel", null);
        AlertDialog dialog = builder.create();
        showDialog(dialog);
        TextView button = (TextView) dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        if (button != null) {
            button.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    // ---- actions ----

    private void openInChat(VeyraGroupLog.Entry e) {
        int mid = e.type == VeyraGroupLog.TYPE_PINNED && e.extra > 0 ? e.extra : e.mid;
        Bundle args = new Bundle();
        args.putLong("chat_id", -e.gid);
        if (mid > 0) {
            args.putInt("message_id", mid);
        }
        if (getMessagesController().checkCanOpenChat(args, this)) {
            presentFragment(new ChatActivity(args));
        }
    }

    private void openProfile(long uid) {
        Bundle args = new Bundle();
        args.putLong("user_id", uid);
        presentFragment(new ProfileActivity(args));
    }

    private void showItemOptions(View view, VeyraGroupLog.Entry e) {
        ItemOptions options = ItemOptions.makeOptions(this, view);
        options.add(R.drawable.msg_message, "Open in Chat", () -> openInChat(e));
        String body = body(e);
        String copy = body != null ? body : headline(e);
        options.add(R.drawable.msg_copy, LocaleController.getString(R.string.Copy), () -> {
            AndroidUtilities.addToClipboard(copy);
            BulletinFactory.of(this).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
        });
        if (e.actor > 0) {
            options.add(R.drawable.msg_openprofile, "Open Profile", () -> openProfile(e.actor));
            options.add(R.drawable.msg_groups, "Only This Person", () -> {
                filterPerson = e.actor;
                filterName = actorName(e);
                rebuild();
            });
        }
        if (gid == 0) {
            options.add(R.drawable.msg_recent, "This Group's Log", () -> presentFragment(new VeyraGroupLogActivity(e.gid)));
        }
        options.show();
    }

    // ---- view ----

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        if (gid != 0) {
            TLRPC.Chat chat = getMessagesController().getChat(-gid);
            actionBar.setTitle(chat != null ? chat.title : "Group Action Log");
        } else {
            actionBar.setTitle("Group Action Log");
        }
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_PERIOD) {
                    showPeriodPicker();
                } else if (id == MENU_BY_PERSON) {
                    showPersonPicker();
                } else if (id == MENU_CLEAR_FILTERS) {
                    filterPerson = 0;
                    filterName = null;
                    rangePreset = RANGE_ALL;
                    rangeFrom = 0;
                    rebuild();
                } else if (id == MENU_SCOPE) {
                    presentFragment(new VeyraScopeSettingsActivity(VeyraScope.SCOPE_GROUP_LOG));
                } else if (id == MENU_CLEAR_LOG) {
                    confirmClear();
                } else if (id == MENU_ALL_GROUPS) {
                    presentFragment(new VeyraGroupLogActivity(0));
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
        searchItem.setSearchFieldHint(gid != 0 ? "Search people and messages" : "Search groups, people and messages");
        menu.addItem(MENU_PERIOD, R.drawable.msg_calendar2).setContentDescription("Period");
        ActionBarMenuItem other = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        other.addSubItem(MENU_BY_PERSON, R.drawable.msg_openprofile, "Filter by Person");
        other.addSubItem(MENU_CLEAR_FILTERS, R.drawable.msg_clear, "Clear Filters");
        if (gid != 0) {
            other.addSubItem(MENU_ALL_GROUPS, R.drawable.msg_groups, "All Groups");
        }
        other.addSubItem(MENU_SCOPE, R.drawable.msg_settings, "Groups to Log");
        other.addSubItem(MENU_CLEAR_LOG, R.drawable.msg_delete, gid != 0 ? "Clear This Log" : "Clear All Logs");

        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = frame;

        VeyraSettingsBaseActivity.TabsCell tabsCell = new VeyraSettingsBaseActivity.TabsCell(context);
        tabsCell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        tabsCell.set(VeyraSettingsRow.tabs(
                new int[]{VeyraGroupLog.GROUP_ALL, VeyraGroupLog.GROUP_MEMBERS, VeyraGroupLog.GROUP_MESSAGES, VeyraGroupLog.GROUP_CHAT},
                new String[]{"All", "Members", "Messages", "Group"}, currentTab, id -> {
                    currentTab = id;
                    rebuild();
                }));
        frame.addView(tabsCell, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP));

        emptyView = new EmptyTextProgressView(context);
        frame.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        RecyclerListView listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(true);
        listView.setClipToPadding(false);
        listView.setPadding(0, 0, 0, AndroidUtilities.dp(16));
        listView.setEmptyView(emptyView);
        adapter = new ListAdapter(context);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> {
            if (position >= 0 && position < rows.size() && rows.get(position) instanceof VeyraGroupLog.Entry) {
                showItemOptions(view, (VeyraGroupLog.Entry) rows.get(position));
            }
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (position >= 0 && position < rows.size() && rows.get(position) instanceof VeyraGroupLog.Entry) {
                showItemOptions(view, (VeyraGroupLog.Entry) rows.get(position));
                return true;
            }
            return false;
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        rebuild();
        return fragmentView;
    }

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

    // Actor avatar; headline and time; quoted text; group name (all groups) and full date.
    private final class ItemCell extends FrameLayout {
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView nameView;
        private final TextView timeView;
        private final TextView textView;
        private final TextView datesView;

        ItemCell(Context context) {
            super(context);
            setWillNotDraw(false);
            boolean rtl = LocaleController.isRTL;
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(20));
            addView(avatarView, LayoutHelper.createFrame(40, 40, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 16, 10, 16, 0));

            LinearLayout content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);
            LinearLayout top = new LinearLayout(context);
            top.setOrientation(LinearLayout.HORIZONTAL);
            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            nameView.setMaxLines(3);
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

            textView = new TextView(context);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            textView.setMaxLines(6);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            textView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(textView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

            datesView = new TextView(context);
            datesView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            datesView.setSingleLine(true);
            datesView.setEllipsize(TextUtils.TruncateAt.END);
            datesView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(datesView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

            addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, rtl ? 16 : 70, 10, rtl ? 70 : 16, 10));
        }

        void set(VeyraGroupLog.Entry e) {
            TLObject peer = null;
            if (e.type != VeyraGroupLog.TYPE_MESSAGES_DELETED && e.actor > 0) {
                peer = getMessagesController().getUser(e.actor);
            } else if (e.type != VeyraGroupLog.TYPE_MESSAGES_DELETED && e.actor < 0) {
                peer = getMessagesController().getChat(-e.actor);
            }
            if (peer == null && e.type == VeyraGroupLog.TYPE_MESSAGES_DELETED) {
                peer = getMessagesController().getChat(-e.gid);
            }
            if (peer != null) {
                avatarDrawable.setInfo(currentAccount, peer);
                avatarView.setForUserOrChat(peer, avatarDrawable);
            } else {
                avatarDrawable.setInfo(e.actor != 0 ? e.actor : e.gid, e.actor != 0 ? actorName(e) : groupNames.get(e.gid), null);
                avatarView.setImageDrawable(avatarDrawable);
            }
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            boolean red = e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED || e.type == VeyraGroupLog.TYPE_MESSAGES_DELETED
                    || e.type == VeyraGroupLog.TYPE_REMOVED;
            nameView.setTextColor(red ? Theme.getColor(Theme.key_text_RedBold) : black);
            timeView.setTextColor(gray);
            textView.setTextColor(black);
            datesView.setTextColor(gray);
            nameView.setText(Emoji.replaceEmoji(headline(e), nameView.getPaint().getFontMetricsInt(), false));
            timeView.setText(VeyraActionLogActivity.time(e.date));
            String body = body(e);
            textView.setVisibility(body != null ? VISIBLE : GONE);
            if (body != null) {
                textView.setText(Emoji.replaceEmoji(body, textView.getPaint().getFontMetricsInt(), false));
            }
            String when = VeyraActionLogActivity.dateTime(e.date);
            String group = gid == 0 ? groupNames.get(e.gid) : null;
            datesView.setText(group != null ? group + "  •  " + when : when);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int min = AndroidUtilities.dp(62);
            if (getMeasuredHeight() < min) {
                setMeasuredDimension(getMeasuredWidth(), min);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float left = LocaleController.isRTL ? 0 : AndroidUtilities.dp(70);
            float right = getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(70) : 0);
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
            return rows.get(position) instanceof VeyraGroupLog.Entry ? VIEW_ITEM : VIEW_HEADER;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == VIEW_ITEM;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == VIEW_ITEM) {
                view = new ItemCell(context);
                view.setBackground(Theme.getSelectorDrawable(false));
            } else {
                view = new HeaderCell(context);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Object o = rows.get(position);
            if (holder.getItemViewType() == VIEW_ITEM) {
                ((ItemCell) holder.itemView).set((VeyraGroupLog.Entry) o);
            } else {
                ((HeaderCell) holder.itemView).set((String) o);
            }
        }
    }
}
