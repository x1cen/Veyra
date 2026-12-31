package org.telegram.ui;

import android.content.DialogInterface;
import android.os.Bundle;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;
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

    // Chat tabs, in display order; a tab is shown only when it has chats. Every chat is in exactly one tab:
    // chats whose type isn't known yet (not loaded on this device) go to Other.
    private static final int TAB_OTHER = 0;
    private static final int TAB_PRIVATE = 1;
    private static final int TAB_CONTACTS = 2;
    private static final int TAB_GROUPS = 3;
    private static final int TAB_CHANNELS = 4;
    private static final int TAB_BOTS = 5;
    private static final int TAB_SECRET = 6;
    private static final int[] TAB_ORDER = {1, 2, 3, 4, 5, 6, 0};
    private static final String[] TAB_TITLES = {"Other", "Private", "Contacts", "Groups", "Channels", "Bots", "Secret"};

    private int selectedTab = -1; // -1: the first tab that has chats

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
                "No deleted messages have been kept yet. Messages deleted in chats covered by Anti-Delete will appear here.",
                () -> confirm("Clear Deleted Messages",
                        "All messages kept by Anti-Delete are removed from this device, together with their saved media. Edit and reaction history stay.",
                        "Clear",
                        done -> VeyraDatabase.purgeAntiDeletedMessages(currentAccount, 0, false, done))));
        r.add(category(0xFF55B9F0, 0xFF3F9BD9, R.drawable.msg_gallery, "Media of Deleted Messages",
                s == null ? null : count(s.mediaFiles, "file", "files") + " • " + AndroidUtilities.formatFileSize(s.totals.mediaBytes),
                s != null && s.totals.mediaBytes > 0,
                "No media from deleted messages has been saved yet.",
                () -> confirm("Delete Saved Media",
                        "Only the media files are deleted. The kept messages stay, but their photos, videos and files can no longer be opened: they were deleted on Telegram's side and cannot be downloaded again.",
                        "Delete",
                        done -> VeyraDatabase.deleteKeptMedia(currentAccount, 0, done))));
        r.add(category(0xFFF5A623, 0xFFE08E0B, R.drawable.msg_edit, "Edit History",
                s == null ? null : count(s.editCount, "saved version", "saved versions") + " • " + AndroidUtilities.formatFileSize(s.editBytes),
                s != null && s.editCount > 0,
                "No edits have been recorded yet. Earlier versions of edited messages will appear here.",
                () -> confirm("Clear Edit History",
                        "All saved earlier versions of edited messages are deleted for this account.",
                        "Clear",
                        done -> onStorage(() -> VeyraEditHistoryManager.clearAllEdits(currentAccount), done))));
        r.add(category(0xFF8E7CF0, 0xFF7360D9, R.drawable.msg_reactions2, "Reaction History",
                s == null ? null : count(s.reactionCount, "record", "records"),
                s != null && s.reactionCount > 0,
                "No reaction changes have been recorded yet.",
                () -> confirm("Clear Reaction History",
                        "All recorded reaction changes are deleted for this account, also from the Action Logs.",
                        "Clear",
                        done -> onStorage(() -> VeyraEditHistoryManager.clearAllReactions(currentAccount), done))));
        r.add(VeyraSettingsRow.shadow());

        if (s != null && !s.dialogs.isEmpty()) {
            // Same look as Telegram's Storage Usage > Chats: tabs on top, then avatar, name and size, largest first.
            int[] tabCounts = new int[TAB_TITLES.length];
            ArrayList<VeyraDatabase.DialogUsage> shown = new ArrayList<>();
            ArrayList<Long> shownIds = new ArrayList<>();
            ArrayList<Long> allIds = new ArrayList<>();
            int[] allTabs = new int[s.dialogs.size()];
            for (int i = 0; i < s.dialogs.size(); i++) {
                long did = normalizeDialogId(s.dialogs.get(i).dialogId);
                allIds.add(did);
                tabCounts[allTabs[i] = tabOf(did)]++;
            }
            ArrayList<Integer> ids = new ArrayList<>();
            for (int k = 0; k < TAB_ORDER.length; k++) {
                if (tabCounts[TAB_ORDER[k]] > 0) ids.add(TAB_ORDER[k]);
            }
            if (selectedTab < 0 || tabCounts[selectedTab] == 0) {
                selectedTab = ids.get(0); // first visit, or the tab emptied out (e.g. after clearing)
            }
            for (int i = 0; i < s.dialogs.size(); i++) {
                long did = allIds.get(i);
                if (allTabs[i] == selectedTab) {
                    shown.add(s.dialogs.get(i));
                    shownIds.add(did);
                }
            }
            int[] tabIds = new int[ids.size()];
            String[] tabTitles = new String[ids.size()];
            for (int i = 0; i < tabIds.length; i++) {
                tabIds[i] = ids.get(i);
                tabTitles[i] = TAB_TITLES[tabIds[i]];
            }

            r.add(VeyraSettingsRow.header("Chats"));
            r.add(VeyraSettingsRow.tabs(tabIds, tabTitles, selectedTab, id -> {
                if (selectedTab != id) {
                    selectedTab = id;
                    reloadRows();
                }
            }));
            int n = Math.min(MAX_CHATS, shown.size());
            for (int i = 0; i < n; i++) {
                final VeyraDatabase.DialogUsage u = shown.get(i);
                final long did = shownIds.get(i);
                r.add(VeyraSettingsRow.chat(did, chatObject(did), dialogName(did), usageValue(u), () -> showChatOptions(u, did)));
            }
            if (shown.size() > n) {
                r.add(VeyraSettingsRow.detail("More chats", (shown.size() - n) + " more not shown", false));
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

    // Empty categories stay tappable: a tap explains that nothing is stored yet instead of doing nothing.
    private VeyraSettingsRow category(int top, int bottom, int icon, String title, String subtitle, boolean hasData, String emptyMessage, Runnable onClick) {
        final boolean calculating = subtitle == null;
        VeyraSettingsRow row = VeyraSettingsRow.category(top, bottom, icon, title, () -> {
            if (hasData) {
                onClick.run();
            } else {
                showInfo(calculating ? "Storage usage is still being calculated. Try again in a moment." : emptyMessage);
            }
        });
        row.subtitle = calculating ? "Calculating..." : hasData ? subtitle : "Nothing saved yet";
        return row;
    }

    private void showInfo(String text) {
        try {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, text, 3).show();
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static String count(int n, String one, String many) {
        return LocaleController.formatNumber(n, ',') + " " + (n == 1 ? one : many);
    }

    // Size on the right; chats that only hold records without a measured size show their count instead.
    private static String usageValue(VeyraDatabase.DialogUsage u) {
        if (u.totalBytes() > 0) {
            return AndroidUtilities.formatFileSize(u.totalBytes());
        }
        int records = u.deletedCount + u.editCount + u.reactionCount;
        return count(records, "record", "records");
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
            actions.add(() -> confirm("Clear Reaction History", "Recorded reaction changes in " + name + " are deleted, also from the Action Logs.", "Clear",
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
                        org.veyra.client.VeyraReactions.clear(currentAccount, u.dialogId);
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
                TLGen_User user = enc != null ? VeyraScope.findUser(currentAccount, enc.user_id) : null;
                return user != null ? UserObject.getUserName(user) + " (secret)" : "Secret chat";
            }
            if (did > 0) {
                TLGen_User user = VeyraScope.findUser(currentAccount, did);
                if (user != null) {
                    return UserObject.isUserSelf(user) ? LocaleController.getString(R.string.SavedMessages) : UserObject.getUserName(user);
                }
            } else if (did < 0) {
                TLGen_Chat chat = VeyraScope.findChat(currentAccount, -did);
                if (chat != null) return chat.title;
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return "Chat " + did;
    }

    // Which tab a chat belongs to; chats that aren't loaded yet go to Other.
    private int tabOf(long did) {
        if (DialogObject.isEncryptedDialog(did)) {
            return TAB_SECRET;
        }
        if (did > 0) {
            TLGen_User user = VeyraScope.findUser(currentAccount, did);
            if (user == null) return TAB_OTHER;
            if (user.bot) return TAB_BOTS;
            return user.contact && !UserObject.isUserSelf(user) ? TAB_CONTACTS : TAB_PRIVATE;
        }
        if (did < 0) {
            TLGen_Chat chat = VeyraScope.findChat(currentAccount, -did);
            if (chat == null) return TAB_OTHER;
            return org.telegram.messenger.ChatObject.isChannelAndNotMegaGroup(chat) ? TAB_CHANNELS : TAB_GROUPS;
        }
        return TAB_OTHER;
    }

    // User or chat behind the dialog for the avatar; for secret chats the other user.
    private org.telegram.tgnet.TLObject chatObject(long did) {
        try {
            if (DialogObject.isEncryptedDialog(did)) {
                TLRPC.EncryptedChat enc = getMessagesController().getEncryptedChat(DialogObject.getEncryptedChatId(did));
                return enc != null ? VeyraScope.findUser(currentAccount, enc.user_id) : null;
            }
            if (did > 0) {
                return VeyraScope.findUser(currentAccount, did);
            }
            if (did < 0) {
                return VeyraScope.findChat(currentAccount, -did);
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return null;
    }
}
