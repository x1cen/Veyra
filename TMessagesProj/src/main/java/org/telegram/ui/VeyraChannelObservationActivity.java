package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatActionCell;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Cells.TextSelectionHelper;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.veyra.client.VeyraActionStats;
import org.veyra.client.VeyraChannelStats;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraScope;
import org.veyra.client.VeyraUIConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

// Veyra: Observation of a channel, opened from the channel's ⋮ > Observation. Veyra logs nothing for
// channels: General analyses the channel's posts as Telegram stored them on the device (VeyraChannelStats:
// views, forwards, reactions, comments, post types, posting times). Messages renders the channel's deleted
// posts (kept by anti-delete) and edited posts (edit history) in Telegram chat-style bubbles over chat
// wallpaper (preserving entities, inline buttons and media); Settings holds this channel's switches.
public class VeyraChannelObservationActivity extends BaseFragment {

    private static final int MENU_OTHER = 1;
    private static final int MENU_SEARCH = 2;
    private static final int MENU_PERIOD = 3;
    private static final int MENU_DELETED = 4;
    private static final int MENU_SCOPES = 5;

    private static final int TAB_GENERAL = 0;
    private static final int TAB_MESSAGES = 1;
    private static final int TAB_SETTINGS = 100;

    private static final int MSG_FILTER_ALL = 0;
    private static final int MSG_FILTER_DELETED = 1;
    private static final int MSG_FILTER_EDITED = 2;

    private static final int VIEW_LINK = 0;
    private static final int VIEW_FILTERS = 1;
    private static final int VIEW_DAY = 2;
    private static final int VIEW_LABEL = 3;
    private static final int VIEW_BUBBLE = 4;
    private static final int VIEW_EMPTY = 5;
    private static final int VIEW_TOP_BAR = 6;
    private static final int VIEW_HEADER = 7;
    private static final int VIEW_EDIT_PREVIEW = 8;

    private static final int[] RANGE_IDS = {VeyraPeriodSheet.ALL, VeyraPeriodSheet.TODAY, 7, 30, 90, 365, VeyraPeriodSheet.CUSTOM};
    private static final String[] RANGE_TITLES = {"All Time", "Today", "7 Days", "30 Days", "90 Days", "1 Year", "Custom…"};

    private static final int C_RED = VeyraActionLogActivity.COLOR_RED;
    private static final int C_ORANGE = VeyraActionLogActivity.COLOR_ORANGE;
    private static final int C_BLUE = VeyraActionLogActivity.COLOR_BLUE;
    private static final int C_GREEN = VeyraActionLogActivity.COLOR_GREEN;
    private static final int C_PURPLE = VeyraActionLogActivity.COLOR_PURPLE;
    private static final int C_TEAL = VeyraActionLogActivity.COLOR_TEAL;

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

    private static final class EmptyRow {
        final String text;

        EmptyRow(String text) {
            this.text = text;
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
        final Runnable onHeaderClick;
        final Runnable onActionClick;

        ChatHeaderRow(int accentColor, String badge, String meta, String actionLabel,
                      boolean firstAfterDay, Runnable onHeaderClick, Runnable onActionClick) {
            this.accentColor = accentColor;
            this.badge = badge;
            this.meta = meta;
            this.actionLabel = actionLabel;
            this.firstAfterDay = firstAfterDay;
            this.onHeaderClick = onHeaderClick;
            this.onActionClick = onActionClick;
        }
    }

    private static final class ChatEditPreviewRow {
        final String beforeText;
        final String hintLabel;
        final Runnable onToggle;

        ChatEditPreviewRow(String beforeText, String hintLabel, Runnable onToggle) {
            this.beforeText = beforeText;
            this.hintLabel = hintLabel;
            this.onToggle = onToggle;
        }
    }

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
        final int mid;
        final int date;
        final boolean isDeleted;
        final boolean isEdited;
        final boolean isBefore;
        final byte[] blob;
        final String fallbackText;
        final String prevTextForDiff;
        final String cacheKey;

        ChatBubbleRow(int mid, int date, boolean isDeleted, boolean isEdited, boolean isBefore,
                      byte[] blob, String fallbackText, String prevTextForDiff, String cacheKey) {
            this.mid = mid;
            this.date = date;
            this.isDeleted = isDeleted;
            this.isEdited = isEdited;
            this.isBefore = isBefore;
            this.blob = blob;
            this.fallbackText = fallbackText;
            this.prevTextForDiff = prevTextForDiff;
            this.cacheKey = cacheKey;
        }
    }

    private static final class ChannelMsgEvent {
        boolean isEdited;
        boolean isDeleted;
        int mid;
        int eventTime;
        int date;
        int views;
        int editVersions;
        byte[] blob;
        byte[] prevBlob;
        String text;
        String prevText;
        int prevDate;
    }

    private final long chatId;
    private final long dialogId;
    private final Runnable onChanged;

    private VeyraLogHeader header;
    private VeyraProfileCard headerCard;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;
    private ScrollView generalScroll;
    private LinearLayout generalLayout;
    private RecyclerListView messagesListView;
    private MessagesAdapter messagesAdapter;
    private final ArrayList<Object> messageRows = new ArrayList<>();
    private TextSelectionHelper.ChatListTextSelectionHelper textSelectionHelper;
    private ChatMessageCell.ChatMessageCellDelegate messageDelegate;
    private ChatMessageCell menuCell;
    private ItemOptions menuOptions;
    private VeyraObservationSettings settingsPage;
    private ActionBarMenuItem searchItem;
    private ActionBarMenuItem otherItem;
    private ActionBarMenuItem periodItem;

    private int currentTab = TAB_GENERAL;
    private int msgSubFilter = MSG_FILTER_ALL;
    private int rangePreset = VeyraPeriodSheet.ALL;
    private int rangeFrom;
    private int rangeTo;
    private String query;
    private int generation;
    private VeyraChannelStats.Result result;
    private LinkedHashMap<Integer, int[]> editedWithHistory = new LinkedHashMap<>();
    private ArrayList<ChannelMsgEvent> channelEvents = new ArrayList<>();
    private HashMap<Integer, byte[]> allChannelBlobs = new HashMap<>();
    private final HashMap<String, MessageObject> chatBubbleCache = new HashMap<>();
    private final HashSet<Integer> expandedEdits = new HashSet<>();
    private int nextChatDisplayId = Integer.MAX_VALUE - 20;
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
        if (textSelectionHelper != null) {
            textSelectionHelper.clear(true);
        }
        super.onFragmentDestroy();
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
            other.addSubItem(MENU_DELETED, R.drawable.msg_delete, "Deleted & Edited Messages");
        }
        other.addSubItem(MENU_SCOPES, R.drawable.msg_folders, "Chat Scopes");

        headerCard = new VeyraProfileCard(context, this);
        header = new VeyraLogHeader(context, actionBar, headerCard);
        fragmentView = header.root;
        tabsCell = header.tabs;

        generalScroll = page(context);
        generalLayout = (LinearLayout) generalScroll.getChildAt(0);
        header.addPage(generalScroll);

        // Chat-style Messages page over Telegram chat wallpaper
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
                BulletinFactory.of(VeyraChannelObservationActivity.this)
                        .createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            }
        });

        messagesListView = new RecyclerListView(context) {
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
                VeyraChatHistoryHelper.drawChatWallpaper(canvas, this, true);
                super.dispatchDraw(canvas);
            }
        };
        messagesListView.setLayoutManager(VeyraLogHeader.newLayoutManager(context));
        messagesListView.setVerticalScrollBarEnabled(true);
        messagesListView.setClipToPadding(false);
        messagesListView.setPadding(0, 0, 0, AndroidUtilities.dp(20));
        messagesListView.setSelectorDrawableColor(0);
        messagesListView.setVisibility(View.GONE);
        messageDelegate = VeyraChatHistoryHelper.createDelegate(this, currentAccount, messagesListView, textSelectionHelper, this::showChatBubbleOptions);
        messagesAdapter = new MessagesAdapter(context);
        messagesListView.setAdapter(messagesAdapter);
        messagesListView.addOnScrollListener(new RecyclerView.OnScrollListener() {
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
        messagesListView.setOnItemClickListener((view, position) -> {
            if (position >= 0 && position < messageRows.size() && messageRows.get(position) instanceof DeletedLink) {
                openDeleted();
            }
        });
        messagesListView.setOnItemLongClickListener((view, position) -> {
            if (view instanceof ChatMessageCell) {
                showChatBubbleOptions((ChatMessageCell) view);
                return true;
            }
            return false;
        });
        header.addPage(messagesListView);
        View selOverlay = textSelectionHelper.getOverlayView(context);
        if (selOverlay != null) {
            if (selOverlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) selOverlay.getParent()).removeView(selOverlay);
            }
            header.pages.addView(selOverlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        }
        textSelectionHelper.setParentView(messagesListView);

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

    private static TLRPC.Message deserializeMsg(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        NativeByteBuffer buf = null;
        try {
            buf = new NativeByteBuffer(bytes.length);
            buf.writeBytes(bytes);
            buf.position(0);
            return TLRPC.Message.TLdeserialize(buf, buf.readInt32(false), false);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (buf != null) buf.reuse();
        }
    }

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
            MessagesStorage storage = getMessagesStorage();
            storage.getStorageQueue().postRunnable(() -> {
                LinkedHashMap<Integer, int[]> edited = VeyraEditHistoryManager.getEditedMessages(account, dialogId);
                HashMap<Integer, ArrayList<VeyraEditHistoryManager.EditEntry>> editHistories =
                        VeyraEditHistoryManager.loadDialogEditHistories(account, dialogId);
                HashMap<Integer, byte[]> delBlobs = VeyraDatabase.getInstance(account).loadDeletedMessageBlobs(dialogId);
                ArrayList<VeyraDatabase.KeptMessage> allKept = VeyraDatabase.getInstance(account).loadKeptMessages();

                HashMap<Integer, VeyraChannelStats.Post> postByMid = new HashMap<>();
                HashMap<Integer, byte[]> blobIndex = new HashMap<>(delBlobs);
                if (r != null) {
                    for (int i = 0; i < r.posts.size(); i++) {
                        VeyraChannelStats.Post p = r.posts.get(i);
                        postByMid.put(p.mid, p);
                        if (p.message != null) {
                            byte[] b = VeyraChatHistoryHelper.serializeMessage(p.message);
                            if (b != null) blobIndex.put(p.mid, b);
                        }
                    }
                }

                // Fetch storage blobs for any edited mids not in postByMid
                ArrayList<Integer> missingEditMids = new ArrayList<>();
                for (Integer mid : editHistories.keySet()) {
                    if (!blobIndex.containsKey(mid)) missingEditMids.add(mid);
                }
                if (!missingEditMids.isEmpty()) {
                    blobIndex.putAll(VeyraChatHistoryHelper.loadStorageBlobsForDialog(storage.getDatabase(), dialogId, missingEditMids));
                }

                ArrayList<ChannelMsgEvent> events = new ArrayList<>();
                HashSet<Integer> deletedMids = new HashSet<>();

                // 1. Kept deleted posts in this channel
                for (int i = 0; i < allKept.size(); i++) {
                    VeyraDatabase.KeptMessage k = allKept.get(i);
                    if (k.dialogId != dialogId && k.dialogId != -dialogId) continue;
                    byte[] data = k.data != null ? k.data : blobIndex.get(k.mid);
                    TLRPC.Message msg = deserializeMsg(data);
                    if (msg == null || msg instanceof TLRPC.TL_messageEmpty) continue;
                    int evTime = k.deletedAt > 0 ? k.deletedAt : (k.date > 0 ? k.date : msg.date);
                    if ((rangeFrom > 0 && evTime < rangeFrom) || (rangeTo > 0 && evTime > rangeTo)) continue;
                    deletedMids.add(k.mid);
                    ChannelMsgEvent ev = new ChannelMsgEvent();
                    ev.isDeleted = true;
                    ev.isEdited = false;
                    ev.mid = k.mid;
                    ev.eventTime = evTime;
                    ev.date = k.date > 0 ? k.date : msg.date;
                    ev.views = msg.views;
                    ev.blob = data;
                    ev.text = msg.message != null ? msg.message : "";
                    events.add(ev);
                }

                // 2. Edited posts with saved edit history
                for (Map.Entry<Integer, ArrayList<VeyraEditHistoryManager.EditEntry>> entry : editHistories.entrySet()) {
                    int mid = entry.getKey();
                    ArrayList<VeyraEditHistoryManager.EditEntry> list = entry.getValue();
                    if (list == null || list.isEmpty()) continue;
                    VeyraEditHistoryManager.EditEntry latestOld = list.get(list.size() - 1);
                    int[] meta = edited.get(mid);
                    int evTime = meta != null && meta[1] > 0 ? meta[1] : latestOld.date;
                    if ((rangeFrom > 0 && evTime < rangeFrom) || (rangeTo > 0 && evTime > rangeTo)) continue;
                    byte[] curBlob = blobIndex.get(mid);
                    VeyraChannelStats.Post p = postByMid.get(mid);
                    TLRPC.Message curMsg = p != null && p.message != null ? p.message : deserializeMsg(curBlob);
                    TLRPC.Message oldMsg = deserializeMsg(latestOld.data);

                    ChannelMsgEvent ev = new ChannelMsgEvent();
                    ev.isEdited = true;
                    ev.isDeleted = deletedMids.contains(mid);
                    ev.mid = mid;
                    ev.eventTime = evTime;
                    ev.date = curMsg != null && curMsg.date > 0 ? curMsg.date : latestOld.date;
                    ev.views = curMsg != null ? curMsg.views : 0;
                    ev.editVersions = list.size();
                    ev.blob = curBlob;
                    ev.prevBlob = latestOld.data;
                    ev.text = curMsg != null && curMsg.message != null ? curMsg.message : "";
                    ev.prevText = oldMsg != null && oldMsg.message != null ? oldMsg.message
                            : (latestOld.text != null ? latestOld.text : "");
                    ev.prevDate = latestOld.date;
                    events.add(ev);
                }

                Collections.sort(events, (a, b) -> {
                    int cmp = Integer.compare(b.eventTime, a.eventTime);
                    return cmp != 0 ? cmp : Integer.compare(b.mid, a.mid);
                });

                AndroidUtilities.runOnUIThread(() -> {
                    if (gen != generation || fragmentView == null) {
                        return;
                    }
                    editedWithHistory = edited;
                    channelEvents = events;
                    allChannelBlobs = blobIndex;
                    chatBubbleCache.clear();
                    hasMessages = antiDelete() || !events.isEmpty();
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
            if (messagesListView != null) {
                messagesListView.stopScroll();
            }
            currentTab = id;
            rebuild();
            header.resetScroll(activePage());
        }));
    }

    private View activePage() {
        return currentTab == TAB_SETTINGS ? settingsPage.view : currentTab == TAB_MESSAGES || query != null ? messagesListView : generalScroll;
    }

    private void updateMenuItems(boolean animated) {
        boolean stuck = header == null || header.isStuck();
        boolean searching = header != null ? header.isSearching() : searchItem != null && searchItem.isSearchFieldVisible();
        boolean settings = currentTab == TAB_SETTINGS;
        if (!searching) {
            VeyraLogHeader.showMenuItem(searchItem, stuck && !settings, animated);
        }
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
        messagesListView.setVisibility(list ? View.VISIBLE : View.GONE);
        settingsPage.view.setVisibility(settings ? View.VISIBLE : View.GONE);
        header.setActivePage(activePage());
        updateMenuItems(true);
        if (settings) {
            settingsPage.refresh();
        } else if (list) {
            buildMessagesList();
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

    private void openPostById(int mid, boolean tryRestoreDeleted) {
        VeyraChatHistoryHelper.openMessageInChat(this, currentAccount, dialogId, mid, tryRestoreDeleted);
    }

    private void openPost(VeyraChannelStats.Post post) {
        openPostById(post.mid, false);
    }

    private void openHistoryById(int mid, byte[] refBlob, String fallbackText, int date) {
        VeyraChatHistoryHelper.openEditHistory(this, currentAccount, dialogId, mid, refBlob, fallbackText, date, false);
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
        if (br != null && br.mid > 0) {
            options.add(R.drawable.msg_message, "Open in Channel", () -> openPostById(br.mid, br.isDeleted));
            if (br.isEdited || editedWithHistory.containsKey(br.mid)) {
                byte[] ref = allChannelBlobs.get(br.mid);
                if (ref == null) ref = br.blob;
                final byte[] finalRef = ref;
                options.add(R.drawable.msg_edit, "Full Edit History", () -> openHistoryById(br.mid, finalRef, br.fallbackText, br.date));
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

    private MessageObject ensureChannelBubble(ChatBubbleRow br) {
        MessageObject cached = chatBubbleCache.get(br.cacheKey);
        if (cached != null) return cached;
        int displayId = nextChatDisplayId--;
        MessageObject obj = VeyraChatHistoryHelper.buildMessageObject(
                currentAccount, dialogId, br.mid, displayId,
                br.blob, br.fallbackText, br.date, false, dialogId, br.isDeleted && !br.isBefore, false);
        if (!br.isBefore && !TextUtils.isEmpty(br.prevTextForDiff) && obj.messageOwner != null && !TextUtils.isEmpty(obj.messageOwner.message)) {
            VeyraChatHistoryHelper.applyDiffHighlight(obj, br.prevTextForDiff, obj.messageOwner.message);
        }
        chatBubbleCache.put(br.cacheKey, obj);
        return obj;
    }

    // ---- Messages tab (chat-style bubbles for deleted/edited posts and search results) ----

    private void buildMessagesList() {
        messageRows.clear();

        if (query != null) {
            // Search across all channel posts (stored + deleted) as real chat bubbles
            VeyraChannelStats.Result r = result;
            long lastDay = -1;
            int found = 0;
            HashSet<Integer> shownMids = new HashSet<>();
            if (r != null) {
                for (int i = 0; i < r.posts.size() && found < 250; i++) {
                    VeyraChannelStats.Post p = r.posts.get(i);
                    if (p.preview == null || !p.preview.toLowerCase().contains(query)) continue;
                    long day = VeyraActionLogActivity.dayKey(p.date);
                    boolean firstAfterDay = day != lastDay;
                    if (firstAfterDay) {
                        messageRows.add(new ChatDayRow(VeyraActionLogActivity.dayTitle(p.date)));
                        lastDay = day;
                    }
                    boolean hasEd = editedWithHistory.containsKey(p.mid);
                    StringBuilder meta = new StringBuilder(VeyraActionLogActivity.time(p.date));
                    if (p.views > 0) meta.append(" \u00B7 ").append(compact(p.views)).append(" views");
                    byte[] blob = allChannelBlobs.get(p.mid);
                    Runnable openAction = hasEd ? () -> openHistoryById(p.mid, blob, p.preview, p.date) : () -> openPost(p);
                    messageRows.add(new ChatHeaderRow(
                            hasEd ? VeyraChatHistoryHelper.COLOR_EDITED : VeyraChatHistoryHelper.COLOR_INFO,
                            hasEd ? "Edited post" : "Post",
                            meta.toString(),
                            hasEd ? "History \u203A" : "In Channel \u203A",
                            firstAfterDay,
                            openAction,
                            openAction));
                    messageRows.add(new ChatBubbleRow(p.mid, p.date, false, hasEd, false,
                            blob, p.preview, null, "ch_s_" + p.mid));
                    shownMids.add(p.mid);
                    found++;
                }
            }
            for (int i = 0; i < channelEvents.size() && found < 250; i++) {
                ChannelMsgEvent ev = channelEvents.get(i);
                if (shownMids.contains(ev.mid)) continue;
                boolean match = (ev.text != null && ev.text.toLowerCase().contains(query))
                        || (ev.prevText != null && ev.prevText.toLowerCase().contains(query));
                if (!match) continue;
                long day = VeyraActionLogActivity.dayKey(ev.eventTime);
                boolean firstAfterDay = day != lastDay;
                if (firstAfterDay) {
                    messageRows.add(new ChatDayRow(VeyraActionLogActivity.dayTitle(ev.eventTime)));
                    lastDay = day;
                }
                appendChannelEventRows(ev, firstAfterDay);
                found++;
            }
            if (found == 0) {
                messageRows.add(new EmptyRow("Nothing found."));
            }
        } else {
            int delCount = 0;
            int edCount = 0;
            for (int i = 0; i < channelEvents.size(); i++) {
                if (channelEvents.get(i).isEdited) edCount++; else delCount++;
            }
            int total = delCount + edCount;
            if (total > 0 || msgSubFilter != MSG_FILTER_ALL || antiDelete()) {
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
                messageRows.add(new ChatTopBarRow(
                        idArr,
                        titles.toArray(new String[0]),
                        msgSubFilter,
                        antiDelete() ? "Archive \u203A" : null,
                        antiDelete() ? this::openDeleted : null));
            }
            long lastDay = -1;
            int shown = 0;
            for (int i = 0; i < channelEvents.size(); i++) {
                ChannelMsgEvent ev = channelEvents.get(i);
                if (msgSubFilter == MSG_FILTER_DELETED && ev.isEdited) continue;
                if (msgSubFilter == MSG_FILTER_EDITED && !ev.isEdited) continue;
                long day = VeyraActionLogActivity.dayKey(ev.eventTime);
                boolean firstAfterDay = day != lastDay;
                if (firstAfterDay) {
                    messageRows.add(new ChatDayRow(VeyraActionLogActivity.dayTitle(ev.eventTime)));
                    lastDay = day;
                }
                appendChannelEventRows(ev, firstAfterDay);
                shown++;
            }
            if (shown == 0) {
                messageRows.add(new EmptyRow(msgSubFilter != MSG_FILTER_ALL
                        ? "Nothing matches this filter."
                        : "No deleted or edited posts kept yet.\nDeleted posts kept by Anti-Delete and edited posts with Edit History appear here."));
            }
        }

        if (messagesAdapter != null) {
            messagesAdapter.notifyDataSetChanged();
        }
    }

    private void appendChannelEventRows(ChannelMsgEvent ev, boolean firstAfterDay) {
        StringBuilder meta = new StringBuilder(VeyraActionLogActivity.time(ev.eventTime));
        if (ev.views > 0) {
            meta.append(" \u00B7 ").append(compact(ev.views)).append(" views");
        }
        if (!ev.isEdited) {
            Runnable openPost = () -> openPostById(ev.mid, true);
            messageRows.add(new ChatHeaderRow(VeyraChatHistoryHelper.COLOR_DELETED, "Deleted post",
                    meta.toString(), "In Channel \u203A", firstAfterDay, openPost, openPost));
            messageRows.add(new ChatBubbleRow(ev.mid, ev.date, true, false, false,
                    ev.blob, ev.text, null, "ch_del_" + ev.mid));
        } else {
            String badge = ev.editVersions > 1 ? "Edited \u00B7 " + ev.editVersions + "x" : "Edited post";
            if (ev.isDeleted) meta.append(" \u00B7 later deleted");
            byte[] refBlob = ev.blob != null ? ev.blob : ev.prevBlob;
            final boolean hasAfter = ev.blob != null || !TextUtils.isEmpty(ev.text);
            final boolean expanded = expandedEdits.contains(ev.mid);
            Runnable toggleExpand = () -> {
                if (expandedEdits.contains(ev.mid)) {
                    expandedEdits.remove(ev.mid);
                } else {
                    expandedEdits.add(ev.mid);
                }
                buildMessagesList();
            };
            Runnable openHistory = () -> openHistoryById(ev.mid, refBlob, !TextUtils.isEmpty(ev.text) ? ev.text : ev.prevText, ev.date);
            messageRows.add(new ChatHeaderRow(VeyraChatHistoryHelper.COLOR_EDITED, badge, meta.toString(),
                    hasAfter ? (expanded ? "Hide \u25B4" : "Original \u25BE") : "History \u203A",
                    firstAfterDay, openHistory, hasAfter ? toggleExpand : openHistory));
            if (expanded || !hasAfter) {
                messageRows.add(new ChatLabelRow(VeyraChatHistoryHelper.COLOR_BEFORE, "Before edit",
                        ev.prevDate > 0 ? VeyraActionLogActivity.time(ev.prevDate) : null, true, null));
                messageRows.add(new ChatBubbleRow(ev.mid, ev.prevDate > 0 ? ev.prevDate : ev.date, false, true, true,
                        ev.prevBlob, ev.prevText, null, "ch_ed_b_" + ev.mid));
                if (hasAfter) {
                    messageRows.add(new ChatLabelRow(VeyraChatHistoryHelper.COLOR_AFTER, "After edit", null, true, null));
                    messageRows.add(new ChatBubbleRow(ev.mid, ev.date, ev.isDeleted, true, false,
                            ev.blob, ev.text, ev.prevText, "ch_ed_a_" + ev.mid));
                }
            } else {
                messageRows.add(new ChatBubbleRow(ev.mid, ev.date, ev.isDeleted, true, false,
                        ev.blob, ev.text, ev.prevText, "ch_ed_a_" + ev.mid));
                messageRows.add(new ChatEditPreviewRow(ev.prevText,
                        ev.editVersions > 1 ? "Compare (" + ev.editVersions + ") \u25BE" : "Show bubble \u25BE",
                        toggleExpand));
            }
        }
    }

    private final class MessagesAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        MessagesAdapter(Context context) {
            this.context = context;
        }

        @Override
        public int getItemCount() {
            return messageRows.size();
        }

        @Override
        public int getItemViewType(int position) {
            Object o = messageRows.get(position);
            if (o instanceof DeletedLink) return VIEW_LINK;
            if (o instanceof FilterChips) return VIEW_FILTERS;
            if (o instanceof ChatTopBarRow) return VIEW_TOP_BAR;
            if (o instanceof ChatDayRow) return VIEW_DAY;
            if (o instanceof ChatHeaderRow) return VIEW_HEADER;
            if (o instanceof ChatEditPreviewRow) return VIEW_EDIT_PREVIEW;
            if (o instanceof ChatLabelRow) return VIEW_LABEL;
            if (o instanceof EmptyRow) return VIEW_EMPTY;
            return VIEW_BUBBLE;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int t = holder.getItemViewType();
            return t == VIEW_LINK || t == VIEW_BUBBLE;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == VIEW_LINK) {
                org.telegram.ui.Cells.TextCell cell = new org.telegram.ui.Cells.TextCell(context);
                cell.setBackgroundColor(Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhite), 0.92f));
                view = cell;
            } else if (viewType == VIEW_FILTERS) {
                VeyraStatsViews.ChipsRow row = new VeyraStatsViews.ChipsRow(context);
                row.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(6));
                row.setBackgroundColor(Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhite), 0.90f));
                view = row;
            } else if (viewType == VIEW_TOP_BAR) {
                view = new VeyraChatHistoryHelper.MessagesTopBarCell(context);
            } else if (viewType == VIEW_DAY) {
                ChatActionCell actionCell = new ChatActionCell(context);
                actionCell.setDelegate(new ChatActionCell.ChatActionCellDelegate() {});
                view = actionCell;
            } else if (viewType == VIEW_HEADER) {
                view = new VeyraChatHistoryHelper.EventHeaderCell(context);
            } else if (viewType == VIEW_EDIT_PREVIEW) {
                view = new VeyraChatHistoryHelper.EditPreviewCell(context);
            } else if (viewType == VIEW_LABEL) {
                view = new VeyraChatHistoryHelper.EventLabelCell(context);
            } else if (viewType == VIEW_EMPTY) {
                FrameLayout box = new FrameLayout(context);
                TextView tv = new TextView(context);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                tv.setGravity(Gravity.CENTER);
                tv.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(12), AndroidUtilities.dp(18), AndroidUtilities.dp(12));
                int st = Theme.getColor(Theme.key_chat_serviceText);
                tv.setTextColor(st != 0 ? st : 0xFFFFFFFF);
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(AndroidUtilities.dp(16));
                int sb = Theme.getColor(Theme.key_chat_serviceBackground);
                bg.setColor(sb != 0 ? sb : 0x88000000);
                tv.setBackground(bg);
                box.addView(tv, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 28, 36, 28, 36));
                view = box;
            } else {
                ChatMessageCell cell = new ChatMessageCell(context, currentAccount);
                cell.setDelegate(messageDelegate);
                view = cell;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Object o = messageRows.get(position);
            int type = holder.getItemViewType();
            if (type == VIEW_LINK) {
                ((org.telegram.ui.Cells.TextCell) holder.itemView).setTextAndIcon("Deleted & Edited Posts in This Channel", R.drawable.msg_delete, true);
            } else if (type == VIEW_FILTERS) {
                FilterChips fc = (FilterChips) o;
                ((VeyraStatsViews.ChipsRow) holder.itemView).set(fc.ids, fc.titles, fc.selected, id -> {
                    if (msgSubFilter != id) {
                        msgSubFilter = id;
                        buildMessagesList();
                    }
                });
            } else if (type == VIEW_TOP_BAR) {
                ChatTopBarRow tb = (ChatTopBarRow) o;
                ((VeyraChatHistoryHelper.MessagesTopBarCell) holder.itemView).set(
                        tb.ids, tb.titles, tb.selected, id -> {
                            if (msgSubFilter != id) {
                                msgSubFilter = id;
                                buildMessagesList();
                            }
                        }, tb.archiveLabel, tb.onOpenArchive);
            } else if (type == VIEW_DAY) {
                ((ChatActionCell) holder.itemView).setCustomText(((ChatDayRow) o).title);
            } else if (type == VIEW_HEADER) {
                ChatHeaderRow hr = (ChatHeaderRow) o;
                ((VeyraChatHistoryHelper.EventHeaderCell) holder.itemView).set(
                        hr.accentColor, hr.badge, hr.meta, hr.actionLabel, hr.firstAfterDay,
                        hr.onHeaderClick, hr.onActionClick);
            } else if (type == VIEW_EDIT_PREVIEW) {
                ChatEditPreviewRow pr = (ChatEditPreviewRow) o;
                ((VeyraChatHistoryHelper.EditPreviewCell) holder.itemView).set(pr.beforeText, pr.hintLabel, pr.onToggle);
            } else if (type == VIEW_LABEL) {
                ChatLabelRow lr = (ChatLabelRow) o;
                ((VeyraChatHistoryHelper.EventLabelCell) holder.itemView).set(lr.dotColor, lr.badge, lr.meta, lr.compact, lr.onClick);
            } else if (type == VIEW_EMPTY) {
                FrameLayout box = (FrameLayout) holder.itemView;
                ((TextView) box.getChildAt(0)).setText(((EmptyRow) o).text);
            } else {
                ChatBubbleRow br = (ChatBubbleRow) o;
                ChatMessageCell cell = (ChatMessageCell) holder.itemView;
                cell.isChat = false;
                cell.isMegagroup = false;
                cell.isForum = false;
                cell.setTag(br);
                MessageObject msg = ensureChannelBubble(br);
                if (msg != null) {
                    cell.setMessageObject(msg, null, false, false, false);
                    cell.setHighlighted(false);
                    cell.setHighlightedText(query);
                }
            }
        }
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
