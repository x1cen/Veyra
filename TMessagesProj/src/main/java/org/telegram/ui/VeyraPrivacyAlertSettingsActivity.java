package org.telegram.ui;

import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tlgen.TLGen_Chat;
import org.telegram.tlgen.TLGen_User;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.veyra.client.VeyraPrivacyRadar;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Telegram-styled settings screen for configuring what {@link VeyraPrivacyRadar} monitors
 * and which chats, senders, or categories should be ignored.
 */
public class VeyraPrivacyAlertSettingsActivity extends VeyraSettingsBaseActivity {

    @Override
    protected String getScreenTitle() {
        return "Security & Privacy Alerts";
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> r = new ArrayList<>();
        final int acc = currentAccount;

        // Section 1: Master switch & Alert feed shortcut
        r.add(VeyraSettingsRow.header("Privacy & Security Monitor"));
        r.add(VeyraSettingsRow.toggle(
                "Enable Security Alerts",
                "Monitor chats for privacy exposures and security risks",
                () -> VeyraPrivacyRadar.isEnabled(acc),
                val -> {
                    VeyraPrivacyRadar.setEnabled(acc, val);
                    reloadRows();
                },
                true
        ));
        r.add(VeyraSettingsRow.detail(
                "Alert History",
                () -> {
                    int unread = VeyraPrivacyRadar.getUnreadCount(acc);
                    return unread > 0 ? unread + " unread" : "Open";
                },
                false,
                () -> presentFragment(new VeyraPrivacyAlertsActivity())
        ));
        r.add(VeyraSettingsRow.info("Open the three-dot menu on the main chat screen and tap Security Alerts to view alerts. A red dot appears on the three-dot button whenever an unread alert needs your attention."));

        // Section 2: Detection Categories
        r.add(VeyraSettingsRow.header("What to Detect"));
        r.add(VeyraSettingsRow.toggle(
                "Phone Number Exposure",
                "Detect your phone number in international, local, or Persian/Arabic digits",
                () -> VeyraPrivacyRadar.isTypeEnabled(acc, VeyraPrivacyRadar.TYPE_PHONE),
                val -> VeyraPrivacyRadar.setTypeEnabled(acc, VeyraPrivacyRadar.TYPE_PHONE, val),
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.toggle(
                "Numeric User ID Exposure",
                "Detect when your Telegram User ID or tg://user?id link is shared",
                () -> VeyraPrivacyRadar.isTypeEnabled(acc, VeyraPrivacyRadar.TYPE_USER_ID),
                val -> VeyraPrivacyRadar.setTypeEnabled(acc, VeyraPrivacyRadar.TYPE_USER_ID, val),
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.toggle(
                "Mentions & Profile Links",
                "Alert on @username, t.me links, and direct mentions",
                () -> VeyraPrivacyRadar.isTypeEnabled(acc, VeyraPrivacyRadar.TYPE_MENTION),
                val -> VeyraPrivacyRadar.setTypeEnabled(acc, VeyraPrivacyRadar.TYPE_MENTION, val),
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.toggle(
                "Your Messages Forwarded",
                "Alert when someone forwards your message with your identity attached",
                () -> VeyraPrivacyRadar.isTypeEnabled(acc, VeyraPrivacyRadar.TYPE_FORWARDED),
                val -> VeyraPrivacyRadar.setTypeEnabled(acc, VeyraPrivacyRadar.TYPE_FORWARDED, val),
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.toggle(
                "Login & Phishing Risks",
                "Alert on Telegram login activity and suspicious phishing links",
                () -> VeyraPrivacyRadar.isTypeEnabled(acc, VeyraPrivacyRadar.TYPE_SECURITY),
                val -> VeyraPrivacyRadar.setTypeEnabled(acc, VeyraPrivacyRadar.TYPE_SECURITY, val),
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.toggle(
                "Custom Watched Info",
                "Monitor additional personal info (email, secondary phone, real name, ID)",
                () -> VeyraPrivacyRadar.isTypeEnabled(acc, VeyraPrivacyRadar.TYPE_CUSTOM),
                val -> {
                    VeyraPrivacyRadar.setTypeEnabled(acc, VeyraPrivacyRadar.TYPE_CUSTOM, val);
                    reloadRows();
                },
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.detail(
                "Watched Keywords",
                () -> {
                    int n = VeyraPrivacyRadar.getCustomKeywords(acc).size();
                    return n == 0 ? "None" : n + " added";
                },
                false,
                this::manageCustomKeywords
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc) && VeyraPrivacyRadar.isTypeEnabled(acc, VeyraPrivacyRadar.TYPE_CUSTOM)));
        r.add(VeyraSettingsRow.shadow());

        // Section 3: Ignore Rules & Noise Control
        r.add(VeyraSettingsRow.header("Ignore & Noise Filters"));
        r.add(VeyraSettingsRow.toggle(
                "Accidental Leak Guard",
                "Warn if you accidentally paste your phone or watched info in a group or channel",
                () -> VeyraPrivacyRadar.isTypeEnabled(acc, VeyraPrivacyRadar.TYPE_OUTGOING_LEAK),
                val -> VeyraPrivacyRadar.setTypeEnabled(acc, VeyraPrivacyRadar.TYPE_OUTGOING_LEAK, val),
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.toggle(
                "Groups & Channels Only",
                "Ignore private 1-on-1 chats (except Telegram security notices)",
                () -> VeyraPrivacyRadar.isGroupsChannelsOnly(acc),
                val -> VeyraPrivacyRadar.setGroupsChannelsOnly(acc, val),
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.toggle(
                "Ignore Contacts",
                "Skip alerts from users saved in your Telegram Contacts",
                () -> VeyraPrivacyRadar.isIgnoreContacts(acc),
                val -> VeyraPrivacyRadar.setIgnoreContacts(acc, val),
                true
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.detail(
                "Ignored Chats",
                () -> {
                    int n = VeyraPrivacyRadar.getIgnoredChats(acc).size();
                    return n == 0 ? "None" : String.valueOf(n);
                },
                true,
                this::manageIgnoredChats
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.detail(
                "Ignored Senders",
                () -> {
                    int n = VeyraPrivacyRadar.getIgnoredSenders(acc).size();
                    return n == 0 ? "None" : String.valueOf(n);
                },
                false,
                this::manageIgnoredSenders
        ).enabledWhen(() -> VeyraPrivacyRadar.isEnabled(acc)));

        r.add(VeyraSettingsRow.info("Saved Messages is always excluded. You can also ignore any chat, sender, or category directly by tapping an alert."));
        return r;
    }

    private void manageCustomKeywords() {
        Context context = getParentActivity();
        if (context == null) return;
        List<String> keywords = VeyraPrivacyRadar.getCustomKeywords(currentAccount);
        List<CharSequence> items = new ArrayList<>();
        items.add("+ Add Watched Keyword");
        for (String k : keywords) {
            items.add("Remove \"" + k + "\"");
        }
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Watched Keywords");
        b.setItems(items.toArray(new CharSequence[0]), (d, which) -> {
            if (which == 0) {
                showAddKeywordDialog();
            } else {
                int idx = which - 1;
                if (idx >= 0 && idx < keywords.size()) {
                    VeyraPrivacyRadar.removeCustomKeyword(currentAccount, keywords.get(idx));
                    reloadRows();
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Keyword removed").show();
                }
            }
        });
        b.setNegativeButton(LocaleController.getString(R.string.Close), null);
        showDialog(b.create());
    }

    private void showAddKeywordDialog() {
        Context context = getParentActivity();
        if (context == null) return;
        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setHint("Email, secondary phone, real name, ID...");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setSingleLine(true);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField),
                Theme.getColor(Theme.key_dialogInputFieldActivated),
                Theme.getColor(Theme.key_text_RedBold));
        field.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));

        FrameLayout box = new FrameLayout(context);
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 4, 24, 8));

        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Add Watched Info");
        b.setView(box);
        b.setPositiveButton(LocaleController.getString(R.string.Add), (d, w) -> {
            String val = field.getText() != null ? field.getText().toString().trim() : "";
            if (val.length() < 3) {
                BulletinFactory.of(this).createErrorBulletin("Enter at least 3 characters").show();
                return;
            }
            VeyraPrivacyRadar.addCustomKeyword(currentAccount, val);
            reloadRows();
            BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Watching \"" + val + "\"").show();
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(b.create());
    }

    private void manageIgnoredChats() {
        Context context = getParentActivity();
        if (context == null) return;
        Set<Long> set = VeyraPrivacyRadar.getIgnoredChats(currentAccount);
        if (set.isEmpty()) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "No ignored chats yet. Tap an alert to ignore its chat.").show();
            return;
        }
        List<Long> ids = new ArrayList<>(set);
        CharSequence[] labels = new CharSequence[ids.size()];
        MessagesController mc = MessagesController.getInstance(currentAccount);
        for (int i = 0; i < ids.size(); i++) {
            long did = ids.get(i);
            labels[i] = "Un-ignore: " + resolveDialogLabel(mc, did);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Ignored Chats");
        b.setItems(labels, (d, which) -> {
            if (which >= 0 && which < ids.size()) {
                VeyraPrivacyRadar.setChatIgnored(currentAccount, ids.get(which), false);
                reloadRows();
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Chat removed from ignore list").show();
            }
        });
        b.setNegativeButton(LocaleController.getString(R.string.Close), null);
        showDialog(b.create());
    }

    private void manageIgnoredSenders() {
        Context context = getParentActivity();
        if (context == null) return;
        Set<Long> set = VeyraPrivacyRadar.getIgnoredSenders(currentAccount);
        if (set.isEmpty()) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "No ignored senders yet. Tap an alert to ignore its sender.").show();
            return;
        }
        List<Long> ids = new ArrayList<>(set);
        CharSequence[] labels = new CharSequence[ids.size()];
        MessagesController mc = MessagesController.getInstance(currentAccount);
        for (int i = 0; i < ids.size(); i++) {
            long uid = ids.get(i);
            labels[i] = "Un-ignore: " + resolveUserLabel(mc, uid);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Ignored Senders");
        b.setItems(labels, (d, which) -> {
            if (which >= 0 && which < ids.size()) {
                VeyraPrivacyRadar.setSenderIgnored(currentAccount, ids.get(which), false);
                reloadRows();
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Sender removed from ignore list").show();
            }
        });
        b.setNegativeButton(LocaleController.getString(R.string.Close), null);
        showDialog(b.create());
    }

    private static String resolveDialogLabel(MessagesController mc, long did) {
        if (DialogObject.isChatDialog(did)) {
            TLGen_Chat c = mc.getChat(-did);
            if (c != null && !TextUtils.isEmpty(c.title)) return c.title;
            return "Chat " + (-did);
        }
        return resolveUserLabel(mc, did);
    }

    private static String resolveUserLabel(MessagesController mc, long uid) {
        TLGen_User u = mc.getUser(uid);
        if (u != null) {
            String name = UserObject.getUserName(u);
            if (!TextUtils.isEmpty(name)) return name;
        }
        return "User " + uid;
    }
}
