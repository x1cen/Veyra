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
import org.telegram.messenger.Emoji;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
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
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ColoredImageSpan;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ScaleStateListAnimator;
import org.telegram.ui.Components.TypefaceSpan;
import org.veyra.client.VeyraActionLog;
import org.veyra.client.VeyraActionStats;
import org.veyra.client.VeyraActionWatch;
import org.veyra.client.VeyraAntiDelete;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraUIConfig;

import java.io.File;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

// Veyra: Observation of a person (private or secret chat), opened from the chat's ⋮ > Observation.
// The person's profile card on top (VeyraLogHeader), then tabs: General (period chips, numbers, Highlights
// and charts from VeyraActionStats), the Action Log's timelines (Messages, Reactions, Profile, Activity; a tab
// only shows once it has entries), and Settings (this chat's switches, see VeyraObservationSettings).
// Timelines are grouped by day, newest first: each event has a tinted icon on a vertical line, its full date
// and time, and a body that fits the event (quoted message, before/after of an edit, old → new of a profile
// field). Online/offline pairs are shown as one session. The period (calendar, VeyraPeriodSheet) limits the
// timelines and General; search and calendar show once the tabs reach the action bar.
public class VeyraActionLogActivity extends BaseFragment implements VeyraActionLog.Listener, VeyraActionWatch.Listener {

    private static final int MENU_OTHER = 1;
    private static final int MENU_SHARE = 2;
    private static final int MENU_COPY = 3;
    private static final int MENU_CLEAR = 4;
    private static final int MENU_SETTINGS = 5;
    private static final int MENU_RANGE = 6;
    private static final int MENU_JUMP = 7;
    private static final int MENU_SEARCH = 8;
    private static final int MENU_WATCH = 9;
    private static final int MENU_UNWATCH = 10;
    private static final int MENU_EXPORT_CSV = 11;
    private static final int MENU_EXPORT_JSON = 12;
    private static final int MENU_DASHBOARD = 13;
    private static final int MENU_WATCH_RULES = 14;
    private static final int MENU_DELETED = 15;
    // The Settings tab, after the Action Log's groups.
    static final int TAB_SETTINGS = 100;


    // Period presets: all time, today, last N days; custom = RANGE_CUSTOM.
    private static final int RANGE_ALL = 0;
    private static final int RANGE_TODAY = 1;
    private static final int RANGE_CUSTOM = -1;
    private static final int[] RANGE_IDS = {RANGE_ALL, RANGE_TODAY, 7, 30, 90, 365, RANGE_CUSTOM};
    private static final String[] RANGE_TITLES = {"All Time", "Today", "Last 7 Days", "Last 30 Days", "Last 90 Days", "Last 12 Months", "Custom Range…"};
    // Telegram's launch: the earliest day the date pickers offer for a custom period.
    private static final long FIRST_DAY_MS = 1376438400000L;

    private static final int VIEW_DAY = 1;
    private static final int VIEW_ENTRY = 2;
    private static final int VIEW_HISTORY = 3;
    private static final int VIEW_LINK = 4;
    private static final int VIEW_FILTERS = 5;
    private static final int VIEW_CHAT_DAY = 6;
    private static final int VIEW_CHAT_LABEL = 7;
    private static final int VIEW_CHAT_BUBBLE = 8;
    private static final int VIEW_CHAT_TOP_BAR = 9;
    private static final int VIEW_CHAT_HEADER = 10;
    private static final int VIEW_CHAT_EDIT_PREVIEW = 11;

    private static final int MSG_FILTER_ALL = 0;
    private static final int MSG_FILTER_DELETED = 1;
    private static final int MSG_FILTER_EDITED = 2;
    private static final int MSG_FILTER_WIPED = 3;

    private static final int ACT_FILTER_ALL = 0;
    private static final int ACT_FILTER_ONLINE = 1;
    private static final int ACT_FILTER_TYPING = 2;
    private static final int ACT_FILTER_STORIES = 3;
    private static final int ACT_FILTER_LAST_SEEN = 4;

    // Top of the Messages tab: the chat's kept deleted messages.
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

    private static final class ChatDayRow {
        final String title;

        ChatDayRow(String title) {
            this.title = title;
        }
    }

    private static final class ChatHeaderRow {
        final int accentColor;
        final String badge;
        final String meta;
        final String actionLabel;
        final boolean firstAfterDay;
        final int date;
        final Runnable onHeaderClick;
        final Runnable onActionClick;

        ChatHeaderRow(int accentColor, String badge, String meta, String actionLabel,
                      boolean firstAfterDay, int date, Runnable onHeaderClick, Runnable onActionClick) {
            this.accentColor = accentColor;
            this.badge = badge;
            this.meta = meta;
            this.actionLabel = actionLabel;
            this.firstAfterDay = firstAfterDay;
            this.date = date;
            this.onHeaderClick = onHeaderClick;
            this.onActionClick = onActionClick;
        }
    }

    private static final class ChatEditPreviewRow {
        final String beforeText;
        final String hintLabel;
        final int date;
        final Runnable onToggle;

        ChatEditPreviewRow(String beforeText, String hintLabel, int date, Runnable onToggle) {
            this.beforeText = beforeText;
            this.hintLabel = hintLabel;
            this.date = date;
            this.onToggle = onToggle;
        }
    }

    private static final class ChatLabelRow {
        final int dotColor;
        final String badge;
        final String meta;
        final boolean compact;
        final int date;
        final Runnable onClick;

        ChatLabelRow(int dotColor, String badge, String meta, boolean compact, int date, Runnable onClick) {
            this.dotColor = dotColor;
            this.badge = badge;
            this.meta = meta;
            this.compact = compact;
            this.date = date;
            this.onClick = onClick;
        }
    }

    private static final class ChatBubbleRow {
        final Item item;
        final boolean isBefore;
        final boolean markDeleted;
        final byte[] blob;
        final String fallbackText;
        final String prevTextForDiff;
        final int date;
        final String cacheKey;

        ChatBubbleRow(Item item, boolean isBefore, boolean markDeleted, byte[] blob, String fallbackText, String prevTextForDiff, int date, String cacheKey) {
            this.item = item;
            this.isBefore = isBefore;
            this.markDeleted = markDeleted;
            this.blob = blob;
            this.fallbackText = fallbackText;
            this.prevTextForDiff = prevTextForDiff;
            this.date = date;
            this.cacheKey = cacheKey;
        }
    }

    // Quick sub-filter chips at the top of Messages and Activity timelines.
    private static final class FilterChips {
        final int[] ids;
        final String[] titles;
        final int selected;
        final boolean forMessages;

        FilterChips(int[] ids, String[] titles, int selected, boolean forMessages) {
            this.ids = ids;
            this.titles = titles;
            this.selected = selected;
            this.forMessages = forMessages;
        }
    }

    // Event colors: destructive, changes to messages, profile, presence.
    static final int COLOR_RED = 0xFFE5534B;
    static final int COLOR_ORANGE = 0xFFF09F1B;
    static final int COLOR_BLUE = 0xFF4F85F6;
    static final int COLOR_GREEN = 0xFF3FB950;
    static final int COLOR_PURPLE = 0xFF8E7CF0;
    static final int COLOR_TEAL = 0xFF2BB5A6;

    private final long userId;
    // The chat the per-chat switches apply to: the private chat, or the secret chat it was opened from.
    private final long dialogId;
    private final Runnable onChanged;
    private VeyraObservationSettings settingsPage;
    private ActionBarMenuItem searchItem;
    private ActionBarMenuItem rangeItem;

    private RecyclerListView listView;
    private LinearLayoutManager layoutManager;
    private ScrollView statsScroll;
    private LinearLayout statsLayout;
    private int statsGeneration;
    private ListAdapter adapter;
    private EmptyTextProgressView emptyView;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;
    private VeyraLogHeader header;
    private VeyraProfileCard headerCard;

    private ArrayList<VeyraActionLog.Entry> all = new ArrayList<>();
    // What the list shows: ProfileHistory / DeletedLink / FilterChips, day headers (String) and Item.
    private final ArrayList<Object> rows = new ArrayList<>();
    private int currentTab = VeyraActionLog.GROUP_ALL;
    private int messagesSubFilter = MSG_FILTER_ALL;
    private int activitySubFilter = ACT_FILTER_ALL;
    private boolean loaded;
    private ActionBarMenuItem otherItem;
    // Search text (lower case), null when not searching.
    private String query;

    // The period shown; 0 = open on that side (unix seconds).
    private int rangePreset = RANGE_ALL;
    private int rangeFrom;
    private int rangeTo;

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

    // Profile tab header: every value each field had, and the saved photos.
    private static final class ProfileHistory {
        final ArrayList<Field> fields = new ArrayList<>();
        final ArrayList<Photo> photos = new ArrayList<>();
    }

    private static final class Field {
        String title;
        int type;
        final ArrayList<Value> values = new ArrayList<>(); // newest first
    }

    private static final class Value {
        String value;
        int since; // 0 = before the log started
        int until; // 0 = current
    }

    private static final class Photo {
        File file;
        boolean current;
    }

    private interface PhotoClickListener {
        void onPhotoClick(List<File> files, List<BackupImageView> views, int index);
    }

    // Event count, first event and profile changes in the period (General's grid).
    private static final class Summary {
        int profile;
        int since;
        int total;
    }

    public VeyraActionLogActivity(long userId) {
        this(userId, userId, null);
    }

    // onChanged: runs after a per-chat switch changed (the chat updates its header icons).
    public VeyraActionLogActivity(long userId, long dialogId, Runnable onChanged) {
        this.userId = userId;
        this.dialogId = dialogId;
        this.onChanged = onChanged;
    }

    // Private chats with people only: not your own profile, bots or Telegram's service accounts.
    public static boolean isAvailable(int account, long userId, boolean myProfile) {
        if (myProfile || userId <= 0 || userId == 777000 || userId == 42777 || userId == UserConfig.getInstance(account).getClientUserId()
                || org.veyra.client.VeyraProtection.isProtectedUser(account, userId)) {
            return false;
        }
        TLGen_User user = org.telegram.messenger.MessagesController.getInstance(account).getUser(userId);
        return user == null || !user.bot;
    }

    @Override
    public boolean onFragmentCreate() {
        if (org.veyra.client.VeyraProtection.isProtectedUser(currentAccount, userId)) {
            return false;
        }
        VeyraActionLog.addListener(this);
        VeyraActionWatch.addListener(this);
        reload();
        return super.onFragmentCreate();
    }

    // Chat-style Messages tab state (loaded off UI thread)
    private HashMap<Integer, byte[]> msgDeletedBlobs = new HashMap<>();
    private HashMap<Integer, ArrayList<VeyraEditHistoryManager.EditEntry>> msgEditHistories = new HashMap<>();
    private HashMap<Integer, byte[]> msgStorageBlobs = new HashMap<>();
    private final HashMap<String, MessageObject> chatBubbleCache = new HashMap<>();
    private final HashSet<String> expandedEdits = new HashSet<>();
    private int nextChatDisplayId = Integer.MAX_VALUE - 20;
    private TextSelectionHelper.ChatListTextSelectionHelper textSelectionHelper;
    private ChatMessageCell.ChatMessageCellDelegate messageDelegate;
    private ChatMessageCell menuCell;
    private ItemOptions menuOptions;

    private boolean isChatMessagesMode() {
        return currentTab == VeyraActionLog.GROUP_MESSAGES;
    }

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
        VeyraActionLog.removeListener(this);
        VeyraActionWatch.removeListener(this);
        if (textSelectionHelper != null) {
            textSelectionHelper.clear(true);
        }
        super.onFragmentDestroy();
    }

    @Override
    public void onResume() {
        super.onResume();
        VeyraActionWatch.clearAlertStack(currentAccount, userId);
        updateWatchItems();
    }

    @Override
    public void onWatchChanged(int account, long uid) {
        if (account == -1 || (account == currentAccount && (uid == 0 || uid == userId))) {
            updateWatchItems();
        }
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
            chatBubbleCache.clear();
            rebuild();
            checkInChat(list);
            loadMessageBlobs(list);
        });
    }

    private void loadMessageBlobs(ArrayList<VeyraActionLog.Entry> list) {
        final int account = currentAccount;
        final long did = dialogId;
        ArrayList<Integer> mids = new ArrayList<>();
        HashSet<Integer> seen = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            VeyraActionLog.Entry e = list.get(i);
            if (e.mid > 0 && (e.type == VeyraActionLog.TYPE_MESSAGE_DELETED || e.type == VeyraActionLog.TYPE_MESSAGE_EDITED) && seen.add(e.mid)) {
                mids.add(e.mid);
            }
        }
        if (mids.isEmpty()) {
            return;
        }
        MessagesStorage storage = getMessagesStorage();
        storage.getStorageQueue().postRunnable(() -> {
            HashMap<Integer, byte[]> delBlobs = VeyraDatabase.getInstance(account).loadDeletedMessageBlobs(did);
            HashMap<Integer, ArrayList<VeyraEditHistoryManager.EditEntry>> edits = VeyraEditHistoryManager.loadDialogEditHistories(account, did);
            HashMap<Integer, byte[]> curBlobs = VeyraChatHistoryHelper.loadStorageBlobsForDialog(storage.getDatabase(), did, mids);
            AndroidUtilities.runOnUIThread(() -> {
                msgDeletedBlobs = delBlobs;
                msgEditHistories = edits;
                msgStorageBlobs = curBlobs;
                chatBubbleCache.clear();
                if (isChatMessagesMode() && fragmentView != null) {
                    rebuild();
                }
            });
        });
    }

    // ---- opening logged messages in the chat ----

    // Logged messages Telegram's storage still has ("<dialogId>_<mid>"); null until checked.
    private HashSet<String> inChat;
    private int earliestMessageDate;

    private static boolean isMessageEntry(VeyraActionLog.Entry e) {
        return e.mid > 0 && (e.type == VeyraActionLog.TYPE_MESSAGE_DELETED || e.type == VeyraActionLog.TYPE_MESSAGE_EDITED
                || e.type == VeyraActionLog.TYPE_REACTION_ADDED || e.type == VeyraActionLog.TYPE_REACTION_REMOVED);
    }

    private void checkInChat(ArrayList<VeyraActionLog.Entry> list) {
        HashSet<Integer> mids = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            VeyraActionLog.Entry e = list.get(i);
            if (isMessageEntry(e)) {
                mids.add(e.mid);
            }
        }
        if (mids.isEmpty()) {
            return;
        }
        HashMap<Long, HashSet<Integer>> wanted = new HashMap<>();
        wanted.put(dialogId, mids);
        VeyraActionLog.findInChat(currentAccount, wanted, found -> {
            inChat = found;
            if (adapter != null) {
                adapter.notifyDataSetChanged();
            }
        });
    }

    // A deleted message the chat no longer has (Veyra didn't keep it, or Telegram reloaded the history) is
    // "gone"; edited and reacted messages can always be opened, the chat loads them from Telegram if needed.
    private int inChatState(Item item) {
        VeyraActionLog.Entry e = item.entry;
        if (item.sessionStart > 0 || !isMessageEntry(e)) {
            return IN_CHAT_UNKNOWN;
        }
        if (e.type != VeyraActionLog.TYPE_MESSAGE_DELETED) {
            return IN_CHAT_YES;
        }
        if (msgDeletedBlobs.containsKey(e.mid)) {
            return IN_CHAT_YES;
        }
        if (inChat == null) {
            return IN_CHAT_UNKNOWN;
        }
        return inChat.contains(dialogId + "_" + e.mid) ? IN_CHAT_YES : IN_CHAT_GONE;
    }

    private void openInChat(Item item) {
        VeyraChatHistoryHelper.openMessageInChat(this, currentAccount, dialogId, item.entry.mid,
                item.entry.type == VeyraActionLog.TYPE_MESSAGE_DELETED);
    }

    private void openLoggedPhotos(List<File> files, List<BackupImageView> views, int index) {
        if (getParentActivity() == null || files == null || files.isEmpty() || index < 0 || index >= files.size()) {
            return;
        }
        ArrayList<Object> entries = new ArrayList<>(files.size());
        ArrayList<BackupImageView> activeViews = new ArrayList<>(files.size());
        int startIndex = 0;
        for (int i = 0; i < files.size(); i++) {
            File file = files.get(i);
            if (file == null || !file.exists()) {
                continue;
            }
            if (i == index) {
                startIndex = entries.size();
            }
            entries.add(new MediaController.PhotoEntry(0, entries.size(), 0, file.getAbsolutePath(), 0, false, 0, 0, 0));
            activeViews.add(views != null && i < views.size() ? views.get(i) : null);
        }
        if (entries.isEmpty()) {
            return;
        }
        PhotoViewer.getInstance().setParentActivity(this);
        PhotoViewer.getInstance().openPhotoForSelect(entries, startIndex, PhotoViewer.SELECT_TYPE_NO_SELECT, false, new PhotoViewer.EmptyPhotoViewerProvider() {
            @Override
            public PhotoViewer.PlaceProviderObject getPlaceForPhoto(MessageObject messageObject, TLRPC.FileLocation fileLocation, int idx, boolean needPreview, boolean closing) {
                if (idx < 0 || idx >= activeViews.size()) {
                    return null;
                }
                BackupImageView view = activeViews.get(idx);
                if (view == null || !view.isAttachedToWindow()) {
                    return null;
                }
                int[] coords = new int[2];
                view.getLocationInWindow(coords);
                if (coords[0] + view.getWidth() <= 0 || coords[0] >= AndroidUtilities.displaySize.x
                        || coords[1] + view.getHeight() <= 0 || coords[1] >= AndroidUtilities.displaySize.y) {
                    return null;
                }
                PhotoViewer.PlaceProviderObject object = new PhotoViewer.PlaceProviderObject();
                object.viewX = coords[0];
                object.viewY = coords[1];
                object.parentView = view;
                object.imageReceiver = view.getImageReceiver();
                object.thumb = object.imageReceiver.getBitmapSafe();
                object.radius = object.imageReceiver.getRoundRadius(true);
                object.scale = view.getScaleX();
                return object;
            }

            @Override
            public boolean allowCaption() {
                return false;
            }
        }, null);
    }

    private TLGen_User user() {
        TLGen_User u = getMessagesController().getUser(userId);
        if (u == null) {
            u = org.veyra.client.VeyraScope.findUser(currentAccount, userId);
        }
        return u;
    }

    private String userName() {
        TLGen_User user = user();
        return user != null ? UserObject.getUserName(user) : "";
    }

    // ---- period ----

    private boolean inRange(int date) {
        return (rangeFrom <= 0 || date >= rangeFrom) && (rangeTo <= 0 || date <= rangeTo);
    }

    // The log within the period, newest first.
    private ArrayList<VeyraActionLog.Entry> visible() {
        if (rangeFrom <= 0 && rangeTo <= 0) {
            return all;
        }
        ArrayList<VeyraActionLog.Entry> list = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            if (inRange(all.get(i).date)) {
                list.add(all.get(i));
            }
        }
        return list;
    }

    private void setPreset(int preset) {
        rangePreset = preset;
        int now = (int) (System.currentTimeMillis() / 1000);
        rangeTo = 0;
        if (preset == RANGE_ALL) {
            rangeFrom = 0;
        } else {
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(VeyraActionStats.dayStart(now) * 1000L);
            if (preset > RANGE_TODAY) {
                c.add(Calendar.DAY_OF_YEAR, -(preset - 1));
            }
            rangeFrom = (int) (c.getTimeInMillis() / 1000);
        }
        rebuild();
    }

    private void setCustomRange(int fromDay, int toDay) {
        if (toDay < fromDay) {
            int t = toDay;
            toDay = fromDay;
            fromDay = t;
        }
        rangePreset = RANGE_CUSTOM;
        rangeFrom = fromDay;
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(toDay * 1000L);
        c.add(Calendar.DAY_OF_YEAR, 1);
        rangeTo = (int) (c.getTimeInMillis() / 1000) - 1;
        rebuild();
    }

    private String rangeLabel() {
        if (rangePreset == RANGE_CUSTOM) {
            return fullDate(rangeFrom) + " – " + fullDate(rangeTo);
        }
        for (int i = 0; i < RANGE_IDS.length; i++) {
            if (RANGE_IDS[i] == rangePreset) {
                return RANGE_TITLES[i];
            }
        }
        return RANGE_TITLES[0];
    }

    private void showRangePicker() {
        long minLog = all.isEmpty() ? 0 : all.get(all.size() - 1).date * 1000L;
        long minMsg = earliestMessageDate > 0 ? earliestMessageDate * 1000L : 0;
        long min = (minLog > 0 && minMsg > 0) ? Math.min(minLog, minMsg) : (minLog > 0 ? minLog : minMsg);
        VeyraPeriodSheet.show(this, rangePreset, rangeFrom, rangeTo, min, (preset, from, to) -> {
            if (preset == RANGE_CUSTOM) {
                rangePreset = RANGE_CUSTOM;
                rangeFrom = from;
                rangeTo = to;
                rebuild();
            } else {
                setPreset(preset);
            }
        });
    }

    private void pickCustomRange() {
        showRangePicker();
    }

    // Scrolls the timeline to a day (or the nearest older one).
    private void pickJumpDate() {
        if (getParentActivity() == null || all.isEmpty()) {
            return;
        }
        long min = all.get(all.size() - 1).date * 1000L;
        org.telegram.ui.ActionBar.BottomSheet.Builder builder = AlertsCreator.createCalendarPickerDialog(getParentActivity(), min, this::jumpTo, getResourceProvider());
        if (builder != null) {
            showDialog(builder.create());
        }
    }

    private void jumpTo(int dayStart) {
        int dayEnd = dayStart + 86400;
        if (!inRange(dayStart) && !inRange(dayEnd - 1)) {
            rangePreset = RANGE_ALL;
            rangeFrom = rangeTo = 0;
        }
        rebuild();
        int target = -1;
        for (int i = 0; i < rows.size(); i++) {
            Object o = rows.get(i);
            int rowDate = 0;
            if (o instanceof Item) {
                rowDate = ((Item) o).date();
            } else if (o instanceof ChatBubbleRow) {
                rowDate = ((ChatBubbleRow) o).date;
            } else if (o instanceof ChatHeaderRow) {
                rowDate = ((ChatHeaderRow) o).date;
            } else if (o instanceof ChatEditPreviewRow) {
                rowDate = ((ChatEditPreviewRow) o).date;
            } else if (o instanceof ChatLabelRow) {
                rowDate = ((ChatLabelRow) o).date;
            }
            if (rowDate > 0 && rowDate < dayEnd) {
                target = i > 0 && (rows.get(i - 1) instanceof String || rows.get(i - 1) instanceof ChatDayRow) ? i - 1 : i;
                break;
            }
        }
        if (target < 0) {
            target = rows.size() - 1;
        }
        if (target >= 0 && layoutManager != null) {
            layoutManager.scrollToPositionWithOffset(target, 0);
        }
    }

    // ---- building the list ----

    // Newest first; an "offline" right after an "online" (in time) becomes one session row.
    private ArrayList<Item> buildItems() {
        ArrayList<VeyraActionLog.Entry> all = visible();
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
        ArrayList<VeyraActionLog.Entry> all = visible();
        Summary s = new Summary();
        for (int i = 0; i < all.size(); i++) {
            VeyraActionLog.Entry e = all.get(i);
            if (VeyraActionLog.groupOf(e.type) == VeyraActionLog.GROUP_PROFILE) {
                s.profile++;
            }
            if (s.since == 0 || e.date < s.since) {
                s.since = e.date;
            }
        }
        s.total = all.size();
        return s;
    }

    private static final int[] HISTORY_TYPES = {VeyraActionLog.TYPE_NAME, VeyraActionLog.TYPE_USERNAME, VeyraActionLog.TYPE_BIO, VeyraActionLog.TYPE_PHONE, VeyraActionLog.TYPE_BIRTHDAY};
    private static final String[] HISTORY_TITLES = {"Names", "Usernames", "Bios", "Phone Numbers", "Birthdays"};

    // From the whole log (not only the period): each change ends one value and starts the next.
    private ProfileHistory buildHistory() {
        ProfileHistory h = new ProfileHistory();
        for (int t = 0; t < HISTORY_TYPES.length; t++) {
            ArrayList<Value> chain = chain(HISTORY_TYPES[t]);
            if (chain.size() < 2) {
                continue;
            }
            Field f = new Field();
            f.title = HISTORY_TITLES[t];
            f.type = HISTORY_TYPES[t];
            for (int i = chain.size() - 1; i >= 0; i--) {
                f.values.add(chain.get(i));
            }
            h.fields.add(f);
        }
        ArrayList<Value> photos = chain(VeyraActionLog.TYPE_PHOTO);
        for (int i = photos.size() - 1; i >= 0; i--) {
            Value v = photos.get(i);
            long id;
            try {
                id = Long.parseLong(v.value);
            } catch (Exception e) {
                continue;
            }
            if (id == 0) {
                continue;
            }
            File file = VeyraActionLog.photoFile(currentAccount, userId, id);
            if (!file.exists()) {
                continue;
            }
            Photo p = new Photo();
            p.file = file;
            p.current = v.until == 0;
            h.photos.add(p);
        }
        return h.fields.isEmpty() && h.photos.isEmpty() ? null : h;
    }

    // Values of one field, oldest first.
    private ArrayList<Value> chain(int type) {
        ArrayList<Value> chain = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0; i--) {
            VeyraActionLog.Entry e = all.get(i);
            if (e.type != type) {
                continue;
            }
            if (chain.isEmpty()) {
                Value first = new Value();
                first.value = e.oldValue;
                chain.add(first);
            }
            chain.get(chain.size() - 1).until = e.date;
            Value next = new Value();
            next.value = e.newValue;
            next.since = e.date;
            chain.add(next);
        }
        return chain;
    }

    private boolean has(int group) {
        for (int i = 0; i < all.size(); i++) {
            if (VeyraActionLog.groupOf(all.get(i).type) == group) {
                return true;
            }
        }
        return false;
    }

    private void setupTabs() {
        if (tabsCell == null) {
            return;
        }
        // A timeline tab only once it has entries; General and Settings always.
        boolean messages = has(VeyraActionLog.GROUP_MESSAGES);
        boolean reactions = has(VeyraActionLog.GROUP_REACTIONS);
        boolean profile = has(VeyraActionLog.GROUP_PROFILE);
        boolean activity = has(VeyraActionLog.GROUP_ACTIVITY);
        if (!messages && currentTab == VeyraActionLog.GROUP_MESSAGES || !reactions && currentTab == VeyraActionLog.GROUP_REACTIONS
                || !profile && currentTab == VeyraActionLog.GROUP_PROFILE || !activity && currentTab == VeyraActionLog.GROUP_ACTIVITY) {
            currentTab = VeyraActionLog.GROUP_ALL;
        }
        ArrayList<Integer> idList = new ArrayList<>();
        ArrayList<String> titleList = new ArrayList<>();
        idList.add(VeyraActionLog.GROUP_ALL);
        titleList.add("General");
        if (messages) {
            idList.add(VeyraActionLog.GROUP_MESSAGES);
            titleList.add("Messages");
        }
        if (reactions) {
            idList.add(VeyraActionLog.GROUP_REACTIONS);
            titleList.add("Reactions");
        }
        if (profile) {
            idList.add(VeyraActionLog.GROUP_PROFILE);
            titleList.add("Profile");
        }
        if (activity) {
            idList.add(VeyraActionLog.GROUP_ACTIVITY);
            titleList.add("Activity");
        }
        idList.add(TAB_SETTINGS);
        titleList.add("Settings");
        int[] ids = new int[idList.size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = idList.get(i);
        }
        String[] titles = titleList.toArray(new String[0]);
        tabsCell.set(VeyraSettingsRow.tabs(ids, titles, currentTab, id -> {
            if (listView != null) {
                listView.stopScroll();
            }
            currentTab = id;
            rebuild();
            if (header != null) {
                header.resetScroll(activePage());
            }
        }));
    }

    private View activePage() {
        return currentTab == TAB_SETTINGS && settingsPage != null ? settingsPage.view : isGeneralPage() ? statsScroll : listView;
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
            VeyraLogHeader.showWhileNotSearching(rangeItem, true);
        } else {
            VeyraLogHeader.showMenuItem(rangeItem, stuck && !settings, animated);
        }
        VeyraLogHeader.showWhileNotSearching(otherItem, searching);
        if (otherItem != null) {
            otherItem.setSubItemShown(MENU_JUMP, !isGeneralPage() && !settings);
        }
    }

    private void rebuild() {
        rows.clear();
        setupTabs();
        // General shows the overview and the stats; while searching it lists matches of every category.
        boolean settings = currentTab == TAB_SETTINGS;
        if (settings && searchItem != null && searchItem.isSearchFieldVisible() && actionBar != null) {
            actionBar.closeSearchField();
            return;
        }
        boolean stats = isGeneralPage();
        if (statsScroll != null) {
            statsScroll.setVisibility(stats ? View.VISIBLE : View.GONE);
        }
        if (settingsPage != null) {
            settingsPage.view.setVisibility(settings ? View.VISIBLE : View.GONE);
            if (settings) {
                settingsPage.refresh();
            }
        }
        boolean chatMessages = isChatMessagesMode();
        if (listView != null) {
            listView.setVisibility(stats || settings ? View.GONE : View.VISIBLE);
            listView.setEmptyView(stats || settings ? null : emptyView);
            if (!stats && !settings) {
                listView.setBackgroundColor(chatMessages ? 0 : Theme.getColor(Theme.key_windowBackgroundWhite));
                listView.setSelectorDrawableColor(chatMessages ? 0 : Theme.getColor(Theme.key_listSelector));
                listView.invalidate();
            }
        }
        if (emptyView != null && (stats || settings)) {
            emptyView.setVisibility(View.GONE);
        }
        if (header != null) {
            header.setActivePage(activePage());
        }
        updateMenuItems(true);
        updateCard();
        if (settings) {
            if (adapter != null) {
                adapter.notifyDataSetChanged();
            }
            updateSubtitle();
            return;
        }
        if (stats) {
            if (adapter != null) {
                adapter.notifyDataSetChanged(); // keep the (covered) list consistent with the cleared rows
            }
            updateSubtitle();
            computeStats();
            return;
        }
        ArrayList<Item> items = buildItems();
        FilterChips chips = (!chatMessages && query == null) ? buildSubFilters(items) : null;

        // Deduplicate repeated edits of the same message in the Messages tab so one heavily-edited
        // message renders once (original -> latest) instead of exploding into dozens of duplicate bubbles.
        HashMap<Integer, Integer> editCountsByMid = null;
        HashMap<Integer, String> earliestOldByMid = null;
        HashSet<Integer> seenEditMids = null;
        int msgDelCount = 0;
        int msgEdCount = 0;
        int msgWipedCount = 0;
        if (chatMessages) {
            editCountsByMid = new HashMap<>();
            earliestOldByMid = new HashMap<>();
            seenEditMids = new HashSet<>();
            for (int i = 0; i < items.size(); i++) {
                Item it = items.get(i);
                int t = it.entry.type;
                if (VeyraActionLog.groupOf(t) != VeyraActionLog.GROUP_MESSAGES) continue;
                if (query != null && !itemText(it).toLowerCase().contains(query)) continue;
                if (t == VeyraActionLog.TYPE_MESSAGE_EDITED) {
                    int mid = it.entry.mid;
                    if (mid > 0) {
                        int prev = editCountsByMid.containsKey(mid) ? editCountsByMid.get(mid) : 0;
                        editCountsByMid.put(mid, prev + 1);
                        if (!isEmpty(it.entry.oldValue)) {
                            earliestOldByMid.put(mid, it.entry.oldValue);
                        }
                        if (prev == 0) msgEdCount++;
                    } else {
                        msgEdCount++;
                    }
                } else if (t == VeyraActionLog.TYPE_MESSAGE_DELETED || t == VeyraActionLog.TYPE_MESSAGES_DELETED) {
                    msgDelCount++;
                } else if (t == VeyraActionLog.TYPE_CHAT_WIPED) {
                    msgWipedCount++;
                }
            }
        }

        int shown = 0;
        long lastDay = -1;
        Item previous = null;
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            if (currentTab != VeyraActionLog.GROUP_ALL && VeyraActionLog.groupOf(item.entry.type) != currentTab) {
                continue;
            }
            if (query != null && !itemText(item).toLowerCase().contains(query)) {
                continue;
            }
            if (query == null && !matchesSubFilter(item.entry.type)) {
                continue;
            }
            long day = dayKey(item.date());
            if (chatMessages) {
                if (item.entry.type == VeyraActionLog.TYPE_MESSAGE_EDITED && item.entry.mid > 0) {
                    if (!seenEditMids.add(item.entry.mid)) {
                        continue;
                    }
                }
                boolean firstAfterDay = day != lastDay;
                if (firstAfterDay) {
                    rows.add(new ChatDayRow(dayTitle(item.date())));
                    lastDay = day;
                }
                int mergedEdits = (item.entry.type == VeyraActionLog.TYPE_MESSAGE_EDITED && item.entry.mid > 0
                        && editCountsByMid.containsKey(item.entry.mid))
                        ? editCountsByMid.get(item.entry.mid) : 1;
                String earliestOld = (item.entry.type == VeyraActionLog.TYPE_MESSAGE_EDITED && item.entry.mid > 0
                        && earliestOldByMid.containsKey(item.entry.mid))
                        ? earliestOldByMid.get(item.entry.mid) : item.entry.oldValue;
                appendChatMessageRows(item, firstAfterDay, mergedEdits, earliestOld);
                shown++;
                continue;
            }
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
        int insertAt = 0;
        if (chatMessages && query == null && (shown > 0 || messagesSubFilter != MSG_FILTER_ALL)) {
            int msgTotal = msgDelCount + msgEdCount + msgWipedCount;
            ArrayList<Integer> ids = new ArrayList<>();
            ArrayList<String> titles = new ArrayList<>();
            ids.add(MSG_FILTER_ALL);
            titles.add("All \u00B7 " + msgTotal);
            if (msgDelCount > 0 || messagesSubFilter == MSG_FILTER_DELETED) {
                ids.add(MSG_FILTER_DELETED);
                titles.add("Deleted \u00B7 " + msgDelCount);
            }
            if (msgEdCount > 0 || messagesSubFilter == MSG_FILTER_EDITED) {
                ids.add(MSG_FILTER_EDITED);
                titles.add("Edited \u00B7 " + msgEdCount);
            }
            if (msgWipedCount > 0 || messagesSubFilter == MSG_FILTER_WIPED) {
                ids.add(MSG_FILTER_WIPED);
                titles.add("Cleared \u00B7 " + msgWipedCount);
            }
            rows.add(insertAt++, new ChatTopBarRow(
                    toIntArray(ids),
                    titles.toArray(new String[0]),
                    messagesSubFilter,
                    "Archive \u203A",
                    this::openDeletedMessages));
        } else if (chips != null) {
            rows.add(insertAt++, chips);
        }
        if (currentTab == VeyraActionLog.GROUP_PROFILE && query == null) {
            ProfileHistory history = buildHistory();
            if (history != null) {
                rows.add(0, history);
            }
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
                } else if (query != null) {
                    emptyView.setText("Nothing found.");
                } else if (currentTab == VeyraActionLog.GROUP_REACTIONS && !VeyraUIConfig.actionLogReactions) {
                    emptyView.setText("Reaction logging is off.\nTurn it on in Action Log Settings.");
                } else if (currentTab == VeyraActionLog.GROUP_REACTIONS) {
                    emptyView.setText("No reactions yet.\nReactions they add to messages, and take back, show up here.");
                } else if (rangeFrom > 0 || rangeTo > 0) {
                    emptyView.setText("Nothing in this period.\nTap the calendar to choose another one.");
                } else {
                    emptyView.setText("Nothing in this category yet.");
                }
            }
        }
        updateSubtitle();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void switchToTab(int tab, int subFilter) {
        if (tab != VeyraActionLog.GROUP_ALL && tab != TAB_SETTINGS && !has(tab)) {
            return;
        }
        if (listView != null) {
            listView.stopScroll();
        }
        currentTab = tab;
        if (tab == VeyraActionLog.GROUP_MESSAGES) {
            messagesSubFilter = subFilter;
        } else if (tab == VeyraActionLog.GROUP_ACTIVITY) {
            activitySubFilter = subFilter;
        }
        rebuild();
        if (header != null) {
            header.resetScroll(activePage());
        }
    }

    private boolean matchesSubFilter(int type) {
        if (currentTab == VeyraActionLog.GROUP_MESSAGES) {
            switch (messagesSubFilter) {
                case MSG_FILTER_DELETED:
                    return type == VeyraActionLog.TYPE_MESSAGE_DELETED || type == VeyraActionLog.TYPE_MESSAGES_DELETED;
                case MSG_FILTER_EDITED:
                    return type == VeyraActionLog.TYPE_MESSAGE_EDITED;
                case MSG_FILTER_WIPED:
                    return type == VeyraActionLog.TYPE_CHAT_WIPED;
                default:
                    return true;
            }
        }
        if (currentTab == VeyraActionLog.GROUP_ACTIVITY) {
            switch (activitySubFilter) {
                case ACT_FILTER_ONLINE:
                    return type == VeyraActionLog.TYPE_ONLINE;
                case ACT_FILTER_TYPING:
                    return type == VeyraActionLog.TYPE_TYPED_NOT_SENT;
                case ACT_FILTER_STORIES:
                    return type == VeyraActionLog.TYPE_STORY;
                case ACT_FILTER_LAST_SEEN:
                    return type == VeyraActionLog.TYPE_LAST_SEEN;
                default:
                    return true;
            }
        }
        return true;
    }

    private FilterChips buildSubFilters(ArrayList<Item> items) {
        if (currentTab == VeyraActionLog.GROUP_MESSAGES) {
            int total = 0, del = 0, ed = 0, wiped = 0;
            for (int i = 0; i < items.size(); i++) {
                int t = items.get(i).entry.type;
                if (VeyraActionLog.groupOf(t) != VeyraActionLog.GROUP_MESSAGES) continue;
                total++;
                if (t == VeyraActionLog.TYPE_MESSAGE_DELETED || t == VeyraActionLog.TYPE_MESSAGES_DELETED) del++;
                else if (t == VeyraActionLog.TYPE_MESSAGE_EDITED) ed++;
                else if (t == VeyraActionLog.TYPE_CHAT_WIPED) wiped++;
            }
            int nonZero = (del > 0 ? 1 : 0) + (ed > 0 ? 1 : 0) + (wiped > 0 ? 1 : 0);
            if (nonZero < 2 && messagesSubFilter == MSG_FILTER_ALL) {
                return null;
            }
            ArrayList<Integer> ids = new ArrayList<>();
            ArrayList<String> titles = new ArrayList<>();
            ids.add(MSG_FILTER_ALL);
            titles.add("All · " + total);
            if (del > 0 || messagesSubFilter == MSG_FILTER_DELETED) {
                ids.add(MSG_FILTER_DELETED);
                titles.add("Deleted · " + del);
            }
            if (ed > 0 || messagesSubFilter == MSG_FILTER_EDITED) {
                ids.add(MSG_FILTER_EDITED);
                titles.add("Edited · " + ed);
            }
            if (wiped > 0 || messagesSubFilter == MSG_FILTER_WIPED) {
                ids.add(MSG_FILTER_WIPED);
                titles.add("Chat cleared · " + wiped);
            }
            return new FilterChips(toIntArray(ids), titles.toArray(new String[0]), messagesSubFilter, true);
        }
        if (currentTab == VeyraActionLog.GROUP_ACTIVITY) {
            int total = 0, online = 0, typing = 0, stories = 0, lastSeen = 0;
            for (int i = 0; i < items.size(); i++) {
                int t = items.get(i).entry.type;
                if (VeyraActionLog.groupOf(t) != VeyraActionLog.GROUP_ACTIVITY) continue;
                total++;
                if (t == VeyraActionLog.TYPE_ONLINE) online++;
                else if (t == VeyraActionLog.TYPE_TYPED_NOT_SENT) typing++;
                else if (t == VeyraActionLog.TYPE_STORY) stories++;
                else if (t == VeyraActionLog.TYPE_LAST_SEEN) lastSeen++;
            }
            int nonZero = (online > 0 ? 1 : 0) + (typing > 0 ? 1 : 0) + (stories > 0 ? 1 : 0) + (lastSeen > 0 ? 1 : 0);
            if (nonZero < 2 && activitySubFilter == ACT_FILTER_ALL) {
                return null;
            }
            ArrayList<Integer> ids = new ArrayList<>();
            ArrayList<String> titles = new ArrayList<>();
            ids.add(ACT_FILTER_ALL);
            titles.add("All · " + total);
            if (online > 0 || activitySubFilter == ACT_FILTER_ONLINE) {
                ids.add(ACT_FILTER_ONLINE);
                titles.add("Online · " + online);
            }
            if (typing > 0 || activitySubFilter == ACT_FILTER_TYPING) {
                ids.add(ACT_FILTER_TYPING);
                titles.add("Typing · " + typing);
            }
            if (stories > 0 || activitySubFilter == ACT_FILTER_STORIES) {
                ids.add(ACT_FILTER_STORIES);
                titles.add("Stories · " + stories);
            }
            if (lastSeen > 0 || activitySubFilter == ACT_FILTER_LAST_SEEN) {
                ids.add(ACT_FILTER_LAST_SEEN);
                titles.add("Last seen · " + lastSeen);
            }
            return new FilterChips(toIntArray(ids), titles.toArray(new String[0]), activitySubFilter, false);
        }
        return null;
    }

    private static int[] toIntArray(ArrayList<Integer> list) {
        int[] a = new int[list.size()];
        for (int i = 0; i < list.size(); i++) a[i] = list.get(i);
        return a;
    }

    private boolean isGeneralPage() {
        return currentTab == VeyraActionLog.GROUP_ALL && query == null;
    }

    private void openDeletedMessages() {
        presentFragment(new VeyraDeletedMessagesActivity(dialogId, userName()));
    }

    private void updateSubtitle() {
        if (actionBar == null) {
            return;
        }
        String info;
        if (!loaded) {
            info = "";
        } else if (rangeFrom > 0 || rangeTo > 0) {
            info = " • " + rangeLabel();
        } else {
            info = " • " + (all.size() == 1 ? "1 event" : all.size() + " events");
        }
        actionBar.setSubtitle(userName() + info);
    }

    static long dayKey(int date) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(date * 1000L);
        return c.get(Calendar.YEAR) * 1000L + c.get(Calendar.DAY_OF_YEAR);
    }

    // "Today, 4 December 2026", "Yesterday, …", "Monday, 1 December 2026".
    static String dayTitle(int date) {
        Calendar cal = Calendar.getInstance();
        long today = cal.get(Calendar.YEAR) * 1000L + cal.get(Calendar.DAY_OF_YEAR);
        cal.add(Calendar.DAY_OF_YEAR, -1);
        long yesterday = cal.get(Calendar.YEAR) * 1000L + cal.get(Calendar.DAY_OF_YEAR);
        long day = dayKey(date);
        String prefix;
        if (day == today) {
            prefix = "Today";
        } else if (day == yesterday) {
            prefix = "Yesterday";
        } else {
            prefix = LocaleController.getInstance().getFormatterWeekLong().format(date * 1000L);
        }
        return prefix + ", " + fullDate(date);
    }

    // "4 December 2026"
    static String fullDate(int date) {
        return LocaleController.getInstance().getChatFullDate().format(date * 1000L);
    }

    // "4 December 2026, 14:05"
    static String dateTime(int date) {
        return fullDate(date) + ", " + time(date);
    }

    // ---- stats ----

    private static final int[] STATS_RANGES = {RANGE_TODAY, 7, 30, 90, 365, RANGE_ALL, RANGE_CUSTOM};
    private static final String[] STATS_RANGE_TITLES = {"Today", "7 days", "30 days", "90 days", "1 year", "All time", "Custom…"};
    private String lastCardSignature;

    private void computeStats() {
        if (statsLayout == null) {
            return;
        }
        final int generation = ++statsGeneration;
        if (statsLayout.getChildCount() == 0) {
            addPeriodChips();
        }
        if (!loaded) {
            return;
        }
        VeyraActionLog.readDelay(currentAccount, userId, read -> VeyraActionStats.compute(currentAccount, dialogId, rangeFrom, rangeTo, all, result -> {
            if (generation != statsGeneration || fragmentView == null || !isGeneralPage()) {
                return;
            }
            if (result.earliestMessageDate > 0) {
                earliestMessageDate = result.earliestMessageDate;
            }
            result.readCount = read[0];
            result.readAverage = read[1];
            renderStats(result);
        }));
    }

    // Top of General: the period chips (the numbers follow in the grid; the profile card is the screen's header).
    private void addPeriodChips() {
        statsLayout.addView(statsHeader(), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    // The screen's header, Telegram-style: photo, name, status, id / username / phone, and this period's numbers.
    private void updateCard() {
        VeyraProfileCard card = headerCard;
        if (card == null) {
            return;
        }
        TLGen_User u = user();
        String name = userName();
        ArrayList<VeyraActionLog.Entry> shown = visible();
        int deleted = 0, edited = 0, reactions = 0;
        for (int i = 0; i < shown.size(); i++) {
            VeyraActionLog.Entry e = shown.get(i);
            if (e.type == VeyraActionLog.TYPE_MESSAGE_DELETED) {
                deleted++;
            } else if (e.type == VeyraActionLog.TYPE_MESSAGES_DELETED) {
                deleted += Math.max(1, e.extra);
            } else if (e.type == VeyraActionLog.TYPE_MESSAGE_EDITED) {
                edited++;
            } else if (e.type == VeyraActionLog.TYPE_REACTION_ADDED || e.type == VeyraActionLog.TYPE_REACTION_REMOVED) {
                reactions++;
            }
        }
        int watchMask = VeyraUIConfig.actionLogEnabled ? VeyraActionWatch.getMask(currentAccount, userId) : 0;
        boolean watchActive = watchMask != 0;
        boolean watchPaused = watchActive && (VeyraActionWatch.isGloballyPaused() || VeyraActionWatch.isSnoozed(currentAccount, userId));
        String watchNote = watchActive ? VeyraActionWatch.getNote(currentAccount, userId) : "";
        String sig = name + "|" + (u != null ? u.hashCode() : 0) + "|" + shown.size() + "|" + deleted + "|" + edited + "|" + reactions
                + "|" + watchMask + "|" + watchPaused + "|" + watchNote;
        if (sig.equals(lastCardSignature)) {
            return;
        }
        lastCardSignature = sig;
        card.setUser(currentAccount, userId, u, name);
        if (VeyraUIConfig.actionLogEnabled) {
            String watchLabel;
            int dotColor;
            if (!watchActive) {
                watchLabel = "Watch";
                dotColor = 0x99FFFFFF;
            } else if (watchPaused) {
                watchLabel = VeyraActionWatch.isGloballyPaused() ? "Watch · Paused" : "Watch · Snoozed";
                dotColor = COLOR_ORANGE;
            } else {
                int rulesCount = Integer.bitCount(watchMask & VeyraActionWatch.WATCH_ALL_EXTENDED);
                watchLabel = TextUtils.isEmpty(watchNote) ? ("Watching · " + rulesCount) : ("Watching · " + watchNote);
                dotColor = COLOR_GREEN;
            }
            card.setWatchAction(watchLabel, dotColor, watchActive && !watchPaused, this::showWatchRules);
        } else {
            card.setWatchAction(null, 0, false, null);
        }
        card.setStats(new String[]{String.valueOf(shown.size()), String.valueOf(deleted), String.valueOf(edited), String.valueOf(reactions)},
                new String[]{"Events", "Deleted", "Edited", "Reactions"});
        if (header != null) {
            header.onCardChanged();
        }
    }

    private View statsHeader() {
        Context context = getParentActivity() != null ? getParentActivity() : fragmentView.getContext();
        VeyraStatsViews.ChipsRow chips = new VeyraStatsViews.ChipsRow(context);
        chips.set(STATS_RANGES, STATS_RANGE_TITLES, rangePreset, id -> {
            if (id == RANGE_CUSTOM) {
                pickCustomRange();
            } else {
                setPreset(id);
            }
        });
        return chips;
    }

    private static String count(int n, String one, String many) {
        return n == 1 ? "1 " + one : n + " " + many;
    }

    private static String duration(int seconds) {
        return seconds < 0 ? "—" : VeyraActionStats.formatDuration(seconds);
    }

    private static String percent(int part, int total) {
        return total <= 0 ? "—" : Math.round(part * 100f / total) + "%";
    }

    private static String hour(int h) {
        return String.format(java.util.Locale.US, "%02d:00", h);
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

    private void renderStats(VeyraActionStats.Result r) {
        Context context = statsLayout.getContext();
        statsLayout.removeAllViews();
        addPeriodChips();

        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
        TextView period = new TextView(context);
        period.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        period.setTextColor(gray);
        period.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        period.setText(fullDate(r.from) + " – " + fullDate(r.to) + "  ·  " + count(r.totalDays, "day", "days"));
        statsLayout.addView(period, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 10, 20, 4));

        // Contextual status banners (peer-deleted chat / deleted account), visible even if the active period is empty.
        addStatusBanners(context, r);

        if (!r.hasData()) {
            TextView empty = new TextView(context);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            empty.setTextColor(gray);
            empty.setGravity(Gravity.CENTER);
            empty.setText("No messages or events in this period.");
            statsLayout.addView(empty, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 48, 24, 48));
            addStatsFootnote(context);
            return;
        }

        int messages = r.myMessages + r.theirMessages;
        int deleted = r.deletedTheirs + r.deletedMine;
        int started = r.startedByMe + r.startedByThem;

        Summary s = buildSummary();
        String them = shortName();
        int replies = r.theirReplies + r.myReplies;

        // Highlights: the period in a few sentences.
        ArrayList<CharSequence> lines = new ArrayList<>();
        ArrayList<Integer> lineColors = new ArrayList<>();
        ArrayList<Integer> lineIcons = new ArrayList<>();
        if (messages > 0) {
            lines.add(VeyraStatsViews.bold("", count(messages, "message", "messages"), " in " + count(r.activeDays, "active day", "active days")
                    + (r.conversations > 0 ? ", " + count(r.conversations, "conversation", "conversations") : "") + "."));
            lineColors.add(COLOR_BLUE);
            lineIcons.add(R.drawable.msg_message);
            if (r.theirMessages > 0 && r.myMessages > 0) {
                float ratio = r.theirMessages / (float) r.myMessages;
                if (ratio >= 1.25f || ratio <= 0.8f) {
                    boolean theyMore = ratio > 1;
                    lines.add(VeyraStatsViews.bold(theyMore ? them + " writes " : "You write ",
                            String.format(java.util.Locale.US, "%.1f×", theyMore ? ratio : 1 / ratio), theyMore ? " as much as you." : " as much as " + them + "."));
                } else {
                    lines.add(VeyraStatsViews.bold("You both write about the same: ", percent(r.theirMessages, messages), " " + them + ", " + percent(r.myMessages, messages) + " you."));
                }
                lineColors.add(COLOR_TEAL);
                lineIcons.add(R.drawable.msg_stats);
            }
        }
        if (r.theirReplyMedian >= 0) {
            CharSequence line = VeyraStatsViews.bold(them + " usually replies in ", duration(r.theirReplyMedian), "");
            if (r.myReplyMedian > 0 && r.theirReplyMedian > 0) {
                float f = r.myReplyMedian / (float) r.theirReplyMedian;
                if (f >= 1.5f) {
                    line = new android.text.SpannableStringBuilder(line).append(String.format(java.util.Locale.US, ", %.1f× faster than you.", f));
                } else if (f <= 0.67f) {
                    line = new android.text.SpannableStringBuilder(line).append(String.format(java.util.Locale.US, ", you reply %.1f× faster.", 1 / f));
                } else {
                    line = new android.text.SpannableStringBuilder(line).append(", about as fast as you.");
                }
            } else {
                line = new android.text.SpannableStringBuilder(line).append(".");
            }
            lines.add(line);
            lineColors.add(COLOR_GREEN);
            lineIcons.add(R.drawable.menu_reply);
        }
        if (started >= 3) {
            int share = Math.round(r.startedByThem * 100f / started);
            lines.add(VeyraStatsViews.bold(share >= 50 ? them + " starts " : "You start ", (share >= 50 ? share : 100 - share) + "%", " of your conversations."));
            lineColors.add(COLOR_PURPLE);
            lineIcons.add(R.drawable.msg_discussion);
        }
        int peakHour = peak(r.theirByHour);
        int peakDow = peak(r.theirByDow);
        if (peakHour >= 0 && r.theirMessages >= 10) {
            lines.add(VeyraStatsViews.bold(them + " is most active " + (peakDow >= 0 ? "on " + dayNames(true)[peakDow] + ", " : ""), "around " + hour(peakHour), "."));
            lineColors.add(COLOR_ORANGE);
            lineIcons.add(R.drawable.msg_recent);
        }
        if (r.firstHalf + r.secondHalf >= 10 && r.totalDays >= 4) {
            int change = r.firstHalf == 0 ? 100 : Math.round((r.secondHalf - r.firstHalf) * 100f / r.firstHalf);
            if (Math.abs(change) >= 15) {
                lines.add(VeyraStatsViews.bold("Chatting is ", (change > 0 ? "up " : "down ") + Math.abs(change) + "%", " in the second half of the period."));
                lineColors.add(change > 0 ? COLOR_GREEN : COLOR_RED);
                lineIcons.add(R.drawable.msg2_trending);
            } else {
                lines.add(VeyraStatsViews.bold("Chatting is ", "steady", " over the period."));
                lineColors.add(COLOR_TEAL);
                lineIcons.add(R.drawable.msg_stats);
            }
        }
        if (r.longestStreak >= 3) {
            lines.add(VeyraStatsViews.bold("Longest run: ", count(r.longestStreak, "day", "days"), " in a row" + (r.currentStreak >= 2 ? ", " + r.currentStreak + " now." : ".")));
            lineColors.add(COLOR_BLUE);
            lineIcons.add(R.drawable.msg_calendar2);
        }
        if (deleted > 0) {
            int totalTheirsSent = r.theirMessages + Math.max(0, r.deletedTheirs - r.keptDeletedTheirs);
            lines.add(VeyraStatsViews.bold(them + " deleted ", count(deleted, "message", "messages"),
                    (r.deletedMine > 0 ? " (" + r.deletedMine + " of yours)" : "") + (totalTheirsSent > 0 ? ", " + percent(Math.min(r.deletedTheirs, totalTheirsSent), totalTheirsSent) + " of what they wrote." : ".")));
            lineColors.add(COLOR_RED);
            lineIcons.add(R.drawable.msg_delete);
        }
        if (r.theirNight + r.myNight >= 5 && messages > 0 && (r.theirNight + r.myNight) * 100 / messages >= 10) {
            lines.add(VeyraStatsViews.bold("Night owls: ", percent(r.theirNight + r.myNight, messages), " of messages are sent between 00:00 and 06:00."));
            lineColors.add(COLOR_PURPLE);
            lineIcons.add(R.drawable.menu_night_mode_24);
        }
        if (r.onlineSessions > 0) {
            lines.add(VeyraStatsViews.bold("Seen online for ", VeyraActionStats.formatDuration(r.onlineSeconds),
                    " in " + count(r.onlineSessions, "session", "sessions") + (r.longestSession >= 60 ? "; the longest lasted " + VeyraActionStats.formatDuration(r.longestSession) + "." : ".")));
            lineColors.add(COLOR_GREEN);
            lineIcons.add(R.drawable.msg_online);
        }
        if (!lines.isEmpty()) {
            statsLayout.addView(VeyraStatsViews.chartCard(context, "Highlights", null, VeyraStatsViews.insights(context, lines, lineColors, lineIcons)),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 8, 12, 0));
        }

        // 1. Overview
        VeyraStatsViews.KpiGrid overview = new VeyraStatsViews.KpiGrid(context);
        overview.add(String.valueOf(s.total), "Events", s.since > 0 ? "Since " + fullDate(s.since) : "Nothing logged in this period", COLOR_TEAL);
        overview.add(String.valueOf(messages), "Messages",
                "Them " + r.theirMessages + "  ·  You " + r.myMessages
                        + (r.activeDays > 0 ? "\n" + String.format(java.util.Locale.US, "%.1f", messages / (float) r.activeDays) + " per active day" : ""), COLOR_BLUE);
        overview.add(r.activeDays + " / " + r.totalDays, "Active days", percent(r.activeDays, r.totalDays) + " of the period"
                + (r.longestStreak > 1 ? "\nLongest run " + count(r.longestStreak, "day", "days") : ""), COLOR_TEAL);
        if (r.conversations > 0) {
            overview.add(String.valueOf(r.conversations), "Conversations", String.format(java.util.Locale.US, "%.1f", r.conversationAvgMessages) + " messages each\nAbout "
                    + VeyraActionStats.formatDuration(r.conversationAvgSeconds) + " long", COLOR_PURPLE);
        }
        addKpiSection(context, "Overview", null, overview);

        // 2. Response & Pace
        VeyraStatsViews.KpiGrid pace = new VeyraStatsViews.KpiGrid(context);
        if (r.theirReplyMedian >= 0 || r.myReplyMedian >= 0) {
            pace.add(duration(r.theirReplyMedian), "Their reply time", "Typical (median)" + (r.theirReplyAverage >= 0 ? "\nAverage " + duration(r.theirReplyAverage) : "")
                    + (r.theirReplyP90 >= 0 ? "\n9 of 10 within " + duration(r.theirReplyP90) : ""), COLOR_BLUE);
            pace.add(duration(r.myReplyMedian), "Your reply time", "Typical (median)" + (r.myReplyAverage >= 0 ? "\nAverage " + duration(r.myReplyAverage) : "")
                    + (r.myReplyP90 >= 0 ? "\n9 of 10 within " + duration(r.myReplyP90) : ""), COLOR_GREEN);
        }
        if (started > 0) {
            pace.add(percent(r.startedByThem, started), "They start chats", count(started, "conversation", "conversations") + "\nThem " + r.startedByThem + "  ·  You " + r.startedByMe, COLOR_PURPLE);
        }
        if (r.readCount > 0) {
            pace.add(duration(r.readAverage), "They read you in", "Average over " + count(r.readCount, "read", "reads") + "\nAll time, not only this period", COLOR_PURPLE);
        }
        if (r.theirBurst > 0 || r.myBurst > 0) {
            pace.add(String.format(java.util.Locale.US, "%.1f", r.theirBurst), "Messages in a row", "Them, before you answer\nYou: " + String.format(java.util.Locale.US, "%.1f", r.myBurst), COLOR_TEAL);
        }
        if (r.lastTheirs > 0) {
            pace.add(VeyraActionStats.formatDuration(Math.max(0, (int) (System.currentTimeMillis() / 1000) - r.lastTheirs)).replace("under a minute", "now"),
                    "Since their last message", dateTime(r.lastTheirs), COLOR_GREEN);
        }
        addKpiSection(context, "Response & Pace", null, pace);

        // 3. Peaks & Timing
        VeyraStatsViews.KpiGrid peaks = new VeyraStatsViews.KpiGrid(context);
        if (peakHour >= 0) {
            peaks.add(hour(peakHour), "Their busiest hour", count(r.theirByHour[peakHour], "message", "messages") + " in that hour"
                    + (peakDow >= 0 ? "\nBusiest weekday: " + dayNames(true)[peakDow] : ""), COLOR_ORANGE);
        }
        if (r.busiestDayCount > 0) {
            peaks.add(String.valueOf(r.busiestDayCount), "Busiest day", fullDate(r.busiestDay), COLOR_ORANGE);
        }
        if (r.longestConversationMessages > 1) {
            peaks.add(String.valueOf(r.longestConversationMessages), "Longest conversation", "messages in " + VeyraActionStats.formatDuration(r.longestConversationSeconds)
                    + "\n" + fullDate(r.longestConversationDate), COLOR_BLUE);
        }
        addKpiSection(context, "Peaks & Timing", null, peaks);

        // 4. Changes & Activity (tappable tiles jump directly to the matching timeline tab/sub-filter)
        VeyraStatsViews.KpiGrid integrity = new VeyraStatsViews.KpiGrid(context);
        Runnable openDel = has(VeyraActionLog.GROUP_MESSAGES)
                ? () -> switchToTab(VeyraActionLog.GROUP_MESSAGES, MSG_FILTER_DELETED)
                : (deleted > 0 ? this::openDeletedMessages : null);
        integrity.add(String.valueOf(deleted), "Deleted", "Theirs " + r.deletedTheirs + "  ·  Yours " + r.deletedMine, COLOR_RED, openDel);
        String editDetail = r.theirMessages > 0 && r.edits <= r.theirMessages
                ? percent(r.edits, r.theirMessages) + " of their messages"
                : (r.edits > 0 ? "Before & after kept" : null);
        integrity.add(String.valueOf(r.edits), "Edited", editDetail, COLOR_ORANGE,
                has(VeyraActionLog.GROUP_MESSAGES) && r.edits > 0 ? () -> switchToTab(VeyraActionLog.GROUP_MESSAGES, MSG_FILTER_EDITED) : null);
        integrity.add(String.valueOf(r.reactionsAdded), "Reactions", r.reactionsRemoved > 0 ? count(r.reactionsRemoved, "taken back", "taken back") : "None taken back", COLOR_PURPLE,
                has(VeyraActionLog.GROUP_REACTIONS) ? () -> switchToTab(VeyraActionLog.GROUP_REACTIONS, 0) : null);
        integrity.add(String.valueOf(s.profile), "Profile changes", "Name, photo, username, bio…", COLOR_BLUE,
                has(VeyraActionLog.GROUP_PROFILE) ? () -> switchToTab(VeyraActionLog.GROUP_PROFILE, 0) : null);
        if (r.typedNotSent > 0 || VeyraUIConfig.actionLogTyping) {
            integrity.add(String.valueOf(r.typedNotSent), "Typed, didn't send", "Typing or recording that ended without a message", COLOR_ORANGE,
                    has(VeyraActionLog.GROUP_ACTIVITY) && r.typedNotSent > 0 ? () -> switchToTab(VeyraActionLog.GROUP_ACTIVITY, ACT_FILTER_TYPING) : null);
        }
        if (r.storiesPosted > 0 || VeyraUIConfig.actionLogStories) {
            integrity.add(String.valueOf(r.storiesPosted), "Stories posted", "Counted while Veyra could see them", COLOR_TEAL,
                    has(VeyraActionLog.GROUP_ACTIVITY) && r.storiesPosted > 0 ? () -> switchToTab(VeyraActionLog.GROUP_ACTIVITY, ACT_FILTER_STORIES) : null);
        }
        if (r.onlineSessions > 0) {
            integrity.add(VeyraActionStats.formatDuration(r.onlineSeconds), "Online time",
                    count(r.onlineSessions, "session", "sessions") + "\nAverage " + VeyraActionStats.formatDuration(r.onlineSeconds / r.onlineSessions)
                            + (r.longestSession >= 60 ? "\nLongest " + VeyraActionStats.formatDuration(r.longestSession) : ""), COLOR_GREEN,
                    has(VeyraActionLog.GROUP_ACTIVITY) ? () -> switchToTab(VeyraActionLog.GROUP_ACTIVITY, ACT_FILTER_ONLINE) : null);
        }
        addKpiSection(context, "Changes & Activity", "Tap a card to inspect", integrity);

        statsLayout.addView(VeyraStatsViews.sectionHeader(context, "Charts & Breakdown", null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 18, 20, 0));

        String per = r.bucketType == VeyraActionStats.BUCKET_DAY ? "Per day" : r.bucketType == VeyraActionStats.BUCKET_WEEK ? "Per week" : "Per month";
        String[] meThem = {them, "You"};
        int[] meThemColors = {COLOR_BLUE, COLOR_GREEN};
        String tap = "  ·  tap for details";

        // Them vs. you, side by side.
        if (messages > 0) {
            ArrayList<String> labels = new ArrayList<>();
            ArrayList<int[]> pairs = new ArrayList<>();
            ArrayList<String[]> texts = new ArrayList<>();
            labels.add("Messages");
            pairs.add(new int[]{r.theirMessages, r.myMessages});
            texts.add(null);
            if (started > 0) {
                labels.add("Conversations started");
                pairs.add(new int[]{r.startedByThem, r.startedByMe});
                texts.add(null);
            }
            if (replies > 0) {
                labels.add("Replies");
                pairs.add(new int[]{r.theirReplies, r.myReplies});
                texts.add(null);
            }
            if (r.theirReplyMedian > 0 && r.myReplyMedian > 0) {
                // The faster side gets the larger share.
                labels.add("Reply speed (median)");
                pairs.add(new int[]{r.myReplyMedian, r.theirReplyMedian});
                texts.add(new String[]{duration(r.theirReplyMedian), duration(r.myReplyMedian)});
            }
            if (r.theirNight + r.myNight > 0) {
                labels.add("At night (00–06)");
                pairs.add(new int[]{r.theirNight, r.myNight});
                texts.add(null);
            }
            if (deleted > 0) {
                labels.add("Deleted messages");
                pairs.add(new int[]{r.deletedTheirs, r.deletedMine});
                texts.add(new String[]{r.deletedTheirs + " theirs", r.deletedMine + " yours"});
            }
            int n = labels.size();
            int[] left = new int[n], right = new int[n];
            String[] lt = new String[n], rt = new String[n];
            for (int i = 0; i < n; i++) {
                left[i] = pairs.get(i)[0];
                right[i] = pairs.get(i)[1];
                if (texts.get(i) != null) {
                    lt[i] = texts.get(i)[0];
                    rt[i] = texts.get(i)[1];
                }
            }
            VeyraStatsViews.SplitBarsView split = new VeyraStatsViews.SplitBarsView(context);
            split.set(labels.toArray(new String[0]), left, right, lt, rt, COLOR_BLUE, COLOR_GREEN);
            addChart(context, them + " vs. you", "Who does more of what", split, meThem, meThemColors);
        }

        if (messages > 0) {
            VeyraStatsViews.BarChartView chart = new VeyraStatsViews.BarChartView(context).withAverage();
            chart.set(r.bucketLabels, new int[][]{r.bucketTheirs, r.bucketMine}, meThemColors, meThem, null);
            addChart(context, "Messages", per + tap, chart, meThem, meThemColors);

            if (r.bucketLabels.length > 2) {
                int[] cumTheirs = new int[r.bucketTheirs.length], cumMine = new int[r.bucketMine.length];
                for (int i = 0; i < cumTheirs.length; i++) {
                    cumTheirs[i] = r.bucketTheirs[i] + (i > 0 ? cumTheirs[i - 1] : 0);
                    cumMine[i] = r.bucketMine[i] + (i > 0 ? cumMine[i - 1] : 0);
                }
                VeyraStatsViews.LineChartView line = new VeyraStatsViews.LineChartView(context).fillAll();
                line.set(r.bucketLabels, new int[][]{cumTheirs, cumMine}, meThemColors, meThem, null);
                addChart(context, "Growth", "Messages added up over the period" + tap, line, meThem, meThemColors);
            }
        }

        // What the log saw, by kind.
        int[] mix = {deleted, r.edits, r.reactionsAdded + r.reactionsRemoved, s.profile, r.onlineSessions, r.typedNotSent, r.storiesPosted};
        int mixTotal = 0;
        for (int v : mix) mixTotal += v;
        if (mixTotal > 0) {
            VeyraStatsViews.DonutView donut = new VeyraStatsViews.DonutView(context);
            donut.set(new String[]{"Deleted", "Edited", "Reactions", "Profile", "Online sessions", "Typed, not sent", "Stories"}, mix,
                    new int[]{COLOR_RED, COLOR_ORANGE, COLOR_PURPLE, COLOR_BLUE, COLOR_GREEN, 0xFFF2C94C, COLOR_TEAL},
                    String.valueOf(mixTotal), "events", null);
            addChart(context, "Activity mix", "What the Action Log recorded" + tap, donut, null, null);
        }

        if (replies > 0) {
            VeyraStatsViews.HBarsView speed = new VeyraStatsViews.HBarsView(context);
            speed.set(VeyraActionStats.REPLY_RANGES, new int[][]{r.theirReplyDist, r.myReplyDist}, meThemColors, null);
            addChart(context, "Reply speed", "How long replies took (within 6 hours)", speed, meThem, meThemColors);
        }

        if (deleted + r.edits > 0) {
            VeyraStatsViews.BarChartView chart = new VeyraStatsViews.BarChartView(context);
            String[] names = {"Deleted", "Edited"};
            int[] colors = {COLOR_RED, COLOR_ORANGE};
            chart.set(r.bucketLabels, new int[][]{r.bucketDeleted, r.bucketEdits}, colors, names, null);
            addChart(context, "Deleted & edited", per + tap, chart, names, colors);
        }
        if (r.reactionsAdded + s.profile > 0 && r.bucketLabels.length > 1) {
            VeyraStatsViews.LineChartView line = new VeyraStatsViews.LineChartView(context).fillAll();
            String[] names = {"Reactions", "Profile changes"};
            int[] colors = {COLOR_PURPLE, COLOR_BLUE};
            line.set(r.bucketLabels, new int[][]{r.bucketReactions, r.bucketProfile}, colors, names, null);
            addChart(context, "Reactions & profile", per + tap, line, names, colors);
        }
        if (r.onlineSessions > 0) {
            VeyraStatsViews.ValueFormatter minutes = m -> VeyraActionStats.formatDuration(m * 60).replace("under a minute", "0");
            if (r.bucketLabels.length > 1) {
                VeyraStatsViews.LineChartView line = new VeyraStatsViews.LineChartView(context);
                line.set(r.bucketLabels, new int[][]{r.bucketOnlineMinutes}, new int[]{COLOR_GREEN}, new String[]{"Online"}, minutes);
                addChart(context, "Online time", per + tap, line, null, null);
            }
            VeyraStatsViews.BarChartView byHour = new VeyraStatsViews.BarChartView(context);
            byHour.set(hours(), new int[][]{r.onlineByHour}, new int[]{COLOR_GREEN}, new String[]{"Online"}, minutes);
            addChart(context, "When they are online", "Online time by hour of the day" + tap, byHour, null, null);
        }
        if (messages > 0) {
            VeyraStatsViews.BarChartView chart = new VeyraStatsViews.BarChartView(context);
            chart.set(hours(), new int[][]{r.theirByHour, r.myByHour}, meThemColors, meThem, null);
            addChart(context, "Time of day", "Messages by hour" + tap, chart, meThem, meThemColors);

            VeyraStatsViews.BarChartView week = new VeyraStatsViews.BarChartView(context);
            week.set(dayNames(false), new int[][]{r.theirByDow, r.myByDow}, meThemColors, meThem, null);
            addChart(context, "Day of the week", "Messages by weekday" + tap, week, meThem, meThemColors);
        }
        if (r.theirMessages > 0) {
            VeyraStatsViews.HeatmapView heatmap = new VeyraStatsViews.HeatmapView(context);
            heatmap.set(r.theirHeat, COLOR_BLUE, "messages");
            addChart(context, "Weekly pattern", "When they write: day of week × hour", heatmap, null, null);
        }
        if (!r.reactions.isEmpty()) {
            ArrayList<java.util.Map.Entry<String, Integer>> list = new ArrayList<>(r.reactions.entrySet());
            java.util.Collections.sort(list, (x, y) -> Integer.compare(y.getValue(), x.getValue()));
            int n = Math.min(8, list.size());
            String[] labels = new String[n];
            int[] values = new int[n];
            for (int i = 0; i < n; i++) {
                labels[i] = list.get(i).getKey();
                values[i] = list.get(i).getValue();
            }
            VeyraStatsViews.HBarsView top = new VeyraStatsViews.HBarsView(context);
            top.set(labels, new int[][]{values}, new int[]{COLOR_PURPLE}, null);
            addChart(context, "Their reactions", "Most used in this period", top, null, null);
        }
        addStatsFootnote(context);
    }

    private void addStatusBanners(Context context, VeyraActionStats.Result r) {
        int latestWipeDate = 0;
        boolean hasAccountDeleted = false;
        for (int i = 0; i < all.size(); i++) {
            VeyraActionLog.Entry e = all.get(i);
            if (e.type == VeyraActionLog.TYPE_CHAT_WIPED && e.date > latestWipeDate) {
                latestWipeDate = e.date;
            } else if (e.type == VeyraActionLog.TYPE_ACCOUNT_DELETED) {
                hasAccountDeleted = true;
            }
        }
        TLGen_User u = user();
        boolean chatWiped = VeyraAntiDelete.isChatDeleted(currentAccount, dialogId, u) || latestWipeDate > 0;
        if (chatWiped) {
            String sub = latestWipeDate > 0
                    ? "Cleared on " + dateTime(latestWipeDate) + ". Kept messages, stats and ongoing logs stay preserved in Veyra."
                    : "Kept messages, stats and ongoing logs stay preserved on this device.";
            statsLayout.addView(VeyraStatsViews.alertBanner(context, COLOR_RED, R.drawable.msg_delete,
                    "Chat cleared for both sides", sub, "Deleted Messages", this::openDeletedMessages),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 8, 12, 0));
        }
        boolean accountDeleted = (u != null && UserObject.isDeleted(u)) || hasAccountDeleted;
        if (accountDeleted) {
            boolean canProfile = has(VeyraActionLog.GROUP_PROFILE);
            statsLayout.addView(VeyraStatsViews.alertBanner(context, COLOR_ORANGE, R.drawable.msg_info,
                    "Deleted account", "Veyra preserves their last known profile, activity log and kept messages on this device.",
                    canProfile ? "Profile History" : null,
                    canProfile ? () -> switchToTab(VeyraActionLog.GROUP_PROFILE, 0) : null),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 8, 12, 0));
        }
    }

    private void addKpiSection(Context context, String title, String badge, VeyraStatsViews.KpiGrid grid) {
        if (grid.isEmpty()) {
            return;
        }
        statsLayout.addView(VeyraStatsViews.sectionHeader(context, title, badge),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 16, 20, 0));
        grid.finish();
        statsLayout.addView(grid, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 8, 12, 0));
    }

    // First name of the person, for chart legends and sentences.
    private String shortName() {
        TLGen_User u = user();
        String name = u != null ? UserObject.getFirstName(u) : null;
        if (TextUtils.isEmpty(name)) name = userName();
        if (TextUtils.isEmpty(name)) return "Them";
        return name.length() > 16 ? name.substring(0, 15) + "…" : name;
    }

    private static String[] hours() {
        String[] hours = new String[24];
        for (int i = 0; i < 24; i++) {
            hours[i] = hour(i);
        }
        return hours;
    }

    // Short weekday names, starting with the first day of the week in this locale.
    static String[] dayNames(boolean full) {
        String[] names = new String[7];
        Calendar c = Calendar.getInstance();
        int first = c.getFirstDayOfWeek();
        for (int i = 0; i < 7; i++) {
            c.set(Calendar.DAY_OF_WEEK, (first - 1 + i) % 7 + 1);
            names[i] = (full ? LocaleController.getInstance().getFormatterWeekLong() : LocaleController.getInstance().getFormatterWeek()).format(c.getTimeInMillis());
        }
        return names;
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
        statsLayout.addView(VeyraStatsViews.chartCard(context, title, subtitle, content), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 12, 12, 0));
    }

    private void addStatsFootnote(Context context) {
        TextView note = new TextView(context);
        note.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        note.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        note.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        note.setLineSpacing(AndroidUtilities.dp(1), 1f);
        note.setText("Messages are counted from what is stored on this device: history that was never loaded here isn't included. "
                + "Deletions, edits, reactions and profile changes are counted since the Action Log was turned on. "
                + "Online time is only recorded while Veyra is connected and online logging is on. "
                + "A reply counts when the other side answers within 6 hours; a message after a longer silence starts a new conversation.");
        statsLayout.addView(note, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 16, 20, 0));
    }

    // ---- screen ----

    @Override
    public ActionBar createActionBar(Context context) {
        ActionBar bar = super.createActionBar(context);
        bar.setAddToContainer(false); // VeyraLogHeader puts it over the profile card
        return bar;
    }

    @Override
    public boolean isLightStatusBar() {
        return false; // white status bar icons over the card's colours
    }

    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Observation");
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
                } else if (id == MENU_RANGE) {
                    showRangePicker();
                } else if (id == MENU_JUMP) {
                    pickJumpDate();
                } else if (id == MENU_EXPORT_CSV || id == MENU_EXPORT_JSON) {
                    java.util.HashMap<Long, String> names = new java.util.HashMap<>();
                    names.put(userId, userName());
                    VeyraActionExport.share(VeyraActionLogActivity.this, visible(), names, id == MENU_EXPORT_JSON, userName());
                } else if (id == MENU_DASHBOARD) {
                    presentFragment(new VeyraActionLogDashboardActivity());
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
        searchItem.setSearchFieldHint(LocaleController.getString(R.string.Search)); // on General: every category
        VeyraLogHeader.styleSearchField(searchItem);
        rangeItem = menu.addItem(MENU_RANGE, R.drawable.msg_calendar2);
        rangeItem.setContentDescription("Period");
        ActionBarMenuItem other = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        otherItem = other;
        // Per-chat settings (watching, clearing) are on the Settings tab.
        other.addSubItem(MENU_JUMP, R.drawable.msg_calendar, "Jump to Date");
        other.addSubItem(MENU_DELETED, R.drawable.msg_delete, "Deleted Messages");
        other.addSubItem(MENU_EXPORT_CSV, R.drawable.msg_download, "Export CSV");
        other.addSubItem(MENU_EXPORT_JSON, R.drawable.msg_download, "Export JSON");
        other.addSubItem(MENU_SHARE, R.drawable.msg_shareout, "Share");
        other.addSubItem(MENU_COPY, R.drawable.msg_copy, "Copy");
        other.addSubItem(MENU_DASHBOARD, R.drawable.msg_contacts, "Everyone");

        // Laid out like Telegram's profile: the card under a transparent action bar, the tabs below it.
        headerCard = new VeyraProfileCard(context, this);
        header = new VeyraLogHeader(context, actionBar, headerCard);
        fragmentView = header.root;
        tabsCell = header.tabs;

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
                BulletinFactory.of(VeyraActionLogActivity.this)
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
        };
        listView.setLayoutManager(layoutManager = VeyraLogHeader.newLayoutManager(context));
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
                return;
            }
            Item item = itemAt(position);
            if (item != null && item.entry.mid > 0 && item.sessionStart == 0) {
                if (inChatState(item) == IN_CHAT_GONE) {
                    explainNotInChat(this);
                } else {
                    openInChat(item);
                }
            }
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (view instanceof ChatMessageCell) {
                showChatBubbleOptions((ChatMessageCell) view);
                return true;
            }
            Item item = itemAt(position);
            if (item == null) {
                return false;
            }
            AndroidUtilities.addToClipboard(itemText(item));
            BulletinFactory.of(this).createCopyBulletin("Copied").show();
            return true;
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

        // The General page (overview and stats) covers the list and its empty view while it is selected.
        statsScroll = new ScrollView(context);
        statsScroll.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        statsScroll.setVisibility(View.GONE);
        statsLayout = new LinearLayout(context);
        statsLayout.setOrientation(LinearLayout.VERTICAL);
        statsLayout.setPadding(0, AndroidUtilities.dp(12), 0, AndroidUtilities.dp(20));
        statsScroll.addView(statsLayout, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        header.addPage(statsScroll);

        // Settings: this chat's switches.
        settingsPage = new VeyraObservationSettings(this, context, dialogId);
        settingsPage.watchUserId = userId;
        settingsPage.onChanged = onChanged;
        settingsPage.onWatchRules = this::showWatchRules;
        settingsPage.onWatchChanged = this::updateWatchItems;
        settingsPage.openDeleted = this::openDeletedMessages;
        settingsPage.clearLog = this::confirmClear;
        settingsPage.logInfo = "Clearing deletes this person's Action Log on this device; kept messages stay.";
        settingsPage.view.setVisibility(View.GONE);
        header.addPage(settingsPage.view);
        header.setOnStuckChanged(stuck -> updateMenuItems(true));
        updateCard();

        updateMenuItems(false);
        rebuild();
        return fragmentView;
    }

    private void updateWatchItems() {
        if (settingsPage != null) {
            settingsPage.refresh();
        }
        updateCard();
    }

    // Opens the rich Watcher configuration sheet (presets, rules, priority, cooldown, snooze, note).
    private void showWatchRules() {
        VeyraWatchSheet.show(this, userId, this::updateWatchItems);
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

    public static String title(VeyraActionLog.Entry e) {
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
            case VeyraActionLog.TYPE_TYPED_NOT_SENT:
                if (VeyraActionLog.TYPING_VOICE.equals(e.newValue)) return "Recorded a voice message, didn't send it";
                if (VeyraActionLog.TYPING_ROUND.equals(e.newValue)) return "Recorded a video message, didn't send it";
                return "Typed, but didn't send anything";
            case VeyraActionLog.TYPE_LAST_SEEN:
                return "0".equals(e.newValue) ? "Hid their last seen from you" : "Showed their last seen again";
            case VeyraActionLog.TYPE_EMOJI_STATUS:
                return "0".equals(e.newValue) ? "Removed their emoji status" : "0".equals(e.oldValue) ? "Set an emoji status" : "Changed their emoji status";
            case VeyraActionLog.TYPE_BIRTHDAY:
                return isEmpty(e.newValue) ? "Removed their birthday" : isEmpty(e.oldValue) ? "Added their birthday" : "Changed their birthday";
            case VeyraActionLog.TYPE_STORY: {
                int n = storyCount(e);
                return n == 1 ? "Posted a story" : "Posted " + n + " stories";
            }
            default:
                return "Update";
        }
    }

    private static String sessionTitle(Item item) {
        return "Was online";
    }

    private static String sessionDetail(Item item) {
        String length = VeyraActionStats.formatDuration(Math.max(0, item.entry.date - item.sessionStart));
        String end = dayKey(item.sessionStart) == dayKey(item.entry.date) ? time(item.entry.date) : dateTime(item.entry.date);
        return time(item.sessionStart) + " – " + end + "  ·  " + length;
    }

    static int storyCount(VeyraActionLog.Entry e) {
        return VeyraActionStats.storyCount(e);
    }

    // "d.m" / "d.m.yyyy" -> "12 March" / "12 March 1995".
    static String birthday(String value) {
        if (isEmpty(value)) {
            return value;
        }
        try {
            String[] p = value.split("\\.");
            Calendar c = Calendar.getInstance();
            c.set(Calendar.DAY_OF_MONTH, 1);
            c.set(Calendar.MONTH, Integer.parseInt(p[1]) - 1);
            c.set(Calendar.DAY_OF_MONTH, Integer.parseInt(p[0]));
            if (p.length > 2) {
                c.set(Calendar.YEAR, Integer.parseInt(p[2]));
                return LocaleController.getInstance().getChatFullDate().format(c.getTimeInMillis());
            }
            return LocaleController.getInstance().getChatDate().format(c.getTimeInMillis());
        } catch (Exception e) {
            return value;
        }
    }

    private static String typingDetail(VeyraActionLog.Entry e) {
        boolean recording = VeyraActionLog.TYPING_VOICE.equals(e.newValue) || VeyraActionLog.TYPING_ROUND.equals(e.newValue);
        return (recording ? "Recording" : "Typing") + " for about " + VeyraActionStats.formatDuration(Math.max(e.extra, 5)).replace("under a minute", e.extra + " s");
    }

    // Plain-text detail, for copying and sharing.
    public static String detail(VeyraActionLog.Entry e) {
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
            case VeyraActionLog.TYPE_BIRTHDAY:
                if (isEmpty(e.oldValue)) return birthday(e.newValue);
                if (isEmpty(e.newValue)) return "Was: " + birthday(e.oldValue);
                return birthday(e.oldValue) + "  →  " + birthday(e.newValue);
            case VeyraActionLog.TYPE_TYPED_NOT_SENT:
                return typingDetail(e);
            default:
                return null;
        }
    }

    private static int deletedMine(VeyraActionLog.Entry e) {
        return VeyraActionStats.deletedMine(e);
    }

    static int icon(int type) {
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
            case VeyraActionLog.TYPE_TYPED_NOT_SENT:
                return R.drawable.msg_message;
            case VeyraActionLog.TYPE_LAST_SEEN:
                return R.drawable.msg_seen;
            case VeyraActionLog.TYPE_EMOJI_STATUS:
                return R.drawable.msg_smile_status;
            case VeyraActionLog.TYPE_BIRTHDAY:
                return R.drawable.msg_gift_premium;
            case VeyraActionLog.TYPE_STORY:
                return R.drawable.msg_menu_stories;
            default:
                return R.drawable.msg_recent;
        }
    }

    static int color(int type) {
        switch (type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED:
            case VeyraActionLog.TYPE_MESSAGES_DELETED:
            case VeyraActionLog.TYPE_CHAT_WIPED:
            case VeyraActionLog.TYPE_ACCOUNT_DELETED:
                return COLOR_RED;
            case VeyraActionLog.TYPE_MESSAGE_EDITED:
            case VeyraActionLog.TYPE_TYPED_NOT_SENT:
                return COLOR_ORANGE;
            case VeyraActionLog.TYPE_LAST_SEEN:
                return COLOR_PURPLE;
            case VeyraActionLog.TYPE_STORY:
                return COLOR_TEAL;
            case VeyraActionLog.TYPE_REACTION_ADDED:
            case VeyraActionLog.TYPE_REACTION_REMOVED:
                return COLOR_PURPLE;
            case VeyraActionLog.TYPE_ONLINE:
                return COLOR_GREEN;
            default:
                return COLOR_BLUE;
        }
    }

    static String time(int date) {
        return LocaleController.getInstance().getFormatterDay().format(date * 1000L);
    }

    private static String itemText(Item item) {
        VeyraActionLog.Entry e = item.entry;
        if (item.sessionStart > 0) {
            return fullDate(item.sessionStart) + " — " + sessionTitle(item) + " " + sessionDetail(item);
        }
        String d = detail(e);
        return dateTime(e.date) + " — " + title(e)
                + (d != null ? "\n    " + d.replace("\n", "\n    ") : "");
    }

    private String buildText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Action Log — ").append(userName()).append('\n');
        if (rangeFrom > 0 || rangeTo > 0) {
            sb.append(rangeLabel()).append('\n');
        }
        int added = 0;
        for (int i = 0; i < rows.size(); i++) {
            Object o = rows.get(i);
            if (o instanceof Item) {
                sb.append('\n').append(itemText((Item) o));
                added++;
            }
        }
        if (added == 0 && (isGeneralPage() || currentTab == TAB_SETTINGS)) {
            ArrayList<Item> items = buildItems();
            for (int i = 0; i < items.size(); i++) {
                sb.append('\n').append(itemText(items.get(i)));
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
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("Clear Log");
        builder.setMessage("Delete all Action Log entries for " + userName() + "? This can't be undone.");
        builder.setPositiveButton(LocaleController.getString(R.string.Clear), (dialog, which) -> VeyraActionLog.clear(currentAccount, userId, null));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog alert = builder.create();
        showDialog(alert);
        alert.redPositive();
    }

    // ---- views ----

    // Rounded block with a colored bar on the leading side, for quoted message text.
    static final class QuoteDrawable extends Drawable {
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

    static TextView quoteView(Context context) {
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
    static CharSequence labeled(String label, int labelColor, CharSequence text, Paint.FontMetricsInt fm) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append(label);
        sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new ForegroundColorSpan(labelColor), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new RelativeSizeSpan(0.86f), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append('\n');
        sb.append(messageText(text, labelColor, fm));
        return sb;
    }

    // A logged message as text. Media is stored as "[Photo] caption" (VeyraActionLog.preview): that becomes the
    // media's icon and kind in the given color, then the caption on the next line. The media itself isn't
    // loaded here; tapping the row opens the message.
    static CharSequence messageText(CharSequence text, int mediaColor, Paint.FontMetricsInt fm) {
        if (text == null) {
            return "";
        }
        String s = text.toString();
        int close = s.startsWith("[") ? s.indexOf(']') : -1;
        int icon = close > 1 ? mediaIcon(s.substring(1, close)) : 0;
        if (icon == 0) {
            return Emoji.replaceEmoji(text, fm, false);
        }
        String kind = s.substring(1, close);
        String caption = s.substring(close + 1).trim();
        SpannableStringBuilder sb = new SpannableStringBuilder();
        sb.append("i ");
        ColoredImageSpan span = new ColoredImageSpan(icon);
        span.setSize(AndroidUtilities.dp(16));
        sb.setSpan(span, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append(kind);
        sb.setSpan(new ForegroundColorSpan(mediaColor), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), 2, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!caption.isEmpty()) {
            sb.append('\n');
            sb.append(Emoji.replaceEmoji(caption, fm, false));
        }
        return sb;
    }

    static int mediaIcon(String kind) {
        switch (kind) {
            case "Photo":
                return R.drawable.msg_photos;
            case "Video message":
                return R.drawable.msg_videocall;
            case "Voice message":
                return R.drawable.msg_filled_data_voice;
            case "Sticker":
                return R.drawable.msg_sticker;
            case "GIF":
                return R.drawable.msg_gif;
            case "Video":
                return R.drawable.msg_video;
            case "Music":
            case "Audio":
                return R.drawable.msg_filled_data_music;
            case "File":
                return R.drawable.msg_filled_data_files;
            case "Location":
                return R.drawable.msg_location;
            case "Contact":
                return R.drawable.msg_contact;
            case "Poll":
                return R.drawable.dialog_media_poll_20;
            default:
                return kind.startsWith("File: ") ? R.drawable.msg_filled_data_files : 0;
        }
    }

    // Whether a logged message can be opened in its chat: unknown until the check is done, in the chat
    // (tapping the row opens it; nothing is shown), or gone (deleted, and Telegram's storage doesn't have it).
    static final int IN_CHAT_UNKNOWN = 0;
    static final int IN_CHAT_YES = 1;
    static final int IN_CHAT_GONE = 2;

    static TextView chatLinkView(Context context) {
        TextView view = new TextView(context);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        return view;
    }

    static LinearLayout.LayoutParams chatLinkParams() {
        return LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 7, 0, 0);
    }

    // Not clickable on its own (RecyclerListView would also fire the row's click): tapping the row opens the
    // message, or explains why it can't.
    static void setChatLink(TextView view, int state) {
        if (state != IN_CHAT_GONE) {
            view.setVisibility(View.GONE);
            return;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder("i ");
        ColoredImageSpan span = new ColoredImageSpan(R.drawable.msg_info);
        span.setSize(AndroidUtilities.dp(15));
        sb.setSpan(span, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append("Not kept in the chat");
        view.setText(sb);
        view.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        view.setVisibility(View.VISIBLE);
    }

    // Shown for "Not kept in the chat".
    static void explainNotInChat(BaseFragment fragment) {
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, "Not kept in the chat",
                "Keep Deleted Messages was off or didn't cover it when it was deleted, or Telegram reloaded the chat's history. Only this log has it.").show();
    }

    // "old" struck through and dimmed, then "new" on the next line (also used by the Group Action Log).
    static CharSequence change(String oldValue, String newValue, int oldColor, int newColor, Paint.FontMetricsInt fm) {
        return EntryCell.change(oldValue, newValue, oldColor, newColor, fm);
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
        private final GradientDrawable iconBg;
        private final TextView titleView;
        private final TextView tagView;
        private final GradientDrawable tagBg;
        private final TextView timeView;
        private final TextView bodyView;
        private final TextView quoteView;
        private final TextView quote2View;
        private final TextView chatLinkView;
        private final LinearLayout photosRow;
        private final AvatarRingView oldPhotoRing;
        private final AvatarRingView newPhotoRing;
        private final TextView photoArrowView;
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean lineAbove;
        private boolean lineBelow;

        EntryCell(Context context) {
            super(context);
            setWillNotDraw(false);

            iconView = new ImageView(context);
            iconBg = new GradientDrawable();
            iconBg.setShape(GradientDrawable.OVAL);
            iconView.setBackground(iconBg);
            iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iconView.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6));
            addView(iconView, LayoutHelper.createFrame(ICON_SIZE, ICON_SIZE, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LINE_X - ICON_SIZE / 2, ICON_TOP, LINE_X - ICON_SIZE / 2, 0));

            LinearLayout content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(context);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setMaxLines(2);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);

            tagView = new TextView(context);
            tagView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            tagView.setTypeface(AndroidUtilities.bold());
            tagView.setSingleLine(true);
            tagView.setPadding(AndroidUtilities.dp(7), AndroidUtilities.dp(2), AndroidUtilities.dp(7), AndroidUtilities.dp(2));
            tagBg = new GradientDrawable();
            tagBg.setCornerRadius(AndroidUtilities.dp(9));
            tagView.setBackground(tagBg);
            tagView.setVisibility(GONE);

            if (LocaleController.isRTL) {
                top.addView(tagView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
                top.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            } else {
                top.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                top.addView(tagView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
            }
            content.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            // Full date and time under the title.
            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            timeView.setSingleLine(true);
            timeView.setEllipsize(TextUtils.TruncateAt.END);
            timeView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(timeView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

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
            chatLinkView = chatLinkView(context);
            content.addView(chatLinkView, chatLinkParams());

            // Old → new profile photo, from the copies the log saved.
            photosRow = new LinearLayout(context);
            photosRow.setOrientation(LinearLayout.HORIZONTAL);
            photosRow.setGravity(Gravity.CENTER_VERTICAL | (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT));
            photosRow.setClipChildren(false);
            photosRow.setClipToPadding(false);
            oldPhotoRing = new AvatarRingView(context, 50);
            newPhotoRing = new AvatarRingView(context, 50);
            photoArrowView = new TextView(context);
            photoArrowView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
            photoArrowView.setText(LocaleController.isRTL ? "←" : "→");
            photosRow.addView(oldPhotoRing, LayoutHelper.createLinear(58, 58));
            photosRow.addView(photoArrowView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 8, 0));
            photosRow.addView(newPhotoRing, LayoutHelper.createLinear(58, 58));
            content.addView(photosRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

            addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP,
                    LocaleController.isRTL ? 18 : LINE_X + ICON_SIZE / 2 + 14, 15, LocaleController.isRTL ? LINE_X + ICON_SIZE / 2 + 14 : 18, 12));
        }

        void set(Item item, int account, int inChat, PhotoClickListener onPhotoClick) {
            VeyraActionLog.Entry e = item.entry;
            boolean session = item.sessionStart > 0;
            int color = color(e.type);

            iconBg.setColor(Theme.multAlpha(color, 0.15f));
            iconView.setImageResource(icon(e.type));
            iconView.setColorFilter(color, PorterDuff.Mode.SRC_IN);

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
            timeView.setText(session ? fullDate(item.sessionStart) : dateTime(e.date));
            bindTag(item, color);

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
                            quote = messageText(e.oldValue, color, fm);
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
                            quote = messageText(e.oldValue, color, fm);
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
                    case VeyraActionLog.TYPE_TYPED_NOT_SENT:
                        body = typingDetail(e);
                        break;
                    case VeyraActionLog.TYPE_BIRTHDAY:
                        body = change(birthday(e.oldValue), birthday(e.newValue), gray, black, bodyView.getPaint().getFontMetricsInt());
                        break;
                    case VeyraActionLog.TYPE_LAST_SEEN:
                        body = "0".equals(e.newValue) ? "Their last seen now shows only roughly (recently, within a week or month)" : null;
                        break;
                }
            }
            show(bodyView, body);
            show(quoteView, quote);
            show(quote2View, quote2);
            ((QuoteDrawable) quoteView.getBackground()).setColor(quoteColor);
            ((QuoteDrawable) quote2View.getBackground()).setColor(quote2Color);
            setChatLink(chatLinkView, session ? IN_CHAT_UNKNOWN : inChat);

            boolean photos = false;
            oldPhotoRing.setOnClickListener(null);
            oldPhotoRing.setClickable(false);
            newPhotoRing.setOnClickListener(null);
            newPhotoRing.setClickable(false);
            if (!session && e.type == VeyraActionLog.TYPE_PHOTO) {
                File oldFile = setPhoto(oldPhotoRing, account, e.uid, e.oldValue);
                File newFile = setPhoto(newPhotoRing, account, e.uid, e.newValue);
                boolean hasOld = oldFile != null;
                boolean hasNew = newFile != null;
                photos = hasOld || hasNew;
                photoArrowView.setVisibility(hasOld && hasNew ? VISIBLE : GONE);
                photoArrowView.setTextColor(gray);
                if (photos && onPhotoClick != null) {
                    ArrayList<File> photoFiles = new ArrayList<>(2);
                    ArrayList<BackupImageView> photoViews = new ArrayList<>(2);
                    if (hasOld) {
                        final int oldIndex = photoFiles.size();
                        photoFiles.add(oldFile);
                        photoViews.add(oldPhotoRing.imageView);
                        oldPhotoRing.setOnClickListener(v -> onPhotoClick.onPhotoClick(photoFiles, photoViews, oldIndex));
                    }
                    if (hasNew) {
                        final int newIndex = photoFiles.size();
                        photoFiles.add(newFile);
                        photoViews.add(newPhotoRing.imageView);
                        newPhotoRing.setOnClickListener(v -> onPhotoClick.onPhotoClick(photoFiles, photoViews, newIndex));
                    }
                }
            }
            photosRow.setVisibility(photos ? VISIBLE : GONE);

            lineAbove = !item.firstOfDay;
            lineBelow = !item.lastOfDay;
            invalidate();
        }

        private void bindTag(Item item, int color) {
            VeyraActionLog.Entry e = item.entry;
            String label = null;
            int pillColor = color;
            if (item.sessionStart > 0) {
                int dur = Math.max(0, e.date - item.sessionStart);
                if (dur > 0) {
                    label = VeyraActionStats.formatDuration(dur).replace("under a minute", "<1m");
                    pillColor = COLOR_GREEN;
                }
            } else {
                switch (e.type) {
                    case VeyraActionLog.TYPE_MESSAGE_DELETED:
                        label = e.extra == 1 ? "Yours" : "Theirs";
                        pillColor = e.extra == 1 ? COLOR_BLUE : COLOR_RED;
                        break;
                    case VeyraActionLog.TYPE_MESSAGES_DELETED:
                        if (e.extra > 0) label = e.extra + " msgs";
                        break;
                    case VeyraActionLog.TYPE_MESSAGE_EDITED:
                        label = "Edited";
                        break;
                    case VeyraActionLog.TYPE_REACTION_ADDED:
                        label = "Added";
                        break;
                    case VeyraActionLog.TYPE_REACTION_REMOVED:
                        label = "Removed";
                        pillColor = COLOR_RED;
                        break;
                    case VeyraActionLog.TYPE_TYPED_NOT_SENT:
                        label = "Unsent";
                        break;
                    case VeyraActionLog.TYPE_CHAT_WIPED:
                        label = "Cleared";
                        break;
                    case VeyraActionLog.TYPE_ACCOUNT_DELETED:
                        label = "Deleted";
                        break;
                }
            }
            if (TextUtils.isEmpty(label)) {
                tagView.setVisibility(GONE);
            } else {
                tagView.setText(label);
                tagView.setTextColor(pillColor);
                tagBg.setColor(Theme.multAlpha(pillColor, 0.13f));
                tagView.setVisibility(VISIBLE);
            }
        }

        private static File setPhoto(AvatarRingView ring, int account, long uid, String value) {
            long id;
            try {
                id = Long.parseLong(value);
            } catch (Exception ignore) {
                id = 0;
            }
            File file = id != 0 ? VeyraActionLog.photoFile(account, uid, id) : null;
            if (file == null || !file.exists()) {
                ring.setVisibility(GONE);
                return null;
            }
            ring.setVisibility(VISIBLE);
            ring.imageView.setImage(ImageLocation.getForPath(file.getAbsolutePath()), "104_104", (Drawable) null, null);
            ring.invalidate();
            return file;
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

    // Circular profile photo thumbnail with a Telegram-style outer ring and subtle inner hairline,
    // so dark or light avatars stay distinct from the background in any theme.
    private static final class AvatarRingView extends FrameLayout {
        final BackupImageView imageView;
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int photoSizeDp;
        private boolean accent;

        AvatarRingView(Context context, int photoSizeDp) {
            super(context);
            this.photoSizeDp = photoSizeDp;
            setWillNotDraw(false);
            ringPaint.setStyle(Paint.Style.STROKE);
            innerPaint.setStyle(Paint.Style.STROKE);
            imageView = new BackupImageView(context);
            imageView.setRoundRadius(AndroidUtilities.dp(photoSizeDp / 2f));
            addView(imageView, LayoutHelper.createFrame(photoSizeDp, photoSizeDp, Gravity.CENTER));
            ScaleStateListAnimator.apply(this);
        }

        void setAccent(boolean accent) {
            this.accent = accent;
            invalidate();
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            float cx = getMeasuredWidth() / 2f;
            float cy = getMeasuredHeight() / 2f;
            float photoR = AndroidUtilities.dp(photoSizeDp / 2f);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);

            float innerStroke = AndroidUtilities.dpf2(0.67f);
            innerPaint.setStrokeWidth(innerStroke);
            innerPaint.setColor(Theme.multAlpha(black, 0.10f));
            canvas.drawCircle(cx, cy, photoR - innerStroke / 2f, innerPaint);

            float ringStroke = AndroidUtilities.dpf2(accent ? 1.8f : 1.5f);
            ringPaint.setStrokeWidth(ringStroke);
            ringPaint.setColor(accent
                    ? Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader)
                    : Theme.multAlpha(black, 0.22f));
            float outerR = Math.min(cx, cy) - ringStroke / 2f - AndroidUtilities.dpf2(0.5f);
            canvas.drawCircle(cx, cy, outerR, ringPaint);
        }
    }

    private interface CopyListener {
        void onCopy(String fieldTitle, String value);
    }

    // Every value of name, username, bio, phone and birthday, and the saved profile photos.
    private static final class ProfileHistoryCell extends LinearLayout {

        ProfileHistoryCell(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setWillNotDraw(false);
            setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(14), AndroidUtilities.dp(20), AndroidUtilities.dp(14));
        }

        void set(ProfileHistory h, PhotoClickListener onPhotoClick, CopyListener onCopy) {
            removeAllViews();
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader);
            boolean rtl = LocaleController.isRTL;
            addView(header("Profile History", blue));
            if (!h.photos.isEmpty()) {
                addView(label("Photos · " + h.photos.size(), gray), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 6));
                android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(getContext());
                scroll.setHorizontalScrollBarEnabled(false);
                scroll.setClipChildren(false);
                scroll.setClipToPadding(false);
                LinearLayout strip = new LinearLayout(getContext());
                strip.setOrientation(HORIZONTAL);
                strip.setClipChildren(false);
                strip.setClipToPadding(false);
                strip.setPadding(0, AndroidUtilities.dp(2), 0, AndroidUtilities.dp(2));
                ArrayList<File> photoFiles = new ArrayList<>(h.photos.size());
                ArrayList<BackupImageView> photoViews = new ArrayList<>(h.photos.size());
                for (int i = 0; i < h.photos.size(); i++) {
                    Photo p = h.photos.get(i);
                    AvatarRingView ring = new AvatarRingView(getContext(), 60);
                    ring.setAccent(p.current);
                    ring.imageView.setImage(ImageLocation.getForPath(p.file.getAbsolutePath()), "128_128", (Drawable) null, null);
                    final int photoIndex = photoFiles.size();
                    photoFiles.add(p.file);
                    photoViews.add(ring.imageView);
                    ring.setOnClickListener(v -> {
                        if (onPhotoClick != null) {
                            onPhotoClick.onPhotoClick(photoFiles, photoViews, photoIndex);
                        }
                    });
                    int startMargin = i == 0 ? 0 : 6;
                    int endMargin = 6;
                    strip.addView(ring, LayoutHelper.createLinear(68, 68,
                            rtl ? endMargin : startMargin, 0,
                            rtl ? startMargin : endMargin, 0));
                }
                scroll.addView(strip, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, rtl ? Gravity.RIGHT : Gravity.LEFT));
                addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
            for (int f = 0; f < h.fields.size(); f++) {
                if (f > 0 || !h.photos.isEmpty()) {
                    View div = new View(getContext());
                    div.setBackgroundColor(Theme.multAlpha(gray, 0.14f));
                    addView(div, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 12, 0, 0));
                }
                Field field = h.fields.get(f);
                addView(label(field.title, gray), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 4));
                for (int i = 0; i < field.values.size(); i++) {
                    Value v = field.values.get(i);
                    String text = field.type == VeyraActionLog.TYPE_BIRTHDAY ? birthday(v.value) : v.value;
                    boolean empty = isEmpty(text);
                    boolean isCurrent = v.until == 0;

                    LinearLayout item = new LinearLayout(getContext());
                    item.setOrientation(VERTICAL);
                    item.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(12), AndroidUtilities.dp(8));
                    int cardBg = isCurrent ? Theme.multAlpha(blue, 0.08f) : Theme.multAlpha(gray, 0.06f);
                    if (!empty && onCopy != null) {
                        item.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(10),
                                cardBg, Theme.multAlpha(blue, 0.16f)));
                        final String copyVal = text;
                        item.setOnClickListener(view -> onCopy.onCopy(field.title, copyVal));
                    } else {
                        GradientDrawable bg = new GradientDrawable();
                        bg.setCornerRadius(AndroidUtilities.dp(10));
                        bg.setColor(cardBg);
                        item.setBackground(bg);
                    }

                    LinearLayout valRow = new LinearLayout(getContext());
                    valRow.setOrientation(HORIZONTAL);
                    valRow.setGravity(Gravity.CENTER_VERTICAL);

                    TextView valView = new TextView(getContext());
                    valView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                    valView.setTextColor(empty ? gray : black);
                    valView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
                    valView.setMaxLines(4);
                    valView.setEllipsize(TextUtils.TruncateAt.END);
                    valView.setText(Emoji.replaceEmoji(empty ? "(none)" : text, valView.getPaint().getFontMetricsInt(), false));

                    TextView badge = null;
                    if (isCurrent) {
                        badge = new TextView(getContext());
                        badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
                        badge.setTypeface(AndroidUtilities.bold());
                        badge.setTextColor(blue);
                        badge.setSingleLine(true);
                        badge.setPadding(AndroidUtilities.dp(7), AndroidUtilities.dp(2), AndroidUtilities.dp(7), AndroidUtilities.dp(2));
                        GradientDrawable pill = new GradientDrawable();
                        pill.setCornerRadius(AndroidUtilities.dp(9));
                        pill.setColor(Theme.multAlpha(blue, 0.14f));
                        badge.setBackground(pill);
                        badge.setText("Current");
                    }

                    if (rtl && badge != null) {
                        valRow.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
                        valRow.addView(valView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                    } else {
                        valRow.addView(valView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                        if (badge != null) {
                            valRow.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
                        }
                    }
                    item.addView(valRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                    TextView dateView = new TextView(getContext());
                    dateView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                    dateView.setTextColor(gray);
                    dateView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
                    dateView.setText(period(v) + (!empty && onCopy != null ? "  ·  tap to copy" : ""));
                    item.addView(dateView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

                    addView(item, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, i == 0 ? 0 : 6, 0, 0));
                }
            }
        }

        private static String period(Value v) {
            if (v.until == 0) {
                return v.since > 0 ? "Since " + fullDate(v.since) : "Current";
            }
            if (v.since == 0) {
                return "Until " + fullDate(v.until);
            }
            return fullDate(v.since) + " – " + fullDate(v.until);
        }

        private TextView header(String text, int color) {
            TextView view = new TextView(getContext());
            view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            view.setTypeface(AndroidUtilities.bold());
            view.setTextColor(color);
            view.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            view.setText(text);
            return view;
        }

        private TextView label(String text, int color) {
            TextView view = new TextView(getContext());
            view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            view.setTypeface(AndroidUtilities.bold());
            view.setTextColor(color);
            view.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            view.setText(text);
            return view;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawLine(0, getMeasuredHeight() - 1, getMeasuredWidth(), getMeasuredHeight() - 1, Theme.dividerPaint);
        }
    }

    private void appendChatMessageRows(Item item, boolean firstAfterDay, int mergedEdits, String earliestOld) {
        VeyraActionLog.Entry e = item.entry;
        String t = time(e.date);
        if (e.type == VeyraActionLog.TYPE_MESSAGE_DELETED) {
            String badge = e.extra == 1 ? "Deleted yours" : "Deleted";
            Runnable openChat = e.mid > 0 ? () -> openInChat(item) : null;
            rows.add(new ChatHeaderRow(VeyraChatHistoryHelper.COLOR_DELETED, badge, t,
                    openChat != null ? "In Chat \u203A" : null, firstAfterDay, e.date, openChat, openChat));
            byte[] blob = e.mid > 0 ? msgDeletedBlobs.get(e.mid) : null;
            if (blob == null && e.mid > 0) blob = msgStorageBlobs.get(e.mid);
            String fallback = !isEmpty(e.oldValue) ? e.oldValue : "(message unavailable)";
            rows.add(new ChatBubbleRow(item, false, true, blob, fallback, null, e.date, "del_" + e.id + "_" + e.mid));
        } else if (e.type == VeyraActionLog.TYPE_MESSAGE_EDITED) {
            ArrayList<VeyraEditHistoryManager.EditEntry> hist = e.mid > 0 ? msgEditHistories.get(e.mid) : null;
            int versions = Math.max(mergedEdits, hist != null ? hist.size() : 0);
            String badge = versions > 1 ? "Edited \u00B7 " + versions + "x" : "Edited";
            String oldText = !isEmpty(earliestOld) ? earliestOld : e.oldValue;
            byte[] curBlob = e.mid > 0 ? msgStorageBlobs.get(e.mid) : null;
            if (curBlob == null && e.mid > 0) curBlob = msgDeletedBlobs.get(e.mid);
            byte[] beforeBlob = VeyraChatHistoryHelper.findMatchingEditBlob(hist, oldText, e.date);
            final byte[] histRefBlob = curBlob != null ? curBlob : beforeBlob;
            final String editKey = e.mid > 0 ? ("mid_" + e.mid) : ("id_" + e.id);
            final boolean expanded = expandedEdits.contains(editKey);
            Runnable toggleExpand = () -> {
                if (expandedEdits.contains(editKey)) {
                    expandedEdits.remove(editKey);
                } else {
                    expandedEdits.add(editKey);
                }
                rebuild();
            };
            Runnable openHistory = e.mid > 0 ? () -> VeyraChatHistoryHelper.openEditHistory(this, currentAccount, dialogId, e.mid,
                    histRefBlob, !isEmpty(e.newValue) ? e.newValue : oldText, e.date, false) : null;
            rows.add(new ChatHeaderRow(VeyraChatHistoryHelper.COLOR_EDITED, badge, t,
                    expanded ? "Hide \u25B4" : "Original \u25BE", firstAfterDay, e.date, openHistory, toggleExpand));
            if (expanded) {
                rows.add(new ChatLabelRow(VeyraChatHistoryHelper.COLOR_BEFORE, "Before edit", null, true, e.date, null));
                rows.add(new ChatBubbleRow(item, true, false, beforeBlob,
                        !isEmpty(oldText) ? oldText : "(empty)", null, e.date, "ed_b_" + e.id + "_" + e.mid));
                rows.add(new ChatLabelRow(VeyraChatHistoryHelper.COLOR_AFTER, "After edit", null, true, e.date, null));
                rows.add(new ChatBubbleRow(item, false, false, curBlob,
                        !isEmpty(e.newValue) ? e.newValue : "(empty)", oldText, e.date, "ed_a_" + e.id + "_" + e.mid));
            } else {
                rows.add(new ChatBubbleRow(item, false, false, curBlob,
                        !isEmpty(e.newValue) ? e.newValue : "(empty)", oldText, e.date, "ed_a_" + e.id + "_" + e.mid));
                rows.add(new ChatEditPreviewRow(oldText,
                        versions > 1 ? "Compare (" + versions + ") \u25BE" : "Show bubble \u25BE",
                        e.date, toggleExpand));
            }
        } else if (e.type == VeyraActionLog.TYPE_MESSAGES_DELETED) {
            String badge = e.extra > 0 ? "Deleted " + e.extra + " messages" : "Deleted messages";
            rows.add(new ChatHeaderRow(VeyraChatHistoryHelper.COLOR_DELETED, badge, t,
                    "Archive \u203A", firstAfterDay, e.date, this::openDeletedMessages, this::openDeletedMessages));
        } else if (e.type == VeyraActionLog.TYPE_CHAT_WIPED) {
            rows.add(new ChatHeaderRow(VeyraChatHistoryHelper.COLOR_DELETED, "Chat cleared", t,
                    "Archive \u203A", firstAfterDay, e.date, this::openDeletedMessages, this::openDeletedMessages));
        } else {
            rows.add(item);
        }
    }

    private MessageObject ensureChatBubble(ChatBubbleRow br) {
        MessageObject cached = chatBubbleCache.get(br.cacheKey);
        if (cached != null) return cached;
        VeyraActionLog.Entry e = br.item.entry;
        boolean out = e.type == VeyraActionLog.TYPE_MESSAGE_DELETED && e.extra == 1;
        long sender = out ? UserConfig.getInstance(currentAccount).getClientUserId() : userId;
        int displayId = nextChatDisplayId--;
        MessageObject obj = VeyraChatHistoryHelper.buildMessageObject(
                currentAccount, dialogId, e.mid, displayId,
                br.blob, br.fallbackText, br.date, out, sender, br.markDeleted, false);
        if (!br.isBefore && !TextUtils.isEmpty(br.prevTextForDiff) && obj.messageOwner != null && !TextUtils.isEmpty(obj.messageOwner.message)) {
            VeyraChatHistoryHelper.applyDiffHighlight(obj, br.prevTextForDiff, obj.messageOwner.message);
        }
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
        if (br != null && br.item.entry.mid > 0) {
            VeyraActionLog.Entry e = br.item.entry;
            options.add(R.drawable.msg_message, "Open in Chat", () -> openInChat(br.item));
            if (e.type == VeyraActionLog.TYPE_MESSAGE_EDITED) {
                byte[] ref = msgStorageBlobs.get(e.mid);
                if (ref == null) ref = msgDeletedBlobs.get(e.mid);
                final byte[] finalRef = ref;
                options.add(R.drawable.msg_edit, "Full Edit History", () ->
                        VeyraChatHistoryHelper.openEditHistory(this, currentAccount, dialogId, e.mid,
                                finalRef, !isEmpty(e.newValue) ? e.newValue : e.oldValue, e.date, false));
            }
        }
        VeyraChatHistoryHelper.addStandardMessageActions(this, currentAccount, options, cell, textSelectionHelper, () -> {
            if (menuCell != cell) {
                clearMenuCell();
                menuCell = cell;
            }
        });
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
            if (o instanceof Item) return VIEW_ENTRY;
            if (o instanceof DeletedLink) return VIEW_LINK;
            if (o instanceof ProfileHistory) return VIEW_HISTORY;
            if (o instanceof FilterChips) return VIEW_FILTERS;
            if (o instanceof ChatTopBarRow) return VIEW_CHAT_TOP_BAR;
            if (o instanceof ChatDayRow) return VIEW_CHAT_DAY;
            if (o instanceof ChatHeaderRow) return VIEW_CHAT_HEADER;
            if (o instanceof ChatEditPreviewRow) return VIEW_CHAT_EDIT_PREVIEW;
            if (o instanceof ChatLabelRow) return VIEW_CHAT_LABEL;
            if (o instanceof ChatBubbleRow) return VIEW_CHAT_BUBBLE;
            return VIEW_DAY;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int t = holder.getItemViewType();
            return t == VIEW_ENTRY || t == VIEW_LINK || t == VIEW_CHAT_BUBBLE;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == VIEW_ENTRY) {
                view = new EntryCell(context);
                view.setBackground(Theme.getSelectorDrawable(false));
            } else if (viewType == VIEW_LINK) {
                org.telegram.ui.Cells.TextCell cell = new org.telegram.ui.Cells.TextCell(context);
                cell.setBackground(Theme.getSelectorDrawable(false));
                view = cell;
            } else if (viewType == VIEW_HISTORY) {
                view = new ProfileHistoryCell(context);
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
            } else if (viewType == VIEW_CHAT_HEADER) {
                view = new VeyraChatHistoryHelper.EventHeaderCell(context);
            } else if (viewType == VIEW_CHAT_EDIT_PREVIEW) {
                view = new VeyraChatHistoryHelper.EditPreviewCell(context);
            } else if (viewType == VIEW_CHAT_LABEL) {
                view = new VeyraChatHistoryHelper.EventLabelCell(context);
            } else if (viewType == VIEW_CHAT_BUBBLE) {
                ChatMessageCell cell = new ChatMessageCell(context, currentAccount);
                cell.setDelegate(messageDelegate);
                view = cell;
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
                Item item = (Item) o;
                ((EntryCell) holder.itemView).set(item, currentAccount, inChatState(item), VeyraActionLogActivity.this::openLoggedPhotos);
            } else if (type == VIEW_LINK) {
                org.telegram.ui.Cells.TextCell cell = (org.telegram.ui.Cells.TextCell) holder.itemView;
                cell.setBackgroundColor(isChatMessagesMode()
                        ? Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhite), 0.92f)
                        : Theme.getColor(Theme.key_windowBackgroundWhite));
                cell.setTextAndIcon("Deleted & Edited Messages in This Chat", R.drawable.msg_delete, true);
            } else if (type == VIEW_HISTORY) {
                ((ProfileHistoryCell) holder.itemView).set((ProfileHistory) o, VeyraActionLogActivity.this::openLoggedPhotos, (fieldTitle, value) -> {
                    AndroidUtilities.addToClipboard(value);
                    BulletinFactory.of(VeyraActionLogActivity.this).createCopyBulletin(fieldTitle + " copied").show();
                });
            } else if (type == VIEW_FILTERS) {
                FilterChips fc = (FilterChips) o;
                VeyraStatsViews.ChipsRow row = (VeyraStatsViews.ChipsRow) holder.itemView;
                row.setBackgroundColor(isChatMessagesMode()
                        ? Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhite), 0.90f)
                        : 0);
                row.set(fc.ids, fc.titles, fc.selected, id -> {
                    if (fc.forMessages) {
                        if (messagesSubFilter != id) {
                            messagesSubFilter = id;
                            rebuild();
                        }
                    } else {
                        if (activitySubFilter != id) {
                            activitySubFilter = id;
                            rebuild();
                        }
                    }
                });
            } else if (type == VIEW_CHAT_TOP_BAR) {
                ChatTopBarRow tb = (ChatTopBarRow) o;
                ((VeyraChatHistoryHelper.MessagesTopBarCell) holder.itemView).set(
                        tb.ids, tb.titles, tb.selected, id -> {
                            if (messagesSubFilter != id) {
                                messagesSubFilter = id;
                                rebuild();
                            }
                        }, tb.archiveLabel, tb.onOpenArchive);
            } else if (type == VIEW_CHAT_DAY) {
                ((ChatActionCell) holder.itemView).setCustomText(((ChatDayRow) o).title);
            } else if (type == VIEW_CHAT_HEADER) {
                ChatHeaderRow hr = (ChatHeaderRow) o;
                ((VeyraChatHistoryHelper.EventHeaderCell) holder.itemView).set(
                        hr.accentColor, hr.badge, hr.meta, hr.actionLabel, hr.firstAfterDay,
                        hr.onHeaderClick, hr.onActionClick);
            } else if (type == VIEW_CHAT_EDIT_PREVIEW) {
                ChatEditPreviewRow pr = (ChatEditPreviewRow) o;
                ((VeyraChatHistoryHelper.EditPreviewCell) holder.itemView).set(pr.beforeText, pr.hintLabel, pr.onToggle);
            } else if (type == VIEW_CHAT_LABEL) {
                ChatLabelRow lr = (ChatLabelRow) o;
                ((VeyraChatHistoryHelper.EventLabelCell) holder.itemView).set(lr.dotColor, lr.badge, lr.meta, lr.compact, lr.onClick);
            } else if (type == VIEW_CHAT_BUBBLE) {
                ChatBubbleRow br = (ChatBubbleRow) o;
                ChatMessageCell cell = (ChatMessageCell) holder.itemView;
                cell.isChat = false;
                cell.isMegagroup = false;
                cell.isForum = false;
                cell.setTag(br);
                MessageObject msg = ensureChatBubble(br);
                if (msg != null) {
                    cell.setMessageObject(msg, null, false, false, false);
                    cell.setHighlighted(false);
                    cell.setHighlightedText(query);
                }
            } else {
                ((DayCell) holder.itemView).set((String) o);
            }
        }
    }
}
