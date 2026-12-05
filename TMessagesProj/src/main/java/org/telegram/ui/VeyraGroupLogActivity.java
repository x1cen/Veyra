package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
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
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.veyra.client.VeyraActionLog;
import org.veyra.client.VeyraActionStats;
import org.veyra.client.VeyraGroupLog;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
    private static final int MENU_LOG_THIS = 9;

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
    private org.telegram.ui.ActionBar.ActionBarMenuSubItem logThisItem;

    private void updateLogThisItem() {
        if (logThisItem != null) {
            logThisItem.setText(VeyraGroupLog.isInScope(currentAccount, gid) ? "Stop Logging This Group" : "Log This Group");
        }
    }

    // gid: the group's dialog id (negative), or 0 for every group.
    public VeyraGroupLogActivity(long gid) {
        this.gid = gid;
    }

    // Clock icon in a group's profile, as in a person's profile: every group (not channels) while the
    // Group Action Log is on. A group outside the scope opens to an empty log with "Log This Group".
    public static boolean isAvailable(int account, long chatId) {
        if (!VeyraGroupLog.isEnabled() || chatId == 0) {
            return false;
        }
        TLRPC.Chat chat = org.telegram.messenger.MessagesController.getInstance(account).getChat(chatId);
        return chat != null && !ChatObject.isChannelAndNotMegaGroup(chat) && !VeyraScope.GROUP_LOG.isLockedType(account, -chatId);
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
                checkInChat(list);
            });
        });
    }

    // ---- "Show in chat" ----

    // Logged messages Telegram's storage still has ("<gid>_<mid>"); null until checked.
    private HashSet<String> inChat;

    private static boolean isMessageEntry(VeyraGroupLog.Entry e) {
        return e.mid > 0 && (e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED || e.type == VeyraGroupLog.TYPE_MESSAGE_EDITED);
    }

    private void checkInChat(ArrayList<VeyraGroupLog.Entry> list) {
        HashMap<Long, HashSet<Integer>> wanted = new HashMap<>();
        for (int i = 0; i < list.size(); i++) {
            VeyraGroupLog.Entry e = list.get(i);
            if (isMessageEntry(e)) {
                HashSet<Integer> mids = wanted.get(e.gid);
                if (mids == null) {
                    wanted.put(e.gid, mids = new HashSet<>());
                }
                mids.add(e.mid);
            }
        }
        if (wanted.isEmpty()) {
            return;
        }
        VeyraActionLog.findInChat(currentAccount, wanted, found -> {
            inChat = found;
            if (adapter != null) {
                adapter.notifyDataSetChanged();
            }
        });
    }

    // A deleted message the chat no longer has is "gone": Keep Deleted Messages was off or didn't cover it
    // (the Group Action Log has its own scope), or Telegram reloaded the group's history. Edited messages
    // can always be opened.
    private int inChatState(VeyraGroupLog.Entry e) {
        if (!isMessageEntry(e)) {
            return VeyraActionLogActivity.IN_CHAT_UNKNOWN;
        }
        if (e.type != VeyraGroupLog.TYPE_MESSAGE_DELETED) {
            return VeyraActionLogActivity.IN_CHAT_YES;
        }
        if (inChat == null) {
            return VeyraActionLogActivity.IN_CHAT_UNKNOWN;
        }
        return inChat.contains(e.gid + "_" + e.mid) ? VeyraActionLogActivity.IN_CHAT_YES : VeyraActionLogActivity.IN_CHAT_GONE;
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
                return "renamed the group";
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
        if (e.type == VeyraGroupLog.TYPE_TITLE) {
            return TextUtils.isEmpty(e.oldValue) ? nz(e.newValue) : e.oldValue + " → " + nz(e.newValue);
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
                        : gid != 0 && !VeyraGroupLog.isInScope(currentAccount, gid)
                        ? "This group isn't logged.\nTurn it on in \u22ee > Log This Group."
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
        if (inChatState(e) == VeyraActionLogActivity.IN_CHAT_GONE) {
            mid = 0; // the chat can't show it; just open the group
        }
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
        boolean gone = inChatState(e) == VeyraActionLogActivity.IN_CHAT_GONE;
        options.add(R.drawable.msg_message, gone ? "Open Group" : "Open in Chat", () -> openInChat(e));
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
                } else if (id == MENU_LOG_THIS) {
                    boolean on = !VeyraGroupLog.isInScope(currentAccount, gid);
                    VeyraScope.GROUP_LOG.setIncluded(currentAccount, gid, on);
                    updateLogThisItem();
                    rebuild();
                    BulletinFactory.of(VeyraGroupLogActivity.this).createSimpleBulletin(R.raw.contact_check,
                            on ? "This group is logged from now on" : "This group is no longer logged").show();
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
            logThisItem = other.addSubItem(MENU_LOG_THIS, R.drawable.msg_recent, "Log This Group");
            updateLogThisItem();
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
                // A message row opens the message (or says why it can't); other rows show the options.
                VeyraGroupLog.Entry e = (VeyraGroupLog.Entry) rows.get(position);
                int inChat = inChatState(e);
                if (inChat == VeyraActionLogActivity.IN_CHAT_YES) {
                    openInChat(e);
                } else if (inChat == VeyraActionLogActivity.IN_CHAT_GONE) {
                    VeyraActionLogActivity.explainNotInChat(this);
                } else {
                    showItemOptions(view, e);
                }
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

    static int color(int type) {
        switch (type) {
            case VeyraGroupLog.TYPE_MESSAGE_DELETED:
            case VeyraGroupLog.TYPE_MESSAGES_DELETED:
            case VeyraGroupLog.TYPE_REMOVED:
                return VeyraActionLogActivity.COLOR_RED;
            case VeyraGroupLog.TYPE_MESSAGE_EDITED:
            case VeyraGroupLog.TYPE_LEFT:
                return VeyraActionLogActivity.COLOR_ORANGE;
            case VeyraGroupLog.TYPE_JOINED:
            case VeyraGroupLog.TYPE_ADDED:
                return VeyraActionLogActivity.COLOR_GREEN;
            case VeyraGroupLog.TYPE_PINNED:
                return VeyraActionLogActivity.COLOR_PURPLE;
            default:
                return VeyraActionLogActivity.COLOR_BLUE;
        }
    }

    static int icon(VeyraGroupLog.Entry e) {
        switch (e.type) {
            case VeyraGroupLog.TYPE_MESSAGE_DELETED:
            case VeyraGroupLog.TYPE_MESSAGES_DELETED:
                return R.drawable.msg_delete;
            case VeyraGroupLog.TYPE_MESSAGE_EDITED:
                return R.drawable.msg_edit;
            case VeyraGroupLog.TYPE_JOINED:
                return e.extra == 1 ? R.drawable.msg_link2 : R.drawable.msg_contact_add;
            case VeyraGroupLog.TYPE_ADDED:
                return R.drawable.msg_addcontact;
            case VeyraGroupLog.TYPE_LEFT:
                return R.drawable.msg_leave;
            case VeyraGroupLog.TYPE_REMOVED:
                return R.drawable.msg_user_remove;
            case VeyraGroupLog.TYPE_TITLE:
                return R.drawable.msg_text_outlined;
            case VeyraGroupLog.TYPE_PHOTO:
                return R.drawable.msg_photos;
            case VeyraGroupLog.TYPE_PINNED:
                return R.drawable.msg_pin;
            default:
                return R.drawable.msg_recent;
        }
    }

    // A timeline row as in a person's Action Log: colored icon on the line, headline, full date (and the
    // group in the all-groups view), then a body that fits the event: the deleted text in a red block,
    // Before / After blocks for edits, the old title struck through above the new one.
    private final class ItemCell extends FrameLayout {
        private static final int LINE_X = 36;
        private static final int ICON_SIZE = 32;
        private static final int ICON_TOP = 10;

        private final ImageView iconView;
        private final TextView titleView;
        private final TextView timeView;
        private final TextView bodyView;
        private final TextView quoteView;
        private final TextView quote2View;
        private final TextView chatLinkView;
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean lineAbove;
        private boolean lineBelow;

        ItemCell(Context context) {
            super(context);
            setWillNotDraw(false);
            boolean rtl = LocaleController.isRTL;

            iconView = new ImageView(context);
            iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iconView.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6));
            addView(iconView, LayoutHelper.createFrame(ICON_SIZE, ICON_SIZE, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LINE_X - ICON_SIZE / 2, ICON_TOP, LINE_X - ICON_SIZE / 2, 0));

            LinearLayout content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setMaxLines(3);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            timeView.setSingleLine(true);
            timeView.setEllipsize(TextUtils.TruncateAt.END);
            timeView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(timeView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

            bodyView = new TextView(context);
            bodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            bodyView.setMaxLines(6);
            bodyView.setEllipsize(TextUtils.TruncateAt.END);
            bodyView.setLineSpacing(AndroidUtilities.dp(1), 1f);
            bodyView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(bodyView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

            quoteView = VeyraActionLogActivity.quoteView(context);
            content.addView(quoteView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
            quote2View = VeyraActionLogActivity.quoteView(context);
            content.addView(quote2View, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
            chatLinkView = VeyraActionLogActivity.chatLinkView(context);
            content.addView(chatLinkView, VeyraActionLogActivity.chatLinkParams());

            addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP,
                    rtl ? 18 : LINE_X + ICON_SIZE / 2 + 14, 15, rtl ? LINE_X + ICON_SIZE / 2 + 14 : 18, 12));
        }

        void set(VeyraGroupLog.Entry e, boolean firstOfDay, boolean lastOfDay) {
            int color = color(e.type);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(Theme.multAlpha(color, 0.15f));
            iconView.setBackground(bg);
            iconView.setImageResource(icon(e));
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
            titleView.setText(Emoji.replaceEmoji(headline(e), titleView.getPaint().getFontMetricsInt(), false));
            String when = VeyraActionLogActivity.dateTime(e.date);
            String group = gid == 0 ? groupNames.get(e.gid) : null;
            timeView.setText(group != null ? group + "  •  " + when : when);

            CharSequence body = null;
            CharSequence quote = null;
            int quoteColor = color;
            CharSequence quote2 = null;
            int quote2Color = color;
            switch (e.type) {
                case VeyraGroupLog.TYPE_MESSAGE_DELETED:
                    if (!TextUtils.isEmpty(e.oldValue)) {
                        quote = VeyraActionLogActivity.messageText(e.oldValue, color, fm);
                    } else {
                        body = "The text was not available";
                    }
                    break;
                case VeyraGroupLog.TYPE_MESSAGES_DELETED: {
                    String[] parts = e.newValue != null ? e.newValue.split(":") : new String[0];
                    String senders = parts.length > 1 ? parts[1] : null;
                    body = senders != null ? "Sent by " + senders + ("1".equals(senders) ? " person" : " people") : null;
                    break;
                }
                case VeyraGroupLog.TYPE_MESSAGE_EDITED:
                    quote = VeyraActionLogActivity.labeled("Before", VeyraActionLogActivity.COLOR_RED, TextUtils.isEmpty(e.oldValue) ? "(empty)" : e.oldValue, fm);
                    quoteColor = VeyraActionLogActivity.COLOR_RED;
                    quote2 = VeyraActionLogActivity.labeled("After", VeyraActionLogActivity.COLOR_GREEN, TextUtils.isEmpty(e.newValue) ? "(empty)" : e.newValue, fm);
                    quote2Color = VeyraActionLogActivity.COLOR_GREEN;
                    break;
                case VeyraGroupLog.TYPE_TITLE:
                    body = VeyraActionLogActivity.change(e.oldValue, e.newValue, gray, black, bodyView.getPaint().getFontMetricsInt());
                    break;
            }
            show(bodyView, body);
            show(quoteView, quote);
            show(quote2View, quote2);
            ((VeyraActionLogActivity.QuoteDrawable) quoteView.getBackground()).setColor(quoteColor);
            ((VeyraActionLogActivity.QuoteDrawable) quote2View.getBackground()).setColor(quote2Color);
            VeyraActionLogActivity.setChatLink(chatLinkView, inChatState(e));

            lineAbove = !firstOfDay;
            lineBelow = !lastOfDay;
            invalidate();
        }

        private void show(TextView view, CharSequence text) {
            if (TextUtils.isEmpty(text)) {
                view.setVisibility(GONE);
            } else {
                view.setVisibility(VISIBLE);
                view.setText(text);
            }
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
                boolean first = position == 0 || !(rows.get(position - 1) instanceof VeyraGroupLog.Entry);
                boolean last = position == rows.size() - 1 || !(rows.get(position + 1) instanceof VeyraGroupLog.Entry);
                ((ItemCell) holder.itemView).set((VeyraGroupLog.Entry) o, first, last);
            } else {
                ((HeaderCell) holder.itemView).set((String) o);
            }
        }
    }
}
