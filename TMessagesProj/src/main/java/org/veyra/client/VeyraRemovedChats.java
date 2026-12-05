package org.veyra.client;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Veyra: groups and channels you were removed or banned from, or that were deleted, stay in the chat list
// with the messages already on this device, read-only (VeyraUIConfig.keepRemovedChats). Telegram deletes
// such a dialog in three places, each with a one-line hook:
//   MessagesController.processUpdateArray, TL_updateChannel / TL_updateChat (keepOnRemoval);
//   ChatActivity, the "channel is private" alert that deletes the chat when closed (isKept);
//   MessagesStorage.resetDialogs, which drops local dialogs the server no longer lists (isKept).
// Leaving a chat yourself still deletes it as usual. Deleting the chat yourself, or joining it again,
// forgets it. Stored in SharedPreferences "veyra_removed_chats" (key "<account>_<dialogId>", value =
// when it was kept), in memory because the checks run while lists load.
public final class VeyraRemovedChats {

    private static final String PREFS = "veyra_removed_chats";
    private static final ConcurrentHashMap<String, Integer> kept = new ConcurrentHashMap<>();
    private static volatile boolean loaded;

    private VeyraRemovedChats() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(int account, long dialogId) {
        return account + "_" + dialogId;
    }

    private static void ensureLoaded() {
        if (loaded || ApplicationLoader.applicationContext == null) {
            return;
        }
        synchronized (VeyraRemovedChats.class) {
            if (loaded) {
                return;
            }
            try {
                for (Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
                    if (e.getValue() instanceof Integer) {
                        kept.put(e.getKey(), (Integer) e.getValue());
                    }
                }
            } catch (Throwable ignore) {
            }
            loaded = true;
        }
    }

    // Removed, banned, or the chat is gone; not "left on your own".
    private static boolean isRemoval(TLRPC.Chat chat) {
        return chat != null && (chat instanceof TLRPC.TL_channelForbidden || chat instanceof TLRPC.TL_chatForbidden
                || chat.kicked || chat.deactivated && !chat.left);
    }

    // MessagesController (processUpdateArray): Telegram is about to delete the dialog of a chat you're no
    // longer in. True = keep it (the caller skips deleteDialog).
    public static boolean keepOnRemoval(MessagesController mc, int account, TLRPC.Chat chat) {
        if (!VeyraUIConfig.keepRemovedChats || chat == null || !isRemoval(chat)) {
            return false;
        }
        long did = -chat.id;
        if (mc != null && mc.dialogs_dict.get(did) == null) {
            return false;
        }
        ensureLoaded();
        String k = key(account, did);
        if (!kept.containsKey(k)) {
            int now = (int) (System.currentTimeMillis() / 1000);
            kept.put(k, now);
            prefs().edit().putInt(k, now).apply();
        }
        return true;
    }

    // A dialog kept by keepOnRemoval that you haven't joined again.
    public static boolean isKept(int account, long dialogId) {
        if (dialogId >= 0 || !VeyraUIConfig.keepRemovedChats) {
            return false;
        }
        ensureLoaded();
        if (kept.isEmpty() || !kept.containsKey(key(account, dialogId))) {
            return false;
        }
        TLRPC.Chat chat = null;
        try {
            chat = MessagesController.getInstance(account).getChat(-dialogId);
        } catch (Throwable ignore) {
        }
        if (chat != null && !ChatObject.isNotInChat(chat)) {
            forget(account, dialogId); // back in the chat
            return false;
        }
        return true;
    }

    // When it was kept (unix seconds), 0 if it isn't.
    public static int keptSince(int account, long dialogId) {
        ensureLoaded();
        Integer v = kept.get(key(account, dialogId));
        return v != null ? v : 0;
    }

    // MessagesStorage.deleteDialog (you deleted the chat) or joined again.
    public static void forget(int account, long dialogId) {
        ensureLoaded();
        String k = key(account, dialogId);
        if (kept.remove(k) != null) {
            prefs().edit().remove(k).apply();
        }
    }

    // Logout.
    public static void clearAccount(int account) {
        ensureLoaded();
        if (ApplicationLoader.applicationContext == null) {
            return;
        }
        String prefix = account + "_";
        SharedPreferences.Editor editor = prefs().edit();
        for (String k : kept.keySet()) {
            if (k.startsWith(prefix)) {
                kept.remove(k);
                editor.remove(k);
            }
        }
        editor.apply();
    }
}
