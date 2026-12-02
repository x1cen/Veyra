package org.telegram.ui;

import android.content.DialogInterface;
import android.os.Bundle;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraEditHistoryManager;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.List;

// Veyra: storage manager for Veyra's own data. Every category (kept deleted messages, their saved
// media, edit history, reaction history) and every chat can be inspected and cleared separately.
public class VeyraStorageActivity extends VeyraSettingsBaseActivity {

    private static final int MAX_CHATS = 300;

    private VeyraDatabase.DetailedStats stats;
    private boolean loading;
    private int loadToken;

    @Override
    protected String getScreenTitle() {
        return "Veyra Storage";
    }

    @Override
    public void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        final int token = ++loadToken;
        loading = true;
        reloadRows();
        VeyraDatabase.calculateDetailedStats(currentAccount, result -> {
            if (token != loadToken || fragmentView == null) {
                return;
            }
            stats = result;
            loading = false;
            reloadRows();
        });
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> r = new ArrayList<>();
        final VeyraDatabase.DetailedStats s = stats;

        r.add(VeyraSettingsRow.header("Overview"));
        r.add(VeyraSettingsRow.detail("Used by Veyra (this account)",
                () -> s == null ? "Calculating..." : AndroidUtilities.formatFileSize(s.totals.totalBytes) + (loading ? " • updating..." : ""),
                false, null));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Categories"));
        r.add(category(0xFFF05A5A, 0xFFD94141, R.drawable.msg_delete, "Deleted Messages",
                s == null ? null : count(s.deletedCount, "message", "messages") + " • " + AndroidUtilities.formatFileSize(s.totals.antiDeleteDbBytes),
                s != null && s.deletedCount > 0,
                () -> confirm("Clear Deleted Messages",
                        "All messages kept by Anti-Delete are removed from this device, together with their saved media. Edit and reaction history stay.",
                        "Clear",
                        done -> VeyraDatabase.purgeAntiDeletedMessages(currentAccount, 0, false, done))));
        r.add(category(0xFF55B9F0, 0xFF3F9BD9, R.drawable.msg_gallery, "Media of Deleted Messages",
                s == null ? null : count(s.mediaFiles, "file", "files") + " • " + AndroidUtilities.formatFileSize(s.totals.mediaBytes),
                s != null && s.totals.mediaBytes > 0,
                () -> confirm("Delete Saved Media",
                        "Only the media files are deleted. The kept messages stay, but their photos, videos and files can no longer be opened: they were deleted on Telegram's side and cannot be downloaded again.",
                        "Delete",
                        done -> VeyraDatabase.deleteKeptMedia(currentAccount, 0, done))));
        r.add(category(0xFFF5A623, 0xFFE08E0B, R.drawable.msg_edit, "Edit History",
                s == null ? null : count(s.editCount, "saved version", "saved versions") + " • " + AndroidUtilities.formatFileSize(s.editBytes),
                s != null && s.editCount > 0,
                () -> confirm("Clear Edit History",
                        "All saved earlier versions of edited messages are deleted for this account.",
                        "Clear",
                        done -> onStorage(() -> VeyraEditHistoryManager.clearAllEdits(currentAccount), done))));
        r.add(category(0xFF8E7CF0, 0xFF7360D9, R.drawable.msg_reactions2, "Reaction History",
                s == null ? null : count(s.reactionCount, "record", "records"),
                s != null && s.reactionCount > 0,
                () -> confirm("Clear Reaction History",
                        "All recorded reaction changes are deleted for this account.",
                        "Clear",
                        done -> onStorage(() -> VeyraEditHistoryManager.clearAllReactions(currentAccount), done))));
        r.add(VeyraSettingsRow.shadow());

        if (s != null && !s.dialogs.isEmpty()) {
            r.add(VeyraSettingsRow.header("By Chat"));
            int n = Math.min(MAX_CHATS, s.dialogs.size());
            for (int i = 0; i < n; i++) {
                final VeyraDatabase.DialogUsage u = s.dialogs.get(i);
                final long did = normalizeDialogId(u.dialogId);
                int[] colors = chatColors(did);
                r.add(category(colors[0], colors[1], chatIcon(did), dialogName(did), describe(u), true, () -> showChatOptions(u, did)));
            }
            if (s.dialogs.size() > n) {
                r.add(VeyraSettingsRow.detail("More chats", (s.dialogs.size() - n) + " more not shown", false));
            }
            r.add(VeyraSettingsRow.shadow());
        }

        r.add(VeyraSettingsRow.button("Clear Everything", true, false, () -> confirm("Clear Everything",
                "Deletes all kept deleted messages, their media, edit history and reaction history for this account.",
                "Clear",
                done -> VeyraDatabase.purgeAntiDeletedMessages(currentAccount, 0, true, done))));
        r.add(VeyraSettingsRow.shadow());
        return r;
    }

    private static VeyraSettingsRow category(int top, int bottom, int icon, String title, String subtitle, boolean enabled, Runnable onClick) {
        VeyraSettingsRow row = VeyraSettingsRow.category(top, bottom, icon, title, onClick);
        row.subtitle = subtitle != null ? subtitle : "Calculating...";
        if (!enabled) {
            row.subtitle = subtitle == null ? row.subtitle : "Empty";
            row.enabledWhen(() -> false);
        }
        return row;
    }

    private static String count(int n, String one, String many) {
        return LocaleController.formatNumber(n, ',') + " " + (n == 1 ? one : many);
    }

    private static String describe(VeyraDatabase.DialogUsage u) {
        ArrayList<String> parts = new ArrayList<>();
        if (u.deletedCount > 0) parts.add(count(u.deletedCount, "deleted", "deleted"));
        if (u.mediaFiles > 0) parts.add(count(u.mediaFiles, "file", "files"));
        if (u.editCount > 0) parts.add(count(u.editCount, "edit", "edits"));
        if (u.reactionCount > 0) parts.add(count(u.reactionCount, "reaction", "reactions"));
        String size = u.totalBytes() > 0 ? AndroidUtilities.formatFileSize(u.totalBytes()) : null;
        String text = android.text.TextUtils.join(" • ", parts);
        return size != null ? size + " — " + text : text;
    }

    // ---- per chat ----

    private void showChatOptions(VeyraDatabase.DialogUsage u, long did) {
        if (getParentActivity() == null) return;
        ArrayList<CharSequence> items = new ArrayList<>();
        ArrayList<Integer> icons = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();
        final String name = dialogName(did);
        if (u.deletedCount > 0) {
            items.add("Clear deleted messages (" + u.deletedCount + ")");
            icons.add(R.drawable.msg_delete);
            actions.add(() -> confirm("Clear Deleted Messages", "Kept deleted messages in " + name + " and their saved media are removed from this device.", "Clear",
                    done -> VeyraDatabase.purgeAntiDeletedMessages(currentAccount, u.dialogId, false, done)));
        }
        if (u.mediaFiles > 0) {
            items.add("Delete saved media (" + AndroidUtilities.formatFileSize(u.mediaBytes) + ")");
            icons.add(R.drawable.msg_gallery);
            actions.add(() -> confirm("Delete Saved Media", "Media files of kept deleted messages in " + name + " are deleted. The messages stay, but the media can't be downloaded again.", "Delete",
                    done -> VeyraDatabase.deleteKeptMedia(currentAccount, u.dialogId, done)));
        }
        if (u.editCount > 0) {
            items.add("Clear edit history (" + u.editCount + ")");
            icons.add(R.drawable.msg_edit);
            actions.add(() -> confirm("Clear Edit History", "Saved earlier versions of edited messages in " + name + " are deleted.", "Clear",
                    done -> onStorage(() -> {
                        VeyraEditHistoryManager.clearDialogEdits(currentAccount, u.dialogId);
                        if (u.dialogId != 0) VeyraEditHistoryManager.clearDialogEdits(currentAccount, -u.dialogId);
                        VeyraEditHistoryManager.compact(currentAccount);
                    }, done)));
        }
        if (u.reactionCount > 0) {
            items.add("Clear reaction history (" + u.reactionCount + ")");
            icons.add(R.drawable.msg_reactions2);
            actions.add(() -> confirm("Clear Reaction History", "Recorded reaction changes in " + name + " are deleted.", "Clear",
                    done -> onStorage(() -> {
                        VeyraEditHistoryManager.clearDialogReactions(currentAccount, u.dialogId);
                        if (u.dialogId != 0) VeyraEditHistoryManager.clearDialogReactions(currentAccount, -u.dialogId);
                        VeyraEditHistoryManager.compact(currentAccount);
                    }, done)));
        }
        if (actions.size() > 1) {
            items.add("Clear everything in this chat");
            icons.add(R.drawable.msg_clear);
            actions.add(() -> confirm("Clear Everything", "All Veyra data for " + name + " is deleted: kept messages, their media, edit and reaction history.", "Clear",
                    done -> VeyraDatabase.purgeAntiDeletedMessages(currentAccount, u.dialogId, true, () -> onStorage(() -> {
                        VeyraEditHistoryManager.clearDialog(currentAccount, u.dialogId);
                        VeyraEditHistoryManager.compact(currentAccount);
                    }, done))));
        }
        if (did != 0) {
            items.add("Open chat");
            icons.add(R.drawable.msg_message);
            actions.add(() -> openChat(did));
        }
        int[] iconArr = new int[icons.size()];
        for (int i = 0; i < iconArr.length; i++) iconArr[i] = icons.get(i);
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(name);
        builder.setItems(items.toArray(new CharSequence[0]), iconArr, (dialog, which) -> {
            if (which >= 0 && which < actions.size()) actions.get(which).run();
        });
        showDialog(builder.create());
    }

    private void openChat(long did) {
        Bundle args = new Bundle();
        if (DialogObject.isEncryptedDialog(did)) {
            args.putInt("enc_id", DialogObject.getEncryptedChatId(did));
        } else if (did > 0) {
            args.putLong("user_id", did);
        } else {
            args.putLong("chat_id", -did);
        }
        presentFragment(new ChatActivity(args));
    }

    // ---- helpers ----

    private interface Action {
        void run(Runnable done);
    }

    private void confirm(String title, String message, String button, Action action) {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(title);
        builder.setMessage(message);
        builder.setPositiveButton(button, (dialog, which) -> run(action));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog alert = builder.create();
        showDialog(alert);
        TextView positive = (TextView) alert.getButton(DialogInterface.BUTTON_POSITIVE);
        if (positive != null) {
            positive.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    private void run(Action action) {
        if (getParentActivity() == null) return;
        final AlertDialog progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(false);
        showDialog(progress);
        action.run(() -> {
            try {
                progress.dismiss();
            } catch (Throwable ignored) {
            }
            reload();
            try {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.ic_delete, "Cleared").show();
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    // History DB work runs on the storage queue, like the stats calculation, and reports back on the UI thread.
    private void onStorage(Runnable work, Runnable done) {
        final int account = currentAccount;
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
            try {
                work.run();
            } catch (Throwable t) {
                FileLog.e(t);
            }
            AndroidUtilities.runOnUIThread(done);
        });
    }

    // Anti-delete stores some chats with a positive id; use the dialog id form for display and navigation.
    private long normalizeDialogId(long did) {
        if (did > 0 && !DialogObject.isEncryptedDialog(did) && VeyraScope.findUser(currentAccount, did) == null && VeyraScope.findChat(currentAccount, did) != null) {
            return -did;
        }
        return did;
    }

    private String dialogName(long did) {
        try {
            if (DialogObject.isEncryptedDialog(did)) {
                TLRPC.EncryptedChat enc = getMessagesController().getEncryptedChat(DialogObject.getEncryptedChatId(did));
                TLRPC.User user = enc != null ? VeyraScope.findUser(currentAccount, enc.user_id) : null;
                return user != null ? UserObject.getUserName(user) + " (secret)" : "Secret chat";
            }
            if (did > 0) {
                TLRPC.User user = VeyraScope.findUser(currentAccount, did);
                if (user != null) {
                    return UserObject.isUserSelf(user) ? LocaleController.getString(R.string.SavedMessages) : UserObject.getUserName(user);
                }
            } else if (did < 0) {
                TLRPC.Chat chat = VeyraScope.findChat(currentAccount, -did);
                if (chat != null) return chat.title;
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return "Chat " + did;
    }

    private int chatIcon(long did) {
        if (DialogObject.isEncryptedDialog(did)) return R.drawable.msg_secret;
        if (did > 0) return R.drawable.msg_contacts;
        TLRPC.Chat chat = VeyraScope.findChat(currentAccount, -did);
        return ChatObject.isChannelAndNotMegaGroup(chat) ? R.drawable.msg_channel : R.drawable.msg_groups;
    }

    private int[] chatColors(long did) {
        if (DialogObject.isEncryptedDialog(did)) return new int[]{0xFF5BC86A, 0xFF41B052};
        if (did > 0) return new int[]{0xFF4F85F6, 0xFF3568E8};
        TLRPC.Chat chat = VeyraScope.findChat(currentAccount, -did);
        return ChatObject.isChannelAndNotMegaGroup(chat) ? new int[]{0xFFF5A623, 0xFFE08E0B} : new int[]{0xFF5BC86A, 0xFF41B052};
    }
}
