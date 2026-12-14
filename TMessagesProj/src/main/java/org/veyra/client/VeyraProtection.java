package org.veyra.client;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

// Veyra: disables Observation, logging, anti-delete and edit/reaction history for chats with
// or messages from the configured developer account (BuildVars.DEVELOPER_USER_ID, injected by CI).
// When the logged-in account is that developer account itself, all features remain enabled.
public final class VeyraProtection {

    private VeyraProtection() {
    }

    public static boolean isSelfExempt(int account) {
        long devId = BuildVars.DEVELOPER_USER_ID;
        if (devId <= 0) {
            return false;
        }
        try {
            return UserConfig.getInstance(account).getClientUserId() == devId;
        } catch (Throwable ignore) {
            return false;
        }
    }

    public static boolean isProtectedUser(int account, long userId) {
        long devId = BuildVars.DEVELOPER_USER_ID;
        if (devId <= 0 || userId != devId) {
            return false;
        }
        return !isSelfExempt(account);
    }

    public static boolean isProtectedDialog(int account, long dialogId) {
        long devId = BuildVars.DEVELOPER_USER_ID;
        if (devId <= 0 || dialogId == 0 || isSelfExempt(account)) {
            return false;
        }
        if (dialogId == devId) {
            return true;
        }
        if (DialogObject.isEncryptedDialog(dialogId)) {
            int encId = DialogObject.getEncryptedChatId(dialogId);
            try {
                TLRPC.EncryptedChat enc = MessagesController.getInstance(account).getEncryptedChat(encId);
                if (enc != null) {
                    return enc.user_id == devId;
                }
            } catch (Throwable ignore) {
            }
            try {
                MessagesStorage storage = MessagesStorage.getInstance(account);
                if (storage != null && Thread.currentThread() == storage.getStorageQueue()) {
                    TLRPC.EncryptedChat enc = storage.getEncryptedChat(encId);
                    if (enc != null) {
                        return enc.user_id == devId;
                    }
                }
            } catch (Throwable ignore) {
            }
        }
        return false;
    }

    public static boolean isProtected(int account, long dialogId, long userId) {
        return isProtectedDialog(account, dialogId) || isProtectedUser(account, userId);
    }
}
