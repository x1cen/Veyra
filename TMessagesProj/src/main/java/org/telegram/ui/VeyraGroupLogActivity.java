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
import android.view.MotionEvent;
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
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLObject;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatActionCell;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Cells.TextSelectionHelper;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.veyra.client.VeyraActionLog;
import org.veyra.client.VeyraActionStats;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraGroupLog;
import org.veyra.client.VeyraScope;
import org.veyra.client.VeyraUIConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

// Veyra: Observation of a group (the Group Action Log, VeyraGroupLog, of one group), opened from the chat's
// ⋮ > Observation; with gid 0 the log of every logged group (Settings > Message History > Group Action Log).
// A tab shows once it has entries; one group also has Settings (VeyraObservationSettings). Tabs:
// - General: numbers (stored messages, events, deletions, edits, reactions, members, group changes) and
//   events over time; while searching it lists matches of every category instead;
// - Activity: members (joined, added, left, removed) and group changes (title, photo, pins);
// - Messages: deleted and edited messages with the sender's photo (and a link to the kept deleted messages);
// - Reactions: added and taken back (VeyraReactions, shared with Reaction History); one line each, a tap
//   opens the message.
// Search, a period (VeyraPeriodSheet) and a filter for people (VeyraMemberPicker) apply to every tab.
// Search and calendar show once the tabs reach the action bar.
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

    private static final int RANGE_ALL = VeyraPeriodSheet.ALL;
    private static final int RANGE_CUSTOM = VeyraPeriodSheet.CUSTOM;
    private static final int[] RANGE_IDS = {RANGE_ALL, VeyraPeriodSheet.TODAY, 7, 30, 90, 365, RANGE_CUSTOM};
    private static final String[] RANGE_TITLES = {"All Time", "Today", "7 Days", "30 Days", "90 Days", "1 Year", "Custom…"};
    private static final int TAB_SETTINGS = 100;

    private static final int LOAD_LIMIT = 3000;

    private static final int VIEW_HEADER = 0;
    private static final int VIEW_ITEM = 1;
    private static final int VIEW_LINK = 2;
    private static final int VIEW_FILTERS = 3;
    private static final int VIEW_CHAT_DAY = 4;
    private static final int VIEW_CHAT_LABEL = 5;
    private static final int VIEW_CHAT_BUBBLE = 6;
    private static final int VIEW_CHAT_TOP_BAR = 7;
    private static final int VIEW_CHAT_FOOTER = 8;

    private static final int MSG_FILTER_ALL = 0;
    private static final int MSG_FILTER_DELETED = 1;
    private static final int MSG_FILTER_EDITED = 2;

    // Top of the Messages tab (one group): the group's kept deleted messages.
    private static final class DeletedLink {
    }

    private static final class ChatTopBarRow {
        final int[] ids;
        final String[] titles;
        final int selected;
        final String archiveLabel;
        final Runnable onOpenArchive;

        ChatTopBarRow(int[] ids, String[] titles, int selected, String archiveLabel, Runnable onOpenArchive) {
            this.ids = ids;
            this.titles = titles;
            this.selected = selected;
            this.archiveLabel = archiveLabel;
            this.onOpenArchive = onOpenArchive;
        }
    }

    private static final class FilterChips {
        final int[] ids;
        final String[] titles;
        final int selected;

        FilterChips(int[] ids, String[] titles, int selected) {
            this.ids = ids;
            this.titles = titles;
            this.selected = selected;
        }
    }

    private static final class ChatDayRow {
        final String title;

        ChatDayRow(String title) {
            this.title = title;
        }
    }

    private static final class ChatFooterRow {
        final int dotColor;
        final String status;
        final String meta;
        final String actionLabel;
        final boolean isOut;
        final Runnable onStatusClick;
        final Runnable onActionClick;

        ChatFooterRow(int dotColor, String status, String meta, String actionLabel,
                      boolean isOut, Runnable onStatusClick, Runnable onActionClick) {
            this.dotColor = dotColor;
            this.status = status;
            this.meta = meta;
            this.actionLabel = actionLabel;
            this.isOut = isOut;
            this.onStatusClick = onStatusClick;
            this.onActionClick = onActionClick;
        }
    }

    // Centered frosted service pill used only for bulk non-bubble delete summaries.
    private static final class ChatLabelRow {
        final int dotColor;
        final String badge;
        final String meta;
        final boolean compact;
        final Runnable onClick;

        ChatLabelRow(int dotColor, String badge, String meta, boolean compact, Runnable onClick) {
            this.dotColor = dotColor;
            this.badge = badge;
            this.meta = meta;
            this.compact = compact;
            this.onClick = onClick;
        }
    }

    private static final class ChatBubbleRow {
        final VeyraGroupLog.Entry entry;
        final boolean markDeleted;
        final byte[] blob;
        final String fallbackText;
        final String cacheKey;

        ChatBubbleRow(VeyraGroupLog.Entry entry, boolean markDeleted, byte[] blob, String fallbackText, String cacheKey) {
            this.entry = entry;
            this.markDeleted = markDeleted;
            this.blob = blob;
            this.fallbackText = fallbackText;
            this.cacheKey = cacheKey;
        }
    }

    private final long gid;
    private ArrayList<VeyraGroupLog.Entry> all = new ArrayList<>();
    private final ArrayList<Object> rows = new ArrayList<>();
    private final HashMap<Long, String> groupNames = new HashMap<>();
    private boolean loaded;
    private int currentTab = VeyraGroupLog.GROUP_ALL;
    private int msgSubFilter = MSG_FILTER_ALL;
    private String query;
    private int rangePreset = RANGE_ALL;
    private int rangeFrom;
    private int rangeTo;
    // People to show (actors, targets, reactors); empty = everyone.
    private final java.util.LinkedHashSet<Long> filterPeople = new java.util.LinkedHashSet<>();
    private String filterName;
    private final Runnable onChanged;
    private VeyraObservationSettings settingsPage;
    private ActionBarMenuItem searchItem;
    private ActionBarMenuItem periodItem;
    private ActionBarMenuItem otherItem;
    private boolean reloadPending;

    private ListAdapter adapter;
    private EmptyTextProgressView emptyView;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;
    private ScrollView generalScroll;
    private RecyclerListView listView;
    private VeyraLogHeader header;
    private VeyraProfileCard headerCard;
    private LinearLayout generalLayout;
    private int generalGeneration;

    // Chat-style Messages tab state (loaded off UI thread)
    private HashMap<String, byte[]> msgDeletedBlobs = new HashMap<>();
    private HashMap<String, ArrayList<VeyraEditHistoryManager.EditEntry>> msgEditHistories = new HashMap<>();
    private HashMap<String, VeyraEditHistoryManager.EditEntry> msgEditCurrents = new HashMap<>();
    private HashMap<String, byte[]> msgStorageBlobs = new HashMap<>();
    private final HashMap<String, MessageObject> chatBubbleCache = new HashMap<>();
    private int nextChatDisplayId = Integer.MAX_VALUE - 20;
    private TextSelectionHelper.ChatListTextSelectionHelper textSelectionHelper;
    private ChatMessageCell.ChatMessageCellDelegate messageDelegate;
    private ChatMessageCell menuCell;
    private ItemOptions menuOptions;

    private boolean isChatMessagesMode() {
        return currentTab == VeyraGroupLog.GROUP_MESSAGES;
    }
    // gid: the group's dialog id (negative), or 0 for every group.
    public VeyraGroupLogActivity(long gid) {
        this(gid, null);
    }

    // onChanged: runs after a per-chat switch changed (the chat updates its header icons).
    public VeyraGroupLogActivity(long gid, Runnable onChanged) {
        this.gid = gid;
        this.onChanged = onChanged;
    }

    // Every group (not channels) while the Group Action Log is on.
    public static boolean isAvailable(int account, long chatId) {
        if (!VeyraGroupLog.isEnabled() || chatId == 0) {
            return false;
        }
        TLGen_Chat chat = org.telegram.messenger.MessagesController.getInstance(account).getChat(chatId);
        return chat != null && !ChatObject.isChannelAndNotMegaGroup(chat) && !VeyraScope.GROUP_LOG.isLockedType(account, -chatId);
    }

    @Override
    public boolean onFragmentCreate() {
        VeyraGroupLog.addListener(this);
        load();
        return super.onFragmentCreate();
    }

    private Runnable reloadRunnable;

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()) {
            if (invoked) {
                textSelectionHelper.clear();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void onFragmentDestroy() {
        VeyraGroupLog.removeListener(this);
        if (reloadRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(reloadRunnable);
            reloadRunnable = null;
        }
        if (textSelectionHelper != null) {
            textSelectionHelper.clear(true);
        }
        reloadPending = false;
        super.onFragmentDestroy();
    }

    @Override
    public void onGroupLogChanged(int account, long changedGid) {
        if (account != currentAccount || gid != 0 && changedGid != 0 && changedGid != gid || reloadPending) {
            return;
        }
        reloadPending = true;
        reloadRunnable = () -> {
            reloadPending = false;
            reloadRunnable = null;
            if (fragmentView != null) {
                load();
            }
        };
        AndroidUtilities.runOnUIThread(reloadRunnable, 1000);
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
                    TLGen_Chat chat = VeyraScope.findChat(account, -g);
                    names.put(g, chat != null ? chat.title : "Group " + (-g));
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                all = list;
                groupNames.clear();
                groupNames.putAll(names);
                chatBubbleCache.clear();
                loaded = true;
                rebuild();
                checkInChat(list);
                loadMessageBlobs(list);
            });
        });
    }

    private void loadMessageBlobs(ArrayList<VeyraGroupLog.Entry> list) {
        final int account = currentAccount;
        HashMap<Long, ArrayList<Integer>> midsByGroup = new HashMap<>();
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            VeyraGroupLog.Entry e = list.get(i);
            if (isMessageEntry(e) && seen.add(e.gid + "_" + e.mid)) {
                ArrayList<Integer> mids = midsByGroup.get(e.gid);
                if (mids == null) midsByGroup.put(e.gid, mids = new ArrayList<>());
                mids.add(e.mid);
            }
        }
        if (midsByGroup.isEmpty()) return;
        MessagesStorage storage = getMessagesStorage();
        storage.getStorageQueue().postRunnable(() -> {
            HashMap<String, byte[]> delBlobs = new HashMap<>();
            HashMap<String, ArrayList<VeyraEditHistoryManager.EditEntry>> editMap = new HashMap<>();
            HashMap<String, VeyraEditHistoryManager.EditEntry> editCurMap = new HashMap<>();
            HashMap<String, byte[]> curBlobs = new HashMap<>();
            VeyraDatabase vDb = VeyraDatabase.getInstance(account);
            for (Map.Entry<Long, ArrayList<Integer>> entry : midsByGroup.entrySet()) {
                long g = entry.getKey();
                for (Map.Entry<Integer, byte[]> d : vDb.loadDeletedMessageBlobs(g).entrySet()) {
                    delBlobs.put(g + "_" + d.getKey(), d.getValue());
                }
                for (Map.Entry<Integer, ArrayList<VeyraEditHistoryManager.EditEntry>> ed : VeyraEditHistoryManager.loadDialogEditHistories(account, g).entrySet()) {
                    editMap.put(g + "_" + ed.getKey(), ed.getValue());
                }
                for (Map.Entry<Integer, VeyraEditHistoryManager.EditEntry> ec : VeyraEditHistoryManager.loadDialogLatestCurrents(account, g).entrySet()) {
                    editCurMap.put(g + "_" + ec.getKey(), ec.getValue());
                }
                for (Map.Entry<Integer, byte[]> s : VeyraChatHistoryHelper.loadStorageBlobsForDialog(storage.getDatabase(), g, entry.getValue()).entrySet()) {
                    curBlobs.put(g + "_" + s.getKey(), s.getValue());
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                msgDeletedBlobs = delBlobs;
                msgEditHistories = editMap;
                msgEditCurrents = editCurMap;
                msgStorageBlobs = curBlobs;
                chatBubbleCache.clear();
                if (isChatMessagesMode() && fragmentView != null) {
                    rebuild();
                }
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
        if (msgDeletedBlobs.containsKey(e.gid + "_" + e.mid)) {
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
            TLGen_User u = getMessagesController().getUser(id);
            if (u != null) return UserObject.getUserName(u);
        } else {
            TLGen_Chat c = getMessagesController().getChat(-id);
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
        if (!filterPeople.isEmpty() && !filterPeople.contains(e.actor) && !filterPeople.contains(e.target)) return false;
        return (rangeFrom <= 0 || e.date >= rangeFrom) && (rangeTo <= 0 || e.date <= rangeTo);
    }

    private boolean matches(VeyraGroupLog.Entry e) {
        if (!matchesTab(e)) return false;
        if (!matchesFilters(e)) return false;
        if (query == null) return true;
        String body = body(e);
        String group = groupNames.get(e.gid);
        return headline(e).toLowerCase().contains(query)
                || body != null && body.toLowerCase().contains(query)
                || gid == 0 && group != null && group.toLowerCase().contains(query)
                || e.actor != 0 && String.valueOf(Math.abs(e.actor)).equals(query);
    }

    private boolean isGeneralPage() {
        return currentTab == VeyraGroupLog.GROUP_ALL && query == null;
    }

    private void rebuild() {
        rows.clear();
        setupTabs();
        boolean settings = currentTab == TAB_SETTINGS;
        if (settings && searchItem != null && searchItem.isSearchFieldVisible() && actionBar != null) {
            actionBar.closeSearchField();
            return;
        }
        boolean general = isGeneralPage();
        if (generalScroll != null) {
            generalScroll.setVisibility(general ? View.VISIBLE : View.GONE);
        }
        if (settingsPage != null) {
            settingsPage.view.setVisibility(settings ? View.VISIBLE : View.GONE);
            if (settings) {
                settingsPage.refresh();
            }
        }
        boolean chatMessages = isChatMessagesMode();
        if (listView != null) {
            listView.setVisibility(general || settings ? View.GONE : View.VISIBLE);
            listView.setEmptyView(general || settings ? null : emptyView);
            if (!general && !settings) {
                listView.setBackgroundColor(chatMessages ? 0 : Theme.getColor(Theme.key_windowBackgroundWhite));
                listView.setSelectorDrawableColor(chatMessages ? 0 : Theme.getColor(Theme.key_listSelector));
                listView.invalidate();
            }
        }
        if (emptyView != null && (general || settings)) {
            emptyView.setVisibility(View.GONE);
        }
        if (header != null) {
            header.setActivePage(activePage());
        }
        updateMenuItems(true);
        if (settings) {
            if (adapter != null) {
                adapter.notifyDataSetChanged();
            }
            return;
        }
        if (general) {
            renderGeneral();
        }
        HashMap<String, Integer> editCountsByKey = null;
        HashMap<String, String> earliestOldByKey = null;
        HashSet<String> seenEditKeys = null;
        if (chatMessages && !general) {
            editCountsByKey = new HashMap<>();
            earliestOldByKey = new HashMap<>();
            seenEditKeys = new HashSet<>();
            for (int i = 0; i < all.size(); i++) {
                VeyraGroupLog.Entry e = all.get(i);
                if (!matches(e) || e.type != VeyraGroupLog.TYPE_MESSAGE_EDITED || e.mid <= 0) continue;
                String k = e.gid + "_" + e.mid;
                int prev = editCountsByKey.containsKey(k) ? editCountsByKey.get(k) : 0;
                editCountsByKey.put(k, prev + 1);
                if (!TextUtils.isEmpty(e.oldValue)) {
                    earliestOldByKey.put(k, e.oldValue);
                }
            }
        }

        int delCount = 0;
        int edCount = 0;
        long lastDay = -1;
        int count = 0;
        for (int i = 0; i < all.size() && !general; i++) {
            VeyraGroupLog.Entry e = all.get(i);
            if (!matches(e)) continue;
            if (chatMessages) {
                boolean isEdit = e.type == VeyraGroupLog.TYPE_MESSAGE_EDITED;
                String editKey = isEdit && e.mid > 0 ? (e.gid + "_" + e.mid) : null;
                if (editKey != null && !seenEditKeys.add(editKey)) {
                    continue;
                }
                if (isEdit) edCount++; else delCount++;
                if (msgSubFilter == MSG_FILTER_DELETED && isEdit) continue;
                if (msgSubFilter == MSG_FILTER_EDITED && !isEdit) continue;
                long day = VeyraActionLogActivity.dayKey(e.date);
                boolean firstAfterDay = day != lastDay;
                if (firstAfterDay) {
                    rows.add(new ChatDayRow(VeyraActionLogActivity.dayTitle(e.date)));
                    lastDay = day;
                }
                int mergedEdits = (editKey != null && editCountsByKey.containsKey(editKey))
                        ? editCountsByKey.get(editKey) : 1;
                String earliestOld = (editKey != null && earliestOldByKey.containsKey(editKey))
                        ? earliestOldByKey.get(editKey) : e.oldValue;
                appendChatMessageRows(e, firstAfterDay, mergedEdits, earliestOld);
                count++;
                continue;
            }
            long day = VeyraActionLogActivity.dayKey(e.date);
            if (day != lastDay) {
                rows.add(VeyraActionLogActivity.dayTitle(e.date));
                lastDay = day;
            }
            rows.add(e);
            count++;
        }
        int insertAt = 0;
        if (chatMessages && query == null && (count > 0 || msgSubFilter != MSG_FILTER_ALL)) {
            int total = delCount + edCount;
            ArrayList<Integer> ids = new ArrayList<>();
            ArrayList<String> titles = new ArrayList<>();
            ids.add(MSG_FILTER_ALL);
            titles.add("All \u00B7 " + total);
            if (delCount > 0 || msgSubFilter == MSG_FILTER_DELETED) {
                ids.add(MSG_FILTER_DELETED);
                titles.add("Deleted \u00B7 " + delCount);
            }
            if (edCount > 0 || msgSubFilter == MSG_FILTER_EDITED) {
                ids.add(MSG_FILTER_EDITED);
                titles.add("Edited \u00B7 " + edCount);
            }
            int[] idArr = new int[ids.size()];
            for (int k = 0; k < ids.size(); k++) idArr[k] = ids.get(k);
            rows.add(insertAt++, new ChatTopBarRow(
                    idArr,
                    titles.toArray(new String[0]),
                    msgSubFilter,
                    gid != 0 ? "Archive \u203A" : null,
                    gid != 0 ? this::openDeletedMessages : null));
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
                if (rangePreset != RANGE_ALL) sub.append(" • ").append(VeyraPeriodSheet.label(rangePreset, rangeFrom, rangeTo));
            }
            actionBar.setSubtitle(sub.toString());
        }
        if (emptyView != null) {
            if (!loaded) {
                emptyView.showProgress();
            } else {
                emptyView.showTextView();
                boolean filtered = query != null || !filterPeople.isEmpty() || rangePreset != RANGE_ALL;
                String tabEmpty = currentTab == VeyraGroupLog.GROUP_ACTIVITY ? "No member or group changes yet.\nJoins, leaves, renames, new photos and pins show up here."
                        : currentTab == VeyraGroupLog.GROUP_MESSAGES ? "No deleted or edited messages yet."
                        : currentTab == VeyraGroupLog.GROUP_REACTIONS ? "No reactions yet.\nReactions added to messages, and taken back, show up here."
                        : null;
                emptyView.setText(filtered ? "Nothing found." : !VeyraGroupLog.isEnabled()
                        ? "Group Action Log is off.\nTurn it on in Settings > Veyra > Message History."
                        : gid != 0 && !VeyraGroupLog.isInScope(currentAccount, gid)
                        ? "This group isn't logged.\nTurn on Group Action Log in the Settings tab."
                        : tabEmpty != null && !all.isEmpty() ? tabEmpty
                        : "Nothing logged yet.\nJoins, leaves, renames, pins, deleted and edited messages and reactions show up here.");
            }
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    // ---- General ----

    private void openDeletedMessages() {
        TLGen_Chat chat = getMessagesController().getChat(-gid);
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
        VeyraGroupLog.loadStoredMessageStats(currentAccount, gids, rangePreset != RANGE_ALL ? rangeFrom : 0, rangeTo, stats -> {
            if (generation != generalGeneration || fragmentView == null || !isGeneralPage()) {
                return;
            }
            buildGeneral(stats);
        });
    }

    private void buildGeneral(VeyraGroupLog.MessageStats ms) {
        int storedTotal = ms.total;
        int storedMine = ms.mine;
        Context context = generalLayout.getContext();
        generalLayout.removeAllViews();
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);

        int events = 0, first = 0;
        int deleted = 0, deletedMine = 0, edited = 0;
        int reactionsAdded = 0, reactionsRemoved = 0;
        int joined = 0, left = 0, removed = 0;
        int titles = 0, photos = 0, pins = 0;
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
        }

        if (gid != 0) {
            // Telegram-style header of the group, with this period's numbers.
            long chatId = Math.abs(gid);
            TLGen_Chat chat = getMessagesController().getChat(chatId);
            TLGen_ChatFull full = getMessagesController().getChatFull(chatId);
            int members = full != null && full.participants_count > 0 ? full.participants_count : chat != null ? chat.participants_count : 0;
            if (headerCard != null) {
                // The screen's header card shows this period's numbers.
                headerCard.setChat(currentAccount, chat, chatId, groupNames.get(gid), members);
                headerCard.setStats(new String[]{String.valueOf(storedTotal), String.valueOf(events), String.valueOf(deleted), (joined - left - removed > 0 ? "+" : "") + (joined - left - removed)},
                        new String[]{"Messages", "Events", "Deleted", "Members"});
                header.onCardChanged();
            }
        }

        VeyraStatsViews.ChipsRow chips = new VeyraStatsViews.ChipsRow(context);
        chips.set(RANGE_IDS, RANGE_TITLES, rangePreset, id -> {
            if (id == RANGE_CUSTOM) {
                showPeriodPicker();
            } else {
                setRange(id);
            }
        });
        generalLayout.addView(chips, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (filterName != null) {
            LinearLayout chip = VeyraStatsViews.activeFilterChip(
                    context,
                    R.drawable.msg_openprofile,
                    filterName,
                    this::showPersonPicker,
                    () -> {
                        filterPeople.clear();
                        filterName = null;
                        rebuild();
                    });
            generalLayout.addView(chip, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, 32,
                    LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT,
                    16, 10, 16, 0));
        }

        if (events == 0 && (!filterPeople.isEmpty() || storedTotal == 0)) {
            TextView empty = new TextView(context);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            empty.setTextColor(gray);
            empty.setGravity(Gravity.CENTER);
            empty.setText(!VeyraGroupLog.isEnabled() ? "Group Action Log is off.\nTurn it on in Settings > Veyra > Message History."
                    : gid != 0 && !VeyraGroupLog.isInScope(currentAccount, gid) ? "This group isn't logged.\nTurn on Group Action Log in the Settings tab."
                    : rangePreset != RANGE_ALL || !filterPeople.isEmpty() ? "Nothing in this period." : "Nothing logged yet.");
            generalLayout.addView(empty, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 48, 24, 48));
            return;
        }

        int C_RED = VeyraActionLogActivity.COLOR_RED, C_ORANGE = VeyraActionLogActivity.COLOR_ORANGE, C_BLUE = VeyraActionLogActivity.COLOR_BLUE,
                C_GREEN = VeyraActionLogActivity.COLOR_GREEN, C_PURPLE = VeyraActionLogActivity.COLOR_PURPLE, C_TEAL = VeyraActionLogActivity.COLOR_TEAL;
        addHighlights(context, ms, shown, deleted, deletedMine, edited, reactionsAdded, joined, left, removed);

        boolean hasMessagesTab = deleted + edited > 0;
        boolean hasReactionsTab = reactionsAdded + reactionsRemoved > 0;
        boolean hasActivityTab = joined + left + removed + titles + photos + pins > 0;

        VeyraStatsViews.KpiGrid overview = new VeyraStatsViews.KpiGrid(context);
        if (filterPeople.isEmpty()) {
            overview.add(String.valueOf(storedTotal), "Messages", "Stored on this device" + (storedTotal > 0 ? "\nOthers " + (storedTotal - storedMine) + "  ·  yours " + storedMine : ""), C_BLUE);
            if (storedTotal > 0) {
                overview.add(String.valueOf(ms.activeDays), "Active days", String.format(java.util.Locale.US, "%.1f", storedTotal / (float) Math.max(1, ms.activeDays)) + " messages per active day", C_TEAL);
                int[] all24 = new int[24];
                for (int h = 0; h < 24; h++) all24[h] = ms.byHourOthers[h] + ms.byHourMine[h];
                int peak = peak(all24);
                overview.add(peak >= 0 ? hour(peak) : "—", "Busiest hour", peak >= 0 ? all24[peak] + " messages in that hour" : null, C_ORANGE);
                int[] dow = new int[7];
                for (int d = 0; d < 7; d++) for (int h = 0; h < 24; h++) dow[d] += ms.heat[d][h];
                int pd = peak(dow);
                if (pd >= 0) {
                    overview.add(VeyraActionLogActivity.dayNames(false)[pd], "Busiest weekday", dow[pd] + " messages  ·  " + percent(dow[pd], storedTotal) + " of all", C_ORANGE);
                }
                int night = 0;
                for (int h = 0; h < 6; h++) night += ms.byHourOthers[h] + ms.byHourMine[h];
                overview.add(percent(night, storedTotal), "At night", night + " messages between 00:00 and 06:00", C_PURPLE);
                overview.add(percent(storedMine, storedTotal), "Your share", storedMine + " of " + storedTotal + " messages are yours", C_GREEN);
            }
        }
        overview.add(String.valueOf(events), "Events", first > 0 ? "Since " + VeyraActionLogActivity.fullDate(first) : "Nothing logged", C_TEAL);
        addGroupKpiSection(context, "Overview", null, overview);

        VeyraStatsViews.KpiGrid messagesKpis = new VeyraStatsViews.KpiGrid(context);
        Runnable openMsg = hasMessagesTab ? () -> switchToTab(VeyraGroupLog.GROUP_MESSAGES) : null;
        messagesKpis.add(String.valueOf(deleted), "Deleted", deletedMine > 0 ? "Yours " + deletedMine : "Messages deleted in the group", C_RED, openMsg);
        messagesKpis.add(String.valueOf(edited), "Edited", storedTotal > 0 && filterPeople.isEmpty() ? percent(edited, storedTotal) + " of stored messages" : "Before / after kept", C_ORANGE, openMsg);
        messagesKpis.add(String.valueOf(reactionsAdded), "Reactions", reactionsRemoved > 0 ? reactionsRemoved + " taken back" : "None taken back", C_PURPLE,
                hasReactionsTab ? () -> switchToTab(VeyraGroupLog.GROUP_REACTIONS) : null);
        if (deleted > 0 && filterPeople.isEmpty() && storedTotal > 0) {
            boolean kept = gid != 0 && VeyraUIConfig.isAntiDeleteInScope(currentAccount, gid);
            int denom = kept ? Math.max(storedTotal, deleted) : storedTotal + deleted;
            messagesKpis.add(percent(Math.min(deleted, denom), denom), "Deletion rate", "Deleted messages among messages seen", C_RED, openMsg);
        }
        addGroupKpiSection(context, "Messages & Reactions", hasMessagesTab || hasReactionsTab ? "Tap a card to inspect" : null, messagesKpis);

        VeyraStatsViews.KpiGrid memberKpis = new VeyraStatsViews.KpiGrid(context);
        Runnable openAct = hasActivityTab ? () -> switchToTab(VeyraGroupLog.GROUP_ACTIVITY) : null;
        memberKpis.add(String.valueOf(joined), "Joined", "Joined or added", C_GREEN, openAct);
        memberKpis.add(String.valueOf(left + removed), "Left", removed > 0 ? "Removed " + removed + "  ·  left " + left : "Left on their own", C_ORANGE, openAct);
        int net = joined - left - removed;
        memberKpis.add((net > 0 ? "+" : "") + net, "Member change", "Joined minus left and removed", net >= 0 ? C_GREEN : C_RED, openAct);
        memberKpis.add(String.valueOf(titles + photos + pins), "Group changes", "Names " + titles + "  ·  photos " + photos + "  ·  pins " + pins, C_BLUE, openAct);
        addGroupKpiSection(context, "Members & Changes", null, memberKpis);

        generalLayout.addView(VeyraStatsViews.sectionHeader(context, "Charts & Breakdown", null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 18, 20, 0));

        addCharts(context, shown, ms);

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

    private void addGroupKpiSection(Context context, String title, String badge, VeyraStatsViews.KpiGrid grid) {
        if (grid.isEmpty()) {
            return;
        }
        generalLayout.addView(VeyraStatsViews.sectionHeader(context, title, badge),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 16, 20, 0));
        grid.finish();
        generalLayout.addView(grid, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 8, 12, 0));
    }

    private void switchToTab(int tab) {
        if (listView != null) {
            listView.stopScroll();
        }
        currentTab = tab;
        rebuild();
        if (header != null) {
            header.resetScroll(activePage());
        }
    }

    private static String percent(int part, int total) {
        return total <= 0 ? "—" : Math.round(part * 100f / total) + "%";
    }

    // The period in a few sentences, above the numbers.
    private void addHighlights(Context context, VeyraGroupLog.MessageStats ms, ArrayList<VeyraGroupLog.Entry> shown, int deleted, int deletedMine,
                               int edited, int reactionsAdded, int joined, int left, int removed) {
        ArrayList<CharSequence> lines = new ArrayList<>();
        ArrayList<Integer> colors = new ArrayList<>();
        ArrayList<Integer> icons = new ArrayList<>();
        boolean messages = filterPeople.isEmpty() && ms.total > 0;
        if (messages) {
            lines.add(VeyraStatsViews.bold("", ms.total + " messages", " stored in " + ms.activeDays + (ms.activeDays == 1 ? " active day" : " active days")
                    + String.format(java.util.Locale.US, " (%.1f a day)", ms.total / (float) Math.max(1, ms.activeDays)) + "; " + percent(ms.mine, ms.total) + " are yours."));
            colors.add(VeyraActionLogActivity.COLOR_BLUE);
            icons.add(R.drawable.msg_message);
            int[] all24 = new int[24];
            for (int h = 0; h < 24; h++) all24[h] = ms.byHourOthers[h] + ms.byHourMine[h];
            int[] dow = new int[7];
            for (int d = 0; d < 7; d++) for (int h = 0; h < 24; h++) dow[d] += ms.heat[d][h];
            int ph = peak(all24), pd = peak(dow);
            if (ph >= 0 && ms.total >= 10) {
                lines.add(VeyraStatsViews.bold("The group is most active " + (pd >= 0 ? "on " + VeyraActionLogActivity.dayNames(true)[pd] + ", " : ""), "around " + hour(ph), "."));
                colors.add(VeyraActionLogActivity.COLOR_ORANGE);
                icons.add(R.drawable.msg_recent);
            }
            // Trend: second half of the period against the first.
            if (ms.hours.size() > 1) {
                int start = ms.hours.get(0)[0], end = ms.hours.get(ms.hours.size() - 1)[0];
                if (rangePreset != RANGE_ALL && rangeFrom > 0) start = rangeFrom;
                int now = (int) (System.currentTimeMillis() / 1000);
                if (rangePreset != RANGE_ALL) end = rangeTo > 0 ? rangeTo : now;
                int mid = start + (end - start) / 2;
                int a = 0, b = 0;
                for (int i = 0; i < ms.hours.size(); i++) {
                    int[] h = ms.hours.get(i);
                    if (h[0] < mid) a += h[1] + h[2];
                    else b += h[1] + h[2];
                }
                if (a + b >= 20 && end - start >= 3 * 86400) {
                    int change = a == 0 ? 100 : Math.round((b - a) * 100f / a);
                    if (Math.abs(change) >= 15) {
                        lines.add(VeyraStatsViews.bold("Activity is ", (change > 0 ? "up " : "down ") + Math.abs(change) + "%", " in the second half of the period."));
                        colors.add(change > 0 ? VeyraActionLogActivity.COLOR_GREEN : VeyraActionLogActivity.COLOR_RED);
                        icons.add(R.drawable.msg2_trending);
                    }
                }
            }
        }
        if (deleted > 0) {
            lines.add(VeyraStatsViews.bold("", deleted + (deleted == 1 ? " message" : " messages"), " deleted" + (deletedMine > 0 ? " (" + deletedMine + " of yours)" : "")
                    + (edited > 0 ? ", " + edited + " edited." : ".")));
            colors.add(VeyraActionLogActivity.COLOR_RED);
            icons.add(R.drawable.msg_delete);
        } else if (edited > 0) {
            lines.add(VeyraStatsViews.bold("", edited + (edited == 1 ? " message" : " messages"), " edited."));
            colors.add(VeyraActionLogActivity.COLOR_ORANGE);
            icons.add(R.drawable.msg_edit);
        }
        if (joined + left + removed > 0) {
            int net = joined - left - removed;
            lines.add(VeyraStatsViews.bold("Members: ", (net > 0 ? "+" : "") + net, "  (" + joined + " joined, " + left + " left" + (removed > 0 ? ", " + removed + " removed" : "") + ")."));
            colors.add(net >= 0 ? VeyraActionLogActivity.COLOR_GREEN : VeyraActionLogActivity.COLOR_RED);
            icons.add(R.drawable.msg_members_list2);
        }
        if (reactionsAdded > 0) {
            HashMap<String, int[]> counts = new HashMap<>();
            for (int i = 0; i < shown.size(); i++) {
                VeyraGroupLog.Entry e = shown.get(i);
                if (e.type != VeyraGroupLog.TYPE_REACTION_ADDED || TextUtils.isEmpty(e.newValue) || VeyraEditHistoryManager.customEmojiId(e.newValue) != 0) continue;
                int[] c = counts.get(e.newValue);
                if (c == null) counts.put(e.newValue, c = new int[1]);
                c[0] += Math.max(1, e.extra);
            }
            ArrayList<Map.Entry<String, int[]>> topList = top(counts, 1);
            lines.add(VeyraStatsViews.bold("", reactionsAdded + (reactionsAdded == 1 ? " reaction" : " reactions"),
                    topList.isEmpty() ? "." : "; the favourite is " + topList.get(0).getKey() + " (" + percent(topList.get(0).getValue()[0], reactionsAdded) + ")."));
            colors.add(VeyraActionLogActivity.COLOR_PURPLE);
            icons.add(R.drawable.msg_reactions);
        }
        if (lines.isEmpty()) {
            return;
        }
        generalLayout.addView(VeyraStatsViews.chartCard(context, "Highlights", null, VeyraStatsViews.insights(context, lines, colors, icons)),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 8, 12, 0));
    }

    private void hbars(Context context, String title, String subtitle, ArrayList<Map.Entry<String, int[]>> list, int color) {
        String[] labels = new String[list.size()];
        int[] values = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            labels[i] = list.get(i).getKey();
            values[i] = list.get(i).getValue()[0];
        }
        VeyraStatsViews.HBarsView view = new VeyraStatsViews.HBarsView(context);
        view.set(labels, new int[][]{values}, new int[]{color}, null);
        addChart(context, title, subtitle, view, null, null);
    }

    private void setRange(int preset) {
        rangePreset = preset;
        int[] r = VeyraPeriodSheet.range(preset);
        rangeFrom = r[0];
        rangeTo = r[1];
        rebuild();
    }

    // Time buckets of a chart: per day up to a month, per week up to half a year, then per month (60 bars at most).
    static final class Buckets {
        int start;
        int step; // days
        int count;
        String[] labels;

        static Buckets from(int startDate) {
            return from(startDate, 0);
        }

        // endDate 0 = up to now.
        static Buckets from(int startDate, int endDate) {
            Buckets b = new Buckets();
            int now = endDate > 0 ? endDate : (int) (System.currentTimeMillis() / 1000L);
            b.start = (int) VeyraActionStats.dayStart(startDate);
            int days = Math.max(1, (now - b.start) / 86400 + 1);
            b.step = days <= 31 ? 1 : days <= 26 * 7 ? 7 : 30;
            b.count = Math.max(1, (days + b.step - 1) / b.step);
            if (b.count > 60) {
                b.step = (days + 59) / 60;
                b.count = (days + b.step - 1) / b.step;
            }
            b.labels = new String[b.count];
            for (int i = 0; i < b.count; i++) {
                b.labels[i] = LocaleController.getInstance().getFormatterDayMonth().format((b.start + (long) i * b.step * 86400) * 1000L);
            }
            return b;
        }

        int index(int date) {
            return Math.min(count - 1, Math.max(0, (date - start) / 86400 / step));
        }

        String per() {
            return step == 1 ? "Per day" : step == 7 ? "Per week" : step == 30 ? "Per month" : "Every " + step + " days";
        }
    }

    private static int peak(int[] values) {
        int best = -1;
        int max = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] > max) {
                max = values[i];
                best = i;
            }
        }
        return best;
    }

    private static String hour(int h) {
        return String.format(java.util.Locale.US, "%02d:00", h);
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

    private void bars(Context context, String title, String subtitle, String[] labels, int[][] series, String[] names, int[] colors) {
        VeyraStatsViews.BarChartView chart = new VeyraStatsViews.BarChartView(context);
        chart.set(labels, series, colors, names, null);
        addChart(context, title, subtitle, chart, names, colors);
    }

    private static int sum(int[] values) {
        int n = 0;
        for (int v : values) n += v;
        return n;
    }

    // "[Photo] caption" -> "Photo"; plain text -> "Text".
    private static String kindOf(String preview) {
        if (preview != null && preview.startsWith("[")) {
            int end = preview.indexOf(']');
            if (end > 1) {
                String kind = preview.substring(1, end);
                return kind.startsWith("File: ") ? "File" : kind;
            }
        }
        return "Text";
    }

    private static <K> ArrayList<Map.Entry<K, int[]>> top(HashMap<K, int[]> counts, int limit) {
        ArrayList<Map.Entry<K, int[]>> list = new ArrayList<>(counts.entrySet());
        java.util.Collections.sort(list, (x, y) -> Integer.compare(y.getValue()[0], x.getValue()[0]));
        return list.size() > limit ? new ArrayList<>(list.subList(0, limit)) : list;
    }

    // Messages over time, events by kind, members, reactions, time of day, weekly pattern, top reactions and
    // what kind of messages were deleted.
    private void addCharts(Context context, ArrayList<VeyraGroupLog.Entry> shown, VeyraGroupLog.MessageStats ms) {
        int red = VeyraActionLogActivity.COLOR_RED, orange = VeyraActionLogActivity.COLOR_ORANGE, purple = VeyraActionLogActivity.COLOR_PURPLE,
                green = VeyraActionLogActivity.COLOR_GREEN, blue = VeyraActionLogActivity.COLOR_BLUE, teal = VeyraActionLogActivity.COLOR_TEAL;
        boolean messages = filterPeople.isEmpty() && ms.total > 0;
        String[] othersYou = {"Others", "You"};
        int[] othersYouColors = {blue, green};

        if (messages) {
            Buckets b = Buckets.from(rangePreset != RANGE_ALL ? rangeFrom : ms.first, rangeTo);
            int[] others = new int[b.count], mine = new int[b.count];
            for (int i = 0; i < ms.hours.size(); i++) {
                int[] h = ms.hours.get(i);
                int index = b.index(h[0]);
                others[index] += h[1];
                mine[index] += h[2];
            }
            VeyraStatsViews.BarChartView chart = new VeyraStatsViews.BarChartView(context).withAverage();
            chart.set(b.labels, new int[][]{others, mine}, othersYouColors, othersYou, null);
            addChart(context, "Messages", b.per() + "  ·  stored on this device  ·  tap for details", chart, othersYou, othersYouColors);
            if (b.count > 2) {
                int[] cumOthers = new int[b.count], cumMine = new int[b.count];
                for (int i = 0; i < b.count; i++) {
                    cumOthers[i] = others[i] + (i > 0 ? cumOthers[i - 1] : 0);
                    cumMine[i] = mine[i] + (i > 0 ? cumMine[i - 1] : 0);
                }
                VeyraStatsViews.LineChartView line = new VeyraStatsViews.LineChartView(context).fillAll();
                line.set(b.labels, new int[][]{cumOthers, cumMine}, othersYouColors, othersYou, null);
                addChart(context, "Growth", "Messages added up over the period  ·  tap for details", line, othersYou, othersYouColors);
            }
        }

        if (!shown.isEmpty()) {
            Buckets b = Buckets.from(rangePreset != RANGE_ALL ? rangeFrom : shown.get(shown.size() - 1).date, rangeTo);
            int[] deleted = new int[b.count], edited = new int[b.count], members = new int[b.count], reactions = new int[b.count], group = new int[b.count];
            int[] joined = new int[b.count], left = new int[b.count], removed = new int[b.count];
            int[] added = new int[b.count], takenBack = new int[b.count];
            HashMap<String, int[]> reactionCounts = new HashMap<>();
            HashMap<String, int[]> deletedKinds = new HashMap<>();
            int[] eventsByHour = new int[24];
            java.util.Calendar cal = java.util.Calendar.getInstance();
            for (int i = 0; i < shown.size(); i++) {
                VeyraGroupLog.Entry e = shown.get(i);
                int index = b.index(e.date);
                int n = Math.max(1, e.extra);
                cal.setTimeInMillis(e.date * 1000L);
                eventsByHour[cal.get(java.util.Calendar.HOUR_OF_DAY)]++;
                switch (e.type) {
                    case VeyraGroupLog.TYPE_MESSAGE_DELETED: {
                        deleted[index]++;
                        String kind = kindOf(e.oldValue);
                        int[] c = deletedKinds.get(kind);
                        if (c == null) deletedKinds.put(kind, c = new int[1]);
                        c[0]++;
                        break;
                    }
                    case VeyraGroupLog.TYPE_MESSAGES_DELETED:
                        deleted[index] += n;
                        break;
                    case VeyraGroupLog.TYPE_MESSAGE_EDITED:
                        edited[index]++;
                        break;
                    case VeyraGroupLog.TYPE_REACTION_ADDED: {
                        reactions[index] += n;
                        added[index] += n;
                        String key = VeyraEditHistoryManager.customEmojiId(e.newValue) != 0 ? "Custom" : e.newValue;
                        if (!TextUtils.isEmpty(key)) {
                            int[] c = reactionCounts.get(key);
                            if (c == null) reactionCounts.put(key, c = new int[1]);
                            c[0] += n;
                        }
                        break;
                    }
                    case VeyraGroupLog.TYPE_REACTION_REMOVED:
                        reactions[index] += n;
                        takenBack[index] += n;
                        break;
                    case VeyraGroupLog.TYPE_JOINED:
                    case VeyraGroupLog.TYPE_ADDED:
                        members[index]++;
                        joined[index]++;
                        break;
                    case VeyraGroupLog.TYPE_LEFT:
                        members[index]++;
                        left[index]++;
                        break;
                    case VeyraGroupLog.TYPE_REMOVED:
                        members[index]++;
                        removed[index]++;
                        break;
                    default:
                        group[index]++;
                        break;
                }
            }
            String tap = "  ·  tap a bar for details";
            bars(context, "Events", b.per() + tap, b.labels, new int[][]{deleted, edited, reactions, members, group},
                    new String[]{"Deleted", "Edited", "Reactions", "Members", "Group"}, new int[]{red, orange, purple, green, blue});
            int[] mix = {sum(deleted), sum(edited), sum(added), sum(takenBack), sum(joined), sum(left), sum(removed), sum(group)};
            VeyraStatsViews.DonutView donut = new VeyraStatsViews.DonutView(context);
            donut.set(new String[]{"Deleted", "Edited", "Reactions", "Taken back", "Joined", "Left", "Removed", "Group changes"}, mix,
                    new int[]{red, orange, purple, 0xFFB39DDB, green, 0xFFF2C94C, 0xFFB71C1C, blue}, String.valueOf(sum(mix)), "events", null);
            addChart(context, "Events by kind", "Share of each kind of event  ·  tap for details", donut, null, null);
            if (sum(deleted) + sum(edited) > 0) {
                bars(context, "Deleted & edited", b.per(), b.labels, new int[][]{deleted, edited},
                        new String[]{"Deleted", "Edited"}, new int[]{red, orange});
            }
            if (sum(joined) + sum(left) + sum(removed) > 0) {
                bars(context, "Members", b.per() + "  ·  joined and added, left, removed", b.labels, new int[][]{joined, left, removed},
                        new String[]{"Joined", "Left", "Removed"}, new int[]{green, orange, red});
                if (b.count > 2) {
                    // Net change added up; shifted so the chart starts at 0 even when members only left.
                    int[] net = new int[b.count];
                    int min = 0;
                    for (int i = 0; i < b.count; i++) {
                        net[i] = joined[i] - left[i] - removed[i] + (i > 0 ? net[i - 1] : 0);
                        min = Math.min(min, net[i]);
                    }
                    final int shift = -min;
                    for (int i = 0; i < b.count; i++) net[i] += shift;
                    VeyraStatsViews.LineChartView line = new VeyraStatsViews.LineChartView(context);
                    line.set(b.labels, new int[][]{net}, new int[]{green}, new String[]{"Change"}, v -> {
                        int value = v - shift;
                        return (value > 0 ? "+" : "") + value;
                    });
                    addChart(context, "Member trend", "Members gained or lost since the start of the period  ·  tap for details", line, null, null);
                }
            }
            if (sum(added) + sum(takenBack) > 0) {
                bars(context, "Reactions", b.per(), b.labels, new int[][]{added, takenBack},
                        new String[]{"Added", "Taken back"}, new int[]{purple, red});
            }
            if (!reactionCounts.isEmpty()) {
                hbars(context, "Top reactions", "Most added in this period", top(reactionCounts, 10), purple);
            }
            if (!deletedKinds.isEmpty()) {
                hbars(context, "What was deleted", "Deleted messages by kind (single deletions)", top(deletedKinds, 8), red);
            }
            if (shown.size() >= 5) {
                String[] hours = new String[24];
                for (int h = 0; h < 24; h++) hours[h] = hour(h);
                bars(context, "Events by hour", "When things happen in the group", hours, new int[][]{eventsByHour}, new String[]{"Events"}, new int[]{teal});
            }
        }

        if (messages) {
            String[] hours = new String[24];
            for (int h = 0; h < 24; h++) hours[h] = hour(h);
            bars(context, "Time of day", "Messages by hour  ·  tap for details", hours, new int[][]{ms.byHourOthers, ms.byHourMine}, othersYou, othersYouColors);
            int[] dow = new int[7];
            for (int d = 0; d < 7; d++) for (int h = 0; h < 24; h++) dow[d] += ms.heat[d][h];
            bars(context, "Day of the week", "Messages by weekday", VeyraActionLogActivity.dayNames(false), new int[][]{dow}, new String[]{"Messages"}, new int[]{blue});
            VeyraStatsViews.HeatmapView heatmap = new VeyraStatsViews.HeatmapView(context);
            heatmap.set(ms.heat, blue, "messages");
            addChart(context, "Weekly pattern", "When the group writes: day of week × hour", heatmap, null, null);
        }
    }

    private void showPeriodPicker() {
        long min = all.isEmpty() ? 0 : all.get(all.size() - 1).date * 1000L;
        VeyraPeriodSheet.show(this, rangePreset, rangeFrom, rangeTo, min, (preset, from, to) -> {
            rangePreset = preset;
            rangeFrom = from;
            rangeTo = to;
            rebuild();
        });
    }

    // Members of the group (or the ids, when it hides them), and everyone in the log with their event count.
    private void showPersonPicker() {
        if (getParentActivity() == null) return;
        HashMap<Long, int[]> counts = new HashMap<>();
        HashMap<Long, String> names = new HashMap<>();
        for (int i = 0; i < all.size(); i++) {
            VeyraGroupLog.Entry e = all.get(i);
            if (e.actor <= 0) continue;
            int[] c = counts.get(e.actor);
            if (c == null) counts.put(e.actor, c = new int[1]);
            c[0]++;
            names.put(e.actor, actorName(e));
        }
        VeyraMemberPicker.show(this, gid != 0 ? -gid : 0, filterPeople, counts, names, (ids, picked) -> {
            filterPeople.clear();
            filterPeople.addAll(ids);
            if (ids.isEmpty()) {
                filterName = null;
            } else if (ids.size() == 1) {
                long id = ids.iterator().next();
                String name = picked.get(id);
                filterName = name != null ? name : personName(id, names.get(id));
            } else {
                filterName = ids.size() + " people";
            }
            rebuild();
        });
    }

    private void confirmClear() {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle(gid != 0 ? "Clear This Log" : "Clear All Group Logs");
        builder.setMessage(gid != 0 ? "Delete all logged events for this group on this device?" : "Delete all logged group events on this device?");
        builder.setPositiveButton(LocaleController.getString(R.string.Clear), (d, w) -> VeyraGroupLog.clear(currentAccount, gid, this::load));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        showDialog(dialog);
        dialog.redPositive();
    }

    // ---- actions ----

    private void openInChat(VeyraGroupLog.Entry e) {
        int mid = e.type == VeyraGroupLog.TYPE_PINNED && e.extra > 0 ? e.extra : e.mid;
        boolean tryRestore = e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED;
        if (!tryRestore && inChatState(e) == VeyraActionLogActivity.IN_CHAT_GONE) {
            mid = 0; // the chat can't show it; just open the group
        }
        VeyraChatHistoryHelper.openMessageInChat(this, currentAccount, e.gid, mid, tryRestore);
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
                filterPeople.clear();
                filterPeople.add(e.actor);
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
    public ActionBar createActionBar(Context context) {
        ActionBar bar = super.createActionBar(context);
        bar.setAddToContainer(false); // VeyraLogHeader puts it over the group's card
        return bar;
    }

    @Override
    public boolean isLightStatusBar() {
        return gid == 0 ? super.isLightStatusBar() : false; // white icons over the group card's colours
    }

    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(gid != 0 ? "Observation" : "Group Action Log");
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
                    filterPeople.clear();
                    filterName = null;
                    rangePreset = RANGE_ALL;
                    rangeFrom = 0;
                    rangeTo = 0;
                    rebuild();
                } else if (id == MENU_SCOPE) {
                    presentFragment(new VeyraScopeSettingsActivity(VeyraScope.SCOPE_GROUP_LOG));
                } else if (id == MENU_CLEAR_LOG) {
                    confirmClear();
                } else if (id == MENU_ALL_GROUPS) {
                    presentFragment(new VeyraGroupLogActivity(0));
                } else if (id == MENU_DELETED) {
                    openDeletedMessages();
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search).setIsSearchField(true).setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchExpand() {
                if (header != null) {
                    header.setSearching(true);
                }
                updateMenuItems(true);
            }

            @Override
            public void onSearchCollapse() {
                query = null;
                if (header != null) {
                    header.setSearching(false);
                }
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
        // On General, search lists matches of every category.
        searchItem.setSearchFieldHint(LocaleController.getString(R.string.Search));
        VeyraLogHeader.styleSearchField(searchItem);
        periodItem = menu.addItem(MENU_PERIOD, R.drawable.msg_calendar2);
        periodItem.setContentDescription("Period");
        ActionBarMenuItem other = otherItem = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        other.addSubItem(MENU_BY_PERSON, R.drawable.msg_openprofile, "Filter by Person");
        other.addSubItem(MENU_CLEAR_FILTERS, R.drawable.msg_clear, "Clear Filters");
        if (gid != 0) {
            // Logging this group and clearing its log are on the Settings tab.
            other.addSubItem(MENU_DELETED, R.drawable.msg_delete, "Deleted Messages");
            other.addSubItem(MENU_ALL_GROUPS, R.drawable.msg_groups, "All Groups");
        } else {
            other.addSubItem(MENU_SCOPE, R.drawable.msg_settings, "Groups to Log");
            other.addSubItem(MENU_CLEAR_LOG, R.drawable.msg_delete, "Clear All Logs");
        }

        // Laid out like Telegram's profile: one group gets its card under a transparent action bar, the tabs below it.
        if (gid != 0) {
            headerCard = new VeyraProfileCard(context, this);
            long chatId = Math.abs(gid);
            TLGen_Chat chat = getMessagesController().getChat(chatId);
            TLGen_ChatFull full = getMessagesController().getChatFull(chatId);
            int members = full != null && full.participants_count > 0 ? full.participants_count : chat != null ? chat.participants_count : 0;
            headerCard.setChat(currentAccount, chat, chatId, groupNames.get(gid), members);
        }
        header = new VeyraLogHeader(context, actionBar, headerCard);
        fragmentView = header.root;

        tabsCell = header.tabs;
        setupTabs();

        emptyView = new EmptyTextProgressView(context);
        header.addPadded(emptyView);

        textSelectionHelper = new TextSelectionHelper.ChatListTextSelectionHelper();
        textSelectionHelper.setCallback(new TextSelectionHelper.Callback() {
            @Override
            public void onStateChanged(boolean isSelected) {
                if (!isSelected && menuOptions == null) {
                    clearMenuCell();
                }
            }

            @Override
            public void onTextCopied() {
                BulletinFactory.of(VeyraGroupLogActivity.this)
                        .createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            }
        });

        listView = new RecyclerListView(context) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()
                        && textSelectionHelper.getOverlayView(getContext()).checkOnTap(ev)) {
                    ev.setAction(MotionEvent.ACTION_CANCEL);
                }
                return super.dispatchTouchEvent(ev);
            }

            @Override
            protected void dispatchDraw(Canvas canvas) {
                if (isChatMessagesMode() && !rows.isEmpty()) {
                    VeyraChatHistoryHelper.drawChatWallpaper(canvas, this, true);
                }
                super.dispatchDraw(canvas);
            }

            @Override
            public boolean drawChild(Canvas canvas, View child, long drawingTime) {
                boolean result = super.drawChild(canvas, child, drawingTime);
                if (isChatMessagesMode()) {
                    VeyraChatHistoryHelper.drawMessageAvatar(canvas, child);
                }
                return result;
            }
        };
        listView.setLayoutManager(VeyraLogHeader.newLayoutManager(context));
        listView.setVerticalScrollBarEnabled(true);
        listView.setClipToPadding(false);
        listView.setPadding(0, 0, 0, AndroidUtilities.dp(16));
        listView.setEmptyView(emptyView);
        messageDelegate = VeyraChatHistoryHelper.createDelegate(this, currentAccount, listView, textSelectionHelper, this::showChatBubbleOptions);
        adapter = new ListAdapter(context);
        listView.setAdapter(adapter);
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && textSelectionHelper != null) {
                    textSelectionHelper.stopScrolling();
                }
            }

            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                if (textSelectionHelper != null) {
                    textSelectionHelper.onParentScrolled();
                }
            }
        });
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
            if (view instanceof ChatMessageCell) {
                showChatBubbleOptions((ChatMessageCell) view);
                return true;
            }
            if (position >= 0 && position < rows.size() && rows.get(position) instanceof VeyraGroupLog.Entry) {
                showItemOptions(view, (VeyraGroupLog.Entry) rows.get(position));
                return true;
            }
            return false;
        });
        header.addPage(listView);
        View selOverlay = textSelectionHelper.getOverlayView(context);
        if (selOverlay != null) {
            if (selOverlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) selOverlay.getParent()).removeView(selOverlay);
            }
            header.pages.addView(selOverlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        }
        textSelectionHelper.setParentView(listView);

        // General covers the list and its empty view while it is selected.
        generalScroll = new ScrollView(context);
        generalScroll.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        generalScroll.setVisibility(View.GONE);
        generalLayout = new LinearLayout(context);
        generalLayout.setOrientation(LinearLayout.VERTICAL);
        generalLayout.setPadding(0, AndroidUtilities.dp(12), 0, AndroidUtilities.dp(20));
        generalScroll.addView(generalLayout, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        header.addPage(generalScroll);

        if (gid != 0) {
            // Settings: this group's switches (Group Action Log = log this group), its deleted messages, clearing.
            settingsPage = new VeyraObservationSettings(this, context, gid);
            settingsPage.onChanged = () -> {
                if (onChanged != null) {
                    onChanged.run();
                }
                rebuild();
            };
            settingsPage.openDeleted = this::openDeletedMessages;
            settingsPage.clearLog = this::confirmClear;
            settingsPage.logInfo = "Clearing deletes this group's Action Log on this device; kept messages stay.";
            settingsPage.view.setVisibility(View.GONE);
            header.addPage(settingsPage.view);
        }
        header.setOnStuckChanged(stuck -> updateMenuItems(true));
        updateMenuItems(false);

        rebuild();
        return fragmentView;
    }

    // A timeline tab only once it has entries; General always, Settings for one group.
    private void setupTabs() {
        if (tabsCell == null) {
            return;
        }
        boolean activity = false, messages = false, reactions = false;
        for (int i = 0; i < all.size(); i++) {
            int type = all.get(i).type;
            if (VeyraGroupLog.isReactionType(type)) reactions = true;
            else if (VeyraGroupLog.isMessageType(type)) messages = true;
            else activity = true;
        }
        if (!activity && currentTab == VeyraGroupLog.GROUP_ACTIVITY || !messages && currentTab == VeyraGroupLog.GROUP_MESSAGES
                || !reactions && currentTab == VeyraGroupLog.GROUP_REACTIONS) {
            currentTab = VeyraGroupLog.GROUP_ALL;
        }
        ArrayList<Integer> ids = new ArrayList<>();
        ArrayList<String> titles = new ArrayList<>();
        ids.add(VeyraGroupLog.GROUP_ALL);
        titles.add("General");
        if (activity) {
            ids.add(VeyraGroupLog.GROUP_ACTIVITY);
            titles.add("Activity");
        }
        if (messages) {
            ids.add(VeyraGroupLog.GROUP_MESSAGES);
            titles.add("Messages");
        }
        if (reactions) {
            ids.add(VeyraGroupLog.GROUP_REACTIONS);
            titles.add("Reactions");
        }
        if (gid != 0) {
            ids.add(TAB_SETTINGS);
            titles.add("Settings");
        }
        int[] idArray = new int[ids.size()];
        for (int i = 0; i < idArray.length; i++) idArray[i] = ids.get(i);
        tabsCell.set(VeyraSettingsRow.tabs(idArray, titles.toArray(new String[0]), currentTab, id -> {
            if (listView != null) {
                listView.stopScroll();
            }
            currentTab = id;
            rebuild();
            header.resetScroll(activePage());
        }));
    }

    private View activePage() {
        return currentTab == TAB_SETTINGS && settingsPage != null ? settingsPage.view : isGeneralPage() ? generalScroll : listView;
    }

    // Search and calendar: only once the tabs reach the action bar, never on Settings.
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
            addView(badgeView, LayoutHelper.createFrame(18, 18, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP,
                    rtl ? 0 : LINE_X + ICON_SIZE / 2 - 13, ICON_TOP + ICON_SIZE - 13, rtl ? LINE_X + ICON_SIZE / 2 - 13 : 0, 0));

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
            if (VeyraGroupLog.isReactionType(e.type) && e.actor != 0 && e.actor != UserConfig.getInstance(currentAccount).getClientUserId()) {
                when = when + "  •  ID " + Math.abs(e.actor); // who reacted, also when the name is ambiguous or unknown
            }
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

        private void setAvatar(VeyraGroupLog.Entry e) {
            TLObject peer = e.actor > 0 ? getMessagesController().getUser(e.actor) : getMessagesController().getChat(-e.actor);
            if (peer instanceof TLGen_User) {
                avatarDrawable.setInfo(currentAccount, (TLGen_User) peer);
                avatarView.setForUserOrChat(peer, avatarDrawable);
            } else if (peer instanceof TLGen_Chat) {
                avatarDrawable.setInfo(currentAccount, (TLGen_Chat) peer);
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

    private void appendChatMessageRows(VeyraGroupLog.Entry e, boolean firstAfterDay, int mergedEdits, String earliestOld) {
        String key = e.gid + "_" + e.mid;
        String t = VeyraActionLogActivity.time(e.date);
        String groupTag = gid == 0 ? groupNames.get(e.gid) : null;
        String meta = !TextUtils.isEmpty(groupTag) ? (groupTag + " \u00B7 " + t) : t;
        long selfId = UserConfig.getInstance(currentAccount).getClientUserId();
        boolean isOut = (e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED && e.extra == 1)
                || (e.actor > 0 && e.actor == selfId);
        if (e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED) {
            String badge = e.extra == 1 ? "Deleted yours" : "Deleted";
            Runnable openChat = e.mid > 0 ? () -> openInChat(e) : null;
            byte[] blob = e.mid > 0 ? msgDeletedBlobs.get(key) : null;
            if (blob == null && e.mid > 0) blob = msgStorageBlobs.get(key);
            String fallback = !TextUtils.isEmpty(e.oldValue) ? e.oldValue : "(message unavailable)";
            rows.add(new ChatBubbleRow(e, true, blob, fallback, "gdel_" + e.id + "_" + key));
            ArrayList<VeyraEditHistoryManager.EditEntry> hist = e.mid > 0 ? msgEditHistories.get(key) : null;
            int editCount = hist != null ? hist.size() : 0;
            Runnable openHistory = null;
            String actionLabel = null;
            if (e.mid > 0 && editCount > 0) {
                VeyraEditHistoryManager.EditEntry savedCur = msgEditCurrents.get(key);
                byte[] curBlob = msgStorageBlobs.get(key);
                if (curBlob == null) curBlob = msgDeletedBlobs.get(key);
                if (curBlob == null && savedCur != null) curBlob = savedCur.data;
                final byte[] finalCurBlob = curBlob;
                final String finalCurText = savedCur != null && !TextUtils.isEmpty(savedCur.text) ? savedCur.text : e.oldValue;
                final long sender = e.actor != 0 ? e.actor : (isOut ? selfId : e.gid);
                actionLabel = editCount > 1 ? editCount + " edits \u203A" : "1 edit \u203A";
                openHistory = () -> VeyraChatHistoryHelper.openEditHistory(
                        this, currentAccount, e.gid, e.mid, finalCurBlob, finalCurText, e.date, isOut, sender);
            }
            rows.add(new ChatFooterRow(VeyraChatHistoryHelper.COLOR_DELETED, badge, meta,
                    actionLabel, isOut, openChat, openHistory));
        } else if (e.type == VeyraGroupLog.TYPE_MESSAGE_EDITED) {
            ArrayList<VeyraEditHistoryManager.EditEntry> hist = e.mid > 0 ? msgEditHistories.get(key) : null;
            VeyraEditHistoryManager.EditEntry savedCur = e.mid > 0 ? msgEditCurrents.get(key) : null;
            int versions = Math.max(mergedEdits, hist != null ? hist.size() : 0);
            String oldText = !TextUtils.isEmpty(earliestOld) ? earliestOld : e.oldValue;
            byte[] curBlob = e.mid > 0 ? msgStorageBlobs.get(key) : null;
            if (curBlob == null && e.mid > 0) curBlob = msgDeletedBlobs.get(key);
            if (curBlob == null && savedCur != null) curBlob = savedCur.data;
            String curText = !TextUtils.isEmpty(e.newValue) ? e.newValue : (savedCur != null ? savedCur.text : null);
            byte[] displayBlob = curBlob;
            if (displayBlob == null && TextUtils.isEmpty(curText)) {
                displayBlob = VeyraChatHistoryHelper.findMatchingEditBlob(hist, oldText, e.date);
            }
            String displayText = !TextUtils.isEmpty(curText) ? curText : "(empty)";
            final byte[] finalCurBlob = curBlob;
            final String finalCurText = curText;
            final long sender = e.actor != 0 ? e.actor : (isOut ? selfId : e.gid);
            Runnable openChat = e.mid > 0 ? () -> openInChat(e) : null;
            Runnable openHistory = e.mid > 0 ? () -> VeyraChatHistoryHelper.openEditHistory(
                    this, currentAccount, e.gid, e.mid, finalCurBlob, finalCurText, e.date, isOut, sender) : null;
            String actionLabel = openHistory != null
                    ? (versions > 1 ? versions + " edits \u203A" : "1 edit \u203A") : null;
            rows.add(new ChatBubbleRow(e, false, displayBlob, displayText, "ged_a_" + e.id + "_" + key));
            rows.add(new ChatFooterRow(VeyraChatHistoryHelper.COLOR_EDITED, "Edited", meta,
                    actionLabel, isOut, openChat, openHistory));
        } else if (e.type == VeyraGroupLog.TYPE_MESSAGES_DELETED) {
            String badge = e.extra > 0 ? e.extra + " messages deleted" : "Messages deleted";
            Runnable openArch = gid != 0 ? this::openDeletedMessages : null;
            rows.add(new ChatLabelRow(VeyraChatHistoryHelper.COLOR_DELETED, badge,
                    openArch != null ? (meta + " \u00B7 Archive \u203A") : meta, false, openArch));
        } else {
            rows.add(e);
        }
    }

    private MessageObject ensureChatBubble(ChatBubbleRow br) {
        MessageObject cached = chatBubbleCache.get(br.cacheKey);
        if (cached != null) return cached;
        VeyraGroupLog.Entry e = br.entry;
        long selfId = UserConfig.getInstance(currentAccount).getClientUserId();
        boolean out = (e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED && e.extra == 1) || (e.actor > 0 && e.actor == selfId);
        long sender = e.actor != 0 ? e.actor : (out ? selfId : e.gid);
        int displayId = nextChatDisplayId--;
        MessageObject obj = VeyraChatHistoryHelper.buildMessageObject(
                currentAccount, e.gid, e.mid, displayId,
                br.blob, br.fallbackText, e.date, out, sender, br.markDeleted, true);
        chatBubbleCache.put(br.cacheKey, obj);
        return obj;
    }

    private void clearMenuCell() {
        if (menuCell != null) {
            menuCell.setDrawSelectionBackground(false);
            menuCell = null;
        }
    }

    private void showChatBubbleOptions(ChatMessageCell cell) {
        if (getParentActivity() == null || cell == null || cell.getMessageObject() == null || menuOptions != null) {
            return;
        }
        if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()) {
            textSelectionHelper.clear();
        }
        clearMenuCell();
        ChatBubbleRow br = cell.getTag() instanceof ChatBubbleRow ? (ChatBubbleRow) cell.getTag() : null;
        ItemOptions options = ItemOptions.makeOptions(this, cell);
        if (br != null) {
            VeyraGroupLog.Entry e = br.entry;
            options.add(R.drawable.msg_message, "Open in Chat", () -> openInChat(e));
            String key = e.gid + "_" + e.mid;
            ArrayList<VeyraEditHistoryManager.EditEntry> hist = e.mid > 0 ? msgEditHistories.get(key) : null;
            if (e.mid > 0 && (e.type == VeyraGroupLog.TYPE_MESSAGE_EDITED || (hist != null && !hist.isEmpty()))) {
                VeyraEditHistoryManager.EditEntry savedCur = msgEditCurrents.get(key);
                byte[] ref = msgStorageBlobs.get(key);
                if (ref == null) ref = msgDeletedBlobs.get(key);
                if (ref == null && savedCur != null) ref = savedCur.data;
                final byte[] finalRef = ref;
                final String curText = !TextUtils.isEmpty(e.newValue) ? e.newValue : (savedCur != null ? savedCur.text : null);
                long selfId = UserConfig.getInstance(currentAccount).getClientUserId();
                final boolean isOut = (e.type == VeyraGroupLog.TYPE_MESSAGE_DELETED && e.extra == 1)
                        || (e.actor > 0 && e.actor == selfId);
                final long sender = e.actor != 0 ? e.actor : (isOut ? selfId : e.gid);
                options.add(R.drawable.msg_edit, "Edit History", () ->
                        VeyraChatHistoryHelper.openEditHistory(this, currentAccount, e.gid, e.mid,
                                finalRef, curText, e.date, isOut, sender));
            }
        }
        VeyraChatHistoryHelper.addStandardMessageActions(this, currentAccount, options, cell, textSelectionHelper, () -> {
            if (menuCell != cell) {
                clearMenuCell();
                menuCell = cell;
            }
        });
        if (br != null) {
            VeyraGroupLog.Entry e = br.entry;
            if (e.actor > 0) {
                options.add(R.drawable.msg_openprofile, "Open Profile", () -> openProfile(e.actor));
                options.add(R.drawable.msg_groups, "Only This Person", () -> {
                    filterPeople.clear();
                    filterPeople.add(e.actor);
                    filterName = actorName(e);
                    rebuild();
                });
            }
            if (gid == 0) {
                options.add(R.drawable.msg_recent, "This Group's Log", () -> presentFragment(new VeyraGroupLogActivity(e.gid)));
            }
        }
        if (options.getItemsCount() == 0) return;
        menuCell = cell;
        cell.setDrawSelectionBackground(true);
        options.setOnDismiss(() -> {
            menuOptions = null;
            if (textSelectionHelper == null || !textSelectionHelper.isInSelectionMode()) {
                clearMenuCell();
            }
        });
        menuOptions = options;
        options.show();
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
            if (o instanceof VeyraGroupLog.Entry) return VIEW_ITEM;
            if (o instanceof DeletedLink) return VIEW_LINK;
            if (o instanceof FilterChips) return VIEW_FILTERS;
            if (o instanceof ChatTopBarRow) return VIEW_CHAT_TOP_BAR;
            if (o instanceof ChatDayRow) return VIEW_CHAT_DAY;
            if (o instanceof ChatFooterRow) return VIEW_CHAT_FOOTER;
            if (o instanceof ChatLabelRow) return VIEW_CHAT_LABEL;
            if (o instanceof ChatBubbleRow) return VIEW_CHAT_BUBBLE;
            return VIEW_HEADER;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int t = holder.getItemViewType();
            return t == VIEW_ITEM || t == VIEW_LINK || t == VIEW_CHAT_BUBBLE;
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
            } else if (viewType == VIEW_FILTERS) {
                VeyraStatsViews.ChipsRow row = new VeyraStatsViews.ChipsRow(context);
                row.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(6));
                view = row;
            } else if (viewType == VIEW_CHAT_TOP_BAR) {
                view = new VeyraChatHistoryHelper.MessagesTopBarCell(context);
            } else if (viewType == VIEW_CHAT_DAY) {
                ChatActionCell actionCell = new ChatActionCell(context);
                actionCell.setDelegate(new ChatActionCell.ChatActionCellDelegate() {});
                view = actionCell;
            } else if (viewType == VIEW_CHAT_FOOTER) {
                view = new VeyraChatHistoryHelper.MessageFooterCell(context);
            } else if (viewType == VIEW_CHAT_LABEL) {
                view = new VeyraChatHistoryHelper.EventLabelCell(context);
            } else if (viewType == VIEW_CHAT_BUBBLE) {
                ChatMessageCell cell = new ChatMessageCell(context, currentAccount);
                cell.setDelegate(messageDelegate);
                view = cell;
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
            if (type == VIEW_LINK) {
                org.telegram.ui.Cells.TextCell cell = (org.telegram.ui.Cells.TextCell) holder.itemView;
                cell.setBackgroundColor(isChatMessagesMode()
                        ? Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhite), 0.92f)
                        : Theme.getColor(Theme.key_windowBackgroundWhite));
                cell.setTextAndIcon("Deleted & Edited Messages in This Group", R.drawable.msg_delete, true);
            } else if (type == VIEW_FILTERS) {
                FilterChips fc = (FilterChips) o;
                VeyraStatsViews.ChipsRow row = (VeyraStatsViews.ChipsRow) holder.itemView;
                row.setBackgroundColor(Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhite), 0.90f));
                row.set(fc.ids, fc.titles, fc.selected, id -> {
                    if (msgSubFilter != id) {
                        msgSubFilter = id;
                        rebuild();
                    }
                });
            } else if (type == VIEW_CHAT_TOP_BAR) {
                ChatTopBarRow tb = (ChatTopBarRow) o;
                ((VeyraChatHistoryHelper.MessagesTopBarCell) holder.itemView).set(
                        tb.ids, tb.titles, tb.selected, id -> {
                            if (msgSubFilter != id) {
                                msgSubFilter = id;
                                rebuild();
                            }
                        }, tb.archiveLabel, tb.onOpenArchive);
            } else if (type == VIEW_CHAT_DAY) {
                ((ChatActionCell) holder.itemView).setCustomText(((ChatDayRow) o).title);
            } else if (type == VIEW_CHAT_FOOTER) {
                ChatFooterRow fr = (ChatFooterRow) o;
                ((VeyraChatHistoryHelper.MessageFooterCell) holder.itemView).set(
                        fr.dotColor, fr.status, fr.meta, fr.actionLabel, fr.isOut, !fr.isOut,
                        fr.onStatusClick, fr.onActionClick);
            } else if (type == VIEW_CHAT_LABEL) {
                ChatLabelRow lr = (ChatLabelRow) o;
                ((VeyraChatHistoryHelper.EventLabelCell) holder.itemView).set(lr.dotColor, lr.badge, lr.meta, lr.compact, lr.onClick);
            } else if (type == VIEW_CHAT_BUBBLE) {
                ChatBubbleRow br = (ChatBubbleRow) o;
                ChatMessageCell cell = (ChatMessageCell) holder.itemView;
                cell.isChat = true;
                cell.isMegagroup = false;
                cell.isForum = false;
                cell.setTag(br);
                MessageObject msg = ensureChatBubble(br);
                if (msg != null) {
                    cell.setMessageObject(msg, null, false, false, false);
                    cell.setHighlighted(false);
                    cell.setHighlightedText(query);
                }
            } else if (type == VIEW_ITEM) {
                boolean first = position == 0 || !(rows.get(position - 1) instanceof VeyraGroupLog.Entry);
                boolean last = position == rows.size() - 1 || !(rows.get(position + 1) instanceof VeyraGroupLog.Entry);
                ((ItemCell) holder.itemView).set((VeyraGroupLog.Entry) o, first, last);
            } else {
                ((HeaderCell) holder.itemView).set((String) o);
            }
        }
    }
}
