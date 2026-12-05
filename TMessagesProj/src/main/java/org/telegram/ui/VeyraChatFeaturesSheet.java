package org.telegram.ui;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.telegram.messenger.DialogObject;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.LayoutHelper;
import org.veyra.client.VeyraActionWatch;
import org.veyra.client.VeyraGhost;
import org.veyra.client.VeyraRemovedChats;
import org.veyra.client.VeyraScope;
import org.veyra.client.VeyraUIConfig;

import java.util.ArrayList;

// Veyra: "Veyra in This Chat" from the chat's ⋮ menu.
// - Features: turns each enabled scoped feature on or off for the open chat only (the same per-chat
//   override Included Chats stores); names match the Veyra settings.
// - This Chat: shortcuts to what Veyra keeps about the chat (its deleted messages, the person's Action
//   Log and Watch, the Group Action Log).
public final class VeyraChatFeaturesSheet {

    private VeyraChatFeaturesSheet() {
    }

    private static final class Item {
        final VeyraScope scope;
        final String title;

        Item(VeyraScope scope, String title) {
            this.scope = scope;
            this.title = title;
        }
    }

    private static ArrayList<Item> items(int account, long dialogId) {
        ArrayList<Item> list = new ArrayList<>();
        boolean secret = DialogObject.isEncryptedDialog(dialogId);
        if (VeyraGhost.ghostMode && VeyraGhost.hideRead && (!secret || VeyraGhost.hideSecretRead)) {
            list.add(new Item(VeyraScope.GHOST_READ, "Hide Read Receipts"));
        }
        if (VeyraUIConfig.antiDeleteEnabled) {
            list.add(new Item(VeyraScope.ANTI_DELETE, "Keep Deleted Messages"));
        }
        if (VeyraUIConfig.editHistoryEnabled) {
            list.add(new Item(VeyraScope.HISTORY, "Edit History"));
        }
        if (VeyraUIConfig.reactionHistoryEnabled && !VeyraScope.REACTIONS.isLockedType(account, dialogId)) {
            list.add(new Item(VeyraScope.REACTIONS, "Reaction History"));
        }
        if (VeyraUIConfig.groupLogEnabled && dialogId < 0 && !VeyraScope.GROUP_LOG.isLockedType(account, dialogId)) {
            list.add(new Item(VeyraScope.GROUP_LOG, "Group Action Log"));
        }
        return list;
    }

    // The person's Action Log (private chats with people, not secret chats).
    private static boolean hasActionLog(int account, long dialogId) {
        return VeyraUIConfig.actionLogEnabled && dialogId > 0 && VeyraActionLogActivity.isAvailable(account, dialogId, false);
    }

    private static boolean hasGroupLog(int account, long dialogId) {
        return dialogId < 0 && VeyraGroupLogActivity.isAvailable(account, -dialogId);
    }

    public static boolean isAvailable(int account, long dialogId) {
        return dialogId != 0 && (!items(account, dialogId).isEmpty() || VeyraUIConfig.antiDeleteEnabled
                || hasActionLog(account, dialogId) || hasGroupLog(account, dialogId));
    }

    private static String state(VeyraScope scope, int account, long dialogId) {
        boolean on = scope.isInScope(account, dialogId, true);
        if (scope.getOverride(account, dialogId) != null) {
            return on ? "On for this chat" : "Off for this chat";
        }
        return on ? "On by your scope rules" : "Off by your scope rules";
    }

    private static String watchState(int account, long uid) {
        int mask = VeyraActionWatch.getMask(account, uid);
        if (mask == 0) {
            return "A notification for each new event";
        }
        if ((mask & VeyraActionWatch.WATCH_ALL) == VeyraActionWatch.WATCH_ALL) {
            return "On for every event";
        }
        int n = Integer.bitCount(mask & VeyraActionWatch.WATCH_ALL);
        return "On for " + n + (n == 1 ? " kind of event" : " kinds of events") + ". Change in the Action Log";
    }

    public static void show(BaseFragment fragment, long dialogId, Runnable onChanged) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        ArrayList<Item> list = items(account, dialogId);
        final boolean actionLog = hasActionLog(account, dialogId);
        final boolean groupLog = hasGroupLog(account, dialogId);
        final boolean deleted = VeyraUIConfig.antiDeleteEnabled;
        if (list.isEmpty() && !actionLog && !groupLog && !deleted) {
            return;
        }
        final AlertDialog[] dialogRef = new AlertDialog[1];
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);

        if (!list.isEmpty()) {
            if (actionLog || groupLog || deleted) {
                addHeader(context, rp, layout, "Features");
            }
            for (int i = 0; i < list.size(); i++) {
                final Item item = list.get(i);
                final boolean divider = i < list.size() - 1;
                final TextCheckCell cell = new TextCheckCell(context, rp);
                cell.setBackground(Theme.getSelectorDrawable(false));
                cell.setTextAndValueAndCheck(item.title, state(item.scope, account, dialogId),
                        item.scope.isInScope(account, dialogId, true), false, divider);
                cell.setOnClickListener(v -> {
                    boolean value = !item.scope.isInScope(account, dialogId, true);
                    item.scope.setIncluded(account, dialogId, value);
                    cell.setTextAndValueAndCheck(item.title, state(item.scope, account, dialogId),
                            item.scope.isInScope(account, dialogId, true), false, divider);
                    if (onChanged != null) {
                        onChanged.run();
                    }
                });
                layout.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        }

        if (actionLog || groupLog || deleted) {
            addHeader(context, rp, layout, "This Chat");
            if (actionLog) {
                final TextCheckCell watch = new TextCheckCell(context, rp);
                watch.setBackground(Theme.getSelectorDrawable(false));
                watch.setTextAndValueAndCheck("Watch This Person", watchState(account, dialogId),
                        VeyraActionWatch.isWatched(account, dialogId), true, true);
                watch.setOnClickListener(v -> {
                    boolean value = !VeyraActionWatch.isWatched(account, dialogId);
                    VeyraActionWatch.setWatched(account, dialogId, value);
                    watch.setTextAndValueAndCheck("Watch This Person", watchState(account, dialogId), value, true, true);
                });
                layout.addView(watch, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                addLink(context, rp, layout, "Action Log", R.drawable.msg_recent, groupLog || deleted, dialogRef,
                        () -> fragment.presentFragment(new VeyraActionLogActivity(dialogId)));
            }
            if (groupLog) {
                addLink(context, rp, layout, "Group Action Log", R.drawable.msg_recent, deleted, dialogRef,
                        () -> fragment.presentFragment(new VeyraGroupLogActivity(dialogId)));
            }
            if (deleted) {
                addLink(context, rp, layout, "Deleted Messages in This Chat", R.drawable.msg_delete, false, dialogRef,
                        () -> fragment.presentFragment(new VeyraDeletedMessagesActivity(dialogId, chatName(account, dialogId))));
            }
        }

        TextInfoPrivacyCell info = new TextInfoPrivacyCell(context, rp);
        info.setBackgroundColor(0);
        String text = list.isEmpty() ? "" : "Switches only change this chat; your scope rules still decide for every other chat.";
        if (VeyraRemovedChats.isKept(account, dialogId)) {
            text += (text.isEmpty() ? "" : "\n\n") + "You're no longer in this chat. It stays in your list, read-only, with the messages on this device.";
        }
        if (!text.isEmpty()) {
            info.setText(text);
            layout.addView(info, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        ScrollView scroll = new ScrollView(context);
        scroll.addView(layout);

        AlertDialog.Builder builder = new AlertDialog.Builder(context, rp);
        builder.setTitle("Veyra in This Chat");
        builder.setView(scroll);
        builder.setPositiveButton("Done", null);
        if (!list.isEmpty()) {
            builder.setNeutralButton("Scope Settings", (dialog, which) -> fragment.presentFragment(new VeyraScopesActivity()));
        }
        AlertDialog dialog = builder.create();
        dialogRef[0] = dialog;
        fragment.showDialog(dialog);
    }

    private static void addHeader(Context context, Theme.ResourcesProvider rp, LinearLayout layout, String title) {
        HeaderCell header = new HeaderCell(context, rp);
        header.setText(title);
        layout.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private static void addLink(Context context, Theme.ResourcesProvider rp, LinearLayout layout, String title, int icon,
                                boolean divider, AlertDialog[] dialogRef, Runnable open) {
        TextCell cell = new TextCell(context, rp);
        cell.setBackground(Theme.getSelectorDrawable(false));
        cell.setTextAndIcon(title, icon, divider);
        cell.setOnClickListener(v -> {
            if (dialogRef[0] != null) {
                dialogRef[0].dismiss();
            }
            open.run();
        });
        layout.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private static String chatName(int account, long dialogId) {
        org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(account);
        if (DialogObject.isEncryptedDialog(dialogId)) {
            org.telegram.tgnet.TLRPC.EncryptedChat enc = mc.getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
            org.telegram.tgnet.TLRPC.User user = enc != null ? mc.getUser(enc.user_id) : null;
            return user != null ? org.telegram.messenger.UserObject.getUserName(user) : "Secret Chat";
        }
        if (dialogId > 0) {
            org.telegram.tgnet.TLRPC.User user = mc.getUser(dialogId);
            return user != null ? org.telegram.messenger.UserObject.getUserName(user) : null;
        }
        org.telegram.tgnet.TLRPC.Chat chat = mc.getChat(-dialogId);
        return chat != null ? chat.title : null;
    }
}
