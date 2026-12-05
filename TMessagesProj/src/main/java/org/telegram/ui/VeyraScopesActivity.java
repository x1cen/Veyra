package org.telegram.ui;

import org.telegram.messenger.UserConfig;
import org.veyra.client.VeyraGhost;
import org.veyra.client.VeyraScope;
import org.veyra.client.VeyraUIConfig;

import java.util.ArrayList;
import java.util.List;

// Veyra: one place for the chat scopes of every feature, plus whether each account has its own.
public class VeyraScopesActivity extends VeyraSettingsBaseActivity {

    @Override
    protected String getScreenTitle() {
        return "Chat Scopes";
    }

    public static boolean isFeatureEnabled(int scopeId) {
        switch (scopeId) {
            case VeyraScope.SCOPE_GHOST_READ: return VeyraGhost.ghostMode && VeyraGhost.hideRead;
            case VeyraScope.SCOPE_ANTI_DELETE: return VeyraUIConfig.antiDeleteEnabled;
            case VeyraScope.SCOPE_HISTORY: return VeyraUIConfig.editHistoryEnabled;
            case VeyraScope.SCOPE_REACTIONS: return VeyraUIConfig.reactionHistoryEnabled;
            case VeyraScope.SCOPE_GROUP_LOG: return VeyraUIConfig.groupLogEnabled;
            default: return false;
        }
    }

    // Short state of a feature's scope, e.g. "Limited · 3 manual changes".
    public static String summary(int account, VeyraScope scope) {
        StringBuilder sb = new StringBuilder();
        if (!isFeatureEnabled(scope.id)) {
            sb.append("Feature off • ");
        }
        sb.append(scope.isLimitEnabled(account) ? "Limited" : "Everywhere");
        int n = scope.getOverrideCount(account);
        if (n > 0) {
            sb.append(" • ").append(n == 1 ? "1 manual change" : n + " manual changes");
        }
        return sb.toString();
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> r = new ArrayList<>();
        r.add(VeyraSettingsRow.header("Features"));
        ArrayList<VeyraScope> scopes = VeyraScope.all();
        for (int i = 0; i < scopes.size(); i++) {
            final VeyraScope scope = scopes.get(i);
            r.add(VeyraSettingsRow.detail(
                    VeyraScopeSettingsActivity.featureName(scope.id),
                    () -> summary(currentAccount, scope),
                    i < scopes.size() - 1,
                    () -> presentFragment(new VeyraScopeSettingsActivity(scope.id))
            ));
        }
        r.add(VeyraSettingsRow.info("A scope decides in which chats a feature works. To change a single chat, open it and choose ⋮ > Veyra in This Chat."));

        r.add(VeyraSettingsRow.header("Accounts"));
        r.add(VeyraSettingsRow.toggle(
                "Separate Settings per Account",
                UserConfig.getActivatedAccountsCount() > 1
                        ? "Each account keeps its own scopes"
                        : "Takes effect when you add another account",
                VeyraScope::isPerAccount,
                val -> { VeyraScope.setPerAccount(val); reloadRows(); },
                false
        ));
        r.add(VeyraSettingsRow.info(VeyraScope.isPerAccount()
                ? "You're editing the scopes of the current account. Turning this off makes every account use the first account's scopes again."
                : "All accounts share the same scopes. When you turn this on, each account starts with a copy of them."));
        return r;
    }
}
