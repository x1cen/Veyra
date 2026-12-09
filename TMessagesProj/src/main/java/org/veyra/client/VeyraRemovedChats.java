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
//   ChatActivity, the "channel is private" alert that deletes the chat when closed (keepOnCantLoad: also
//     keeps chats the server refuses although no update said you were removed; onAccessible ends that);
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

    // A dialog kept by keepOnRemoval or keepOnCantLoad that you haven't joined again.
    public static boolean isKept(int account, long dialogId) {
        if (dialogId >= 0 || !VeyraUIConfig.keepRemovedChats) {
            return false;
        }
        ensureLoaded();
        Integer v = kept.isEmpty() ? null : kept.get(key(account, dialogId));
        if (v == null) {
            return false;
        }
        if (v < 0) {
            // kept because the server refused it: the local copy may still say you're in it,
            // so only a successful load (onAccessible) ends it
            return true;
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

    // ChatActivity (chatInfoCantLoad): the server refused the chat (private now, banned, no longer available)
    // while it is still in the chat list, typically because it was deleted or you were removed while the app
    // was closed, so no update said so. Telegram shows an alert that deletes the chat when closed, again on
    // every open. True = keep it (no alert). Stored with a negative time, see isKept. reason 3 is a preview of
    // a private channel you never joined: not a removal.
    public static boolean keepOnCantLoad(MessagesController mc, int account, TLRPC.Chat chat, int reason) {
        if (!VeyraUIConfig.keepRemovedChats || chat == null || reason == 3) {
            return false;
        }
        long did = -chat.id;
        ensureLoaded();
        String k = key(account, did);
        Integer v = kept.get(k);
        if (v != null && (v < 0 || ChatObject.isNotInChat(chat))) {
            return true;
        }
        if (mc != null && mc.dialogs_dict.get(did) == null) {
            return false;
        }
        int now = (int) (System.currentTimeMillis() / 1000);
        kept.put(k, -now);
        prefs().edit().putInt(k, -now).apply();
        return true;
    }

    // MessagesController.loadFullChat succeeded from the server: the chat is reachable again (joined again,
    // unbanned), so a chat kept by keepOnCantLoad is a normal chat again.
    public static void onAccessible(int account, long dialogId) {
        ensureLoaded();
        if (kept.isEmpty()) {
            return;
        }
        Integer v = kept.get(key(account, dialogId));
        if (v != null && v < 0) {
            forget(account, dialogId);
        }
    }

    // When it was kept (unix seconds), 0 if it isn't.
    public static int keptSince(int account, long dialogId) {
        ensureLoaded();
        Integer v = kept.get(key(account, dialogId));
        return v != null ? Math.abs(v) : 0;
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
