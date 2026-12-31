package org.veyra.client;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Base64;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SecretChatHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

import java.util.ArrayList;

// Veyra: incoming secret chat requests held while auto-accept is off, until the user
// accepts or declines them from the chat list alert. Persisted per account.
public final class VeyraSecretChatRequests {

    public static final class Request {
        public TLRPC.EncryptedChat chat;
        public TLGen_User user;
        public int date;
    }

    private static final String KEY = "requests";
    private static final VeyraSecretChatRequests[] instances = new VeyraSecretChatRequests[UserConfig.MAX_ACCOUNT_COUNT];

    public static VeyraSecretChatRequests getInstance(int account) {
        VeyraSecretChatRequests local = instances[account];
        if (local == null) {
            synchronized (VeyraSecretChatRequests.class) {
                local = instances[account];
                if (local == null) {
                    local = new VeyraSecretChatRequests(account);
                    instances[account] = local;
                }
            }
        }
        return local;
    }

    // Called when the user turns auto-accept on: pending requests are accepted instead of staying hidden.
    public static void acceptAllPending() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                continue;
            }
            VeyraSecretChatRequests controller = getInstance(a);
            for (Request r : controller.getRequests()) {
                if (controller.remove(r.chat.id) != null) {
                    SecretChatHelper.getInstance(a).acceptRequestedSecretChat(r.chat, r.user, r.date);
                }
            }
        }
    }

    // Hook: SecretChatHelper.acceptSecretChat failed (getDhConfig or acceptEncryption). The request was
    // already taken off the list and its dialog shows "Exchanging encryption keys" with nothing left
    // to finish it. If the server says the chat is gone, mark it discarded so the dialog says so;
    // otherwise (no connection, flood wait, ...) put the request back so it can be accepted again.
    public static void onAcceptFailed(int account, TLRPC.EncryptedChat chat, TLRPC.TL_error error) {
        if (chat == null) {
            return;
        }
        String text = error != null && error.text != null ? error.text : "";
        boolean gone = text.startsWith("ENCRYPTION_") || text.equals("CHAT_ID_INVALID") || text.equals("USER_DELETED");
        AndroidUtilities.runOnUIThread(() -> {
            if (gone) {
                TLRPC.TL_encryptedChatDiscarded discarded = new TLRPC.TL_encryptedChatDiscarded();
                discarded.id = chat.id;
                discarded.access_hash = chat.access_hash;
                discarded.date = chat.date;
                discarded.admin_id = chat.admin_id;
                discarded.participant_id = chat.participant_id;
                discarded.user_id = chat.user_id;
                discarded.folder_id = chat.folder_id;
                MessagesStorage.getInstance(account).updateEncryptedChat(discarded);
                MessagesController.getInstance(account).putEncryptedChat(discarded, false);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.encryptedChatUpdated, discarded);
            } else {
                TLGen_User user = MessagesController.getInstance(account).getUser(chat.user_id);
                getInstance(account).add(chat, user, chat.date);
            }
        });
    }

    // Hook: MessagesController.performLogout. Requests belong to the account that logged out.
    public void clear() {
        synchronized (this) {
            requests.clear();
            prefs().edit().remove(KEY).apply();
        }
        notifyChanged();
    }

    private final int account;
    private final ArrayList<Request> requests = new ArrayList<>();

    private VeyraSecretChatRequests(int account) {
        this.account = account;
        load();
    }

    public synchronized ArrayList<Request> getRequests() {
        return new ArrayList<>(requests);
    }

    public synchronized boolean hasRequests() {
        return !requests.isEmpty();
    }

    public void add(TLRPC.EncryptedChat chat, TLGen_User user, int date) {
        if (chat == null) {
            return;
        }
        synchronized (this) {
            for (int i = 0; i < requests.size(); i++) {
                if (requests.get(i).chat.id == chat.id) {
                    return;
                }
            }
            Request r = new Request();
            r.chat = chat;
            r.user = user;
            r.date = date;
            requests.add(r);
            save();
        }
        notifyChanged();
    }

    public Request remove(int chatId) {
        Request removed = null;
        synchronized (this) {
            for (int i = 0; i < requests.size(); i++) {
                if (requests.get(i).chat.id == chatId) {
                    removed = requests.remove(i);
                    break;
                }
            }
            if (removed != null) {
                save();
            }
        }
        if (removed != null) {
            notifyChanged();
        }
        return removed;
    }

    private void notifyChanged() {
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.secretChatRequestsUpdate));
    }

    private SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("veyra_secret_chat_requests" + account, Context.MODE_PRIVATE);
    }

    private void save() {
        SerializedData data = null;
        try {
            data = new SerializedData();
            data.writeInt32(requests.size());
            for (Request r : requests) {
                data.writeInt32(r.date);
                data.writeInt64(r.chat.user_id);
                r.chat.serializeToStream(data);
                data.writeBool(r.user != null);
                if (r.user != null) {
                    r.user.serializeToStream(data);
                }
            }
            prefs().edit().putString(KEY, Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP)).apply();
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            if (data != null) {
                data.cleanup();
            }
        }
    }

    private void load() {
        String raw = prefs().getString(KEY, null);
        if (TextUtils.isEmpty(raw)) {
            return;
        }
        SerializedData data = null;
        try {
            data = new SerializedData(Base64.decode(raw, Base64.NO_WRAP));
            int count = data.readInt32(true);
            for (int i = 0; i < count; i++) {
                Request r = new Request();
                r.date = data.readInt32(true);
                long userId = data.readInt64(true);
                r.chat = TLRPC.EncryptedChat.TLdeserialize(data, data.readInt32(true), true);
                if (data.readBool(true)) {
                    r.user = TLGen_User.TLdeserialize(data, data.readInt32(true), true);
                }
                if (r.chat != null) {
                    r.chat.user_id = userId;
                    requests.add(r);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
            requests.clear();
            prefs().edit().remove(KEY).apply();
        } finally {
            if (data != null) {
                data.cleanup();
            }
        }
    }
}
