package org.telegram.ui;

import android.content.Context;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BetaUpdate;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.VeyraUpdateAlertDialog;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraGhost;
import org.veyra.client.VeyraLocalRead;
import org.veyra.client.VeyraScope;
import org.veyra.client.VeyraSettingsBackup;
import org.veyra.client.VeyraUIConfig;
import org.veyra.client.VeyraUpdater;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

// Veyra: settings hub. SECTION_MAIN lists broad categories in the style of Telegram's main
// settings screen. Categories are intentionally generic so new features fit into an existing
// one instead of needing a new category.
public class VeyraSettingsActivity extends VeyraSettingsBaseActivity {

    public static final int SECTION_MAIN = 0;
    public static final int SECTION_PRIVACY = 1;
    public static final int SECTION_CHATS = 2;
    public static final int SECTION_MEDIA = 3;
    public static final int SECTION_APPEARANCE = 4;
    public static final int SECTION_NETWORK = 5;
    public static final int SECTION_GENERAL = 6;
    public static final int SECTION_GHOST = 7;
    public static final int SECTION_CONFIRM_SEND = 8;
    public static final int SECTION_HISTORY = 9;

    private static final int REQUEST_EXPORT_SETTINGS = 0x5645;
    private static final int REQUEST_IMPORT_SETTINGS = 0x5646;
    private static final int REQUEST_EXPORT_DATABASE = 0x5647;
    private static final int REQUEST_IMPORT_DATABASE = 0x5648;

    private final int section;
    private VeyraDatabase.StorageStats cachedStorageStats;
    private VeyraDatabase.AllAccountsStorageStats cachedAllAccountsStats;
    private int storageCalcToken;

    public VeyraSettingsActivity() {
        this(SECTION_MAIN);
    }

    public VeyraSettingsActivity(int section) {
        this.section = section;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (section == SECTION_NETWORK) {
            refreshStorageStats();
        }
    }

    private void refreshStorageStats() {
        final int token = ++storageCalcToken;
        final int account = currentAccount;
        if (UserConfig.getActivatedAccountsCount() > 1) {
            VeyraDatabase.calculateAllAccountsStorageStats(allStats -> {
                if (token != storageCalcToken || fragmentView == null || getParentActivity() == null) {
                    return;
                }
                cachedAllAccountsStats = allStats;
                cachedStorageStats = (allStats != null && account >= 0 && account < allStats.perAccount.length && allStats.perAccount[account] != null)
                        ? allStats.perAccount[account]
                        : new VeyraDatabase.StorageStats(account, 0L, 0L, 0L, null);
                reloadRows();
            });
        } else {
            cachedAllAccountsStats = null;
            VeyraDatabase.calculateStorageStats(account, stats -> {
                if (token != storageCalcToken || fragmentView == null || getParentActivity() == null) {
                    return;
                }
                cachedStorageStats = stats;
                reloadRows();
            });
        }
    }

    @Override
    protected String getScreenTitle() {
        switch (section) {
            case SECTION_PRIVACY: return "Privacy & Security";
            case SECTION_CHATS: return "Chats";
            case SECTION_MEDIA: return "Media";
            case SECTION_NETWORK: return "Data & Storage";
            case SECTION_GENERAL: return "General";
            case SECTION_GHOST: return "Ghost Mode";
            case SECTION_CONFIRM_SEND: return "Confirm Before Sending";
            case SECTION_HISTORY: return "Message History";
            default: return "Veyra Settings";
        }
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> r = new ArrayList<>();
        switch (section) {
            case SECTION_PRIVACY: buildPrivacy(r); break;
            case SECTION_CHATS: buildChats(r); break;
            case SECTION_MEDIA: buildMedia(r); break;
            case SECTION_NETWORK: buildNetwork(r); break;
            case SECTION_GENERAL: buildGeneral(r); break;
            case SECTION_GHOST: buildGhost(r); break;
            case SECTION_CONFIRM_SEND: buildConfirmSend(r); break;
            case SECTION_HISTORY: buildHistory(r); break;
            default: buildMain(r); break;
        }
        return r;
    }

    private VeyraSettingsRow category(IconBackgroundColors color, int icon, String title, String subtitle, int target) {
        VeyraSettingsRow row = VeyraSettingsRow.category(color.top, color.bottom, icon, title, () -> presentFragment(new VeyraSettingsActivity(target)));
        row.subtitle = subtitle;
        return row;
    }

    private void buildMain(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.shadow());
        r.add(category(IconBackgroundColors.GREEN, R.drawable.settings_privacy, "Privacy & Security", "Ghost mode, phone number, identity", SECTION_PRIVACY));
        r.add(category(IconBackgroundColors.ORANGE_DEEP, R.drawable.msg_recent, "Message History", "Deleted messages, edits, Action Log", SECTION_HISTORY));
        VeyraSettingsRow scopes = VeyraSettingsRow.category(IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom, R.drawable.settings_folders, "Chat Scopes", () -> presentFragment(new VeyraScopesActivity()));
        scopes.subtitle = "Where each feature works";
        r.add(scopes);
        r.add(VeyraSettingsRow.shadow());
        r.add(category(IconBackgroundColors.ORANGE, R.drawable.settings_chat, "Chats", "Indicators, groups, chat behavior", SECTION_CHATS));
        r.add(category(IconBackgroundColors.RED, R.drawable.msg_media, "Media", "Send confirmation, playback", SECTION_MEDIA));
        r.add(VeyraSettingsRow.shadow());
        r.add(category(IconBackgroundColors.BLUE_DEEP, R.drawable.settings_data, "Data & Storage", "Download speed, storage, backup", SECTION_NETWORK));
        r.add(category(IconBackgroundColors.GRAY, R.drawable.settings_features, "General", "Calls, updates, backup", SECTION_GENERAL));
        r.add(VeyraSettingsRow.info("Veyra " + VeyraUpdater.currentVersionLabel()));
    }

    private void buildPrivacy(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Ghost Mode"));
        r.add(VeyraSettingsRow.toggleWithAction(
                "Ghost Mode",
                VeyraGhost.ghostMode ? "Enabled. Tap to configure options" : "Disabled. Tap to enable",
                () -> VeyraGhost.ghostMode,
                val -> {
                    VeyraGhost.toggleGhostMode();
                    reloadRows();
                },
                false,
                () -> {
                    if (VeyraGhost.ghostMode) {
                        presentFragment(new VeyraSettingsActivity(SECTION_GHOST));
                    } else {
                        VeyraGhost.toggleGhostMode();
                        reloadRows();
                    }
                }
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Account"));
        r.add(VeyraSettingsRow.toggle(
                "Hide My Phone Number",
                "Mask your phone number in accounts list and profile screen",
                () -> VeyraUIConfig.hidePhoneNumber,
                val -> VeyraUIConfig.toggleHidePhoneNumber(),
                true
        ));
        r.add(VeyraSettingsRow.detail(
                "Duress Code",
                org.veyra.client.VeyraDuress::stateText,
                false,
                () -> org.veyra.client.VeyraDuress.showSettings(this, this::reloadRows)
        ));
        r.add(VeyraSettingsRow.info("A second passcode for your Passcode Lock. Entering it instead of the real one logs out every account and erases all of Veyra's data on this phone. Also in Privacy and Security > Passcode Lock."));
    }

    private void showSyncWithTelegramAlert() {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Sync with Telegram");
        builder.setMessage("Forget the chats this device marked as read locally and reload the real read state from Telegram? Chats you read in Ghost Mode will show as unread again.");
        builder.setPositiveButton("Sync", (dialog, which) -> VeyraLocalRead.syncWithTelegram());
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }

    private void buildGhost(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Online Status"));
        r.add(VeyraSettingsRow.toggle(
                "Hide Online Status",
                "Appear offline to other users at all times",
                () -> VeyraGhost.hideOnline,
                val -> { VeyraGhost.toggleHideOnline(); reloadRows(); },
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Go Offline After Sending",
                "Sending a message briefly shows you online; switch back to offline right after",
                () -> VeyraGhost.offlineAfterMessage,
                val -> VeyraGhost.toggleOfflineAfterMessage(),
                false
        ).enabledWhen(() -> VeyraGhost.hideOnline));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Typing & Actions"));
        r.add(VeyraSettingsRow.toggle(
                "Hide Typing & Actions",
                "Don't show others what you're doing in a chat",
                () -> VeyraGhost.hideTyping,
                val -> { VeyraGhost.toggleHideTyping(); reloadRows(); },
                true
        ));
        r.add(VeyraSettingsRow.toggle("Typing", "Text, stickers and other actions",
                () -> VeyraGhost.hideTypingText, val -> VeyraGhost.toggleHideTypingText(), true
        ).enabledWhen(() -> VeyraGhost.hideTyping));
        r.add(VeyraSettingsRow.toggle("Recording Voice", "Recording and uploading voice messages",
                () -> VeyraGhost.hideTypingVoice, val -> VeyraGhost.toggleHideTypingVoice(), true
        ).enabledWhen(() -> VeyraGhost.hideTyping));
        r.add(VeyraSettingsRow.toggle("Recording Video", "Videos and video messages",
                () -> VeyraGhost.hideTypingVideo, val -> VeyraGhost.toggleHideTypingVideo(), true
        ).enabledWhen(() -> VeyraGhost.hideTyping));
        r.add(VeyraSettingsRow.toggle("Uploading Files", "Photos and documents",
                () -> VeyraGhost.hideTypingFiles, val -> VeyraGhost.toggleHideTypingFiles(), false
        ).enabledWhen(() -> VeyraGhost.hideTyping));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Read Receipts"));
        r.add(VeyraSettingsRow.toggle(
                "Hide Read Receipts",
                "Read messages without the sender seeing it",
                () -> VeyraGhost.hideRead,
                val -> { VeyraGhost.toggleHideRead(); reloadRows(); },
                true
        ));
        r.add(VeyraSettingsRow.toggle("Mark as Read on Reply", "Recommended. When you reply, the chat is marked as read",
                () -> VeyraGhost.readOnReply, val -> VeyraGhost.toggleReadOnReply(), true
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.toggle("Secret Chats", "Also hide read receipts in secret chats",
                () -> VeyraGhost.hideSecretRead, val -> VeyraGhost.toggleHideSecretRead(), true
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.toggle("Reactions", "Don't report that you've seen reactions to your messages",
                () -> VeyraGhost.hideReadReactions, val -> VeyraGhost.toggleHideReadReactions(), true
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.toggle("Voice & Video Playback", "Don't report played voice and video messages. Mentions and view-once media are always reported",
                () -> VeyraGhost.hideMediaReceipts, val -> VeyraGhost.toggleHideMediaReceipts(), false
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.toggle("Mark All as Read Stays Local", "The Mark all as read button only clears unread badges on this device. Telegram is not told",
                () -> VeyraGhost.markAllReadLocalOnly, val -> VeyraGhost.toggleMarkAllReadLocalOnly(), true
        ));
        r.add(VeyraSettingsRow.button("Sync with Telegram", false, false, this::showSyncWithTelegramAlert));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Scope"));
        r.add(VeyraSettingsRow.detail(
                "Read Receipt Scope",
                () -> VeyraScopesActivity.summary(currentAccount, VeyraScope.GHOST_READ),
                false,
                () -> presentFragment(new VeyraScopeSettingsActivity(VeyraScope.SCOPE_GHOST_READ))
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.info("Choose the chats where read receipts are hidden. Every other chat sends them as usual."));

        r.add(VeyraSettingsRow.header("Views"));
        r.add(VeyraSettingsRow.toggle(
                "Stealth Story Views",
                "View stories anonymously without appearing in viewer list",
                () -> VeyraGhost.hideStories,
                val -> VeyraGhost.toggleHideStories(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Anonymous Channel Browsing",
                "Reading channel posts doesn't increase their view count",
                () -> VeyraGhost.hideChannelViews,
                val -> VeyraGhost.toggleHideChannelViews(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());
    }

    private void buildHistory(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Deleted Messages"));
        r.add(featureToggle(
                "Keep Deleted Messages",
                "Messages others delete stay in the chat, marked as deleted",
                () -> VeyraUIConfig.antiDeleteEnabled,
                VeyraUIConfig::toggleAntiDelete,
                VeyraScope.SCOPE_ANTI_DELETE,
                false
        ));
        r.add(VeyraSettingsRow.toggle(
                "Keep Chats I Was Removed From",
                "Groups and channels you were removed or banned from, or that were deleted, stay in your list read-only",
                () -> VeyraUIConfig.keepRemovedChats,
                val -> VeyraUIConfig.toggleKeepRemovedChats(),
                true
        ));
        r.add(VeyraSettingsRow.detail("All Deleted Messages", () -> "", true, () -> presentFragment(new VeyraDeletedMessagesActivity())));
        r.add(retentionRow("Keep Deleted Messages For", "deletedRetentionDays", "Keep Deleted Messages For"));
        r.add(VeyraSettingsRow.info("Kept messages and their media are stored only on this device. Manage them in Data & Storage > Manage Veyra Storage. Forever means they are never deleted automatically; otherwise they are removed that long after they were deleted."));

        r.add(VeyraSettingsRow.header("Edits & Reactions"));
        r.add(featureToggle(
                "Edit History",
                "Keep earlier versions of edited messages",
                () -> VeyraUIConfig.editHistoryEnabled,
                VeyraUIConfig::toggleEditHistory,
                VeyraScope.SCOPE_HISTORY,
                true
        ));
        r.add(featureToggle(
                "Reaction History",
                "Remember reactions that were taken back",
                () -> VeyraUIConfig.reactionHistoryEnabled,
                VeyraUIConfig::toggleReactionHistory,
                VeyraScope.SCOPE_REACTIONS,
                false
        ));
        r.add(retentionRow("Keep Edit History For", "editRetentionDays", "Keep Edit History For"));
        r.add(retentionRow("Keep Reaction History For", "reactionRetentionDays", "Keep Reaction History For"));
        r.add(VeyraSettingsRow.info("Long-press a message and choose Edit History or Reaction History to see what changed. Forever keeps every version; otherwise a version is removed that long after it was saved."));

        r.add(VeyraSettingsRow.header("Action Log"));
        r.add(VeyraSettingsRow.toggle(
                "Action Log for Private Chats",
                "Record deleted, edited and reacted messages and every profile change of the people you chat with",
                () -> VeyraUIConfig.actionLogEnabled,
                val -> { VeyraUIConfig.toggleActionLog(); reloadRows(); },
                true
        ));
        r.add(actionLogCategory("Deleted & Edited Messages", "Messages they delete or edit, and a chat deleted for both sides", "actionLogMessages", () -> VeyraUIConfig.actionLogMessages));
        r.add(actionLogCategory("Reactions", "Reactions they add to or take back from messages", "actionLogReactions", () -> VeyraUIConfig.actionLogReactions));
        r.add(actionLogCategory("Profile Changes", "Name, username, photo, phone, bio, emoji status, birthday, Premium, contact", "actionLogProfile", () -> VeyraUIConfig.actionLogProfile));
        r.add(actionLogCategory("Typing Without Sending", "They typed or recorded and stopped without sending anything", "actionLogTyping", () -> VeyraUIConfig.actionLogTyping));
        r.add(actionLogCategory("Last Seen Hidden or Shown", "They hid their last seen from you, or showed it again", "actionLogLastSeen", () -> VeyraUIConfig.actionLogLastSeen));
        r.add(actionLogCategory("New Stories", "When they post stories", "actionLogStories", () -> VeyraUIConfig.actionLogStories));
        r.add(VeyraSettingsRow.toggle(
                "Online Status",
                "When they come online and go offline. Logs a lot",
                () -> VeyraUIConfig.actionLogOnline,
                val -> VeyraUIConfig.toggleActionLogOnline(),
                true
        ).enabledWhen(() -> VeyraUIConfig.actionLogEnabled));
        r.add(retentionRow("Keep Entries For", "actionLogRetentionDays", "Keep Action Log Entries For"));
        r.add(VeyraSettingsRow.detail(
                "Everyone's Action Log",
                () -> {
                    int watched = org.veyra.client.VeyraActionWatch.count(currentAccount);
                    return watched > 0 ? watched + " watched" : "";
                },
                true,
                () -> presentFragment(new VeyraActionLogDashboardActivity())
        ));
        r.add(VeyraSettingsRow.button("Clear All Action Logs", true, false, this::confirmClearActionLogs));
        r.add(VeyraSettingsRow.info("Open a person's log from the clock icon next to \u22ee in their profile; there you can also watch them (a notification for each new event) or export the log as CSV or JSON. Bots and Telegram's service accounts are not logged. Stored only on this device."));

        r.add(VeyraSettingsRow.header("Group Action Log"));
        r.add(featureToggle(
                "Group Action Log",
                "Record who joins, leaves, is added or removed, renames, pins, and deleted and edited messages in groups",
                () -> VeyraUIConfig.groupLogEnabled,
                () -> VeyraUIConfig.setGroupLogEnabled(!VeyraUIConfig.groupLogEnabled),
                VeyraScope.SCOPE_GROUP_LOG,
                true
        ));
        r.add(retentionRow("Keep Group Entries For", "groupLogRetentionDays", "Keep Group Action Log Entries For"));
        r.add(VeyraSettingsRow.detail("All Groups' Logs", () -> "", false, () -> presentFragment(new VeyraGroupLogActivity(0))));
        r.add(VeyraSettingsRow.info("Off by default. By default it covers small private groups where you're not an admin; tap the switch's row to change which groups. Groups you manage already have Telegram's own Recent Actions. Open a group's log from the clock icon next to \u22ee in its profile. Stored only on this device."));
    }

    private VeyraSettingsRow actionLogCategory(String title, String subtitle, String key, java.util.function.BooleanSupplier getter) {
        return VeyraSettingsRow.toggle(title, subtitle, getter, val -> VeyraUIConfig.setActionLogCategory(key, val), true)
                .enabledWhen(() -> VeyraUIConfig.actionLogEnabled);
    }

    // 0 = forever: nothing is deleted automatically (the default for every kind of history).
    private static final int[] RETENTION_DAYS = {0, 7, 30, 90, 180, 365};

    private static String retentionTitle(int days) {
        switch (days) {
            case 0: return "Forever";
            case 365: return "1 Year";
            default: return days + " Days";
        }
    }

    private VeyraSettingsRow retentionRow(String title, String key, String dialogTitle) {
        return VeyraSettingsRow.detail(title, () -> retentionTitle(VeyraUIConfig.getRetentionDays(key)), true,
                () -> pickRetention(key, dialogTitle));
    }

    private void pickRetention(String key, String dialogTitle) {
        Context context = getParentActivity();
        if (context == null) return;
        int current = VeyraUIConfig.getRetentionDays(key);
        CharSequence[] options = new CharSequence[RETENTION_DAYS.length];
        for (int i = 0; i < options.length; i++) {
            options[i] = (RETENTION_DAYS[i] == current ? "\u2713  " : "") + retentionTitle(RETENTION_DAYS[i]);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle(dialogTitle);
        b.setItems(options, (d, which) -> {
            int days = RETENTION_DAYS[which];
            if (days == current) return;
            Runnable apply = () -> {
                VeyraUIConfig.setRetentionDays(key, days);
                if ("actionLogRetentionDays".equals(key)) {
                    org.veyra.client.VeyraActionLog.applyRetention();
                } else {
                    org.veyra.client.VeyraRetention.applyNow();
                }
                reloadRows();
            };
            if (days == 0 || current != 0 && days >= current) {
                apply.run();
                return;
            }
            // Shortening the period deletes data at once: ask first.
            AlertDialog.Builder confirm = new AlertDialog.Builder(context);
            confirm.setTitle(dialogTitle);
            confirm.setMessage("Everything older than " + retentionTitle(days).toLowerCase(java.util.Locale.US) + " is deleted now and can't be brought back.");
            confirm.setPositiveButton("Delete Older", (d2, w2) -> apply.run());
            confirm.setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Cancel), null);
            showDialog(confirm.create());
        });
        showDialog(b.create());
    }

    private void confirmClearActionLogs() {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Clear All Action Logs");
        builder.setMessage("Delete the Action Log of every chat in this account? This can't be undone.");
        builder.setPositiveButton("Clear", (dialog, which) -> org.veyra.client.VeyraActionLog.clear(currentAccount, 0, () -> {
            try {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Action Logs cleared").show();
            } catch (Throwable ignore) {
            }
        }));
        builder.setNegativeButton("Cancel", null);
        AlertDialog alert = builder.create();
        showDialog(alert);
        alert.redPositive();
    }

    // A feature switch whose row opens the feature's scope while it's on.
    private VeyraSettingsRow featureToggle(String title, String description, java.util.function.BooleanSupplier getter, Runnable toggle, int scopeId, boolean divider) {
        return VeyraSettingsRow.toggleWithAction(
                title,
                getter.getAsBoolean()
                        ? VeyraScopesActivity.summary(currentAccount, VeyraScope.byId(scopeId)) + ". Tap to choose chats"
                        : description,
                getter,
                val -> {
                    toggle.run();
                    reloadRows();
                },
                divider,
                () -> {
                    if (getter.getAsBoolean()) {
                        presentFragment(new VeyraScopeSettingsActivity(scopeId));
                    } else {
                        toggle.run();
                        reloadRows();
                    }
                }
        );
    }

    private void buildChats(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Indicators"));
        r.add(VeyraSettingsRow.toggle(
                "Feature Icons in Chats",
                "Next to the chat name at the top of a chat: a ghost when read receipts are hidden, a shield when deleted messages are kept",
                () -> VeyraUIConfig.showChatFeatureBadges,
                val -> VeyraUIConfig.toggleShowChatFeatureBadges(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Mark Chats Deleted by Others",
                "A red trash icon next to the chat name at the top of chats the other person deleted for both sides",
                () -> VeyraUIConfig.markPeerDeletedChats,
                val -> VeyraUIConfig.toggleMarkPeerDeletedChats(),
                false
        ));
        r.add(VeyraSettingsRow.info("The trash icon needs Keep Deleted Messages: Veyra can only tell a chat was wiped if it kept its messages."));

        r.add(VeyraSettingsRow.header("Groups"));
        r.add(VeyraSettingsRow.toggle(
                "Ignore Blocked Users",
                "Blur media and collapse messages from people you blocked",
                () -> VeyraUIConfig.ignoreBlocked,
                val -> VeyraUIConfig.toggleIgnoreBlocked(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Behavior"));
        r.add(VeyraSettingsRow.toggle(
                "Hide Keyboard on Scroll",
                "Dismiss keyboard automatically when dragging message list",
                () -> VeyraUIConfig.hideKeyboardOnChatScroll,
                val -> VeyraUIConfig.toggleHideKeyboardOnChatScroll(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Disable Jump to Next Channel",
                "Stop pull-to-jump to next unread channel at the bottom",
                () -> VeyraUIConfig.disableJumpToNextChannel,
                val -> VeyraUIConfig.toggleDisableJumpToNextChannel(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());
    }

    private void buildMedia(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Confirm Before Sending"));
        r.add(VeyraSettingsRow.toggleWithAction(
                "Confirm Before Sending",
                VeyraUIConfig.confirmBeforeSending ? "Enabled. Tap to configure media types" : "Disabled. Tap to enable",
                () -> VeyraUIConfig.confirmBeforeSending,
                val -> {
                    VeyraUIConfig.toggleConfirmBeforeSending();
                    reloadRows();
                },
                false,
                () -> {
                    if (VeyraUIConfig.confirmBeforeSending) {
                        presentFragment(new VeyraSettingsActivity(SECTION_CONFIRM_SEND));
                    } else {
                        VeyraUIConfig.toggleConfirmBeforeSending();
                        reloadRows();
                    }
                }
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Playback"));
        r.add(VeyraSettingsRow.toggle(
                "Disable Voice Auto-Play",
                "Play only the selected voice note and do not auto-play next",
                () -> VeyraUIConfig.disableVoiceAutoPlay,
                val -> VeyraUIConfig.toggleDisableVoiceAutoPlay(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());
    }

    private void buildConfirmSend(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Media Confirmation Types"));
        r.add(VeyraSettingsRow.toggle(
                "Photos & Videos",
                "Ask for confirmation before sending photos and videos",
                () -> VeyraUIConfig.confirmSendPhotoVideo,
                val -> VeyraUIConfig.toggleConfirmSendPhotoVideo(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Voice Messages",
                "Review voice notes and ask for confirmation before sending",
                () -> VeyraUIConfig.confirmSendVoice,
                val -> VeyraUIConfig.toggleConfirmSendVoice(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Video Messages",
                "Ask for confirmation before sending round video messages",
                () -> VeyraUIConfig.confirmSendRoundVideo,
                val -> VeyraUIConfig.toggleConfirmSendRoundVideo(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "GIFs",
                "Ask for confirmation before sending GIFs",
                () -> VeyraUIConfig.confirmSendGif,
                val -> VeyraUIConfig.toggleConfirmSendGif(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Stickers",
                "Ask for confirmation before sending stickers",
                () -> VeyraUIConfig.confirmSendSticker,
                val -> VeyraUIConfig.toggleConfirmSendSticker(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Files & Documents",
                "Ask for confirmation before sending files and documents",
                () -> VeyraUIConfig.confirmSendDocument,
                val -> VeyraUIConfig.toggleConfirmSendDocument(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Audio & Music",
                "Ask for confirmation before sending audio files",
                () -> VeyraUIConfig.confirmSendAudio,
                val -> VeyraUIConfig.toggleConfirmSendAudio(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());
    }

    private void buildNetwork(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Downloads"));
        r.add(VeyraSettingsRow.detail(
                "Download Speed Boost",
                () -> {
                    switch (VeyraUIConfig.downloadSpeedBoost) {
                        case 2: return "Extreme (12 threads / 1MB)";
                        case 1: return "Fast (8 threads / 512KB)";
                        default: return "Standard (Off)";
                    }
                },
                false,
                () -> {
                    Context context = getParentActivity();
                    if (context == null) return;
                    AlertDialog.Builder b = new AlertDialog.Builder(context);
                    b.setTitle("Download Speed Boost");
                    CharSequence[] options = new CharSequence[]{"Standard (Off)", "Fast (8 connections)", "Extreme (12 connections)"};
                    b.setItems(options, (d, which) -> {
                        VeyraUIConfig.setDownloadSpeedBoost(which);
                        reloadRows();
                    });
                    showDialog(b.create());
                }
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Storage"));
        r.add(VeyraSettingsRow.detail(
                "Manage Veyra Storage",
                () -> {
                    if (cachedStorageStats == null) {
                        return "Calculating...";
                    }
                    if (UserConfig.getActivatedAccountsCount() > 1
                            && cachedAllAccountsStats != null
                            && cachedAllAccountsStats.totalBytes != cachedStorageStats.totalBytes) {
                        return AndroidUtilities.formatFileSize(cachedStorageStats.totalBytes)
                                + " • All: " + AndroidUtilities.formatFileSize(cachedAllAccountsStats.totalBytes);
                    }
                    return AndroidUtilities.formatFileSize(cachedStorageStats.totalBytes);
                },
                true,
                () -> presentFragment(new VeyraStorageActivity())
        ));
        r.add(VeyraSettingsRow.button(
                "Clear Veyra Database",
                true,
                false,
                this::showClearVeyraDatabaseAlert
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Database Backup"));
        r.add(VeyraSettingsRow.button("Export Veyra Database", false, true, () -> pickFile(true, REQUEST_EXPORT_DATABASE, "veyra-database-")));
        r.add(VeyraSettingsRow.button("Import Veyra Database", false, false, () -> pickFile(false, REQUEST_IMPORT_DATABASE, null)));
        r.add(VeyraSettingsRow.info("One .zip file with kept deleted messages, edit and reaction history and Action Logs of all your accounts, plus your Veyra settings. Import adds to what is already here and never deletes. Media files of kept messages are not included."));
    }

    public static long getVeyraDataSize(int account) {
        return VeyraDatabase.calculateStorageStatsSync(account).totalBytes;
    }

    private void showClearVeyraDatabaseAlert() {
        if (getParentActivity() == null) return;
        final boolean multiAccountWithExtraData = UserConfig.getActivatedAccountsCount() > 1
                && cachedAllAccountsStats != null
                && cachedAllAccountsStats.totalBytes > 0
                && (cachedStorageStats == null || cachedAllAccountsStats.totalBytes > cachedStorageStats.totalBytes);

        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Clear Veyra Database");
        builder.setMessage("This will permanently delete all saved anti-deleted messages, media files, edit history logs and reaction records for this account.");
        builder.setPositiveButton("Clear", (dialog, which) -> purgeSingleAccount(currentAccount));
        if (multiAccountWithExtraData) {
            builder.setNeutralButton("Clear All Accounts", (dialog, which) -> purgeAllAccounts());
        }
        builder.setNegativeButton("Cancel", null);
        AlertDialog alert = builder.create();
        showDialog(alert);
        TextView btn = (TextView) alert.getButton(DialogInterface.BUTTON_POSITIVE);
        if (btn != null) {
            btn.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
        if (multiAccountWithExtraData) {
            TextView neutralBtn = (TextView) alert.getButton(DialogInterface.BUTTON_NEUTRAL);
            if (neutralBtn != null) {
                neutralBtn.setTextColor(Theme.getColor(Theme.key_text_RedBold));
            }
        }
    }

    private void purgeSingleAccount(final int account) {
        if (getParentActivity() == null) return;
        final AlertDialog progressDialog = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progressDialog.setCanCancel(false);
        showDialog(progressDialog);
        VeyraDatabase.purgeAntiDeletedMessages(account, 0, () -> {
            try {
                progressDialog.dismiss();
            } catch (Throwable ignored) {}
            cachedStorageStats = null;
            cachedAllAccountsStats = null;
            refreshStorageStats();
            reloadRows();
            try {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.fire_on, "Veyra database cleared").show();
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    private void purgeAllAccounts() {
        if (getParentActivity() == null) return;
        ArrayList<Integer> accounts = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                accounts.add(a);
            }
        }
        if (accounts.isEmpty()) {
            return;
        }
        final AlertDialog progressDialog = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progressDialog.setCanCancel(false);
        showDialog(progressDialog);
        final AtomicInteger remaining = new AtomicInteger(accounts.size());
        for (int i = 0; i < accounts.size(); i++) {
            final int acc = accounts.get(i);
            VeyraDatabase.purgeAntiDeletedMessages(acc, 0, () -> {
                if (remaining.decrementAndGet() == 0) {
                    try {
                        progressDialog.dismiss();
                    } catch (Throwable ignored) {}
                    cachedStorageStats = null;
                    cachedAllAccountsStats = null;
                    refreshStorageStats();
                    reloadRows();
                    try {
                        BulletinFactory.of(this).createSimpleBulletin(R.raw.fire_on, "Veyra database cleared for all accounts").show();
                    } catch (Throwable t) {
                        FileLog.e(t);
                    }
                }
            });
        }
    }

    private void buildGeneral(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Calls"));
        r.add(VeyraSettingsRow.toggle(
                "Ask Before Calling",
                "Show confirmation dialog before initiating voice or video calls",
                () -> VeyraUIConfig.askBeforeCall,
                val -> VeyraUIConfig.toggleAskBeforeCall(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Updates"));
        r.add(VeyraSettingsRow.detail("Installed Version", VeyraUpdater.currentVersionLabel(), true));
        r.add(VeyraSettingsRow.toggle(
                "Check for Updates Automatically",
                "Look for new Veyra releases on GitHub every few hours",
                () -> VeyraUpdater.getInstance().autoCheck,
                val -> VeyraUpdater.getInstance().setAutoCheck(!VeyraUpdater.getInstance().autoCheck),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Beta Channel",
                "Get beta builds from the dev branch. Off: stable builds from master only",
                () -> VeyraUpdater.getInstance().betaChannel,
                val -> VeyraUpdater.getInstance().setBetaChannel(!VeyraUpdater.getInstance().betaChannel),
                true
        ));
        r.add(VeyraSettingsRow.button("Check for Updates", false, false, this::checkForUpdatesNow));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Backup"));
        r.add(VeyraSettingsRow.button("Export Settings", false, true, this::exportSettings));
        r.add(VeyraSettingsRow.button("Import Settings", false, false, this::importSettings));
        r.add(VeyraSettingsRow.info("Saves your Veyra settings and chat scopes to a file. API credentials, device identity and kept messages are never included."));
    }

    private void exportSettings() {
        pickFile(true, REQUEST_EXPORT_SETTINGS, "veyra-settings-");
    }

    private void importSettings() {
        pickFile(false, REQUEST_IMPORT_SETTINGS, null);
    }

    // Opens the system file picker: a new file to save (namePrefix + date) or an existing one to open.
    private void pickFile(boolean save, int requestCode, String namePrefix) {
        try {
            Intent intent = new Intent(save ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            if (save) {
                boolean zip = requestCode == REQUEST_EXPORT_DATABASE;
                intent.setType(zip ? "application/zip" : "application/json");
                intent.putExtra(Intent.EXTRA_TITLE, namePrefix + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + (zip ? ".zip" : ".json"));
            } else {
                intent.setType("*/*");
            }
            startActivityForResult(intent, requestCode);
        } catch (Throwable t) {
            FileLog.e(t);
            BulletinFactory.of(this).createErrorBulletin(save ? "No app to save files with" : "No app to open files with").show();
        }
    }

    private AlertDialog showProgress() {
        AlertDialog progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(false);
        showDialog(progress);
        return progress;
    }

    private static void dismiss(AlertDialog dialog) {
        try {
            dialog.dismiss();
        } catch (Throwable ignore) {
        }
    }

    private void exportDatabase(Uri uri, ContentResolver resolver) {
        final AlertDialog progress = showProgress();
        Utilities.globalQueue.postRunnable(() -> {
            int accounts = -1;
            try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
                if (out != null) {
                    accounts = org.veyra.client.VeyraDatabaseBackup.exportTo(out);
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
            final int n = accounts;
            AndroidUtilities.runOnUIThread(() -> {
                dismiss(progress);
                if (getParentActivity() == null) return;
                if (n >= 0) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, n == 1 ? "Database exported" : "Database of " + n + " accounts exported").show();
                } else {
                    BulletinFactory.of(this).createErrorBulletin("Couldn't export the database").show();
                }
            });
        });
    }

    private void importDatabase(Uri uri, ContentResolver resolver) {
        final AlertDialog progress = showProgress();
        Utilities.globalQueue.postRunnable(() -> {
            org.veyra.client.VeyraDatabaseBackup.BackupFile file = null;
            String error = null;
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in != null) {
                    file = org.veyra.client.VeyraDatabaseBackup.read(in);
                }
            } catch (IllegalArgumentException e) {
                error = e.getMessage();
            } catch (Throwable t) {
                FileLog.e(t);
            }
            final org.veyra.client.VeyraDatabaseBackup.BackupFile backup = file;
            final String err = error != null ? error : "This file is not a Veyra database backup";
            AndroidUtilities.runOnUIThread(() -> {
                dismiss(progress);
                if (backup == null) {
                    if (getParentActivity() != null) BulletinFactory.of(this).createErrorBulletin(err).show();
                    return;
                }
                if (getParentActivity() == null) {
                    backup.discard();
                    return;
                }
                confirmDatabaseImport(backup);
            });
        });
    }

    private void confirmDatabaseImport(org.veyra.client.VeyraDatabaseBackup.BackupFile backup) {
        int total = backup.accountCount();
        int matching = backup.matchingAccounts();
        if (matching == 0) {
            backup.discard();
            BulletinFactory.of(this).createErrorBulletin("This backup is from accounts that aren't logged in here").show();
            return;
        }
        String message = "Add the kept messages, edit and reaction history and Action Logs from this backup? Nothing already on this device is deleted.";
        if (matching < total) {
            message += "\n\n" + (total - matching) + " of the " + total + " accounts in the backup aren't logged in here and will be skipped.";
        }
        final boolean[] handled = {false};
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Import Veyra Database");
        builder.setMessage(message);
        builder.setPositiveButton("Import", (dialog, which) -> { handled[0] = true; runDatabaseImport(backup, false); });
        if (backup.hasSettings()) {
            builder.setNeutralButton("Import with Settings", (dialog, which) -> { handled[0] = true; runDatabaseImport(backup, true); });
        }
        builder.setNegativeButton("Cancel", (dialog, which) -> { });
        AlertDialog alert = builder.create();
        alert.setOnDismissListener(d -> {
            if (!handled[0]) {
                Utilities.globalQueue.postRunnable(backup::discard);
            }
        });
        showDialog(alert);
    }

    private void runDatabaseImport(org.veyra.client.VeyraDatabaseBackup.BackupFile backup, boolean withSettings) {
        final AlertDialog progress = showProgress();
        Utilities.globalQueue.postRunnable(() -> {
            org.veyra.client.VeyraDatabaseBackup.Result result = null;
            try {
                result = org.veyra.client.VeyraDatabaseBackup.apply(backup, withSettings);
            } catch (Throwable t) {
                FileLog.e(t);
            }
            final org.veyra.client.VeyraDatabaseBackup.Result r = result;
            AndroidUtilities.runOnUIThread(() -> {
                dismiss(progress);
                cachedStorageStats = null;
                cachedAllAccountsStats = null;
                if (getParentActivity() == null) return;
                if (section == SECTION_NETWORK) refreshStorageStats();
                reloadRows();
                if (r == null) {
                    BulletinFactory.of(this).createErrorBulletin("Import failed").show();
                } else {
                    String text = r.accounts == 1 ? "Database imported" : "Imported " + r.accounts + " accounts";
                    if (r.settingsRestored) text += " with settings";
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, text).show();
                }
            });
        });
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_EXPORT_SETTINGS && requestCode != REQUEST_IMPORT_SETTINGS
                && requestCode != REQUEST_EXPORT_DATABASE && requestCode != REQUEST_IMPORT_DATABASE) {
            super.onActivityResultFragment(requestCode, resultCode, data);
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null || getParentActivity() == null) {
            return;
        }
        final Uri uri = data.getData();
        final ContentResolver resolver = getParentActivity().getContentResolver();
        if (requestCode == REQUEST_EXPORT_DATABASE) {
            exportDatabase(uri, resolver);
            return;
        }
        if (requestCode == REQUEST_IMPORT_DATABASE) {
            importDatabase(uri, resolver);
            return;
        }
        if (requestCode == REQUEST_EXPORT_SETTINGS) {
            Utilities.globalQueue.postRunnable(() -> {
                boolean ok = false;
                try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
                    if (out != null) {
                        out.write(VeyraSettingsBackup.exportJson().getBytes(StandardCharsets.UTF_8));
                        ok = true;
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                }
                final boolean success = ok;
                AndroidUtilities.runOnUIThread(() -> {
                    if (getParentActivity() == null) return;
                    if (success) {
                        BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Settings exported").show();
                    } else {
                        BulletinFactory.of(this).createErrorBulletin("Couldn't save the file").show();
                    }
                });
            });
        } else {
            Utilities.globalQueue.postRunnable(() -> {
                String text = null;
                try (InputStream in = resolver.openInputStream(uri)) {
                    if (in != null) {
                        ByteArrayOutputStream buf = new ByteArrayOutputStream();
                        byte[] chunk = new byte[8192];
                        int n;
                        while ((n = in.read(chunk)) > 0 && buf.size() < 4 * 1024 * 1024) {
                            buf.write(chunk, 0, n);
                        }
                        text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                    }
                } catch (Throwable t) {
                    FileLog.e(t);
                }
                final String json = text;
                AndroidUtilities.runOnUIThread(() -> confirmImport(json));
            });
        }
    }

    private void confirmImport(String json) {
        if (getParentActivity() == null) {
            return;
        }
        if (json == null) {
            BulletinFactory.of(this).createErrorBulletin("Couldn't read the file").show();
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Import Settings");
        builder.setMessage("Replace your current Veyra settings and chat scopes with the ones in this file?");
        builder.setPositiveButton("Import", (dialog, which) -> {
            try {
                int n = VeyraSettingsBackup.importJson(json);
                reloadRows();
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Restored " + n + " settings").show();
            } catch (Throwable t) {
                FileLog.e(t);
                String msg = t instanceof IllegalArgumentException && t.getMessage() != null ? t.getMessage() : "This file is not a Veyra settings backup";
                BulletinFactory.of(this).createErrorBulletin(msg).show();
            }
        });
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }

    private void checkForUpdatesNow() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final AlertDialog progress = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(false);
        showDialog(progress);
        VeyraUpdater.getInstance().checkForUpdate(true, () -> {
            try {
                progress.dismiss();
            } catch (Exception ignore) {
            }
            if (getParentActivity() == null) {
                return;
            }
            BetaUpdate update = VeyraUpdater.getInstance().getUpdate();
            if (update != null) {
                showDialog(new VeyraUpdateAlertDialog(getParentActivity(), update, currentAccount));
            } else if (VeyraUpdater.getInstance().lastCheckFailed) {
                BulletinFactory.of(this).createErrorBulletin("Couldn't reach GitHub. Try again later").show();
            } else {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.chats_infotip, "Veyra is up to date").show();
            }
        });
    }
}
