package org.telegram.ui;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.BulletinFactory;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.List;

// Veyra: scope screen of one feature (read receipts, anti-delete, edit history, reaction history).
// Sections follow the order the rules are applied in: Limit Scope, then chat types, folder rules,
// people, and finally the per-chat list.
public class VeyraScopeSettingsActivity extends VeyraSettingsBaseActivity {

    private final int scopeId;
    private final VeyraScope scope;
    private int inScopeCount = -1;
    private int listedCount;

    public VeyraScopeSettingsActivity(int scopeId) {
        this.scopeId = scopeId;
        this.scope = VeyraScope.byId(scopeId);
    }

    public static String featureName(int scopeId) {
        switch (scopeId) {
            case VeyraScope.SCOPE_GHOST_READ: return "Hide Read Receipts";
            case VeyraScope.SCOPE_ANTI_DELETE: return "Keep Deleted Messages";
            case VeyraScope.SCOPE_HISTORY: return "Edit History";
            case VeyraScope.SCOPE_REACTIONS: return "Reaction History";
            case VeyraScope.SCOPE_GROUP_LOG: return "Group Action Log";
            default: return "Feature";
        }
    }

    @Override
    protected String getScreenTitle() {
        return featureName(scopeId);
    }

    private String actionVerb() {
        switch (scopeId) {
            case VeyraScope.SCOPE_GHOST_READ: return "Read receipts are hidden";
            case VeyraScope.SCOPE_ANTI_DELETE: return "Deleted messages are kept";
            case VeyraScope.SCOPE_HISTORY: return "Edits are logged";
            case VeyraScope.SCOPE_REACTIONS: return "Removed reactions are logged";
            case VeyraScope.SCOPE_GROUP_LOG: return "Groups are logged";
            default: return "The feature applies";
        }
    }

    @Override
    public void onResume() {
        // Included Chats, folder or people changes may have moved chats in or out; the base reloads the rows.
        inScopeCount = -1;
        super.onResume();
    }

    private void countInScope() {
        int on = 0;
        int all = 0;
        ArrayList<TLRPC.Dialog> dialogs = getMessagesController().getAllDialogs();
        if (dialogs != null) {
            for (int i = 0; i < dialogs.size(); i++) {
                TLRPC.Dialog d = dialogs.get(i);
                if (d == null || d.id == 0 || scope.isLockedType(currentAccount, d.id)) {
                    continue;
                }
                all++;
                if (scope.isInScope(currentAccount, d.id, true)) {
                    on++;
                }
            }
        }
        inScopeCount = on;
        listedCount = all;
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> r = new ArrayList<>();
        if (scope == null) {
            return r;
        }
        if (inScopeCount < 0) {
            countInScope();
        }
        final boolean limit = scope.isLimitEnabled(currentAccount);

        r.add(VeyraSettingsRow.header("Scope"));
        r.add(VeyraSettingsRow.toggle(
                "Limit Scope",
                limit ? "Only in the chats chosen below" : actionVerb() + (scope.hasLockedOptions() ? " in every supported chat" : " in every chat"),
                () -> scope.isLimitEnabled(currentAccount),
                val -> { scope.setLimitEnabled(currentAccount, val); inScopeCount = -1; reloadRows(); },
                true
        ));
        r.add(VeyraSettingsRow.detail(
                "Included Chats",
                () -> {
                    String count = inScopeCount + " of " + listedCount + " chats";
                    int n = scope.getOverrideCount(currentAccount);
                    if (n == 0) return count;
                    return count + " • " + (n == 1 ? "1 manual change" : n + " manual changes");
                },
                false,
                () -> presentFragment(new VeyraIncludedChatsActivity(scopeId))
        ));
        r.add(VeyraSettingsRow.info(limit
                ? "Rules apply from top to bottom: chats you change by hand, then folders, then chat types. You can also change one chat from its ⋮ menu > Veyra in This Chat."
                : "Turn on Limit Scope to choose chat types and folders. Chats you turn off by hand in Included Chats stay off."));

        int threshold = scope.effectiveThreshold(currentAccount);
        String small = "Up to " + threshold + " members";
        String large = "More than " + threshold + " members";

        // Group Action Log only covers groups: its private-chat and channel sections are left out.
        if (!scope.isLocked(VeyraScope.OPT_PRIVATE)) {
            r.add(VeyraSettingsRow.header("Private Chats"));
            r.add(opt("Private Chats", "One-on-one chats and secret chats", VeyraScope.OPT_PRIVATE, true, true));
            r.add(subOpt("Contacts", "People in your contacts", VeyraScope.OPT_CONTACTS, VeyraScope.OPT_PRIVATE, true));
            r.add(subOpt("Non-Contacts", "Everyone else", VeyraScope.OPT_NON_CONTACTS, VeyraScope.OPT_PRIVATE, true));
            r.add(opt("Bots", scope.isLocked(VeyraScope.OPT_BOTS) ? null : "Chats with bots and messages sent by bots", VeyraScope.OPT_BOTS, false, false));
            r.add(VeyraSettingsRow.shadow());
        }

        r.add(VeyraSettingsRow.header("Private Groups"));
        r.add(opt("Private Groups", "Joined by invite link, no public @username", VeyraScope.OPT_PRIVATE_GROUPS, true, true));
        r.add(subOpt("Small Groups", small, VeyraScope.OPT_PRIVATE_GROUPS_SMALL, VeyraScope.OPT_PRIVATE_GROUPS, true));
        r.add(subOpt("Large Groups", large, VeyraScope.OPT_PRIVATE_GROUPS_LARGE, VeyraScope.OPT_PRIVATE_GROUPS, false));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Public Groups"));
        r.add(opt("Public Groups", "Anyone can find and join them by @username", VeyraScope.OPT_PUBLIC_GROUPS, true, true));
        r.add(subOpt("Small Groups", small, VeyraScope.OPT_PUBLIC_GROUPS_SMALL, VeyraScope.OPT_PUBLIC_GROUPS, true));
        r.add(subOpt("Large Groups", large, VeyraScope.OPT_PUBLIC_GROUPS_LARGE, VeyraScope.OPT_PUBLIC_GROUPS, false));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("All Groups"));
        r.add(opt("Skip Groups I Manage", "Leave out groups where you're the owner or an admin", VeyraScope.OPT_SKIP_GROUPS_OWN_ADMIN, false, true));
        r.add(VeyraSettingsRow.detail(
                "Large Group Limit",
                () -> {
                    int custom = scope.getCustomThreshold(currentAccount);
                    return custom > 0 ? "More than " + custom + " members" : "As Telegram (" + VeyraScope.largeGroupThreshold(currentAccount) + ")";
                },
                false,
                this::showThresholdPicker
        ).enabledWhen(() -> scope.isLimitEnabled(currentAccount)));
        r.add(VeyraSettingsRow.info("By default a group is large when Telegram no longer shows who has seen a message in it."));

        if (!scope.isLocked(VeyraScope.OPT_PRIVATE) || !scope.isLocked(VeyraScope.OPT_PRIVATE_CHANNELS)) {
            r.add(VeyraSettingsRow.header("Channels"));
            r.add(opt("Private Channels", "Channels without a public link", VeyraScope.OPT_PRIVATE_CHANNELS, false, true));
            r.add(opt("Public Channels", "Channels with a public @username link", VeyraScope.OPT_PUBLIC_CHANNELS, false, true));
            r.add(opt("Skip Channels I Manage", "Leave out channels where you're the owner or an admin", VeyraScope.OPT_SKIP_CHANNELS_OWN_ADMIN, false, false));
            r.add(VeyraSettingsRow.shadow());
        }

        r.add(VeyraSettingsRow.header("Folders"));
        r.add(VeyraSettingsRow.detail(
                "Folder Rules",
                () -> {
                    int always = scope.getFolderRuleCount(currentAccount, true);
                    int never = scope.getFolderRuleCount(currentAccount, false);
                    if (always == 0 && never == 0) return "No rules";
                    StringBuilder sb = new StringBuilder();
                    if (always > 0) sb.append(always).append(" always");
                    if (never > 0) {
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(never).append(" never");
                    }
                    return sb.toString();
                },
                false,
                () -> presentFragment(new VeyraFolderRulesActivity(scopeId))
        ).enabledWhen(() -> scope.isLimitEnabled(currentAccount)));
        r.add(VeyraSettingsRow.info("Always or never include every chat in a folder. Never wins when a chat is in both kinds of folder."));

        if (scope.supportsSenderRules()) {
            r.add(VeyraSettingsRow.header("People"));
            r.add(VeyraSettingsRow.detail("Always Include", () -> peopleCount(true), true, () -> openPeople(true)));
            r.add(VeyraSettingsRow.detail("Never Include", () -> peopleCount(false), false, () -> openPeople(false)));
            r.add(VeyraSettingsRow.info("Applies to messages from these people in every chat, whatever the other rules say."));
        }

        r.add(VeyraSettingsRow.header("Manage"));
        r.add(VeyraSettingsRow.button("Copy Settings From…", false, true, this::showCopyFrom));
        r.add(VeyraSettingsRow.button("Reset Manual Changes", true, false, this::showResetAlert)
                .enabledWhen(() -> scope.getOverrideCount(currentAccount) > 0));
        r.add(VeyraSettingsRow.shadow());
        return r;
    }

    private String peopleCount(boolean always) {
        int n = scope.getSenders(currentAccount, always).size();
        if (n == 0) return "Nobody";
        return n == 1 ? "1 person" : n + " people";
    }

    private void openPeople(boolean always) {
        final String title = always ? "Always Include" : "Never Include";
        PrivacyUsersActivity fragment = new PrivacyUsersActivity(PrivacyUsersActivity.TYPE_PRIVACY, scope.getSenders(currentAccount, always), false, always) {
            @Override
            public View createView(Context context) {
                View v = super.createView(context);
                if (simpleActionBar != null) {
                    simpleActionBar.setTitle(title);
                }
                return v;
            }
        };
        fragment.setDelegate((ids, added) -> {
            scope.setSenders(currentAccount, always, ids);
            reloadRows();
        });
        presentFragment(fragment);
    }

    // Top-level option. Parents reload rows so their sub-options enable/disable right away.
    private VeyraSettingsRow opt(String title, String subtitle, String key, boolean isParent, boolean divider) {
        if (scope.isLocked(key)) {
            // Not supported by this feature: shown off and can't be changed.
            return VeyraSettingsRow.toggle(
                    title, "Not supported by this feature",
                    () -> false,
                    val -> { },
                    divider
            ).enabledWhen(() -> false);
        }
        return VeyraSettingsRow.toggle(
                title, subtitle,
                () -> scope.isOn(currentAccount, key),
                val -> { scope.setOn(currentAccount, key, val); inScopeCount = -1; reloadRows(); },
                divider
        ).enabledWhen(() -> scope.isLimitEnabled(currentAccount));
    }

    // Sub-option: only tickable while its parent option is on.
    private VeyraSettingsRow subOpt(String title, String subtitle, String key, String parentKey, boolean divider) {
        return VeyraSettingsRow.toggle(
                title, subtitle,
                () -> scope.isOn(currentAccount, key),
                val -> { scope.setOn(currentAccount, key, val); inScopeCount = -1; reloadRows(); },
                divider
        ).enabledWhen(() -> scope.isLimitEnabled(currentAccount) && scope.isOn(currentAccount, parentKey));
    }

    private void showThresholdPicker() {
        if (getParentActivity() == null) {
            return;
        }
        int[] choices = VeyraScope.THRESHOLD_CHOICES;
        CharSequence[] labels = new CharSequence[choices.length];
        for (int i = 0; i < choices.length; i++) {
            labels[i] = choices[i] == 0
                    ? "As Telegram (" + VeyraScope.largeGroupThreshold(currentAccount) + " members)"
                    : "More than " + choices[i] + " members";
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Large Group Limit");
        builder.setItems(labels, (dialog, which) -> {
            scope.setCustomThreshold(currentAccount, choices[which]);
            inScopeCount = -1;
            reloadRows();
        });
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }

    private void showCopyFrom() {
        if (getParentActivity() == null) {
            return;
        }
        final ArrayList<VeyraScope> others = new ArrayList<>();
        ArrayList<VeyraScope> all = VeyraScope.all();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i) != scope) {
                others.add(all.get(i));
            }
        }
        CharSequence[] labels = new CharSequence[others.size()];
        for (int i = 0; i < others.size(); i++) {
            labels[i] = featureName(others.get(i).id);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Copy Settings From");
        builder.setItems(labels, (dialog, which) -> {
            VeyraScope from = others.get(which);
            scope.copyFrom(currentAccount, from);
            inScopeCount = -1;
            reloadRows();
            try {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Copied from " + featureName(from.id)).show();
            } catch (Throwable ignore) {
            }
        });
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }

    private void showResetAlert() {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Reset Manual Changes");
        builder.setMessage("Remove all manual changes? Every chat will follow your scope rules again.");
        builder.setPositiveButton("Reset", (dialog, which) -> {
            scope.clearOverrides(currentAccount);
            inScopeCount = -1;
            reloadRows();
        });
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }
}
