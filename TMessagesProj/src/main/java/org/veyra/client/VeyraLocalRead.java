package org.veyra.client;

import android.content.SharedPreferences;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.util.concurrent.ConcurrentHashMap;

// Veyra: local "read up to" marks for chats that were read while Ghost Mode held the receipt back.
// Telegram's servers still count those messages as unread, so after a restart the next dialogs sync
// would bring the unread badge back. These marks are re-applied on top of every server dialog sync,
// until the server catches up (the receipt was sent, or another device read the chat) or the user
// presses "Sync with Telegram", which drops all of them.
public class VeyraLocalRead {

    private static SharedPreferences prefs;
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> marks = new ConcurrentHashMap<>();

    private static SharedPreferences prefs() {
        if (prefs == null && ApplicationLoader.applicationContext != null) {
            prefs = ApplicationLoader.applicationContext.getSharedPreferences("veyra_local_read", 0);
        }
        return prefs;
    }

    private static ConcurrentHashMap<Long, Integer> map(int account) {
        ConcurrentHashMap<Long, Integer> m = marks.get(account);
        if (m == null) {
            m = new ConcurrentHashMap<>();
            SharedPreferences p = prefs();
            String raw = p != null ? p.getString("acc" + account, "") : "";
            if (!TextUtils.isEmpty(raw)) {
                for (String part : raw.split(",")) {
                    int i = part.indexOf(':');
                    if (i <= 0) {
                        continue;
                    }
                    try {
                        m.put(Long.parseLong(part.substring(0, i)), Integer.parseInt(part.substring(i + 1)));
                    } catch (NumberFormatException ignore) {
                    }
                }
            }
            ConcurrentHashMap<Long, Integer> prev = marks.putIfAbsent(account, m);
            if (prev != null) {
                m = prev;
            }
        }
        return m;
    }

    private static void persist(int account) {
        SharedPreferences p = prefs();
        if (p == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<Long, Integer> e : map(account).entrySet()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        p.edit().putString("acc" + account, sb.toString()).apply();
    }

    // Called when a read receipt was held back: remember how far this device has read the chat.
    public static void record(int account, long dialogId, int maxId) {
        if (dialogId == 0 || maxId <= 0 || maxId == Integer.MAX_VALUE) {
            return;
        }
        ConcurrentHashMap<Long, Integer> m = map(account);
        Integer old = m.get(dialogId);
        if (old == null || old < maxId) {
            m.put(dialogId, maxId);
            persist(account);
        }
    }

    // Called when the receipt really reached the server.
    public static void remove(int account, long dialogId) {
        if (map(account).remove(dialogId) != null) {
            persist(account);
        }
    }

    // Re-applies the local mark to a dialog that just arrived from the server or the database.
    public static void apply(int account, TLRPC.Dialog dialog) {
        if (dialog == null) {
            return;
        }
        ConcurrentHashMap<Long, Integer> m = map(account);
        if (m.isEmpty()) {
            return;
        }
        long did = dialog.id;
        if (did == 0 && dialog.peer != null) {
            did = org.telegram.messenger.DialogObject.getPeerDialogId(dialog.peer);
        }
        Integer local = m.get(did);
        if (local == null) {
            return;
        }
        if (dialog.read_inbox_max_id > local) {
            // read further than our mark (receipt sent, or read on another device): the mark is obsolete.
            // Equal values are not enough: the local database already stores our own mark, so a dialog
            // loaded from cache always matches it and must not drop the mark.
            m.remove(did);
            persist(account);
            return;
        }
        if (dialog.top_message > 0 && local >= dialog.top_message) {
            dialog.read_inbox_max_id = dialog.top_message;
            dialog.unread_count = 0;
            dialog.unread_mark = false;
        } else if (dialog.read_inbox_max_id < local) {
            // newer messages arrived after the chat was read here: keep the read position, the count
            // stays as the server reports it
            dialog.read_inbox_max_id = local;
        }
    }

    public static void clear(int account) {
        map(account).clear();
        persist(account);
    }

    // "Sync with Telegram": forget every local mark and reload the real state from the servers.
    public static void syncWithTelegram() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                continue;
            }
            java.util.ArrayList<Long> held = new java.util.ArrayList<>(map(a).keySet());
            clear(a);
            org.telegram.messenger.MessagesController.getInstance(a).resyncReadStateFromServer(held);
        }
    }
}
