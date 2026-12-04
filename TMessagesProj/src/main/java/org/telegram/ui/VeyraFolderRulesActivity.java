package org.telegram.ui;

import org.telegram.messenger.MessagesController;
import org.telegram.ui.ActionBar.AlertDialog;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.List;

// Veyra: per-folder rules of one scope. Each chat folder can always include its chats, never
// include them, or have no rule (chat types decide).
public class VeyraFolderRulesActivity extends VeyraSettingsBaseActivity {

    private final VeyraScope scope;

    public VeyraFolderRulesActivity(int scopeId) {
        this.scope = VeyraScope.byId(scopeId);
    }

    @Override
    protected String getScreenTitle() {
        return "Folder Rules";
    }

    private static String label(Boolean rule) {
        if (rule == null) return "No rule";
        return rule ? "Always include" : "Never include";
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> r = new ArrayList<>();
        if (scope == null) {
            return r;
        }
        ArrayList<MessagesController.DialogFilter> folders = new ArrayList<>();
        ArrayList<MessagesController.DialogFilter> all = getMessagesController().dialogFilters;
        if (all != null) {
            for (int i = 0; i < all.size(); i++) {
                MessagesController.DialogFilter f = all.get(i);
                if (f != null && !f.isDefault()) {
                    folders.add(f);
                }
            }
        }
        if (folders.isEmpty()) {
            r.add(VeyraSettingsRow.shadow());
            r.add(VeyraSettingsRow.info("You have no chat folders. Create folders in Telegram Settings > Folders to use them here."));
            return r;
        }
        r.add(VeyraSettingsRow.header("Folders"));
        for (int i = 0; i < folders.size(); i++) {
            final MessagesController.DialogFilter f = folders.get(i);
            final String name = f.name != null ? f.name : "Folder";
            r.add(VeyraSettingsRow.detail(
                    name,
                    () -> label(scope.getFolderRule(currentAccount, f.id)),
                    i < folders.size() - 1,
                    () -> showRulePicker(f.id, name)
            ));
        }
        r.add(VeyraSettingsRow.info("Chats you change by hand in Included Chats are not affected. If a chat is in an Always folder and a Never folder, Never wins."));
        return r;
    }

    private void showRulePicker(int folderId, String name) {
        if (getParentActivity() == null) {
            return;
        }
        final Boolean[] values = {null, Boolean.TRUE, Boolean.FALSE};
        CharSequence[] labels = new CharSequence[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = label(values[i]);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(name);
        builder.setItems(labels, (dialog, which) -> {
            scope.setFolderRule(currentAccount, folderId, values[which]);
            reloadRows();
        });
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }
}
