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
import android.widget.ScrollView;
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
import org.veyra.client.VeyraActionLog;
import org.veyra.client.VeyraActionStats;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraGroupLog;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

// Veyra: Group Action Log (VeyraGroupLog) of one group, or of every logged group (gid 0). Opened from
// the clock icon in a group's profile, or Settings > Message History > Group Action Log. Tabs:
// - General: overview and numbers (stored messages, events, deletions, edits, reactions, members, the most
//   active people, events over time); while searching it lists matches of every category instead;
// - Activity: members (joined, added, left, removed) and group changes (title, photo, pins);
// - Messages: deleted and edited messages with the sender's photo (and a link to the kept deleted messages);
// - Reactions: added and taken back (VeyraReactions, shared with Reaction History).
// Search, a period and a filter for one person apply to every tab.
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
    private static final int MENU_DELETED = 10;

    private static final int RANGE_ALL = 0;
    private static final int RANGE_TODAY = 1;
    private static final int RANGE_7 = 2;
    private static final int RANGE_30 = 3;
    private static final int[] RANGE_IDS = {RANGE_ALL, RANGE_TODAY, RANGE_7, RANGE_30};
    private static final String[] RANGE_TITLES = {"All Time", "Today", "Last 7 Days", "Last 30 Days"};

    private static final int LOAD_LIMIT = 3000;

    private static final int VIEW_HEADER = 0;
    private static final int VIEW_ITEM = 1;
    private static final int VIEW_LINK = 2;

    // Top of the Messages tab (one group): the group's kept deleted messages.
    private static final class DeletedLink {
    }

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
    private VeyraSettingsBaseActivity.TabsCell tabsCell;
    private ScrollView generalScroll;
    private LinearLayout generalLayout;
    private int generalGeneration;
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
            list.addAll(VeyraGroupLog.loadReactions(account, gid, 0, 0, LOAD_LIMIT));
            java.util.Collections.sort(list, (a, b) -> a.date != b.date ? Integer.compare(b.date, a.date) : Long.compare(b.id, a.id));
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

    // ---- opening logged messages in the chat ----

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
        if (VeyraGroupLog.isReactionType(e.type) && e.mid > 0) {
            return VeyraActionLogActivity.IN_CHAT_YES;
        }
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
            case VeyraGroupLog.TYPE_REACTION_ADDED:
                return "reacted " + reaction(e.newValue);
            case VeyraGroupLog.TYPE_REACTION_REMOVED:
                return "took back " + reaction(e.newValue);
            default:
                return "did something";
        }
    }

    private static String reaction(String key) {
        if (key == null) return "";
        return VeyraEditHistoryManager.customEmojiId(key) != 0 ? "a custom emoji" : key;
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
        if (VeyraGroupLog.isReactionType(e.type) && e.actor == 0) {
            // Telegram didn't say who (only the newest reactors are listed in larger groups).
            boolean added = e.type == VeyraGroupLog.TYPE_REACTION_ADDED;
            return e.extra > 1
                    ? e.extra + " \u00D7 " + reaction(e.newValue) + (added ? " added" : " taken back")
                    : "Someone " + action(e);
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
        if (VeyraGroupLog.isReactionType(e.type)) {
            return TextUtils.isEmpty(e.oldValue) ? null : e.oldValue;
        }
        return null;
    }

    // ---- filtering ----

    // Activity: members and group changes (everything that isn't a message or a reaction).
    private static boolean isActivityType(int type) {
        return !VeyraGroupLog.isMessageType(type) && !VeyraGroupLog.isReactionType(type);
    }

    private boolean matchesTab(VeyraGroupLog.Entry e) {
        switch (currentTab) {
            case VeyraGroupLog.GROUP_ACTIVITY: return isActivityType(e.type);
            case VeyraGroupLog.GROUP_MESSAGES: return VeyraGroupLog.isMessageType(e.type);
            case VeyraGroupLog.GROUP_REACTIONS: return VeyraGroupLog.isReactionType(e.type);
            default: return true; // General: only reached while searching, then every category
        }
    }

    // The person and the period (General's numbers use these too).
    private boolean matchesFilters(VeyraGroupLog.Entry e) {
        if (filterPerson != 0 && e.actor != filterPerson && e.target != filterPerson) return false;
        return rangePreset == RANGE_ALL || e.date >= rangeFrom;
    }

    private boolean matches(VeyraGroupLog.Entry e) {
        if (!matchesTab(e)) return false;
        if (!matchesFilters(e)) return false;
        if (query == null) return true;
        String body = body(e);
        String group = groupNames.get(e.gid);
        return headline(e).toLowerCase().contains(query)
                || body != null && body.toLowerCase().contains(query)
                || gid == 0 && group != null && group.toLowerCase().contains(query);
    }

    private boolean isGeneralPage() {
        return currentTab == VeyraGroupLog.GROUP_ALL && query == null;
    }

    private void rebuild() {
        rows.clear();
        boolean general = isGeneralPage();
        if (generalScroll != null) {
            generalScroll.setVisibility(general ? View.VISIBLE : View.GONE);
        }
        if (general) {
            renderGeneral();
        }
        long lastDay = -1;
        int count = 0;
        for (int i = 0; i < all.size() && !general; i++) {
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
        if (count > 0 && currentTab == VeyraGroupLog.GROUP_MESSAGES && query == null && gid != 0) {
            rows.add(0, new DeletedLink());
        }
        if (general) {
            count = 0;
            for (int i = 0; i < all.size(); i++) {
                if (matchesFilters(all.get(i))) count++;
            }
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
                boolean filtered = query != null || filterPerson != 0 || rangePreset != RANGE_ALL;
                String tabEmpty = currentTab == VeyraGroupLog.GROUP_ACTIVITY ? "No member or group changes yet.\nJoins, leaves, renames, new photos and pins show up here."
                        : currentTab == VeyraGroupLog.GROUP_MESSAGES ? "No deleted or edited messages yet."
                        : currentTab == VeyraGroupLog.GROUP_REACTIONS ? "No reactions yet.\nReactions added to messages, and taken back, show up here."
                        : null;
                emptyView.setText(filtered ? "Nothing found." : !VeyraGroupLog.isEnabled()
                        ? "Group Action Log is off.\nTurn it on in Settings > Veyra > Message History."
                        : gid != 0 && !VeyraGroupLog.isInScope(currentAccount, gid)
                        ? "This group isn't logged.\nTurn it on in \u22ee > Log This Group."
                        : tabEmpty != null && !all.isEmpty() ? tabEmpty
                        : "Nothing logged yet.\nJoins, leaves, renames, pins, deleted and edited messages and reactions show up here.");
            }
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    // ---- General ----

    private static final class Person {
        long id;
        String name;
        int events;
        int deleted;
        int edited;
        int reactions;
    }

    private void openDeletedMessages() {
        TLRPC.Chat chat = getMessagesController().getChat(-gid);
        presentFragment(new VeyraDeletedMessagesActivity(gid, chat != null ? chat.title : groupNames.get(gid)));
    }

    // Numbers for the person and period filters, then the stored message count (storage queue) fills in.
    private void renderGeneral() {
        if (generalLayout == null) {
            return;
        }
        final int generation = ++generalGeneration;
        if (!loaded) {
            generalLayout.removeAllViews();
            return;
        }
        java.util.Set<Long> gids = new HashSet<>();
        if (gid != 0) {
            gids.add(gid);
        } else {
            gids.addAll(groupNames.keySet());
        }
        VeyraGroupLog.countStoredMessages(currentAccount, gids, rangePreset != RANGE_ALL ? rangeFrom : 0, (total, mine) -> {
            if (generation != generalGeneration || fragmentView == null || !isGeneralPage()) {
                return;
            }
            buildGeneral(total, mine);
        });
    }

    private void buildGeneral(int storedTotal, int storedMine) {
        Context context = generalLayout.getContext();
        generalLayout.removeAllViews();
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);

        int events = 0, first = 0;
        int deleted = 0, deletedMine = 0, edited = 0;
        int reactionsAdded = 0, reactionsRemoved = 0;
        int joined = 0, left = 0, removed = 0;
        int titles = 0, photos = 0, pins = 0;
        HashMap<Long, Person> people = new HashMap<>();
        ArrayList<VeyraGroupLog.Entry> shown = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            VeyraGroupLog.Entry e = all.get(i);
            if (!matchesFilters(e)) continue;
            shown.add(e);
            events++;
            if (first == 0 || e.date < first) first = e.date;
            switch (e.type) {
                case VeyraGroupLog.TYPE_MESSAGE_DELETED:
                    deleted++;
                    if (e.extra == 1) deletedMine++;
                    break;
                case VeyraGroupLog.TYPE_MESSAGES_DELETED:
                    deleted += Math.max(1, e.extra);
                    break;
                case VeyraGroupLog.TYPE_MESSAGE_EDITED:
                    edited++;
                    break;
                case VeyraGroupLog.TYPE_REACTION_ADDED:
                    reactionsAdded += Math.max(1, e.extra);
                    break;
                case VeyraGroupLog.TYPE_REACTION_REMOVED:
                    reactionsRemoved += Math.max(1, e.extra);
                    break;
                case VeyraGroupLog.TYPE_JOINED:
                case VeyraGroupLog.TYPE_ADDED:
                    joined++;
                    break;
                case VeyraGroupLog.TYPE_LEFT:
                    left++;
                    break;
                case VeyraGroupLog.TYPE_REMOVED:
                    removed++;
                    break;
                case VeyraGroupLog.TYPE_TITLE:
                    titles++;
                    break;
                case VeyraGroupLog.TYPE_PHOTO:
                    photos++;
                    break;
                case VeyraGroupLog.TYPE_PINNED:
                    pins++;
                    break;
            }
            if (e.actor != 0 && e.type != VeyraGroupLog.TYPE_MESSAGES_DELETED) {
                Person p = people.get(e.actor);
                if (p == null) {
                    p = new Person();
                    p.id = e.actor;
                    p.name = actorName(e);
                    people.put(e.actor, p);
                }
                p.events++;
                if (e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED) p.deleted++;
                else if (e.type == VeyraGroupLog.TYPE_MESSAGE_EDITED) p.edited++;
                else if (VeyraGroupLog.isReactionType(e.type)) p.reactions++;
            }
        }

        generalLayout.addView(overview(context, events, first), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, -12, 0, 0));

        VeyraStatsViews.ChipsRow chips = new VeyraStatsViews.ChipsRow(context);
        chips.set(RANGE_IDS, RANGE_TITLES, rangePreset, id -> setRange(id));
        generalLayout.addView(chips, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        if (filterName != null) {
            TextView person = new TextView(context);
            person.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            person.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
            person.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            person.setText("Only " + filterName + "  ·  tap to show everyone");
            person.setOnClickListener(v -> {
                filterPerson = 0;
                filterName = null;
                rebuild();
            });
            generalLayout.addView(person, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 10, 20, 0));
        }

        if (events == 0 && (filterPerson != 0 || storedTotal == 0)) {
            TextView empty = new TextView(context);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            empty.setTextColor(gray);
            empty.setGravity(Gravity.CENTER);
            empty.setText(!VeyraGroupLog.isEnabled() ? "Group Action Log is off.\nTurn it on in Settings > Veyra > Message History."
                    : gid != 0 && !VeyraGroupLog.isInScope(currentAccount, gid) ? "This group isn't logged.\nTurn it on in ⋮ > Log This Group."
                    : rangePreset != RANGE_ALL || filterPerson != 0 ? "Nothing in this period." : "Nothing logged yet.");
            generalLayout.addView(empty, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 48, 24, 48));
            return;
        }

        int C_RED = VeyraActionLogActivity.COLOR_RED, C_ORANGE = VeyraActionLogActivity.COLOR_ORANGE, C_BLUE = VeyraActionLogActivity.COLOR_BLUE,
                C_GREEN = VeyraActionLogActivity.COLOR_GREEN, C_PURPLE = VeyraActionLogActivity.COLOR_PURPLE, C_TEAL = VeyraActionLogActivity.COLOR_TEAL;
        VeyraStatsViews.KpiGrid kpis = new VeyraStatsViews.KpiGrid(context);
        if (filterPerson == 0) {
            kpis.add(String.valueOf(storedTotal), "Messages", "Stored on this device" + (storedTotal > 0 ? "\nYours " + storedMine : ""), C_BLUE);
        }
        kpis.add(String.valueOf(events), "Events", first > 0 ? "Since " + VeyraActionLogActivity.fullDate(first) : "Nothing logged", C_TEAL);
        kpis.add(String.valueOf(deleted), "Deleted", deletedMine > 0 ? "Yours " + deletedMine : "Messages deleted in the group", C_RED);
        kpis.add(String.valueOf(edited), "Edited", storedTotal > 0 && filterPerson == 0 ? percent(edited, storedTotal) + " of stored messages" : "Before / after kept", C_ORANGE);
        kpis.add(String.valueOf(reactionsAdded), "Reactions", reactionsRemoved > 0 ? reactionsRemoved + " taken back" : "None taken back", C_PURPLE);
        kpis.add(String.valueOf(joined), "Joined", "Joined or added", C_GREEN);
        kpis.add(String.valueOf(left + removed), "Left", removed > 0 ? "Removed " + removed + "  ·  left " + left : "Left on their own", C_ORANGE);
        kpis.add(String.valueOf(titles + photos + pins), "Group changes", "Names " + titles + "  ·  photos " + photos + "  ·  pins " + pins, C_BLUE);
        kpis.finish();
        generalLayout.addView(kpis, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 8, 12, 0));

        addEventsChart(context, shown);

        if (filterPerson == 0 && !people.isEmpty()) {
            ArrayList<Person> top = new ArrayList<>(people.values());
            java.util.Collections.sort(top, (a, b) -> Integer.compare(b.events, a.events));
            LinearLayout list = new LinearLayout(context);
            list.setOrientation(LinearLayout.VERTICAL);
            for (int i = 0; i < Math.min(5, top.size()); i++) {
                Person p = top.get(i);
                list.addView(personRow(context, p), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, i == 0 ? 0 : 6, 0, 0));
            }
            generalLayout.addView(VeyraStatsViews.chartCard(context, "Most active", "By logged events  ·  tap to see only them", list),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 12, 12, 0));
        }

        TextView note = new TextView(context);
        note.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        note.setTextColor(gray);
        note.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        note.setLineSpacing(AndroidUtilities.dp(1), 1f);
        note.setText("Messages are counted from what is stored on this device: history that was never loaded here isn't included. "
                + "Deletions, edits and member changes are counted while the group is logged. Reactions are the ones Veyra recorded, "
                + "also for Reaction History; in larger groups Telegram only names the newest reactors.");
        generalLayout.addView(note, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 16, 20, 0));
    }

    private static String percent(int part, int total) {
        return total <= 0 ? "—" : Math.round(part * 100f / total) + "%";
    }

    private void setRange(int preset) {
        int today = (int) VeyraActionStats.dayStart((int) (System.currentTimeMillis() / 1000L));
        rangePreset = preset;
        switch (rangePreset) {
            case RANGE_TODAY: rangeFrom = today; break;
            case RANGE_7: rangeFrom = today - 6 * 86400; break;
            case RANGE_30: rangeFrom = today - 29 * 86400; break;
            default: rangeFrom = 0; break;
        }
        rebuild();
    }

    // Group photo, title and how much is logged.
    private View overview(Context context, int events, int first) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        box.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(16), AndroidUtilities.dp(18), AndroidUtilities.dp(16));
        TLRPC.Chat chat = gid != 0 ? getMessagesController().getChat(-gid) : null;
        if (gid != 0) {
            BackupImageView avatar = new BackupImageView(context);
            avatar.setRoundRadius(AndroidUtilities.dp(26));
            AvatarDrawable drawable = new AvatarDrawable();
            if (chat != null) {
                drawable.setInfo(currentAccount, chat);
                avatar.setForUserOrChat(chat, drawable);
            } else {
                drawable.setInfo(gid, groupNames.get(gid), null);
                avatar.setImageDrawable(drawable);
            }
            box.addView(avatar, LayoutHelper.createLinear(52, 52, 0, 0, 14, 0));
        }
        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(context);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        title.setTypeface(AndroidUtilities.bold());
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        String name = gid != 0 ? (chat != null ? chat.title : groupNames.get(gid)) : "All Groups";
        title.setText(Emoji.replaceEmoji(name != null ? name : "Group", title.getPaint().getFontMetricsInt(), false));
        texts.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        TextView sub = new TextView(context);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        sub.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        String info = (events == 1 ? "1 event" : events + " events") + (first > 0 ? "  ·  since " + LocaleController.formatDateChat(first, true) : "");
        if (gid == 0) {
            int groups = groupNames.size();
            info = (groups == 1 ? "1 group" : groups + " groups") + "  ·  " + info;
        }
        sub.setText(info);
        texts.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));
        box.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        return box;
    }

    private View personRow(Context context, Person p) {
        TextView row = new TextView(context);
        row.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        row.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        row.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        row.setPadding(0, AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4));
        StringBuilder detail = new StringBuilder();
        if (p.deleted > 0) detail.append(p.deleted).append(" deleted");
        if (p.edited > 0) detail.append(detail.length() > 0 ? "  ·  " : "").append(p.edited).append(" edited");
        if (p.reactions > 0) detail.append(detail.length() > 0 ? "  ·  " : "").append(p.reactions).append(p.reactions == 1 ? " reaction" : " reactions");
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        sb.append(p.name).append("  ");
        int start = sb.length();
        sb.append(String.valueOf(p.events));
        sb.setSpan(new org.telegram.ui.Components.TypefaceSpan(AndroidUtilities.bold()), start, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (detail.length() > 0) {
            sb.append('\n');
            int d = sb.length();
            sb.append(detail);
            sb.setSpan(new android.text.style.ForegroundColorSpan(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText)), d, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.RelativeSizeSpan(0.9f), d, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        row.setText(Emoji.replaceEmoji(sb, row.getPaint().getFontMetricsInt(), false));
        row.setBackground(Theme.getSelectorDrawable(false));
        row.setOnClickListener(v -> {
            filterPerson = p.id;
            filterName = p.name;
            rebuild();
        });
        return row;
    }

    // Events per day (per week for longer periods, per month beyond half a year), by kind.
    private void addEventsChart(Context context, ArrayList<VeyraGroupLog.Entry> shown) {
        if (shown.size() < 2) {
            return;
        }
        int now = (int) (System.currentTimeMillis() / 1000L);
        int start = rangePreset != RANGE_ALL ? rangeFrom : shown.get(shown.size() - 1).date;
        start = (int) VeyraActionStats.dayStart(start);
        int days = Math.max(1, (now - start) / 86400 + 1);
        int step = days <= 31 ? 1 : days <= 26 * 7 ? 7 : 30;
        int buckets = Math.max(1, (days + step - 1) / step);
        if (buckets > 60) {
            step = (days + 59) / 60;
            buckets = (days + step - 1) / step;
        }
        String[] labels = new String[buckets];
        int[] deleted = new int[buckets], edited = new int[buckets], members = new int[buckets], reactions = new int[buckets], group = new int[buckets];
        for (int i = 0; i < buckets; i++) {
            labels[i] = LocaleController.getInstance().getFormatterDayMonth().format((start + (long) i * step * 86400) * 1000L);
        }
        for (int i = 0; i < shown.size(); i++) {
            VeyraGroupLog.Entry e = shown.get(i);
            int index = Math.min(buckets - 1, Math.max(0, (e.date - start) / 86400 / step));
            if (VeyraGroupLog.isMessageType(e.type)) {
                if (e.type == VeyraGroupLog.TYPE_MESSAGE_EDITED) edited[index]++;
                else deleted[index] += e.type == VeyraGroupLog.TYPE_MESSAGES_DELETED ? Math.max(1, e.extra) : 1;
            } else if (VeyraGroupLog.isReactionType(e.type)) {
                reactions[index] += Math.max(1, e.extra);
            } else if (VeyraGroupLog.isMemberType(e.type)) {
                members[index]++;
            } else {
                group[index]++;
            }
        }
        String[] names = {"Deleted", "Edited", "Reactions", "Members", "Group"};
        int[] colors = {VeyraActionLogActivity.COLOR_RED, VeyraActionLogActivity.COLOR_ORANGE, VeyraActionLogActivity.COLOR_PURPLE,
                VeyraActionLogActivity.COLOR_GREEN, VeyraActionLogActivity.COLOR_BLUE};
        VeyraStatsViews.BarChartView chart = new VeyraStatsViews.BarChartView(context);
        chart.set(labels, new int[][]{deleted, edited, reactions, members, group}, colors, names, null);
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(chart, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        box.addView(VeyraStatsViews.legend(context, names, colors), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        String per = step == 1 ? "Per day" : step == 7 ? "Per week" : step == 30 ? "Per month" : "Every " + step + " days";
        generalLayout.addView(VeyraStatsViews.chartCard(context, "Events", per + "  ·  tap a bar for details", box),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 12, 12, 0));
    }

    private void showPeriodPicker() {
        if (getParentActivity() == null) return;
        CharSequence[] items = new CharSequence[RANGE_TITLES.length];
        for (int i = 0; i < items.length; i++) {
            items[i] = (RANGE_IDS[i] == rangePreset ? "✓  " : "") + RANGE_TITLES[i];
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Period");
        builder.setItems(items, (dialog, which) -> setRange(RANGE_IDS[which]));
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
                } else if (id == MENU_DELETED) {
                    openDeletedMessages();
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
        // On General, search lists matches of every category.
        searchItem.setSearchFieldHint(gid != 0 ? "Search people and messages" : "Search groups, people and messages");
        menu.addItem(MENU_PERIOD, R.drawable.msg_calendar2).setContentDescription("Period");
        ActionBarMenuItem other = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        other.addSubItem(MENU_BY_PERSON, R.drawable.msg_openprofile, "Filter by Person");
        other.addSubItem(MENU_CLEAR_FILTERS, R.drawable.msg_clear, "Clear Filters");
        if (gid != 0) {
            logThisItem = other.addSubItem(MENU_LOG_THIS, R.drawable.msg_recent, "Log This Group");
            updateLogThisItem();
            other.addSubItem(MENU_DELETED, R.drawable.msg_delete, "Deleted Messages in This Group");
            other.addSubItem(MENU_ALL_GROUPS, R.drawable.msg_groups, "All Groups");
        }
        other.addSubItem(MENU_SCOPE, R.drawable.msg_settings, "Groups to Log");
        other.addSubItem(MENU_CLEAR_LOG, R.drawable.msg_delete, gid != 0 ? "Clear This Log" : "Clear All Logs");

        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = frame;

        tabsCell = new VeyraSettingsBaseActivity.TabsCell(context);
        tabsCell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        tabsCell.set(VeyraSettingsRow.tabs(
                new int[]{VeyraGroupLog.GROUP_ALL, VeyraGroupLog.GROUP_ACTIVITY, VeyraGroupLog.GROUP_MESSAGES, VeyraGroupLog.GROUP_REACTIONS},
                new String[]{"General", "Activity", "Messages", "Reactions"}, currentTab, id -> {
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
            if (position >= 0 && position < rows.size() && rows.get(position) instanceof DeletedLink) {
                openDeletedMessages();
            } else if (position >= 0 && position < rows.size() && rows.get(position) instanceof VeyraGroupLog.Entry) {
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

        // General covers the list and its empty view while it is selected.
        generalScroll = new ScrollView(context);
        generalScroll.setFillViewport(true);
        generalScroll.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        generalScroll.setVisibility(View.GONE);
        generalLayout = new LinearLayout(context);
        generalLayout.setOrientation(LinearLayout.VERTICAL);
        generalLayout.setPadding(0, AndroidUtilities.dp(12), 0, AndroidUtilities.dp(20));
        generalScroll.addView(generalLayout, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        frame.addView(generalScroll, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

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
            case VeyraGroupLog.TYPE_REACTION_ADDED:
            case VeyraGroupLog.TYPE_REACTION_REMOVED:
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
            case VeyraGroupLog.TYPE_REACTION_ADDED:
            case VeyraGroupLog.TYPE_REACTION_REMOVED:
                return R.drawable.msg_reactions2;
            default:
                return R.drawable.msg_recent;
        }
    }

    // A timeline row as in a person's Action Log: colored icon on the line, headline, full date (and the
    // group in the all-groups view), then a body that fits the event: the deleted text in a red block,
    // Before / After blocks for edits, the old title struck through above the new one. Messages and
    // reactions show the person's photo on the line instead, with the kind's icon as a small badge.
    private final class ItemCell extends FrameLayout {
        private static final int LINE_X = 36;
        private static final int ICON_SIZE = 32;
        private static final int ICON_TOP = 10;

        private final ImageView iconView;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final ImageView badgeView;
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

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(ICON_SIZE / 2));
            addView(avatarView, LayoutHelper.createFrame(ICON_SIZE, ICON_SIZE, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LINE_X - ICON_SIZE / 2, ICON_TOP, LINE_X - ICON_SIZE / 2, 0));

            badgeView = new ImageView(context);
            badgeView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            badgeView.setPadding(AndroidUtilities.dp(3), AndroidUtilities.dp(3), AndroidUtilities.dp(3), AndroidUtilities.dp(3));
            addView(badgeView, LayoutHelper.createFrame(18, 18, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LINE_X + ICON_SIZE / 2 - 13, ICON_TOP + ICON_SIZE - 13, LINE_X + ICON_SIZE / 2 - 13, 0));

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
            boolean photo = e.actor != 0 && (VeyraGroupLog.isMessageType(e.type) && e.type != VeyraGroupLog.TYPE_MESSAGES_DELETED
                    || VeyraGroupLog.isReactionType(e.type));
            iconView.setVisibility(photo ? GONE : VISIBLE);
            avatarView.setVisibility(photo ? VISIBLE : GONE);
            badgeView.setVisibility(photo ? VISIBLE : GONE);
            if (photo) {
                setAvatar(e);
                GradientDrawable badge = new GradientDrawable();
                badge.setShape(GradientDrawable.OVAL);
                badge.setColor(color);
                badge.setStroke(AndroidUtilities.dp(1.5f), Theme.getColor(Theme.key_windowBackgroundWhite));
                badgeView.setBackground(badge);
                badgeView.setImageResource(icon(e));
                badgeView.setColorFilter(new PorterDuffColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN));
            }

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
                case VeyraGroupLog.TYPE_REACTION_ADDED:
                case VeyraGroupLog.TYPE_REACTION_REMOVED:
                    if (!TextUtils.isEmpty(e.oldValue)) {
                        quote = VeyraActionLogActivity.messageText(e.oldValue, gray, fm);
                        quoteColor = gray;
                    }
                    if (e.onMyMessage) {
                        body = "On your message";
                    }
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

        private void setAvatar(VeyraGroupLog.Entry e) {
            TLObject peer = e.actor > 0 ? getMessagesController().getUser(e.actor) : getMessagesController().getChat(-e.actor);
            if (peer instanceof TLRPC.User) {
                avatarDrawable.setInfo(currentAccount, (TLRPC.User) peer);
                avatarView.setForUserOrChat(peer, avatarDrawable);
            } else if (peer instanceof TLRPC.Chat) {
                avatarDrawable.setInfo(currentAccount, (TLRPC.Chat) peer);
                avatarView.setForUserOrChat(peer, avatarDrawable);
            } else {
                avatarDrawable.setInfo(e.actor, actorName(e), null);
                avatarView.setImageDrawable(avatarDrawable);
            }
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
            Object o = rows.get(position);
            return o instanceof VeyraGroupLog.Entry ? VIEW_ITEM : o instanceof DeletedLink ? VIEW_LINK : VIEW_HEADER;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == VIEW_ITEM || holder.getItemViewType() == VIEW_LINK;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == VIEW_ITEM) {
                view = new ItemCell(context);
                view.setBackground(Theme.getSelectorDrawable(false));
            } else if (viewType == VIEW_LINK) {
                view = new org.telegram.ui.Cells.TextCell(context);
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
            if (holder.getItemViewType() == VIEW_LINK) {
                ((org.telegram.ui.Cells.TextCell) holder.itemView).setTextAndIcon("Deleted Messages in This Group", R.drawable.msg_delete, true);
            } else if (holder.getItemViewType() == VIEW_ITEM) {
                boolean first = position == 0 || !(rows.get(position - 1) instanceof VeyraGroupLog.Entry);
                boolean last = position == rows.size() - 1 || !(rows.get(position + 1) instanceof VeyraGroupLog.Entry);
                ((ItemCell) holder.itemView).set((VeyraGroupLog.Entry) o, first, last);
            } else {
                ((HeaderCell) holder.itemView).set((String) o);
            }
        }
    }
}
