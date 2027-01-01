package org.telegram.ui;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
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
import androidx.collection.LongSparseArray;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLObject;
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
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraProtection;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;

// Veyra: unified Deleted & Edited Messages hub rendered in Telegram Group-History / chat style.
// Shows real ChatMessageCell bubbles over chat wallpaper with sender profile avatars, full entities,
// inline keyboard buttons, media previews, Before/After edit comparison, and filters by chat type
// (Private / Groups / Channels), event type (All / Deleted / Edited), period, chat, person, and search.
public class VeyraDeletedMessagesActivity extends BaseFragment {

    public static final int EVENT_ALL = 0;
    public static final int EVENT_DELETED = 1;
    public static final int EVENT_EDITED = 2;

    private static final int MENU_OTHER = 1;
    private static final int MENU_SEARCH = 2;
    private static final int MENU_PERIOD = 3;
    private static final int MENU_BY_CHAT = 4;
    private static final int MENU_BY_PERSON = 5;
    private static final int MENU_CLEAR_FILTERS = 6;
    private static final int MENU_SETTINGS = 7;

    private static final int TAB_ALL = 0;
    private static final int TAB_PRIVATE = 1;
    private static final int TAB_GROUPS = 2;
    private static final int TAB_CHANNELS = 3;

    private static final int CHIP_CLEAR_TARGET = 100;
    private static final int CHIP_CLEAR_PERIOD = 101;

    private static final int RANGE_ALL = VeyraPeriodSheet.ALL;

    private static final int VIEW_DAY = 0;
    private static final int VIEW_BUBBLE = 1;
    private static final int VIEW_FOOTER = 2;

    static final class HistoryItem {
        boolean isDeleted;
        boolean isEdited;
        long dialogId;
        int mid;
        int eventTime;    // deletion time or latest edit logged_at
        int date;         // original message date
        boolean out;
        long senderId;
        String text;      // deleted message text OR current version text for edits
        String prevText;  // previous text (for search matching)
        String media;
        String chatName;
        String senderName;
        int kind;         // TAB_PRIVATE, TAB_GROUPS or TAB_CHANNELS
        int editVersions; // number of saved prior versions (for edited items)
        byte[] blob;      // deleted message blob OR current version blob (never an old pre-edit blob)
        byte[] fallbackBlob; // only used to display bubble if current blob is missing and no current text exists

        // Lazily built on UI thread for smooth scrolling with thousands of items.
        MessageObject primaryMsg;
    }

    private static final class FooterRow {
        final int dotColor;
        final String status;
        final String meta;
        final String actionLabel;
        final boolean isOut;
        final boolean hasAvatar;
        final Runnable onStatusClick;
        final Runnable onActionClick;

        FooterRow(int dotColor, String status, String meta, String actionLabel,
                  boolean isOut, boolean hasAvatar, Runnable onStatusClick, Runnable onActionClick) {
            this.dotColor = dotColor;
            this.status = status;
            this.meta = meta;
            this.actionLabel = actionLabel;
            this.isOut = isOut;
            this.hasAvatar = hasAvatar;
            this.onStatusClick = onStatusClick;
            this.onActionClick = onActionClick;
        }
    }

    private static final class BubbleRow {
        final HistoryItem item;

        BubbleRow(HistoryItem item) {
            this.item = item;
        }
    }

    private ArrayList<HistoryItem> all = new ArrayList<>();
    private final ArrayList<Object> rows = new ArrayList<>();
    private boolean loaded;
    private int currentTab = TAB_ALL;
    private int eventFilter = EVENT_ALL;
    private String query;
    private int rangePreset = RANGE_ALL;
    private int rangeFrom;
    private int rangeTo;
    private long filterDialogId;
    private long filterSenderId;
    private String filterName;
    private int nextDisplayId = Integer.MAX_VALUE - 10;

    private VeyraSettingsBaseActivity.TabsCell tabsCell;
    private VeyraStatsViews.ChipsRow chipsRow;
    private RecyclerListView listView;
    private HistoryAdapter adapter;
    private FrameLayout emptyContainer;
    private RadialProgressView emptyProgress;
    private TextView emptyText;

    private TextSelectionHelper.ChatListTextSelectionHelper textSelectionHelper;
    private ChatMessageCell.ChatMessageCellDelegate messageDelegate;
    private ChatMessageCell menuCell;
    private ItemOptions menuOptions;

    public VeyraDeletedMessagesActivity() {
        this(EVENT_ALL);
    }

    public VeyraDeletedMessagesActivity(int initialEventFilter) {
        this.eventFilter = initialEventFilter;
    }

    public VeyraDeletedMessagesActivity(long dialogId, String chatName) {
        this(dialogId, chatName, EVENT_ALL);
    }

    public VeyraDeletedMessagesActivity(long dialogId, String chatName, int initialEventFilter) {
        this.filterDialogId = dialogId;
        this.filterName = chatName;
        this.eventFilter = initialEventFilter;
    }

    @Override
    public boolean onFragmentCreate() {
        load();
        return super.onFragmentCreate();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (adapter != null && loaded) {
            load();
        }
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
        super.onFragmentDestroy();
        if (textSelectionHelper != null) {
            textSelectionHelper.clear(true);
        }
    }

    // ---- loading ----

    private void load() {
        final int account = currentAccount;
        MessagesStorage storage = getMessagesStorage();
        storage.getStorageQueue().postRunnable(() -> {
            ArrayList<HistoryItem> items = new ArrayList<>();
            try {
                SQLiteDatabase db = storage.getDatabase();
                HashMap<Long, TLObject> peers = new HashMap<>();
                long self = UserConfig.getInstance(account).getClientUserId();

                // 1. Kept deleted messages
                ArrayList<VeyraDatabase.KeptMessage> kept = VeyraDatabase.getInstance(account).loadKeptMessages();
                fillFromTelegramStorage(db, kept);
                HashMap<String, HistoryItem> deletedByKey = new HashMap<>();
                HashMap<String, byte[]> deletedBlobIndex = new HashMap<>();
                for (int i = 0; i < kept.size(); i++) {
                    VeyraDatabase.KeptMessage k = kept.get(i);
                    String key = k.dialogId + "_" + k.mid;
                    if (k.data != null && k.data.length > 0) {
                        deletedBlobIndex.put(key, k.data);
                    }
                    HistoryItem item = fromDeleted(account, k, peers, self);
                    if (item != null) {
                        items.add(item);
                        deletedByKey.put(key, item);
                    }
                }

                // 2. Edited messages (with saved edit versions)
                ArrayList<VeyraEditHistoryManager.AllEditSummary> edits = VeyraEditHistoryManager.loadAllEditedMessages(account, 0);
                if (!edits.isEmpty()) {
                    HashMap<String, VeyraEditHistoryManager.EditEntry> savedCurrents =
                            VeyraEditHistoryManager.loadAllLatestCurrents(account, 0);
                    LongSparseArray<ArrayList<Integer>> midsByDialog = new LongSparseArray<>();
                    for (int i = 0; i < edits.size(); i++) {
                        VeyraEditHistoryManager.AllEditSummary e = edits.get(i);
                        ArrayList<Integer> list = midsByDialog.get(e.dialogId);
                        if (list == null) {
                            midsByDialog.put(e.dialogId, list = new ArrayList<>());
                        }
                        list.add(e.messageId);
                    }
                    HashMap<String, byte[]> currentBlobs = new HashMap<>();
                    for (int a = 0; a < midsByDialog.size(); a++) {
                        long did = midsByDialog.keyAt(a);
                        HashMap<Integer, byte[]> map = VeyraChatHistoryHelper.loadStorageBlobsForDialog(db, did, midsByDialog.valueAt(a));
                        for (Map.Entry<Integer, byte[]> entry : map.entrySet()) {
                            currentBlobs.put(did + "_" + entry.getKey(), entry.getValue());
                        }
                    }
                    for (int i = 0; i < edits.size(); i++) {
                        VeyraEditHistoryManager.AllEditSummary e = edits.get(i);
                        String key = e.dialogId + "_" + e.messageId;
                        byte[] curBlob = currentBlobs.get(key);
                        if (curBlob == null) {
                            curBlob = deletedBlobIndex.get(key);
                        }
                        VeyraEditHistoryManager.EditEntry savedCur = savedCurrents.get(key);
                        if (curBlob == null && savedCur != null && savedCur.data != null) {
                            curBlob = savedCur.data;
                        }
                        HistoryItem existingDeleted = deletedByKey.get(key);
                        if (existingDeleted != null) {
                            // Merge into the existing kept deleted item so the same message never appears twice.
                            existingDeleted.isEdited = true;
                            existingDeleted.editVersions = e.versionCount;
                            existingDeleted.prevText = e.latestOldText != null ? e.latestOldText : "";
                            if (curBlob != null && existingDeleted.blob == null) {
                                existingDeleted.blob = curBlob;
                            }
                            if (e.loggedAt > existingDeleted.eventTime) {
                                existingDeleted.eventTime = e.loggedAt;
                            }
                            continue;
                        }
                        HistoryItem item = fromEdited(account, e, curBlob, savedCur, peers, self);
                        if (item != null) {
                            items.add(item);
                        }
                    }
                }

                Collections.sort(items, (a, b) -> {
                    int cmp = Integer.compare(b.eventTime, a.eventTime);
                    if (cmp != 0) return cmp;
                    cmp = Integer.compare(b.mid, a.mid);
                    if (cmp != 0) return cmp;
                    return Boolean.compare(b.isEdited, a.isEdited);
                });
            } catch (Throwable t) {
                FileLog.e(t);
            }
            AndroidUtilities.runOnUIThread(() -> {
                all = items;
                loaded = true;
                rebuild();
            });
        });
    }

    private static void fillFromTelegramStorage(SQLiteDatabase db, ArrayList<VeyraDatabase.KeptMessage> kept) {
        if (db == null) return;
        LongSparseArray<ArrayList<VeyraDatabase.KeptMessage>> missing = new LongSparseArray<>();
        for (int i = 0; i < kept.size(); i++) {
            VeyraDatabase.KeptMessage k = kept.get(i);
            if (k.data == null) {
                ArrayList<VeyraDatabase.KeptMessage> list = missing.get(k.dialogId);
                if (list == null) {
                    missing.put(k.dialogId, list = new ArrayList<>());
                }
                list.add(k);
            }
        }
        for (int a = 0; a < missing.size(); a++) {
            long did = missing.keyAt(a);
            ArrayList<VeyraDatabase.KeptMessage> list = missing.valueAt(a);
            HashMap<Integer, VeyraDatabase.KeptMessage> byMid = new HashMap<>();
            for (int i = 0; i < list.size(); i++) {
                byMid.put(list.get(i).mid, list.get(i));
            }
            ArrayList<Integer> mids = new ArrayList<>(byMid.keySet());
            for (int start = 0; start < mids.size(); start += 500) {
                String ids = TextUtils.join(",", mids.subList(start, Math.min(mids.size(), start + 500)));
                SQLiteCursor cursor = null;
                try {
                    String sql = did < 0
                            ? String.format(Locale.US, "SELECT mid, data FROM messages_v2 WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did)
                            : String.format(Locale.US, "SELECT mid, data FROM messages_v2 WHERE mid IN(%s) AND uid = %d", ids, did);
                    cursor = db.queryFinalized(sql);
                    while (cursor.next()) {
                        VeyraDatabase.KeptMessage k = byMid.get(cursor.intValue(0));
                        NativeByteBuffer data = cursor.byteBufferValue(1);
                        if (k != null && data != null) {
                            k.data = new byte[data.limit()];
                            data.readBytes(k.data, false);
                        }
                        if (data != null) data.reuse();
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    if (cursor != null) cursor.dispose();
                }
            }
        }
    }

    private static TLRPC.Message deserialize(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        NativeByteBuffer buffer = null;
        try {
            buffer = new NativeByteBuffer(bytes.length);
            buffer.writeBytes(bytes);
            buffer.position(0);
            return TLRPC.Message.TLdeserialize(buffer, buffer.readInt32(false), false);
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        } finally {
            if (buffer != null) buffer.reuse();
        }
    }

    private static HistoryItem fromDeleted(int account, VeyraDatabase.KeptMessage k, HashMap<Long, TLObject> peers, long self) {
        TLRPC.Message message = deserialize(k.data);
        if (message == null || message instanceof TLRPC.TL_messageEmpty) {
            return null;
        }
        HistoryItem item = new HistoryItem();
        item.isDeleted = true;
        item.isEdited = false;
        item.dialogId = k.dialogId;
        item.mid = k.mid;
        item.eventTime = k.deletedAt > 0 ? k.deletedAt : (k.date > 0 ? k.date : message.date);
        item.date = k.date > 0 ? k.date : message.date;
        item.out = message.out;
        item.text = message.message != null ? message.message : "";
        item.media = mediaLabel(message);
        item.blob = k.data;
        item.senderId = message.from_id != null ? MessageObject.getPeerId(message.from_id) : 0;
        if (!resolveChatAndSender(account, item, peers, self)) return null;
        return item;
    }

    private static HistoryItem fromEdited(int account, VeyraEditHistoryManager.AllEditSummary e,
                                          byte[] currentBlob, VeyraEditHistoryManager.EditEntry savedCurrent,
                                          HashMap<Long, TLObject> peers, long self) {
        TLRPC.Message curMsg = deserialize(currentBlob);
        TLRPC.Message oldMsg = deserialize(e.latestOldData);
        if (curMsg instanceof TLRPC.TL_messageEmpty) curMsg = null;
        if (oldMsg instanceof TLRPC.TL_messageEmpty) oldMsg = null;
        TLRPC.Message ref = curMsg != null ? curMsg : oldMsg;

        String prevText = oldMsg != null && oldMsg.message != null ? oldMsg.message
                : (e.latestOldText != null ? e.latestOldText : "");
        String curText = curMsg != null && curMsg.message != null ? curMsg.message
                : (savedCurrent != null && savedCurrent.text != null ? savedCurrent.text : "");
        if (curMsg == null && oldMsg == null && TextUtils.isEmpty(curText) && TextUtils.isEmpty(prevText)) {
            return null;
        }
        // Skip entries where current message matches saved version with no media change.
        if (curMsg != null && oldMsg != null && curText.equals(prevText)
                && VeyraEditHistoryManager.mediaKey(curMsg) == VeyraEditHistoryManager.mediaKey(oldMsg)
                && e.versionCount <= 1) {
            return null;
        }

        HistoryItem item = new HistoryItem();
        item.isDeleted = false;
        item.isEdited = true;
        item.dialogId = e.dialogId;
        item.mid = e.messageId;
        item.eventTime = e.loggedAt > 0 ? e.loggedAt : (curMsg != null && curMsg.edit_date > 0 ? curMsg.edit_date : e.latestOldDate);
        item.date = ref != null && ref.date > 0 ? ref.date : e.latestOldDate;
        item.out = ref != null && ref.out;
        item.text = curText;
        item.prevText = prevText;
        item.media = ref != null ? mediaLabel(ref) : null;
        item.editVersions = e.versionCount;
        item.blob = currentBlob;
        item.fallbackBlob = currentBlob == null ? e.latestOldData : null;
        item.senderId = ref != null && ref.from_id != null ? MessageObject.getPeerId(ref.from_id) : 0;
        if (!resolveChatAndSender(account, item, peers, self)) return null;
        return item;
    }

    private static boolean resolveChatAndSender(int account, HistoryItem item, HashMap<Long, TLObject> peers, long self) {
        long did = item.dialogId;
        if (DialogObject.isEncryptedDialog(did)) {
            TLRPC.EncryptedChat enc = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(did));
            TLGen_User user = enc != null ? peerUser(account, enc.user_id, peers) : null;
            item.chatName = user != null ? UserObject.getUserName(user) : "Secret Chat";
            item.kind = TAB_PRIVATE;
            if (item.senderId == 0 && enc != null) item.senderId = item.out ? self : enc.user_id;
        } else if (did > 0) {
            TLGen_User user = peerUser(account, did, peers);
            item.chatName = user != null ? UserObject.getUserName(user) : "User " + did;
            item.kind = TAB_PRIVATE;
            if (item.senderId == 0) item.senderId = item.out ? self : did;
        } else {
            TLGen_Chat chat = peerChat(account, -did, peers);
            item.chatName = chat != null ? chat.title : "Chat " + (-did);
            item.kind = chat != null && ChatObject.isChannelAndNotMegaGroup(chat) ? TAB_CHANNELS : TAB_GROUPS;
            if (item.senderId == 0) item.senderId = item.out ? self : did;
        }
        if (VeyraProtection.isProtected(account, did, item.senderId)) {
            return false;
        }
        if (item.senderId > 0) {
            TLGen_User u = peerUser(account, item.senderId, peers);
            item.senderName = item.senderId == self ? "You" : (u != null ? UserObject.getUserName(u) : "User " + item.senderId);
        } else if (item.senderId < 0) {
            TLGen_Chat c = peerChat(account, -item.senderId, peers);
            item.senderName = c != null ? c.title : item.chatName;
        }
        return true;
    }

    private static TLGen_User peerUser(int account, long uid, HashMap<Long, TLObject> peers) {
        TLObject o = peers.get(uid);
        if (o == null && !peers.containsKey(uid)) {
            o = VeyraScope.findUser(account, uid);
            peers.put(uid, o);
        }
        return o instanceof TLGen_User ? (TLGen_User) o : null;
    }

    private static TLGen_Chat peerChat(int account, long chatId, HashMap<Long, TLObject> peers) {
        TLObject o = peers.get(-chatId);
        if (o == null && !peers.containsKey(-chatId)) {
            o = VeyraScope.findChat(account, chatId);
            peers.put(-chatId, o);
        }
        return o instanceof TLGen_Chat ? (TLGen_Chat) o : null;
    }

    static String mediaLabel(TLRPC.Message message) {
        TLRPC.MessageMedia media = message.media;
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty || media instanceof TLRPC.TL_messageMediaWebPage) {
            return message.action != null ? "Service message" : null;
        }
        if (media instanceof TLRPC.TL_messageMediaPhoto) return "Photo";
        if (media instanceof TLRPC.TL_messageMediaGeo || media instanceof TLRPC.TL_messageMediaGeoLive || media instanceof TLRPC.TL_messageMediaVenue) return "Location";
        if (media instanceof TLRPC.TL_messageMediaContact) return "Contact";
        if (media instanceof TLRPC.TL_messageMediaPoll) return "Poll";
        if (media instanceof TLRPC.TL_messageMediaDice) return "Dice";
        TLRPC.Document doc = media.document;
        if (doc != null) {
            if (MessageObject.isVoiceDocument(doc)) return "Voice message";
            if (MessageObject.isRoundVideoDocument(doc)) return "Video message";
            if (MessageObject.isStickerDocument(doc) || MessageObject.isAnimatedStickerDocument(doc, true)) return "Sticker";
            if (MessageObject.isGifDocument(doc)) return "GIF";
            if (MessageObject.isVideoDocument(doc)) return "Video";
            if (MessageObject.isMusicDocument(doc)) return "Audio";
            String name = FileLoader.getDocumentFileName(doc);
            return TextUtils.isEmpty(name) ? "File" : "File: " + name;
        }
        return "Media";
    }

    // ---- filtering & rows ----

    private boolean inRange(int date) {
        if (rangePreset == RANGE_ALL) return true;
        return date >= rangeFrom && (rangeTo == 0 || date <= rangeTo);
    }

    private boolean matchesBase(HistoryItem item) {
        if (currentTab != TAB_ALL && item.kind != currentTab) return false;
        if (filterDialogId != 0 && item.dialogId != filterDialogId) return false;
        if (filterSenderId != 0 && item.senderId != filterSenderId) return false;
        if (!inRange(item.eventTime)) return false;
        if (query == null) return true;
        return (item.text != null && item.text.toLowerCase().contains(query))
                || (item.prevText != null && item.prevText.toLowerCase().contains(query))
                || (item.chatName != null && item.chatName.toLowerCase().contains(query))
                || (item.senderName != null && item.senderName.toLowerCase().contains(query))
                || (item.media != null && item.media.toLowerCase().contains(query));
    }

    private void rebuild() {
        rows.clear();
        int deletedCount = 0;
        int editedCount = 0;
        int totalVisibleBase = 0;
        ArrayList<HistoryItem> visible = new ArrayList<>();
        HashSet<Long> chats = new HashSet<>();

        for (int i = 0; i < all.size(); i++) {
            HistoryItem item = all.get(i);
            if (!matchesBase(item)) continue;
            totalVisibleBase++;
            if (item.isDeleted) deletedCount++;
            if (item.isEdited) editedCount++;
            if (eventFilter == EVENT_DELETED && !item.isDeleted) continue;
            if (eventFilter == EVENT_EDITED && !item.isEdited) continue;
            visible.add(item);
            chats.add(item.dialogId);
        }

        if (tabsCell != null) {
            tabsCell.setVisibility(filterDialogId != 0 ? View.GONE : View.VISIBLE);
        }

        if (chipsRow != null) {
            ArrayList<Integer> ids = new ArrayList<>();
            ArrayList<String> titles = new ArrayList<>();
            ids.add(EVENT_ALL);
            titles.add(totalVisibleBase > 0 ? "All \u00B7 " + totalVisibleBase : "All");
            ids.add(EVENT_DELETED);
            titles.add(deletedCount > 0 ? "Deleted \u00B7 " + deletedCount : "Deleted");
            ids.add(EVENT_EDITED);
            titles.add(editedCount > 0 ? "Edited \u00B7 " + editedCount : "Edited");
            if (filterDialogId != 0 || filterSenderId != 0) {
                ids.add(CHIP_CLEAR_TARGET);
                titles.add((filterName != null ? filterName : "Filtered") + " \u2715");
            }
            if (rangePreset != RANGE_ALL) {
                ids.add(CHIP_CLEAR_PERIOD);
                titles.add(VeyraPeriodSheet.label(rangePreset, rangeFrom, rangeTo) + " \u2715");
            }
            int[] idArr = new int[ids.size()];
            for (int i = 0; i < ids.size(); i++) idArr[i] = ids.get(i);
            chipsRow.set(idArr, titles.toArray(new String[0]), eventFilter, chipId -> {
                if (chipId == CHIP_CLEAR_TARGET) {
                    filterDialogId = 0;
                    filterSenderId = 0;
                    filterName = null;
                } else if (chipId == CHIP_CLEAR_PERIOD) {
                    rangePreset = RANGE_ALL;
                    rangeFrom = rangeTo = 0;
                } else {
                    eventFilter = chipId;
                }
                rebuild();
            });
        }

        boolean singlePrivate = filterDialogId != 0 && (filterDialogId > 0 || DialogObject.isEncryptedDialog(filterDialogId));
        long lastDay = -1;
        for (int i = 0; i < visible.size(); i++) {
            HistoryItem item = visible.get(i);
            long day = VeyraActionLogActivity.dayKey(item.eventTime);
            if (day != lastDay) {
                rows.add(VeyraActionLogActivity.dayTitle(item.eventTime));
                lastDay = day;
            }
            String time = VeyraActionLogActivity.time(item.eventTime);
            StringBuilder meta = new StringBuilder();
            if (filterDialogId == 0 && !TextUtils.isEmpty(item.chatName)) {
                meta.append(item.chatName);
            }
            if (!TextUtils.isEmpty(time)) {
                if (meta.length() > 0) meta.append(" \u00B7 ");
                meta.append(time);
            }

            rows.add(new BubbleRow(item));

            boolean hasAvatar = !singlePrivate && !item.out;
            Runnable openChat = () -> VeyraChatHistoryHelper.openMessageInChat(
                    this, currentAccount, item.dialogId, item.mid, item.isDeleted);
            if (item.isEdited) {
                String status = item.isDeleted ? "Deleted \u00B7 Edited" : "Edited";
                int dot = item.isDeleted ? VeyraChatHistoryHelper.COLOR_DELETED : VeyraChatHistoryHelper.COLOR_EDITED;
                String btnLabel = item.editVersions > 1
                        ? (item.editVersions + " edits \u203A")
                        : "1 edit \u203A";
                rows.add(new FooterRow(dot, status, meta.toString(), btnLabel,
                        item.out, hasAvatar, openChat, () -> openFullEditHistory(item)));
            } else {
                rows.add(new FooterRow(VeyraChatHistoryHelper.COLOR_DELETED, "Deleted", meta.toString(), null,
                        item.out, hasAvatar, openChat, null));
            }
        }

        if (actionBar != null) {
            actionBar.setTitle(filterName != null ? filterName : "Deleted & Edited Messages");
            StringBuilder sub = new StringBuilder();
            if (loaded) {
                if (eventFilter == EVENT_DELETED) {
                    sub.append(deletedCount == 1 ? "1 deleted" : deletedCount + " deleted");
                } else if (eventFilter == EVENT_EDITED) {
                    sub.append(editedCount == 1 ? "1 edited" : editedCount + " edited");
                } else {
                    sub.append(deletedCount).append(" deleted \u00B7 ").append(editedCount).append(" edited");
                }
                if (filterDialogId == 0 && chats.size() > 1) {
                    sub.append(" in ").append(chats.size()).append(" chats");
                }
                if (rangePreset != RANGE_ALL) {
                    sub.append(" \u2022 ").append(VeyraPeriodSheet.label(rangePreset, rangeFrom, rangeTo));
                }
            }
            actionBar.setSubtitle(sub.toString());
        }

        if (emptyContainer != null) {
            boolean isEmpty = rows.isEmpty();
            emptyContainer.setVisibility(isEmpty ? View.VISIBLE : View.GONE);
            if (!loaded) {
                emptyProgress.setVisibility(View.VISIBLE);
                emptyText.setVisibility(View.GONE);
            } else if (isEmpty) {
                emptyProgress.setVisibility(View.GONE);
                emptyText.setVisibility(View.VISIBLE);
                boolean filtered = query != null || filterDialogId != 0 || filterSenderId != 0
                        || rangePreset != RANGE_ALL || currentTab != TAB_ALL || eventFilter != EVENT_ALL;
                emptyText.setText(filtered
                        ? "Nothing matches the current filters."
                        : "No deleted or edited messages kept yet.\nMessages kept by Anti-Delete or Edit History appear here in chat style.");
            }
        }

        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private MessageObject ensureBubbleMessage(HistoryItem item) {
        if (item.primaryMsg == null) {
            int id = nextDisplayId--;
            byte[] displayBlob = item.blob != null ? item.blob
                    : (TextUtils.isEmpty(item.text) ? item.fallbackBlob : null);
            String displayText = !TextUtils.isEmpty(item.text) ? item.text : item.prevText;
            item.primaryMsg = VeyraChatHistoryHelper.buildMessageObject(
                    currentAccount, item.dialogId, item.mid, id,
                    displayBlob, displayText, item.date,
                    item.out, item.senderId, item.isDeleted, true);
        }
        return item.primaryMsg;
    }

    private void openFullEditHistory(HistoryItem item) {
        // Never pass an old pre-edit blob as Current Version; let VeyraMessageHistoryActivity
        // resolve the freshest copy from messages_v2 / VeyraDatabase / edit_current.
        VeyraChatHistoryHelper.openEditHistory(
                this, currentAccount, item.dialogId, item.mid,
                item.blob, item.text, item.date, item.out, item.senderId);
    }

    // ---- pickers & menu ----

    private void showPeriodPicker() {
        long min = 0;
        for (int i = 0; i < all.size(); i++) {
            int d = all.get(i).eventTime;
            if (d > 0 && (min == 0 || d * 1000L < min)) min = d * 1000L;
        }
        VeyraPeriodSheet.show(this, rangePreset, rangeFrom, rangeTo, min, (preset, from, to) -> {
            rangePreset = preset;
            rangeFrom = from;
            rangeTo = to;
            rebuild();
        });
    }

    private void showFilterPicker(boolean bySender) {
        if (getParentActivity() == null || all.isEmpty()) return;
        HashMap<Long, int[]> counts = new HashMap<>();
        HashMap<Long, String> names = new HashMap<>();
        for (int i = 0; i < all.size(); i++) {
            HistoryItem item = all.get(i);
            long key = bySender ? item.senderId : item.dialogId;
            if (key == 0) continue;
            int[] c = counts.get(key);
            if (c == null) counts.put(key, c = new int[1]);
            c[0]++;
            names.put(key, bySender ? item.senderName : item.chatName);
        }
        ArrayList<Map.Entry<Long, int[]>> entries = new ArrayList<>(counts.entrySet());
        Collections.sort(entries, (a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]));
        ArrayList<VeyraMemberPicker.PeerOption> options = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            Map.Entry<Long, int[]> e = entries.get(i);
            String name = names.get(e.getKey());
            options.add(new VeyraMemberPicker.PeerOption(
                    e.getKey(),
                    bySender,
                    TextUtils.isEmpty(name) ? String.valueOf(e.getKey()) : name,
                    e.getValue()[0]));
        }
        VeyraMemberPicker.showPeerPicker(
                this,
                bySender ? "Filter by Person" : "Filter by Chat",
                bySender ? "Everyone" : "All Chats",
                bySender ? "Search people" : "Search chats",
                bySender ? filterSenderId : filterDialogId,
                options,
                (id, name) -> {
                    if (id == 0) {
                        if (bySender) filterSenderId = 0; else filterDialogId = 0;
                        filterName = null;
                    } else {
                        if (bySender) {
                            filterSenderId = id;
                            filterDialogId = 0;
                        } else {
                            filterDialogId = id;
                            filterSenderId = 0;
                        }
                        filterName = name;
                    }
                    rebuild();
                });
    }

    private void clearMenuCell() {
        if (menuCell != null) {
            menuCell.setDrawSelectionBackground(false);
            menuCell = null;
        }
    }

    private HistoryItem findItemForCell(ChatMessageCell cell) {
        if (cell == null) return null;
        Object tag = cell.getTag();
        if (tag instanceof HistoryItem) {
            return (HistoryItem) tag;
        }
        MessageObject msg = cell.getMessageObject();
        if (msg == null) return null;
        for (int i = 0; i < all.size(); i++) {
            HistoryItem it = all.get(i);
            if (it.primaryMsg == msg) return it;
        }
        return null;
    }

    private void showBubbleOptions(ChatMessageCell cell) {
        if (getParentActivity() == null || cell == null || cell.getMessageObject() == null || menuOptions != null) {
            return;
        }
        if (textSelectionHelper != null && textSelectionHelper.isInSelectionMode()) {
            textSelectionHelper.clear();
        }
        clearMenuCell();
        HistoryItem item = findItemForCell(cell);
        ItemOptions options = ItemOptions.makeOptions(this, cell);

        if (item != null) {
            options.add(R.drawable.msg_message, "Open in Chat", () ->
                    VeyraChatHistoryHelper.openMessageInChat(this, currentAccount, item.dialogId, item.mid, item.isDeleted));
            if (item.isEdited) {
                options.add(R.drawable.msg_edit, "Edit History", () -> openFullEditHistory(item));
            }
        }

        VeyraChatHistoryHelper.addStandardMessageActions(this, currentAccount, options, cell, textSelectionHelper, () -> {
            if (menuCell != cell) {
                clearMenuCell();
                menuCell = cell;
            }
        });

        if (item != null) {
            if (item.senderId != 0) {
                options.add(R.drawable.msg_openprofile, "Open Profile", () ->
                        VeyraChatHistoryHelper.openPeerProfile(this, item.senderId));
            }
            if (filterDialogId != item.dialogId) {
                options.add(R.drawable.msg_discussion, "Only This Chat", () -> {
                    filterDialogId = item.dialogId;
                    filterSenderId = 0;
                    filterName = item.chatName;
                    rebuild();
                });
            }
            if (item.senderId != 0 && filterSenderId != item.senderId && item.kind == TAB_GROUPS) {
                options.add(R.drawable.msg_openprofile, "Only This Person", () -> {
                    filterSenderId = item.senderId;
                    filterDialogId = 0;
                    filterName = item.senderName;
                    rebuild();
                });
            }
            if (item.isDeleted) {
                options.add(R.drawable.msg_delete, "Delete for Good", true, () -> confirmDeleteKept(item));
            }
            if (item.isEdited) {
                options.add(R.drawable.msg_delete, "Clear Edit History", true, () -> confirmClearEditHistory(item));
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

    private void confirmDeleteKept(HistoryItem item) {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("Delete for Good");
        builder.setMessage("Remove this kept message from this device? It will also be removed from the chat and can't be restored.");
        builder.setPositiveButton(LocaleController.getString(R.string.Delete), (dialog, which) -> {
            LongSparseArray<ArrayList<Integer>> subset = new LongSparseArray<>();
            ArrayList<Integer> mids = new ArrayList<>();
            mids.add(item.mid);
            subset.put(item.dialogId, mids);
            item.isDeleted = false;
            item.primaryMsg = null;
            if (!item.isEdited) {
                all.remove(item);
            }
            rebuild();
            VeyraDatabase.purgeKeptMessages(currentAccount, subset, null);
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        showDialog(dialog);
        dialog.redPositive();
    }

    private void confirmClearEditHistory(HistoryItem item) {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("Clear Edit History");
        builder.setMessage("Remove all saved earlier versions of this message from this device?");
        builder.setPositiveButton(LocaleController.getString(R.string.Clear), (dialog, which) -> {
            item.isEdited = false;
            item.editVersions = 0;
            if (!item.isDeleted) {
                all.remove(item);
            }
            rebuild();
            final int account = currentAccount;
            getMessagesStorage().getStorageQueue().postRunnable(() ->
                    VeyraEditHistoryManager.deleteHistory(account, item.dialogId, item.mid));
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        showDialog(dialog);
        dialog.redPositive();
    }

    // ---- view ----

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(filterName != null ? filterName : "Deleted & Edited Messages");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_PERIOD) {
                    showPeriodPicker();
                } else if (id == MENU_BY_CHAT || id == MENU_BY_PERSON) {
                    showFilterPicker(id == MENU_BY_PERSON);
                } else if (id == MENU_CLEAR_FILTERS) {
                    filterDialogId = 0;
                    filterSenderId = 0;
                    filterName = null;
                    rangePreset = RANGE_ALL;
                    rangeFrom = rangeTo = 0;
                    currentTab = TAB_ALL;
                    eventFilter = EVENT_ALL;
                    rebuild();
                } else if (id == MENU_SETTINGS) {
                    presentFragment(new VeyraSettingsActivity(VeyraSettingsActivity.SECTION_HISTORY));
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search)
                .setIsSearchField(true)
                .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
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
        searchItem.setSearchFieldHint("Search messages, chats, people");
        menu.addItem(MENU_PERIOD, R.drawable.msg_calendar2).setContentDescription("Period");
        ActionBarMenuItem other = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        other.addSubItem(MENU_BY_CHAT, R.drawable.msg_discussion, "Filter by Chat");
        other.addSubItem(MENU_BY_PERSON, R.drawable.msg_openprofile, "Filter by Person");
        other.addSubItem(MENU_CLEAR_FILTERS, R.drawable.msg_clear, "Clear Filters");
        other.addSubItem(MENU_SETTINGS, R.drawable.msg_settings, "History Settings");

        hasOwnBackground = true;
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        fragmentView = root;

        // Top filter header (Chat Type tabs + Event Type chips)
        LinearLayout filterBar = new LinearLayout(context);
        filterBar.setOrientation(LinearLayout.VERTICAL);
        filterBar.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        tabsCell = new VeyraSettingsBaseActivity.TabsCell(context);
        tabsCell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        tabsCell.set(VeyraSettingsRow.tabs(
                new int[]{TAB_ALL, TAB_PRIVATE, TAB_GROUPS, TAB_CHANNELS},
                new String[]{"All", "Private", "Groups", "Channels"},
                currentTab,
                id -> {
                    currentTab = id;
                    rebuild();
                }));
        filterBar.addView(tabsCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));

        chipsRow = new VeyraStatsViews.ChipsRow(context);
        chipsRow.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(8));
        filterBar.addView(chipsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        View divider = new View(context);
        divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
        filterBar.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

        root.addView(filterBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Telegram chat-wallpaper area with ChatMessageCell feed + TextSelection overlay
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
                BulletinFactory.of(VeyraDeletedMessagesActivity.this)
                        .createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            }
        });

        SizeNotifierFrameLayout chatCanvas = VeyraChatHistoryHelper.createWallpaperLayout(context, textSelectionHelper);
        root.addView(chatCanvas, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        listView = new RecyclerListView(context) {
            @Override
            public boolean drawChild(android.graphics.Canvas canvas, View child, long drawingTime) {
                boolean result = super.drawChild(canvas, child, drawingTime);
                VeyraChatHistoryHelper.drawMessageAvatar(canvas, child);
                return result;
            }
        };
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(true);
        listView.setClipToPadding(false);
        listView.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(20));
        listView.setSelectorDrawableColor(0);

        messageDelegate = VeyraChatHistoryHelper.createDelegate(this, currentAccount, listView, textSelectionHelper, this::showBubbleOptions);
        adapter = new HistoryAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemLongClickListener((view, position) -> {
            if (view instanceof ChatMessageCell) {
                showBubbleOptions((ChatMessageCell) view);
                return true;
            }
            return false;
        });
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
        chatCanvas.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        // Frosted empty / loading state centered over chat wallpaper
        emptyContainer = new FrameLayout(context);
        emptyProgress = new RadialProgressView(context);
        emptyContainer.addView(emptyProgress, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

        emptyText = new TextView(context);
        emptyText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(12), AndroidUtilities.dp(18), AndroidUtilities.dp(12));
        int serviceText = Theme.getColor(Theme.key_chat_serviceText);
        emptyText.setTextColor(serviceText != 0 ? serviceText : 0xFFFFFFFF);
        GradientDrawable emptyBg = new GradientDrawable();
        emptyBg.setCornerRadius(AndroidUtilities.dp(16));
        int serviceBg = Theme.getColor(Theme.key_chat_serviceBackground);
        emptyBg.setColor(serviceBg != 0 ? serviceBg : 0x88000000);
        emptyText.setBackground(emptyBg);
        emptyContainer.addView(emptyText, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 32, 0, 32, 0));
        chatCanvas.addView(emptyContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        View overlay = textSelectionHelper.getOverlayView(context);
        if (overlay != null) {
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
            chatCanvas.addView(overlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        }
        textSelectionHelper.setParentView(listView);

        rebuild();
        return fragmentView;
    }

    // ---- adapter ----

    private final class HistoryAdapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public int getItemViewType(int position) {
            Object row = rows.get(position);
            if (row instanceof String) return VIEW_DAY;
            if (row instanceof FooterRow) return VIEW_FOOTER;
            return VIEW_BUBBLE;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == VIEW_BUBBLE;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            View view;
            if (viewType == VIEW_DAY) {
                ChatActionCell actionCell = new ChatActionCell(context);
                actionCell.setDelegate(new ChatActionCell.ChatActionCellDelegate() {});
                view = actionCell;
            } else if (viewType == VIEW_FOOTER) {
                view = new VeyraChatHistoryHelper.MessageFooterCell(context);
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
            Object row = rows.get(position);
            int type = holder.getItemViewType();
            if (type == VIEW_DAY) {
                ((ChatActionCell) holder.itemView).setCustomText((String) row);
            } else if (type == VIEW_FOOTER) {
                FooterRow fr = (FooterRow) row;
                ((VeyraChatHistoryHelper.MessageFooterCell) holder.itemView).set(
                        fr.dotColor, fr.status, fr.meta, fr.actionLabel,
                        fr.isOut, fr.hasAvatar, fr.onStatusClick, fr.onActionClick);
            } else {
                BubbleRow br = (BubbleRow) row;
                ChatMessageCell cell = (ChatMessageCell) holder.itemView;
                boolean singlePrivate = filterDialogId != 0 && (filterDialogId > 0 || DialogObject.isEncryptedDialog(filterDialogId));
                // Show sender profile avatar beside incoming bubbles in multi-chat or group views, not in a single 1-on-1 chat.
                cell.isChat = !singlePrivate;
                cell.isMegagroup = false;
                cell.isForum = false;
                cell.setTag(br.item);
                MessageObject msg = ensureBubbleMessage(br.item);
                if (msg != null) {
                    msg.forceAvatar = !singlePrivate && !msg.isOutOwner();
                    cell.setMessageObject(msg, null, false, false, false);
                    cell.setHighlighted(false);
                    cell.setHighlightedText(query);
                }
            }
        }
    }
}
