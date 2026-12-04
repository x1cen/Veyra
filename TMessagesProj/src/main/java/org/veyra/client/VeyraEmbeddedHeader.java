package org.veyra.client;

import android.view.View;

import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBar;

// Veyra: header access for fragments embedded in another screen (DialogOrContactPickerActivity,
// opened by Blocked Users > Block User).
//
// Since 13.2 ContactsActivity uses a SimpleActionBar, so getActionBar() is null. The picker still
// expected a classic ActionBar and crashed when it added that null header to its page and when it
// forwarded its search text. These helpers fall back to the SimpleActionBar.
public final class VeyraEmbeddedHeader {

    private VeyraEmbeddedHeader() {
    }

    public static View get(BaseFragment fragment) {
        ActionBar actionBar = fragment.getActionBar();
        return actionBar != null ? actionBar : fragment.getSimpleActionBar();
    }

    public static void openSearch(BaseFragment fragment) {
        ActionBar actionBar = fragment.getActionBar();
        if (actionBar != null) {
            actionBar.openSearchField("", false);
            return;
        }
        SimpleActionBar simple = fragment.getSimpleActionBar();
        if (simple != null) {
            // no keyboard: the embedded header is hidden, the picker's own search field has the focus
            simple.openSearchField(false, false);
        }
    }

    public static void closeSearch(BaseFragment fragment) {
        ActionBar actionBar = fragment.getActionBar();
        if (actionBar != null) {
            actionBar.closeSearchField(false);
            return;
        }
        SimpleActionBar simple = fragment.getSimpleActionBar();
        if (simple != null) {
            simple.closeSearchField(false);
        }
    }

    public static void setSearchText(BaseFragment fragment, String text) {
        ActionBar actionBar = fragment.getActionBar();
        if (actionBar != null) {
            actionBar.setSearchFieldText(text);
            return;
        }
        SimpleActionBar simple = fragment.getSimpleActionBar();
        if (simple != null) {
            simple.setSearchFieldText(text);
        }
    }
}
