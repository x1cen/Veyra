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
            sb.append("Off · ");
        }
        sb.append(scope.isLimitEnabled(account) ? "Limited" : "All chats");
        int n = scope.getOverrideCount(account);
        if (n > 0) {
            sb.append(" · ").append(n == 1 ? "1 exception" : n + " exceptions");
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
        r.add(VeyraSettingsRow.info("To change a single chat, open ⋮ > Observation inside that chat."));

        r.add(VeyraSettingsRow.header("Accounts"));
        r.add(VeyraSettingsRow.toggle(
                "Separate Settings per Account",
                UserConfig.getActivatedAccountsCount() > 1
                        ? "Each account keeps its own chat scopes"
                        : "Applies when multiple accounts are signed in",
                VeyraScope::isPerAccount,
                val -> { VeyraScope.setPerAccount(val); reloadRows(); },
                false
        ));
        r.add(VeyraSettingsRow.info(VeyraScope.isPerAccount()
                ? "Editing scopes for this account only. When off, all accounts share the first account's scopes."
                : "All accounts share these scopes."));
        return r;
    }
}
