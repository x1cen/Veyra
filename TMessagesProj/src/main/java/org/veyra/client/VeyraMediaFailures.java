package org.veyra.client;

import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// Veyra: media whose download failed because Telegram no longer serves the message (the file reference
// can't be renewed: the message was deleted, or the chat was deleted / you were removed). Telegram shows
// "Message doesn't exist" and, since auto-download still says yes, the cell starts the same download again
// on every redraw, so the error repeats. Remembered for this process only (a later download may work again
// after joining back); auto-download skips them and the error says why once per file.
// Hooks: FileRefController.sendErrorToObject, DownloadController.onDownloadFail and the three
// canDownloadMedia* checks.
public final class VeyraMediaFailures {

    private static final Set<String> failed = ConcurrentHashMap.newKeySet();
    private static final Set<String> shown = ConcurrentHashMap.newKeySet();

    private VeyraMediaFailures() {
    }

    private static String key(int account, TLRPC.Message message) {
        if (message == null) {
            return null;
        }
        TLRPC.Document document = MessageObject.getDocument(message);
        if (document != null && document.id != 0) {
            return account + "_d" + document.id;
        }
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        if (media != null && media.photo != null && media.photo.id != 0) {
            return account + "_p" + media.photo.id;
        }
        return null;
    }

    // DownloadController.canDownloadMedia*: no automatic retry of a file that already failed this way.
    public static boolean skipAutoDownload(int account, TLRPC.Message message) {
        if (failed.isEmpty()) {
            return false;
        }
        String k = key(account, message);
        return k != null && failed.contains(k);
    }

    // FileRefController: the file reference could not be renewed (the message is gone for Telegram), right
    // before the download fails. Every such download, also automatic ones.
    public static void onReferenceFailed(int account, Object parentObject) {
        if (parentObject instanceof MessageObject) {
            String k = key(account, ((MessageObject) parentObject).messageOwner);
            if (k != null) {
                failed.add(k);
            }
        }
    }

    // DownloadController.onDownloadFail, reason 0: the error for a download the user started. Null = show
    // none: it was shown for this file already.
    public static String failText(int account, MessageObject messageObject, String original) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return original;
        }
        String k = key(account, messageObject.messageOwner);
        if (k == null || !failed.contains(k)) {
            return original; // another kind of failure
        }
        if (!shown.add(k)) {
            return null;
        }
        if (messageObject.isDeleted()) {
            return "This media wasn't downloaded before the message was deleted. Telegram no longer serves it.";
        }
        if (VeyraRemovedChats.isKept(account, messageObject.getDialogId())) {
            return "This media wasn't downloaded before you lost access to this chat. Telegram no longer serves it.";
        }
        return original;
    }
}
