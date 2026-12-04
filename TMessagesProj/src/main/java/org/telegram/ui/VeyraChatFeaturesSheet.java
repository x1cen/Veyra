package org.telegram.ui;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.telegram.messenger.DialogObject;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.LayoutHelper;
import org.veyra.client.VeyraGhost;
import org.veyra.client.VeyraScope;
import org.veyra.client.VeyraUIConfig;

import java.util.ArrayList;

// Veyra: "Veyra in This Chat" from the chat's ⋮ menu. Turns each enabled Veyra feature on or off
// for the open chat only; the change is the same per-chat override Included Chats stores.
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
            list.add(new Item(VeyraScope.HISTORY, "Log Edited Messages"));
        }
        if (VeyraUIConfig.reactionHistoryEnabled && !VeyraScope.REACTIONS.isLockedType(account, dialogId)) {
            list.add(new Item(VeyraScope.REACTIONS, "Log Removed Reactions"));
        }
        return list;
    }

    public static boolean isAvailable(int account, long dialogId) {
        return dialogId != 0 && !items(account, dialogId).isEmpty();
    }

    private static String state(VeyraScope scope, int account, long dialogId) {
        return scope.getOverride(account, dialogId) != null ? "Set for this chat" : "Follows your scope rules";
    }

    public static void show(BaseFragment fragment, long dialogId, Runnable onChanged) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        ArrayList<Item> list = items(account, dialogId);
        if (list.isEmpty()) {
            return;
        }
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < list.size(); i++) {
            final Item item = list.get(i);
            final boolean divider = i < list.size() - 1;
            final TextCheckCell cell = new TextCheckCell(context, fragment.getResourceProvider());
            cell.setBackground(org.telegram.ui.ActionBar.Theme.getSelectorDrawable(false));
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
                // The chat list shows these features as icons next to the mute icon: redraw its rows.
                org.telegram.messenger.NotificationCenter.getInstance(account).postNotificationName(
                        org.telegram.messenger.NotificationCenter.updateInterfaces, org.telegram.messenger.MessagesController.UPDATE_MASK_ALL);
            });
            layout.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        TextInfoPrivacyCell info = new TextInfoPrivacyCell(context, fragment.getResourceProvider());
        info.setBackgroundColor(0);
        info.setText("Only changes this chat. Your scope rules still decide for every other chat.");
        layout.addView(info, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(context);
        scroll.addView(layout);

        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle("Veyra in This Chat");
        builder.setView(scroll);
        builder.setPositiveButton("Done", null);
        builder.setNeutralButton("Scope Settings", (dialog, which) -> fragment.presentFragment(new VeyraScopesActivity()));
        fragment.showDialog(builder.create());
    }
}
