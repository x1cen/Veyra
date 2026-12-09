package org.veyra.client;

import android.content.Context;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

public class VeyraMediaConfirm {

    public static void showConfirm(Context context, BaseFragment fragment, String title, String message, Runnable onConfirm) {
        if (context == null && fragment != null) {
            context = fragment.getParentActivity();
        }
        if (context == null) {
            onConfirm.run();
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(title);
        builder.setMessage(message);
        builder.setPositiveButton(LocaleController.getString(R.string.Send), (dialog, which) -> onConfirm.run());
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        // Shown on its own, never through fragment.showDialog: that first dismisses the fragment's open
        // dialog, which is the attach menu while files are picked there. Dismissed with a selection, the
        // menu asks "Discard selection?", and that question stayed on screen after the file was sent.
        // showDialog also refuses during a screen transition, and the send would silently not happen.
        try {
            dialog.show();
        } catch (Exception e) {
            if (fragment != null) {
                fragment.showDialog(dialog);
            }
        }
    }
}
