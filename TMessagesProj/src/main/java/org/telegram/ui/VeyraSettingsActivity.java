package org.telegram.ui;

import android.content.Context;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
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
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.VeyraUpdateAlertDialog;
import org.veyra.client.VeyraDatabase;
import org.veyra.client.VeyraGhost;
import org.veyra.client.VeyraLinkPreview;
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
    public static final int SECTION_LIGHT = 10;
    public static final int SECTION_LINK_FIXER = 11;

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
            case SECTION_LIGHT: return "Light Mode";
            case SECTION_LINK_FIXER: return "Link Preview Fixer";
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
            case SECTION_LIGHT: buildLight(r); break;
            case SECTION_LINK_FIXER: buildLinkFixer(r); break;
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
        r.add(category(IconBackgroundColors.GREEN, R.drawable.settings_privacy, "Privacy & Security", "Ghost Mode, hidden phone number", SECTION_PRIVACY));
        r.add(category(IconBackgroundColors.ORANGE_DEEP, R.drawable.msg_recent, "Message History", "Deleted & edited messages, Action Log", SECTION_HISTORY));
        VeyraSettingsRow scopes = VeyraSettingsRow.category(IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom, R.drawable.settings_folders, "Chat Scopes", () -> presentFragment(new VeyraScopesActivity()));
        scopes.subtitle = "Where each feature works";
        r.add(scopes);
        r.add(VeyraSettingsRow.shadow());
        r.add(category(IconBackgroundColors.ORANGE, R.drawable.settings_chat, "Chats", "Chat icons, blocked users, scrolling", SECTION_CHATS));
        r.add(category(IconBackgroundColors.RED, R.drawable.msg_media, "Media", "Confirm before sending, voice playback", SECTION_MEDIA));
        r.add(VeyraSettingsRow.shadow());
        r.add(category(IconBackgroundColors.BLUE_DEEP, R.drawable.settings_data, "Data & Storage", "Light Mode, download speed, storage", SECTION_NETWORK));
        r.add(category(IconBackgroundColors.GRAY, R.drawable.settings_features, "General", "Calls, updates, backup", SECTION_GENERAL));
        r.add(VeyraSettingsRow.info("Veyra " + VeyraUpdater.currentVersionLabel()));
    }

    private void buildPrivacy(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Ghost Mode"));
        r.add(VeyraSettingsRow.toggleWithAction(
                "Ghost Mode",
                VeyraGhost.ghostMode ? "On. Tap for options" : "Off. Tap to turn on",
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
                "Hidden in your profile and the account list",
                () -> VeyraUIConfig.hidePhoneNumber,
                val -> VeyraUIConfig.toggleHidePhoneNumber(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());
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
                "Always appear offline to others",
                () -> VeyraGhost.hideOnline,
                val -> { VeyraGhost.toggleHideOnline(); reloadRows(); },
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Go Offline After Sending",
                "Sending shows you online; go offline again right away",
                () -> VeyraGhost.offlineAfterMessage,
                val -> VeyraGhost.toggleOfflineAfterMessage(),
                false
        ).enabledWhen(() -> VeyraGhost.hideOnline));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Typing & Actions"));
        r.add(VeyraSettingsRow.toggle(
                "Hide Typing & Actions",
                "Others don't see \"typing…\" and similar",
                () -> VeyraGhost.hideTyping,
                val -> { VeyraGhost.toggleHideTyping(); reloadRows(); },
                true
        ));
        r.add(VeyraSettingsRow.toggle("Typing", "Typing, choosing stickers and more",
                () -> VeyraGhost.hideTypingText, val -> VeyraGhost.toggleHideTypingText(), true
        ).enabledWhen(() -> VeyraGhost.hideTyping));
        r.add(VeyraSettingsRow.toggle("Recording Voice", "Recording or sending voice messages",
                () -> VeyraGhost.hideTypingVoice, val -> VeyraGhost.toggleHideTypingVoice(), true
        ).enabledWhen(() -> VeyraGhost.hideTyping));
        r.add(VeyraSettingsRow.toggle("Recording Video", "Recording videos and video messages",
                () -> VeyraGhost.hideTypingVideo, val -> VeyraGhost.toggleHideTypingVideo(), true
        ).enabledWhen(() -> VeyraGhost.hideTyping));
        r.add(VeyraSettingsRow.toggle("Uploading Files", "Sending photos and files",
                () -> VeyraGhost.hideTypingFiles, val -> VeyraGhost.toggleHideTypingFiles(), false
        ).enabledWhen(() -> VeyraGhost.hideTyping));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Read Receipts"));
        r.add(VeyraSettingsRow.toggle(
                "Hide Read Receipts",
                "Read messages without the sender knowing",
                () -> VeyraGhost.hideRead,
                val -> { VeyraGhost.toggleHideRead(); reloadRows(); },
                true
        ));
        r.add(VeyraSettingsRow.toggle("Mark as Read on Reply", "Recommended. Replying marks the chat as read",
                () -> VeyraGhost.readOnReply, val -> VeyraGhost.toggleReadOnReply(), true
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.toggle("Secret Chats", "Also hide read receipts in secret chats",
                () -> VeyraGhost.hideSecretRead, val -> VeyraGhost.toggleHideSecretRead(), true
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.toggle("Reactions", "Seen reactions to your messages aren't reported",
                () -> VeyraGhost.hideReadReactions, val -> VeyraGhost.toggleHideReadReactions(), true
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.toggle("Voice & Video Playback", "Played voice and video messages aren't reported, except mentions and view-once",
                () -> VeyraGhost.hideMediaReceipts, val -> VeyraGhost.toggleHideMediaReceipts(), false
        ).enabledWhen(() -> VeyraGhost.hideRead));
        r.add(VeyraSettingsRow.toggle("Mark All as Read Stays Local", "Mark all as read clears badges only on this device",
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
        r.add(VeyraSettingsRow.info("Other chats send read receipts as usual."));

        r.add(VeyraSettingsRow.header("Views"));
        r.add(VeyraSettingsRow.toggle(
                "Stealth Story Views",
                "Watch stories without appearing in the viewer list",
                () -> VeyraGhost.hideStories,
                val -> VeyraGhost.toggleHideStories(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Anonymous Channel Browsing",
                "Your reading doesn't add to post view counts",
                () -> VeyraGhost.hideChannelViews,
                val -> VeyraGhost.toggleHideChannelViews(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());
    }

    private void buildHistory(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("History & Logs"));
        r.add(VeyraSettingsRow.detail(
                "Deleted & Edited Messages",
                () -> "Unified chat-style history with chat type and event filters",
                true,
                () -> presentFragment(new VeyraDeletedMessagesActivity())
        ));
        r.add(VeyraSettingsRow.detail(
                "Everyone's Action Log",
                () -> {
                    int watched = org.veyra.client.VeyraActionWatch.count(currentAccount);
                    String text = "Everyone's events in one feed";
                    return watched > 0 ? text + " \u2022 " + watched + " watched" : text;
                },
                true,
                () -> presentFragment(new VeyraActionLogDashboardActivity())
        ));
        r.add(VeyraSettingsRow.detail(
                "Watcher & Alerts",
                () -> {
                    int watched = org.veyra.client.VeyraActionWatch.count(currentAccount);
                    if (org.veyra.client.VeyraActionWatch.isGloballyPaused()) {
                        return "Paused (" + org.veyra.client.VeyraActionWatch.formatUntilTime(org.veyra.client.VeyraActionWatch.getGlobalPauseUntilMs()) + ")";
                    }
                    String base = watched == 0 ? "No people watched yet" : watched + (watched == 1 ? " person watched" : " people watched");
                    if (org.veyra.client.VeyraActionWatch.isQuietHoursEnabled()) {
                        return base + " \u2022 Quiet " + org.veyra.client.VeyraActionWatch.formatMinutes(org.veyra.client.VeyraActionWatch.getQuietStartMinutes())
                                + "–" + org.veyra.client.VeyraActionWatch.formatMinutes(org.veyra.client.VeyraActionWatch.getQuietEndMinutes());
                    }
                    return base;
                },
                true,
                () -> presentFragment(new VeyraActionLogDashboardActivity(VeyraActionLogDashboardActivity.TAB_WATCHLIST))
        ));
        r.add(VeyraSettingsRow.detail(
                "All Groups' Logs",
                () -> "Every logged group in one timeline",
                false,
                () -> presentFragment(new VeyraGroupLogActivity(0))
        ));
        r.add(VeyraSettingsRow.info("Browse all kept deleted and edited messages, private Action Logs, Watcher alerts, and group logs from one place."));

        r.add(VeyraSettingsRow.header("Deleted Messages"));
        r.add(featureToggle(
                "Keep Deleted Messages",
                "Messages others delete stay, marked as deleted",
                () -> VeyraUIConfig.antiDeleteEnabled,
                VeyraUIConfig::toggleAntiDelete,
                VeyraScope.SCOPE_ANTI_DELETE,
                false
        ));
        r.add(VeyraSettingsRow.toggle(
                "Keep Chats I Was Removed From",
                "Stay in your list, read-only, after a ban, removal or deletion",
                () -> VeyraUIConfig.keepRemovedChats,
                val -> VeyraUIConfig.toggleKeepRemovedChats(),
                true
        ));
        r.add(retentionRow("Keep Deleted Messages For", "deletedRetentionDays", "Keep Deleted Messages For"));
        r.add(VeyraSettingsRow.info("Stored only on this device. Forever = never removed automatically."));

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
                "Keep reactions people take back",
                () -> VeyraUIConfig.reactionHistoryEnabled,
                VeyraUIConfig::toggleReactionHistory,
                VeyraScope.SCOPE_REACTIONS,
                false
        ));
        r.add(retentionRow("Keep Edit History For", "editRetentionDays", "Keep Edit History For"));
        r.add(retentionRow("Keep Reaction History For", "reactionRetentionDays", "Keep Reaction History For"));
        r.add(VeyraSettingsRow.info("Long-press a message to see its full edit or reaction history."));

        r.add(VeyraSettingsRow.header("Action Log"));
        r.add(VeyraSettingsRow.toggle(
                "Action Log for Private Chats",
                "Deletions, edits, reactions and profile changes of people you chat with",
                () -> VeyraUIConfig.actionLogEnabled,
                val -> { VeyraUIConfig.toggleActionLog(); reloadRows(); },
                true
        ));
        r.add(actionLogCategory("Deleted & Edited Messages", "Also when they delete the whole chat", "actionLogMessages", () -> VeyraUIConfig.actionLogMessages));
        r.add(actionLogCategory("Reactions", "Reactions they add or take back", "actionLogReactions", () -> VeyraUIConfig.actionLogReactions));
        r.add(actionLogCategory("Profile Changes", "Name, username, photo, bio, phone and more", "actionLogProfile", () -> VeyraUIConfig.actionLogProfile));
        r.add(actionLogCategory("Typing Without Sending", "They typed or recorded but sent nothing", "actionLogTyping", () -> VeyraUIConfig.actionLogTyping));
        r.add(actionLogCategory("Last Seen Hidden or Shown", "They hid or showed their last seen", "actionLogLastSeen", () -> VeyraUIConfig.actionLogLastSeen));
        r.add(actionLogCategory("New Stories", "When they post stories", "actionLogStories", () -> VeyraUIConfig.actionLogStories));
        r.add(VeyraSettingsRow.toggle(
                "Online Status",
                "Each time they come online. Logs a lot",
                () -> VeyraUIConfig.actionLogOnline,
                val -> VeyraUIConfig.toggleActionLogOnline(),
                true
        ).enabledWhen(() -> VeyraUIConfig.actionLogEnabled));
        r.add(retentionRow("Keep Entries For", "actionLogRetentionDays", "Keep Action Log Entries For"));
        r.add(VeyraSettingsRow.button("Clear All Action Logs", true, false, this::confirmClearActionLogs));
        r.add(VeyraSettingsRow.info("Open it from ⋮ > Observation in a chat. Bots aren't logged."));

        r.add(VeyraSettingsRow.header("Group Action Log"));
        r.add(featureToggle(
                "Group Action Log",
                "Joins, leaves, removals, renames, pins, deleted and edited messages",
                () -> VeyraUIConfig.groupLogEnabled,
                () -> VeyraUIConfig.setGroupLogEnabled(!VeyraUIConfig.groupLogEnabled),
                VeyraScope.SCOPE_GROUP_LOG,
                true
        ));
        r.add(retentionRow("Keep Group Entries For", "groupLogRetentionDays", "Keep Group Action Log Entries For"));
        r.add(VeyraSettingsRow.info("Default: small private groups you don't manage. Open it from ⋮ > Observation in a group."));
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
                "By the chat name: ghost = reads hidden, shield = deletions kept",
                () -> VeyraUIConfig.showChatFeatureBadges,
                val -> VeyraUIConfig.toggleShowChatFeatureBadges(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Mark Chats Deleted by Others",
                "A red trash icon when they cleared the chat for both sides",
                () -> VeyraUIConfig.markPeerDeletedChats,
                val -> VeyraUIConfig.toggleMarkPeerDeletedChats(),
                false
        ));
        r.add(VeyraSettingsRow.info("The trash icon needs Keep Deleted Messages."));

        r.add(VeyraSettingsRow.header("Groups"));
        r.add(VeyraSettingsRow.toggle(
                "Ignore Blocked Users",
                "Collapse messages and blur media from people you blocked",
                () -> VeyraUIConfig.ignoreBlocked,
                val -> VeyraUIConfig.toggleIgnoreBlocked(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Behavior"));
        r.add(VeyraSettingsRow.toggle(
                "Hide Keyboard on Scroll",
                "Close the keyboard when you scroll messages",
                () -> VeyraUIConfig.hideKeyboardOnChatScroll,
                val -> VeyraUIConfig.toggleHideKeyboardOnChatScroll(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Disable Jump to Next Channel",
                "No pull-up to the next unread channel",
                () -> VeyraUIConfig.disableJumpToNextChannel,
                val -> VeyraUIConfig.toggleDisableJumpToNextChannel(),
                false
        ));
        r.add(VeyraSettingsRow.toggle(
                "Swipe to Close Browser",
                "Swipe right to close web pages in the in-app browser",
                () -> VeyraUIConfig.browserSwipeToClose,
                val -> VeyraUIConfig.toggleBrowserSwipeToClose(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Link Previews"));
        r.add(VeyraSettingsRow.toggleWithAction(
                "Link Preview Fixer",
                VeyraUIConfig.linkPreviewFixer
                        ? VeyraLinkPreview.fixerSummary() + ". Tap to configure"
                        : "Off. Tap to turn on",
                () -> VeyraUIConfig.linkPreviewFixer,
                val -> {
                    VeyraUIConfig.setLinkPreviewFixer(val);
                    reloadRows();
                },
                false,
                () -> {
                    if (VeyraUIConfig.linkPreviewFixer) {
                        presentFragment(new VeyraSettingsActivity(SECTION_LINK_FIXER));
                    } else {
                        VeyraUIConfig.setLinkPreviewFixer(true);
                        reloadRows();
                    }
                }
        ));
        r.add(VeyraSettingsRow.info("Generates rich previews for Instagram, X, TikTok and Reddit via an embed proxy without changing the link text."));

        r.add(VeyraSettingsRow.header("Profile Gifts & Effects"));
        r.add(VeyraSettingsRow.toggle(
                "3D Orbiting Gift Bubbles",
                "Unlock 3D gift orbits and physics on all devices",
                () -> VeyraUIConfig.unlockProfileGiftOrbit,
                val -> { VeyraUIConfig.setUnlockProfileGiftOrbit(val); reloadRows(); },
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Profile Music Club Lighting",
                "Enable music lighting and avatar beat pulse on any profile, even without Premium color or pinned gifts",
                () -> VeyraUIConfig.unlockProfileClubLight,
                val -> VeyraUIConfig.setUnlockProfileClubLight(val),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Glass Profile Header & Tabs",
                "Unlock the new profile glass tabs and header style on all devices",
                () -> VeyraUIConfig.unlockProfileRedesign,
                val -> VeyraUIConfig.setUnlockProfileRedesign(val),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Orbit All Saved Unique Gifts",
                "Show up to 16 saved collectible gifts in orbit locally, beyond the 6 pinned slots",
                () -> VeyraUIConfig.profileOrbitAllUniqueGifts,
                val -> VeyraUIConfig.setProfileOrbitAllUniqueGifts(val),
                false
        ).enabledWhen(() -> VeyraUIConfig.unlockProfileGiftOrbit));
        r.add(VeyraSettingsRow.info("These unlocks change how profiles render on your device; server-enforced Premium features (wearing gifts, custom colors, pinning >6) remain controlled by Telegram."));
    }

    private void buildLinkFixer(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("General"));
        r.add(VeyraSettingsRow.toggle(
                "Enable Link Preview Fixer",
                "Use an embed proxy only for the preview; the sent link text stays original",
                () -> VeyraUIConfig.linkPreviewFixer,
                val -> {
                    VeyraUIConfig.setLinkPreviewFixer(val);
                    reloadRows();
                },
                false
        ));
        r.add(VeyraSettingsRow.info("Turn individual sites on or off, or tap a site to pick another proxy domain or enter your own."));

        r.add(VeyraSettingsRow.header("Sites"));
        r.add(linkFixerSiteRow(
                "Instagram",
                () -> VeyraUIConfig.linkFixInstagram,
                () -> VeyraUIConfig.linkFixInstagramHost,
                VeyraUIConfig::setLinkFixInstagram,
                VeyraUIConfig::setLinkFixInstagramHost,
                new String[]{"kkclip.com", "kkinstagram.com", "vxinstagram.com", "ddinstagram.com", "instagramez.com"},
                true
        ));
        r.add(linkFixerSiteRow(
                "X / Twitter",
                () -> VeyraUIConfig.linkFixTwitter,
                () -> VeyraUIConfig.linkFixTwitterHost,
                VeyraUIConfig::setLinkFixTwitter,
                VeyraUIConfig::setLinkFixTwitterHost,
                new String[]{"fixupx.com", "fxtwitter.com", "vxtwitter.com", "fixvx.com"},
                true
        ));
        r.add(linkFixerSiteRow(
                "TikTok",
                () -> VeyraUIConfig.linkFixTikTok,
                () -> VeyraUIConfig.linkFixTikTokHost,
                VeyraUIConfig::setLinkFixTikTok,
                VeyraUIConfig::setLinkFixTikTokHost,
                new String[]{"vxtiktok.com", "tnktok.com", "tfxktok.com"},
                true
        ));
        r.add(linkFixerSiteRow(
                "Reddit",
                () -> VeyraUIConfig.linkFixReddit,
                () -> VeyraUIConfig.linkFixRedditHost,
                VeyraUIConfig::setLinkFixReddit,
                VeyraUIConfig::setLinkFixRedditHost,
                new String[]{"rxddit.com", "vxreddit.com"},
                false
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.button("Reset to Defaults", true, false, () -> {
            VeyraUIConfig.resetLinkPreviewFixer();
            reloadRows();
        }));
        r.add(VeyraSettingsRow.shadow());
    }

    private VeyraSettingsRow linkFixerSiteRow(String siteName, java.util.function.BooleanSupplier enabled,
                                              java.util.function.Supplier<String> hostGetter,
                                              java.util.function.Consumer<Boolean> enabledSetter,
                                              java.util.function.Consumer<String> hostSetter,
                                              String[] presets, boolean divider) {
        return VeyraSettingsRow.toggleWithAction(
                siteName,
                enabled.getAsBoolean() ? "Using " + hostGetter.get() + " · Tap to change" : "Off",
                enabled,
                val -> {
                    enabledSetter.accept(val);
                    reloadRows();
                },
                divider,
                () -> showProxyHostPicker(siteName, hostGetter.get(), presets, host -> {
                    enabledSetter.accept(true);
                    hostSetter.accept(host);
                    reloadRows();
                })
        ).enabledWhen(() -> VeyraUIConfig.linkPreviewFixer);
    }

    private void showProxyHostPicker(String siteName, String currentHost, String[] presets,
                                     java.util.function.Consumer<String> onPicked) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        String[] options = new String[presets.length + 1];
        for (int i = 0; i < presets.length; i++) {
            options[i] = presets[i].equalsIgnoreCase(currentHost) ? presets[i] + " (active)" : presets[i];
        }
        options[presets.length] = "Custom domain…";
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle(siteName + " Proxy Domain");
        b.setItems(options, (d, which) -> {
            if (which < presets.length) {
                onPicked.accept(presets[which]);
            } else {
                showCustomProxyHostDialog(siteName, currentHost, onPicked);
            }
        });
        showDialog(b.create());
    }

    private void showCustomProxyHostDialog(String siteName, String currentHost,
                                           java.util.function.Consumer<String> onPicked) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(siteName + " Custom Domain");
        builder.setMessage("Enter the proxy domain (for example, kkclip.com).");
        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setHint("example.com");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setSingleLine(true);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField), Theme.getColor(Theme.key_dialogInputFieldActivated), Theme.getColor(Theme.key_text_RedBold));
        field.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        if (currentHost != null) {
            field.setText(currentHost);
            field.setSelection(currentHost.length());
        }
        FrameLayout box = new FrameLayout(context);
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 0, 24, 6));
        builder.setView(box);
        builder.setPositiveButton("Save", (d, w) -> {
            String sanitized = VeyraUIConfig.sanitizeHost(field.getText().toString(), null);
            if (sanitized != null) {
                onPicked.accept(sanitized);
            }
        });
        builder.setNegativeButton("Cancel", null);
        showDialog(builder.create());
    }

    private void buildMedia(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Confirm Before Sending"));
        r.add(VeyraSettingsRow.toggleWithAction(
                "Confirm Before Sending",
                VeyraUIConfig.confirmBeforeSending ? "On. Tap to choose media types" : "Off. Tap to turn on",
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
                "Don't play the next voice message automatically",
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
                "Ask before sending photos or videos",
                () -> VeyraUIConfig.confirmSendPhotoVideo,
                val -> VeyraUIConfig.toggleConfirmSendPhotoVideo(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Voice Messages",
                "Listen to the recording, then confirm",
                () -> VeyraUIConfig.confirmSendVoice,
                val -> VeyraUIConfig.toggleConfirmSendVoice(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Video Messages",
                "Ask before sending round videos",
                () -> VeyraUIConfig.confirmSendRoundVideo,
                val -> VeyraUIConfig.toggleConfirmSendRoundVideo(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "GIFs",
                "Ask before sending a GIF",
                () -> VeyraUIConfig.confirmSendGif,
                val -> VeyraUIConfig.toggleConfirmSendGif(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Stickers",
                "Ask before sending a sticker",
                () -> VeyraUIConfig.confirmSendSticker,
                val -> VeyraUIConfig.toggleConfirmSendSticker(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Files & Documents",
                "Ask before sending a file",
                () -> VeyraUIConfig.confirmSendDocument,
                val -> VeyraUIConfig.toggleConfirmSendDocument(),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Audio & Music",
                "Ask before sending audio files",
                () -> VeyraUIConfig.confirmSendAudio,
                val -> VeyraUIConfig.toggleConfirmSendAudio(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());
    }

    private static String lightModeSubtitle() {
        if (!VeyraUIConfig.lightEnabled) {
            if (org.veyra.client.dnstunnel.VeyraDnsTunnelManager.shouldApplyAutoLightMode()) {
                return "Active via DNS Tunnel. Tap to configure";
            }
            return "Off. Tap to turn on";
        }
        if (!VeyraUIConfig.lightAuto) {
            return "On. Tap for options";
        }
        return (org.veyra.client.VeyraLightMode.isActive() ? "Auto, active now" : "Auto, not needed now") + ". Tap for options";
    }

    private void buildLight(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("Mode"));
        String autoState;
        if (!VeyraUIConfig.lightAuto) {
            autoState = "Off: Light Mode is always active";
        } else if (org.veyra.client.VeyraLightMode.isActive()) {
            String reason = org.veyra.client.VeyraLightMode.autoReason();
            autoState = "Active now" + (reason != null ? " (" + reason + ")" : "");
        } else {
            autoState = "Not needed now, the connection is fast enough";
        }
        r.add(VeyraSettingsRow.toggle(
                "Auto Mode",
                autoState,
                () -> VeyraUIConfig.lightAuto,
                val -> {
                    VeyraUIConfig.setLightAuto(val);
                    reloadRows();
                },
                false
        ));
        r.add(VeyraSettingsRow.info("Auto Mode turns Light Mode on only on 2G, while Android's Data Saver is on, or when Android estimates the connection below " + org.veyra.client.VeyraLightMode.AUTO_KBPS + " kbps."));

        r.add(VeyraSettingsRow.header("Media"));
        r.add(VeyraSettingsRow.toggle(
                "No Automatic Downloads",
                "Tap media to load it",
                () -> VeyraUIConfig.lightNoAutoDownload,
                VeyraUIConfig::setLightNoAutoDownload,
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "No Autoplay",
                "Videos and GIFs don't play by themselves",
                () -> VeyraUIConfig.lightNoAutoplay,
                VeyraUIConfig::setLightNoAutoplay,
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Smaller Photos",
                "Load and send photos at " + org.veyra.client.VeyraLightMode.PHOTO_SIZE + " px instead of 1280 px",
                () -> VeyraUIConfig.lightSmallPhotos,
                VeyraUIConfig::setLightSmallPhotos,
                false
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Images"));
        r.add(VeyraSettingsRow.toggle(
                "No Profile Photos",
                "Initials or a blurred preview; opened profiles still load",
                () -> VeyraUIConfig.lightNoAvatars,
                VeyraUIConfig::setLightNoAvatars,
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "No Stickers",
                "Only stickers already saved show",
                () -> VeyraUIConfig.lightNoStickers,
                VeyraUIConfig::setLightNoStickers,
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "No Animated Emoji",
                "Custom emoji and emoji statuses",
                () -> VeyraUIConfig.lightNoEmoji,
                VeyraUIConfig::setLightNoEmoji,
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "No Effects",
                "Sticker, message and reaction animations",
                () -> VeyraUIConfig.lightNoEffects,
                VeyraUIConfig::setLightNoEffects,
                false
        ));
        r.add(VeyraSettingsRow.info("Images already saved on the device still show."));

        r.add(VeyraSettingsRow.header("Updates"));
        r.add(VeyraSettingsRow.toggle(
                "Pause Live Updates",
                "New messages arrive when you check, not live",
                () -> VeyraUIConfig.lightPauseUpdates,
                val -> {
                    VeyraUIConfig.setLightPauseUpdates(val);
                    reloadRows();
                },
                true
        ));
        if (VeyraUIConfig.lightPauseUpdates) {
            r.add(VeyraSettingsRow.detail(
                    "Check Every",
                    () -> VeyraUIConfig.lightRefreshMinutes + " min",
                    true,
                    () -> {
                        Context context = getParentActivity();
                        if (context == null) return;
                        final int[] values = {1, 5, 15, 30};
                        CharSequence[] options = {"1 minute", "5 minutes", "15 minutes", "30 minutes"};
                        AlertDialog.Builder b = new AlertDialog.Builder(context);
                        b.setTitle("Check Every");
                        b.setItems(options, (d, which) -> {
                            VeyraUIConfig.setLightRefreshMinutes(values[which]);
                            reloadRows();
                        });
                        showDialog(b.create());
                    }
            ));
            r.add(VeyraSettingsRow.button("Check Now", false, true, org.veyra.client.VeyraLightMode::refreshNow));
        }
        r.add(VeyraSettingsRow.toggle(
                "Skip Muted Channels",
                "Muted or archived channels and groups update when opened",
                () -> VeyraUIConfig.lightSkipMutedChannels,
                VeyraUIConfig::setLightSkipMutedChannels,
                false
        ));
        r.add(VeyraSettingsRow.info("Telegram can't be asked to send updates only for some chats. Pause Live Updates lets the connection sleep while you don't use it, so nothing is pushed (new messages, typing, online status); it wakes when you do something, when you open the app, and every few minutes, then everything new arrives at once. Typing and online activity aren't seen while it sleeps."));

        r.add(VeyraSettingsRow.header("Calls"));
        r.add(VeyraSettingsRow.toggle(
                "Data Saving in Calls",
                "Calls use less data",
                () -> VeyraUIConfig.lightCallSaving,
                VeyraUIConfig::setLightCallSaving,
                false
        ));
        r.add(VeyraSettingsRow.info("While it's active, files also download in small parts with few requests at a time, Download Speed Boost is paused and stories aren't preloaded."));
    }

    private void buildNetwork(List<VeyraSettingsRow> r) {
        r.add(VeyraSettingsRow.header("DNS Tunnel"));
        r.add(VeyraSettingsRow.detail(
                "DNS Tunnel",
                org.veyra.client.dnstunnel.VeyraDnsTunnelManager::getShortStatus,
                false,
                () -> presentFragment(new VeyraDnsTunnelActivity())
        ));
        r.add(VeyraSettingsRow.info("Connect Telegram natively over DNSTT, NoizDNS, VayDNS, or Slipstream without a VPN."));

        r.add(VeyraSettingsRow.header("Light Mode"));
        r.add(VeyraSettingsRow.toggleWithAction(
                "Light Mode",
                lightModeSubtitle(),
                () -> VeyraUIConfig.lightEnabled,
                val -> {
                    VeyraUIConfig.setLightEnabled(val);
                    reloadRows();
                },
                false,
                () -> {
                    if (VeyraUIConfig.lightEnabled) {
                        presentFragment(new VeyraSettingsActivity(SECTION_LIGHT));
                    } else {
                        VeyraUIConfig.setLightEnabled(true);
                        reloadRows();
                    }
                }
        ));
        r.add(VeyraSettingsRow.info("Uses as little data as possible on a very slow connection."));

        r.add(VeyraSettingsRow.header("Downloads"));
        r.add(VeyraSettingsRow.detail(
                "Download Speed Boost",
                () -> {
                    if (org.veyra.client.VeyraLightMode.isActive()) return "Paused by Light Mode";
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
        r.add(VeyraSettingsRow.info("All accounts' kept messages, histories, logs and settings, without media. Import only adds."));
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
                "Confirm before starting a voice or video call",
                () -> VeyraUIConfig.askBeforeCall,
                val -> VeyraUIConfig.toggleAskBeforeCall(),
                false
        ));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Updates"));
        r.add(VeyraSettingsRow.detail("Installed Version", VeyraUpdater.currentVersionLabel(), true));
        r.add(VeyraSettingsRow.toggle(
                "Check for Updates Automatically",
                "Checks GitHub every few hours",
                () -> VeyraUpdater.getInstance().autoCheck,
                val -> VeyraUpdater.getInstance().setAutoCheck(!VeyraUpdater.getInstance().autoCheck),
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Beta Channel",
                "Also get beta builds. Off: stable releases only",
                () -> VeyraUpdater.getInstance().betaChannel,
                val -> VeyraUpdater.getInstance().setBetaChannel(!VeyraUpdater.getInstance().betaChannel),
                true
        ));
        r.add(VeyraSettingsRow.button("Check for Updates", false, false, this::checkForUpdatesNow));
        r.add(VeyraSettingsRow.shadow());

        r.add(VeyraSettingsRow.header("Backup"));
        r.add(VeyraSettingsRow.button("Export Settings", false, true, this::exportSettings));
        r.add(VeyraSettingsRow.button("Import Settings", false, false, this::importSettings));
        r.add(VeyraSettingsRow.info("API credentials and device identity aren't included."));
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
