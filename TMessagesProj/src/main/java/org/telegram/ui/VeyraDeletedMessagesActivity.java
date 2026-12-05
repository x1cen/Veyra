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
import androidx.collection.LongSparseArray;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.veyra.client.VeyraActionStats;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;

// Veyra: every message kept by anti-delete, from every chat, in one list (Settings > Message History >
// All Deleted Messages). Newest deletion first, grouped by the day it was deleted. Tabs by chat type,
// search over text, chat and sender, a period, and filters for one chat or one person. Tapping opens the
// message in its chat; long-press copies it, filters by it or deletes it for good.
public class VeyraDeletedMessagesActivity extends BaseFragment {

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

    private static final int RANGE_ALL = 0;
    private static final int RANGE_TODAY = 1;
    private static final int RANGE_7 = 2;
    private static final int RANGE_30 = 3;
    private static final int RANGE_CUSTOM = 4;
    private static final int[] RANGE_IDS = {RANGE_ALL, RANGE_TODAY, RANGE_7, RANGE_30, RANGE_CUSTOM};
    private static final String[] RANGE_TITLES = {"All Time", "Today", "Last 7 Days", "Last 30 Days", "Custom Period…"};
    private static final long FIRST_DAY_MS = 1376438400000L;

    private static final int VIEW_HEADER = 0;
    private static final int VIEW_ITEM = 1;

    // One kept message, resolved off the UI thread.
    static final class Item {
        long dialogId;
        int mid;
        int deletedAt;
        int date;
        boolean out;
        long senderId;
        String text;      // message text or caption
        String media;     // "Photo", "Voice message", ... or null
        String chatName;
        String senderName;
        TLObject chatPeer; // TLRPC.User or TLRPC.Chat of the chat
        TLObject senderPeer; // who sent it (the row's avatar), or null
        int kind;          // TAB_PRIVATE, TAB_GROUPS or TAB_CHANNELS
        boolean inChat = true; // false: only Veyra's copy is left (Telegram reloaded the chat's history)
    }

    private ArrayList<Item> all = new ArrayList<>();
    private final ArrayList<Object> rows = new ArrayList<>();
    private boolean loaded;
    private int currentTab = TAB_ALL;
    private String query;
    private int rangePreset = RANGE_ALL;
    private int rangeFrom;
    private int rangeTo;
    private long filterDialogId;
    private long filterSenderId;
    private String filterName;

    private RecyclerListView listView;
    private ListAdapter adapter;
    private EmptyTextProgressView emptyView;

    public VeyraDeletedMessagesActivity() {
    }

    // Opened from Veyra in This Chat: only this chat's kept messages (the filter can be cleared as usual).
    public VeyraDeletedMessagesActivity(long dialogId, String chatName) {
        filterDialogId = dialogId;
        filterName = chatName;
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

    // ---- loading ----

    private void load() {
        final int account = currentAccount;
        MessagesStorage storage = getMessagesStorage();
        storage.getStorageQueue().postRunnable(() -> {
            ArrayList<Item> items = new ArrayList<>();
            try {
                ArrayList<VeyraDatabase.KeptMessage> kept = VeyraDatabase.getInstance(account).loadKeptMessages();
                fillFromTelegramStorage(storage.getDatabase(), kept);
                HashMap<Long, TLObject> peers = new HashMap<>();
                long self = UserConfig.getInstance(account).getClientUserId();
                HashSet<String> inChat = findInTelegramStorage(storage.getDatabase(), kept);
                for (int i = 0; i < kept.size(); i++) {
                    Item item = toItem(account, kept.get(i), peers, self);
                    if (item != null) {
                        item.inChat = inChat == null || inChat.contains(item.dialogId + "_" + item.mid);
                        items.add(item);
                    }
                }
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

    // Kept messages Telegram's storage still has, so the chat can show them ("<dialogId>_<mid>"; null on error).
    // Telegram drops a group's or channel's stored history when it reloads it (channelDifferenceTooLong); the
    // messages kept before that are then only in Veyra's copy.
    private static HashSet<String> findInTelegramStorage(SQLiteDatabase db, ArrayList<VeyraDatabase.KeptMessage> kept) {
        if (db == null) {
            return null;
        }
        LongSparseArray<ArrayList<Integer>> byDialog = new LongSparseArray<>();
        for (int i = 0; i < kept.size(); i++) {
            VeyraDatabase.KeptMessage k = kept.get(i);
            ArrayList<Integer> list = byDialog.get(k.dialogId);
            if (list == null) {
                byDialog.put(k.dialogId, list = new ArrayList<>());
            }
            list.add(k.mid);
        }
        HashSet<String> found = new HashSet<>();
        SQLiteCursor cursor = null;
        try {
            for (int a = 0; a < byDialog.size(); a++) {
                long did = byDialog.keyAt(a);
                ArrayList<Integer> mids = byDialog.valueAt(a);
                for (int start = 0; start < mids.size(); start += 500) {
                    String ids = TextUtils.join(",", mids.subList(start, Math.min(mids.size(), start + 500)));
                    // Both signs, as in fillFromTelegramStorage: older rows may store a channel's id unsigned.
                    cursor = db.queryFinalized(String.format(Locale.US, "SELECT mid FROM messages_v2 WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did));
                    while (cursor.next()) {
                        found.add(did + "_" + cursor.intValue(0));
                    }
                    cursor.dispose();
                    cursor = null;
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        } finally {
            if (cursor != null) cursor.dispose();
        }
        return found;
    }

    // Kept messages whose copy is only in Telegram's storage (messages_v2).
    private static void fillFromTelegramStorage(SQLiteDatabase db, ArrayList<VeyraDatabase.KeptMessage> kept) {
        if (db == null) {
            return;
        }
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
                    cursor = db.queryFinalized(String.format(Locale.US, "SELECT mid, data FROM messages_v2 WHERE mid IN(%s) AND (uid = %d OR uid = %d)", ids, did, -did));
                    while (cursor.next()) {
                        VeyraDatabase.KeptMessage k = byMid.get(cursor.intValue(0));
                        NativeByteBuffer data = cursor.byteBufferValue(1);
                        if (k != null && data != null) {
                            k.data = new byte[data.limit()];
                            data.readBytes(k.data, false);
                        }
                        if (data != null) {
                            data.reuse();
                        }
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    if (cursor != null) cursor.dispose();
                }
            }
        }
    }

    private static Item toItem(int account, VeyraDatabase.KeptMessage k, HashMap<Long, TLObject> peers, long self) {
        Item item = new Item();
        item.dialogId = k.dialogId;
        item.mid = k.mid;
        item.deletedAt = k.deletedAt;
        item.date = k.date;
        TLRPC.Message message = null;
        if (k.data != null && k.data.length > 0) {
            NativeByteBuffer buffer = null;
            try {
                buffer = new NativeByteBuffer(k.data.length);
                buffer.writeBytes(k.data);
                buffer.position(0);
                message = TLRPC.Message.TLdeserialize(buffer, buffer.readInt32(false), false);
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                if (buffer != null) buffer.reuse();
            }
        }
        if (message == null || message instanceof TLRPC.TL_messageEmpty) {
            // Anti-delete also remembers ids of deleted messages that never reached this device (a
            // deletion in a group whose history wasn't loaded). Nothing of them is kept, so they're not listed.
            return null;
        }
        if (item.date == 0) item.date = message.date;
        item.out = message.out;
        item.text = message.message;
        item.media = mediaLabel(message);
        item.senderId = message.from_id != null ? MessageObject.getPeerId(message.from_id) : 0;
        long did = k.dialogId;
        if (DialogObject.isEncryptedDialog(did)) {
            TLRPC.EncryptedChat enc = org.telegram.messenger.MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(did));
            TLRPC.User user = enc != null ? peerUser(account, enc.user_id, peers) : null;
            item.chatPeer = user;
            item.chatName = user != null ? UserObject.getUserName(user) : "Secret Chat";
            item.kind = TAB_PRIVATE;
            if (item.senderId == 0 && enc != null) item.senderId = item.out ? self : enc.user_id;
        } else if (did > 0) {
            TLRPC.User user = peerUser(account, did, peers);
            item.chatPeer = user;
            item.chatName = user != null ? UserObject.getUserName(user) : "User " + did;
            item.kind = TAB_PRIVATE;
            if (item.senderId == 0) item.senderId = item.out ? self : did;
        } else {
            TLRPC.Chat chat = peerChat(account, -did, peers);
            item.chatPeer = chat;
            item.chatName = chat != null ? chat.title : "Chat " + (-did);
            item.kind = chat != null && org.telegram.messenger.ChatObject.isChannelAndNotMegaGroup(chat) ? TAB_CHANNELS : TAB_GROUPS;
            if (item.senderId == 0) item.senderId = item.out ? self : did;
        }
        if (item.senderId > 0) {
            TLRPC.User u = peerUser(account, item.senderId, peers);
            item.senderPeer = u;
            item.senderName = item.senderId == self ? "You" : u != null ? UserObject.getUserName(u) : "User " + item.senderId;
        } else if (item.senderId < 0) {
            TLRPC.Chat c = peerChat(account, -item.senderId, peers);
            item.senderPeer = c;
            item.senderName = c != null ? c.title : item.chatName;
        }
        if (item.text == null) item.text = "";
        return item;
    }

    private static TLRPC.User peerUser(int account, long uid, HashMap<Long, TLObject> peers) {
        TLObject o = peers.get(uid);
        if (o == null && !peers.containsKey(uid)) {
            o = VeyraScope.findUser(account, uid);
            peers.put(uid, o);
        }
        return o instanceof TLRPC.User ? (TLRPC.User) o : null;
    }

    private static TLRPC.Chat peerChat(int account, long chatId, HashMap<Long, TLObject> peers) {
        TLObject o = peers.get(-chatId);
        if (o == null && !peers.containsKey(-chatId)) {
            o = VeyraScope.findChat(account, chatId);
            peers.put(-chatId, o);
        }
        return o instanceof TLRPC.Chat ? (TLRPC.Chat) o : null;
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

    // ---- filtering ----

    private boolean inRange(int date) {
        if (rangePreset == RANGE_ALL) return true;
        return date >= rangeFrom && (rangeTo == 0 || date < rangeTo);
    }

    private boolean matches(Item item) {
        if (currentTab != TAB_ALL && item.kind != currentTab) return false;
        if (filterDialogId != 0 && item.dialogId != filterDialogId) return false;
        if (filterSenderId != 0 && item.senderId != filterSenderId) return false;
        if (!inRange(item.deletedAt)) return false;
        if (query == null) return true;
        return item.text.toLowerCase().contains(query)
                || item.chatName != null && item.chatName.toLowerCase().contains(query)
                || item.senderName != null && item.senderName.toLowerCase().contains(query)
                || item.media != null && item.media.toLowerCase().contains(query);
    }

    private ArrayList<Item> visible() {
        ArrayList<Item> list = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            if (matches(all.get(i))) list.add(all.get(i));
        }
        return list;
    }

    private void rebuild() {
        rows.clear();
        ArrayList<Item> list = visible();
        long lastDay = -1;
        HashMap<Long, Boolean> chats = new HashMap<>();
        for (int i = 0; i < list.size(); i++) {
            Item item = list.get(i);
            long day = VeyraActionLogActivity.dayKey(item.deletedAt);
            if (day != lastDay) {
                rows.add(VeyraActionLogActivity.dayTitle(item.deletedAt));
                lastDay = day;
            }
            rows.add(item);
            chats.put(item.dialogId, Boolean.TRUE);
        }
        if (actionBar != null) {
            // A chat or person filter becomes the title; the subtitle only counts.
            actionBar.setTitle(filterName != null ? filterName : "Deleted Messages");
            StringBuilder sub = new StringBuilder();
            if (loaded) {
                sub.append(list.size() == 1 ? "1 deleted message" : list.size() + " deleted messages");
                if (filterDialogId == 0 && chats.size() > 1) sub.append(" in ").append(chats.size()).append(" chats");
                if (rangePreset != RANGE_ALL) sub.append(" • ").append(rangeTitle());
            }
            actionBar.setSubtitle(sub.toString());
        }
        if (emptyView != null) {
            if (!loaded) {
                emptyView.showProgress();
            } else {
                emptyView.showTextView();
                boolean filtered = query != null || filterDialogId != 0 || filterSenderId != 0 || rangePreset != RANGE_ALL || currentTab != TAB_ALL;
                emptyView.setText(filtered ? "Nothing found." : "No deleted messages kept yet.\nMessages others delete in chats where Keep Deleted Messages is on show up here.");
            }
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    // Just the time when it was sent the day it was deleted, else the day and time.
    private static String sentText(int sent, int deleted) {
        String time = VeyraActionLogActivity.time(sent);
        if (VeyraActionLogActivity.dayKey(sent) == VeyraActionLogActivity.dayKey(deleted)) {
            return time;
        }
        long now = System.currentTimeMillis();
        java.util.Calendar a = java.util.Calendar.getInstance();
        a.setTimeInMillis(sent * 1000L);
        java.util.Calendar b = java.util.Calendar.getInstance();
        b.setTimeInMillis(now);
        String day = a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR)
                ? LocaleController.getInstance().getFormatterDayMonth().format(sent * 1000L)
                : LocaleController.getInstance().getFormatterYear().format(sent * 1000L);
        return day + ", " + time;
    }

    private String rangeTitle() {
        if (rangePreset == RANGE_CUSTOM) {
            return VeyraActionLogActivity.fullDate(rangeFrom) + " – " + VeyraActionLogActivity.fullDate(Math.max(rangeFrom, rangeTo - 1));
        }
        for (int i = 0; i < RANGE_IDS.length; i++) {
            if (RANGE_IDS[i] == rangePreset) return RANGE_TITLES[i];
        }
        return "";
    }

    private void setPreset(int preset) {
        int now = (int) (System.currentTimeMillis() / 1000L);
        int today = (int) VeyraActionStats.dayStart(now);
        rangePreset = preset;
        rangeTo = 0;
        switch (preset) {
            case RANGE_TODAY: rangeFrom = today; break;
            case RANGE_7: rangeFrom = today - 6 * 86400; break;
            case RANGE_30: rangeFrom = today - 29 * 86400; break;
            default: rangeFrom = 0; break;
        }
        rebuild();
    }

    private void showPeriodPicker() {
        if (getParentActivity() == null) return;
        CharSequence[] items = new CharSequence[RANGE_TITLES.length];
        for (int i = 0; i < items.length; i++) {
            items[i] = (RANGE_IDS[i] == rangePreset ? "✓  " : "") + RANGE_TITLES[i];
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Deleted During");
        builder.setItems(items, (dialog, which) -> {
            if (RANGE_IDS[which] == RANGE_CUSTOM) {
                int now = (int) (System.currentTimeMillis() / 1000L);
                int from = rangePreset == RANGE_CUSTOM ? rangeFrom : (int) VeyraActionStats.dayStart(now - 29 * 86400);
                int to = rangePreset == RANGE_CUSTOM && rangeTo > 0 ? rangeTo - 86400 : (int) VeyraActionStats.dayStart(now);
                showCustomRange(from, to);
            } else {
                setPreset(RANGE_IDS[which]);
            }
        });
        showDialog(builder.create());
    }

    private void showCustomRange(int fromDay, int toDay) {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Custom Period");
        builder.setItems(new CharSequence[]{"From:  " + VeyraActionLogActivity.fullDate(fromDay), "To:  " + VeyraActionLogActivity.fullDate(toDay)}, (dialog, which) -> {
            org.telegram.ui.ActionBar.BottomSheet.Builder picker = AlertsCreator.createCalendarPickerDialog(getParentActivity(),
                    which == 0 ? FIRST_DAY_MS : fromDay * 1000L,
                    day -> AndroidUtilities.runOnUIThread(() -> showCustomRange(which == 0 ? day : fromDay, which == 0 ? Math.max(day, toDay) : day), 200),
                    null);
            if (picker != null) {
                showDialog(picker.create());
            }
        });
        builder.setPositiveButton("Apply", (dialog, which) -> {
            rangePreset = RANGE_CUSTOM;
            rangeFrom = fromDay;
            rangeTo = toDay + 86400;
            rebuild();
        });
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }

    // A list of the chats (or senders) with their counts, most first.
    private void showFilterPicker(boolean bySender) {
        if (getParentActivity() == null || all.isEmpty()) return;
        HashMap<Long, int[]> counts = new HashMap<>();
        HashMap<Long, String> names = new HashMap<>();
        for (int i = 0; i < all.size(); i++) {
            Item item = all.get(i);
            long key = bySender ? item.senderId : item.dialogId;
            if (key == 0) continue;
            int[] c = counts.get(key);
            if (c == null) counts.put(key, c = new int[1]);
            c[0]++;
            names.put(key, bySender ? item.senderName : item.chatName);
        }
        ArrayList<Map.Entry<Long, int[]>> entries = new ArrayList<>(counts.entrySet());
        java.util.Collections.sort(entries, (a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]));
        CharSequence[] items = new CharSequence[entries.size() + 1];
        items[0] = bySender ? "Everyone" : "All Chats";
        for (int i = 0; i < entries.size(); i++) {
            Map.Entry<Long, int[]> e = entries.get(i);
            String name = names.get(e.getKey());
            items[i + 1] = (TextUtils.isEmpty(name) ? String.valueOf(e.getKey()) : name) + "  (" + e.getValue()[0] + ")";
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(bySender ? "Deleted Messages Of" : "Deleted Messages In");
        builder.setItems(items, (dialog, which) -> {
            if (which == 0) {
                if (bySender) filterSenderId = 0; else filterDialogId = 0;
                filterName = null;
            } else {
                Map.Entry<Long, int[]> e = entries.get(which - 1);
                if (bySender) {
                    filterSenderId = e.getKey();
                    filterDialogId = 0;
                } else {
                    filterDialogId = e.getKey();
                    filterSenderId = 0;
                }
                filterName = names.get(e.getKey());
            }
            rebuild();
        });
        showDialog(builder.create());
    }

    // ---- actions ----

    private void openInChat(Item item) {
        if (!item.inChat) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Only Veyra's copy is left",
                    "Telegram reloaded this chat's history, which removed the message from the chat. It stays here.").show();
            return;
        }
        Bundle args = new Bundle();
        if (DialogObject.isEncryptedDialog(item.dialogId)) {
            args.putInt("enc_id", DialogObject.getEncryptedChatId(item.dialogId));
        } else if (item.dialogId > 0) {
            args.putLong("user_id", item.dialogId);
        } else {
            args.putLong("chat_id", -item.dialogId);
        }
        args.putInt("message_id", item.mid);
        if (getMessagesController().checkCanOpenChat(args, this)) {
            presentFragment(new ChatActivity(args));
        }
    }

    private void showItemOptions(View view, Item item) {
        ItemOptions options = ItemOptions.makeOptions(this, view);
        if (item.inChat) {
            options.add(R.drawable.msg_message, "Open in Chat", () -> openInChat(item));
        }
        if (!TextUtils.isEmpty(item.text)) {
            options.add(R.drawable.msg_copy, LocaleController.getString(R.string.Copy), () -> {
                AndroidUtilities.addToClipboard(item.text);
                BulletinFactory.of(this).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            });
        }
        options.add(R.drawable.msg_discussion, "Only This Chat", () -> {
            filterDialogId = item.dialogId;
            filterSenderId = 0;
            filterName = item.chatName;
            rebuild();
        });
        if (item.senderId != 0 && item.kind == TAB_GROUPS) {
            options.add(R.drawable.msg_openprofile, "Only This Person", () -> {
                filterSenderId = item.senderId;
                filterDialogId = 0;
                filterName = item.senderName;
                rebuild();
            });
        }
        options.add(R.drawable.msg_delete, "Delete for Good", true, () -> confirmDelete(item));
        options.show();
    }

    private void confirmDelete(Item item) {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Delete for Good");
        builder.setMessage("Remove this kept message from this device? It disappears from the chat too and can't be brought back.");
        builder.setPositiveButton("Delete", (dialog, which) -> {
            LongSparseArray<ArrayList<Integer>> subset = new LongSparseArray<>();
            ArrayList<Integer> mids = new ArrayList<>();
            mids.add(item.mid);
            subset.put(item.dialogId, mids);
            all.remove(item);
            rebuild();
            VeyraDatabase.purgeKeptMessages(currentAccount, subset, null);
        });
        builder.setNegativeButton("Cancel", null);
        AlertDialog dialog = builder.create();
        showDialog(dialog);
        TextView button = (TextView) dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        if (button != null) {
            button.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    // ---- view ----

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Deleted Messages");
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
                    rebuild();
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
        searchItem.setSearchFieldHint("Search text, chats and people");
        menu.addItem(MENU_PERIOD, R.drawable.msg_calendar2).setContentDescription("Period");
        ActionBarMenuItem other = menu.addItem(MENU_OTHER, R.drawable.ic_ab_other);
        other.addSubItem(MENU_BY_CHAT, R.drawable.msg_discussion, "Filter by Chat");
        other.addSubItem(MENU_BY_PERSON, R.drawable.msg_openprofile, "Filter by Person");
        other.addSubItem(MENU_CLEAR_FILTERS, R.drawable.msg_clear, "Clear Filters");
        other.addSubItem(MENU_SETTINGS, R.drawable.msg_settings, "Message History Settings");

        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = frame;

        VeyraSettingsBaseActivity.TabsCell tabsCell = new VeyraSettingsBaseActivity.TabsCell(context);
        tabsCell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        tabsCell.set(VeyraSettingsRow.tabs(new int[]{TAB_ALL, TAB_PRIVATE, TAB_GROUPS, TAB_CHANNELS},
                new String[]{"All", "Private", "Groups", "Channels"}, currentTab, id -> {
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
            if (position >= 0 && position < rows.size() && rows.get(position) instanceof Item) {
                openInChat((Item) rows.get(position));
            }
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (position >= 0 && position < rows.size() && rows.get(position) instanceof Item) {
                showItemOptions(view, (Item) rows.get(position));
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

    // Sender's avatar; sender and the time it was deleted; the message; where and when it was sent.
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
            avatarView.setRoundRadius(AndroidUtilities.dp(21));
            addView(avatarView, LayoutHelper.createFrame(42, 42, (rtl ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 16, 12, 16, 0));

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

            textView = new TextView(context);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            textView.setMaxLines(3);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            textView.setLineSpacing(AndroidUtilities.dp(1), 1f);
            textView.setTextDirection(TEXT_DIRECTION_FIRST_STRONG_LTR);
            content.addView(textView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            datesView = new TextView(context);
            datesView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            datesView.setSingleLine(true);
            datesView.setEllipsize(TextUtils.TruncateAt.END);
            datesView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            content.addView(datesView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

            addView(content, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, rtl ? 16 : 72, 11, rtl ? 72 : 16, 11));
        }

        void set(Item item) {
            TLObject peer = item.senderPeer != null ? item.senderPeer : item.chatPeer;
            if (peer != null) {
                avatarDrawable.setInfo(currentAccount, peer);
                avatarView.setForUserOrChat(peer, avatarDrawable);
            } else {
                long id = item.senderId != 0 ? item.senderId : item.dialogId;
                avatarDrawable.setInfo(id, item.senderName != null ? item.senderName : item.chatName, null);
                avatarView.setImageDrawable(avatarDrawable);
            }
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText);
            nameView.setTextColor(black);
            timeView.setTextColor(gray);
            textView.setTextColor(black);
            datesView.setTextColor(gray);

            String name = item.senderName != null ? item.senderName : item.chatName;
            nameView.setText(Emoji.replaceEmoji(name != null ? name : "", nameView.getPaint().getFontMetricsInt(), false));
            timeView.setText(VeyraActionLogActivity.time(item.deletedAt));

            // The media type in the accent colour, then the text.
            android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
            if (item.media != null) {
                int icon = VeyraActionLogActivity.mediaIcon(item.media);
                if (icon != 0) {
                    sb.append("i ");
                    org.telegram.ui.Components.ColoredImageSpan span = new org.telegram.ui.Components.ColoredImageSpan(icon);
                    span.setSize(AndroidUtilities.dp(16));
                    sb.setSpan(span, 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                sb.append(item.media);
                sb.setSpan(new android.text.style.ForegroundColorSpan(accent), 0, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (!TextUtils.isEmpty(item.text)) sb.append(", ");
            }
            sb.append(Emoji.replaceEmoji(item.text.replace('\n', ' '), textView.getPaint().getFontMetricsInt(), false));
            if (sb.length() == 0) {
                sb.append("Empty message");
                sb.setSpan(new android.text.style.ForegroundColorSpan(gray), 0, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            textView.setText(sb);

            // Where (unless the list is already one chat, or it's the sender's own private chat) and when sent.
            StringBuilder where = new StringBuilder();
            if (filterDialogId == 0 && item.chatName != null) {
                if (item.kind != TAB_PRIVATE) {
                    where.append("in ").append(item.chatName);
                } else if (item.out) {
                    where.append("to ").append(item.chatName);
                }
            }
            if (item.date > 0) {
                if (where.length() > 0) where.append("  •  ");
                where.append("sent ").append(sentText(item.date, item.deletedAt));
            }
            if (!item.inChat) {
                if (where.length() > 0) where.append("  •  ");
                where.append("only in Veyra");
            }
            if (where.length() > 0) {
                where.setCharAt(0, Character.toUpperCase(where.charAt(0)));
            }
            datesView.setVisibility(where.length() > 0 ? VISIBLE : GONE);
            datesView.setText(Emoji.replaceEmoji(where.toString(), datesView.getPaint().getFontMetricsInt(), false));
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
            return rows.get(position) instanceof Item ? VIEW_ITEM : VIEW_HEADER;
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
                ((ItemCell) holder.itemView).set((Item) o);
            } else {
                ((HeaderCell) holder.itemView).set((String) o);
            }
        }
    }
}
