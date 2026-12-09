# AGENTS.md — Read this before you touch anything

Instructions for AI agents (and humans) working on **Veyra**. Read all of it before you start.
These rules exist because breaking them has already cost builds or features.

---

## 1. What this repository is

- **Veyra** is a privacy-focused fork of the official Telegram Android client.
- Upstream is `https://github.com/TelegramMessenger/Telegram-Android` (branch `master`). The old `DrKLO/Telegram` address is obsolete. Do not use it.
- Current base: see `APP_VERSION_NAME` / `APP_VERSION_CODE` in `gradle.properties` (13.4.6 / 7421 at the time of writing).
- Application id: `org.veyra.messenger` (`APP_PACKAGE` in `gradle.properties`). The Java namespaces stay `org.telegram.*` as in upstream.
- The only shipped flavor is **standalone**: module `TMessagesProj_AppStandalone`, task `assembleAfatStandalone`. `TMessagesProj_App`, `_AppHockeyApp`, `_AppHuawei` and `_AppTests` are upstream modules that we keep but don't ship.
- The repository is public. License: GPL-2.0.

## 2. Non-negotiable rules

1. **Never lose a Veyra feature.** Every change, and every upstream merge above all, must keep all Veyra behavior working (inventory in Section 4). If upstream refactors code that Veyra hooks into, port the hook to the new code. Do not drop it.
2. **Minimize the footprint in upstream files.** Put logic in `org.veyra.client.*` or in `Veyra*` classes. In upstream files, add only the smallest hook, written fully qualified (`org.veyra.client.VeyraGhost.shouldHideRead(...)`), plus a `// Veyra: ...` comment that explains why. This keeps upstream merges small and the hooks easy to find with `grep -rn "org.veyra\|Veyra:"`.
3. **Don't push to `master`, and don't rewrite its history, without the maintainer's explicit permission for that push.** Work on the branch you were given. Permission for one push does not carry over to the next one.
4. **Never commit secrets.** API ID/hash, keystore passwords, the Google API key and special user ids are injected by CI from repository secrets (see Section 7). The committed `google-services.json` files contain the placeholder `REDACTED_VEYRA_GOOGLE_SERVICES_KEY`, and that's intended. Keep it.
5. **Don't create pull requests, issues or comments unless asked.** When you do comment on GitHub, end with the footer the session requires.
6. **Report honestly.** If you could not build or run something, say so. Never claim a build passed without seeing it.
7. **Don't add model names or AI identifiers to commits, code comments or PR text.**

## 3. Repository layout (what matters)

| Path | What |
|---|---|
| `TMessagesProj/src/main/java/org/veyra/client/` | Veyra core logic (ghost mode, scopes, anti-delete, edit history, local read state, updater, identity, database, ...) |
| `TMessagesProj/src/main/java/org/telegram/ui/Veyra*.java` | Veyra screens (and `VeyraStatsViews`, the Action Log's chart views, and `VeyraActionExport`): `VeyraActionLogDashboardActivity`, `VeyraSettingsActivity`, `VeyraSettingsBaseActivity`, `VeyraSettingsRow`, `VeyraScopesActivity`, `VeyraScopeSettingsActivity`, `VeyraIncludedChatsActivity`, `VeyraFolderRulesActivity`, `VeyraChatFeaturesSheet` (routes ⋮ > Observation), `VeyraActionLogActivity` / `VeyraGroupLogActivity` / `VeyraChannelObservationActivity` (the Observation screens), `VeyraObservationSettings` (their Settings tab), `VeyraProfileCard` (their header card), `VeyraLogHeader` (their profile-style header), `VeyraPeriodSheet` (period picker with a month calendar), `VeyraMemberPicker` (Filter by Person), `VeyraMessageHistoryActivity`, `VeyraStorageActivity`, `VeyraDeletedMessagesActivity` |
| `TMessagesProj/src/main/java/org/telegram/ui/Components/VeyraUpdate*.java` | In-app updater UI (sheet + side-menu button) |
| `TMessagesProj_AppStandalone/` | Shipped app module. Its `ApplicationLoaderImpl` wires the Veyra updater; its `build.gradle` holds ABI splits and the `veyra_build` resource |
| `buildSrc/.../TelegramBuildAppPlugin.kt` | Upstream plugin. Sets APK names and version codes. Veyra extended it for per-ABI split outputs |
| `.github/workflows/veyra-build.yml` | Build, sign and release (manual `workflow_dispatch`) |
| `.github/workflows/upstream-sync.yml` | Every 6 h: mirrors upstream into branch `upstream`, merges it into `dev` (never `master`) and triggers a beta build on a new version |

Upstream files with the most Veyra hooks (merge carefully): `MessagesController`, `MessagesStorage`, `ChatActivity`, `ConnectionsManager`, `SecretChatHelper`, `LoginActivity`, `ChatActivityEnterView`, `ProfileActivity`, `DialogsActivity`, `PhotoViewer`, `SettingsActivity`, `AlertsCreator`, `SendMessagesHelper`, `MediaController`, `MessageObject`, `FileLoadOperation`, `DialogCellTags`, `FilterTabsView`, `PasscodeView`, `PasscodeActivity`.
Run `grep -rlc "org\.veyra\.\|Veyra" --include=*.java TMessagesProj/src TMessagesProj_AppStandalone/src` for the current list.

## 4. Veyra feature inventory (must keep working)

**Ghost mode** (`VeyraGhost`, settings section *Ghost Mode*)
- Requests are intercepted in `ConnectionsManager.sendRequestInternal`, covering:
  - read history (`messages.readHistory`, `channels.readHistory`, encrypted, `readDiscussion`, `readSavedHistory`);
  - typing actions;
  - online status;
  - story views;
  - channel views.
- `MessagesController.completeReadTask` holds back read receipts. Deferred tasks are kept for "mark as read on reply".
- `allowSendReadOnce(did)` opens a short window for explicit user actions.
- `prepareMarkAllRead(did)` is used by **Mark all as read**. It sends receipts, unless *Mark All as Read Stays Local* is on: then the receipt is forced local even with ghost mode off, and mentions are only cleared on the device.
- Always open the window **before** `markAllTopicsAsRead` (forum topics are marked asynchronously).
- **Read up to Here** (message menu, shortened from "Mark as Read up to Here", `ChatActivity` option `OPTION_VEYRA_READ_UP_TO` = 990, only while read receipts are hidden for that chat, incoming messages, not secret chats): `VeyraGhost.markReadUpTo` sends one `readHistory` / `channels.readHistory` / `readDiscussion` (topic) with that max id. `ConnectionsManager` lets exactly that request object through (`consumeExplicitRequest`, checked first in the interception chain); it does **not** use `allowSendReadOnce`, which would also release a held receipt for later messages. Local read state and deferred receipts are untouched.

**Local read state** (`VeyraLocalRead`)
- Chats read while a receipt was held back are remembered per account (SharedPreferences `veyra_local_read`).
- `apply()` re-applies the mark to every dialog loaded from the server or the cache, in `processLoadedDialogs` and `processDialogsUpdate`.
- A mark is dropped only when the receipt is really sent, or when the server/cache value is **strictly greater**. The local DB already stores our own mark, so "equal" must not drop it.
- *Sync with Telegram* calls `MessagesController.resyncReadStateFromServer()`. It refetches via `messages.getPeerDialogs`. Never use `loadDialogs()` for this: it continues pagination from a stored offset.

**Scopes** (`VeyraScope`: `GHOST_READ`, `ANTI_DELETE`, `HISTORY`, `REACTIONS`, `GROUP_LOG`)
- Decision order in `isInScope`: locked type → never; chat turned off by hand → off (also with *Limit Scope* off); *Limit Scope* off → on; chat turned on by hand → on; folder rules (*Never* beats *Always*); chat-type options.
- `isMessageInScope` checks sender rules first (*Always* / *Never Include* people; not for `GHOST_READ`), then the chat, then the bot-sender filter.
- Chat types: Private Chats (Contacts / Non-Contacts), Bots, Private and Public Groups (Small / Large), Skip Groups I Manage, Private and Public Channels, Skip Channels I Manage. Small/Large uses the scope's *Large Group Limit* or, by default, the server's `chatReadMarkSizeThreshold`. Member counts are cached (`memberCounts` in `veyra_scope`) and gigagroups always count as large.
- A scope can have *locked* options (constructor `lockedOff`): always off, shown disabled, and chats of that type are never in scope, even with *Limit Scope* off or a manual override, and aren't listed in Included Chats. `REACTIONS` locks Bots, both Channel types and Skip Channels. `GROUP_LOG` locks everything but groups (Private Chats, Contacts, Non-Contacts, Bots, channels); `isLockedType` covers private chats when `OPT_PRIVATE` is locked, and the scope screens hide sections and tabs whose options are all locked. A new scope id must be added to `VeyraScopesActivity.isFeatureEnabled`, `VeyraScopeSettingsActivity.featureName` / `actionVerb`, `VeyraChatFeaturesSheet.items` and the per-chat cleanup in `MessagesStorage.deleteDialog`.
- *Separate Settings per Account* (`VeyraScope.setPerAccount`): account 0 keeps the original keys, other accounts use `<key>_a<account>`. Every scope call takes the account.
- Per-chat overrides move with a group upgrade (`migrateChat`, from `MessagesController.putChat`) and are dropped when a chat is deleted (`MessagesStorage`).
- UI: hub `VeyraScopesActivity` (Settings > Chat Scopes), per feature `VeyraScopeSettingsActivity` (copy from another feature, reset), `VeyraIncludedChatsActivity` (search, type tabs, *Changed* tab, in-scope count), `VeyraFolderRulesActivity`, and the in-chat ⋮ > *Observation* (`VeyraChatFeaturesSheet`, `ChatActivity` id `veyra_chat_features` = 921, hook unchanged). It opens the chat's **Observation screen**: a person (private or secret chat; switches apply to the dialog it was opened from) → `VeyraActionLogActivity(uid, dialogId, onChanged)`, a group → `VeyraGroupLogActivity(gid, onChanged)`, a channel → `VeyraChannelObservationActivity`; bots and service accounts still get the small sheet. **Saved Messages has no Observation** and no Veyra header marks. Each screen's *Settings* tab (`VeyraObservationSettings`, rounded cards like the Veyra settings) holds only what applies to this chat: *Features in This Chat* (per-chat switches named as in the settings, with the state: on/off for this chat, or by the scope rules; for a group *Group Action Log* = log this group), *Notifications* (Watch This Person, Notify Me About…), *This Chat* (Deleted Messages, Clear Log, the note for chats kept after a removal) and links to the global settings (*Observation Settings* = Message History, *Chat Scopes*). `onChanged` refreshes the chat's header icons. Global settings stay in Veyra Settings.
- Anti-delete, edit history and reaction history start with *Limit Scope* on and their default chat types ticked.
- Their settings rows are toggles that open the scope when tapped while enabled.

**Anti-delete** (`VeyraAntiDelete`, `VeyraUIConfig.antiDeleteEnabled` + scope)
- Deleted messages are kept locally (`MessageObject.isDeleted()`).
- When each was deleted is in `veyra_deleted_times (mid, uid, deleted_at)` (written in `saveDeletedIndex`; rows from before it existed get "now" on first use). A separate table on purpose: `veyra_deleted_index` / `veyra_deleted_messages` are imported with `SELECT *`, so their columns must never change.
- **All Deleted Messages** (`VeyraDeletedMessagesActivity`, Message History): every kept message of the account by deletion day (row: the sender's avatar and name, deletion time, the message with its media type, then "In <chat>" / "To <person>" and when it was sent; a chat or person filter becomes the title); tabs, search, period, filter by chat / person; tap opens the message in its chat; a message Telegram's storage no longer has (`overwriteChannel` on `channelDifferenceTooLong` deletes a channel's whole `messages_v2`, kept rows included) is marked "Only in Veyra" and a tap explains instead of opening; index rows with no stored copy (deletions of messages that never reached the device) are not listed; *Delete for Good* uses `VeyraDatabase.purgeKeptMessages` (also used by retention), which removes the copies from Telegram's storage and Veyra's tables and updates dialogs.
- **Keep Chats I Was Removed From** (`VeyraRemovedChats`, `VeyraUIConfig.keepRemovedChats`, default on): groups and channels you were removed or banned from, or that were deleted (`kicked`, `TL_chatForbidden`, `TL_channelForbidden`), stay in the list with their stored messages. Hooks: `processUpdateArray` `TL_updateChannel` / `TL_updateChat` (`keepOnRemoval` before `deleteDialog`), `ChatActivity` `chatInfoCantLoad` (`keepOnCantLoad`: no "private channel" / "no longer accessible" alert, which deletes the chat on close; it also keeps a chat the server refuses although no update said you were removed, e.g. deleted while the app was closed, stored with a negative time and ended by `onAccessible` when `loadFullChat` succeeds again), `MessagesStorage.resetDialogs` (kept like peer-deleted chats). Leaving yourself deletes as usual; deleting the chat yourself, joining again or logging out forgets it (SharedPreferences `veyra_removed_chats`).
- **Media Telegram no longer serves** (`VeyraMediaFailures`, in memory): when a file reference can't be renewed (`FileRefController.sendErrorToObject`: the message is deleted, or the chat is gone), the file is remembered; `DownloadController.canDownloadMedia*` then skips auto-download for it (it used to retry on every redraw, repeating "Message doesn't exist"), and `onDownloadFail` shows the error once per file, saying why for kept deleted messages and kept removed chats.
- Kept messages must not block edit/reply/share for other selected messages, and they are skipped when forwarding (`ChatActivity.getSingleActiveSelectedMessage`).

**Edit history** (`VeyraEditHistoryManager`, own SQLite DB, `DB_VERSION` 6: `logged_at` = when a row was saved, used by retention; the version `date` is the message's own date)
- Edits are logged from live updates and from `MessagesStorage.logEditsFromStoredMessages`. The second path compares incoming edited messages with the stored copy and covers edits received via getDifference or a history reload.
- The history context-menu entry is added once at the end of `ChatActivity.fillMessageMenu` (before Delete); `VeyraEditHistoryManager.getHistoryMenuLabel` decides whether it shows and whether it reads "Edit History" or "Reaction History". "Edit History" only shows when a saved earlier version differs from the current message in text or media (`hasVisibleHistory`); the "edited" mark alone is not enough.
- `VeyraMessageHistoryActivity` draws versions with `ChatMessageCell`. Its delegate must return `canPerformActions() == true`, or the cell ignores every press (no download, no opening media). Old versions get an unused display id (`Integer.MAX_VALUE - 1 - index`, `realId` = the real id for file-reference refreshes), because cells, text selection and the player tell messages apart by id. Long-press: Copy, Select Text (`ChatListTextSelectionHelper`), Save, Share.

**Reactions: one record** (`VeyraReactions`, table `veyra_reactions` in the account's `veyra.db`: `did, mid, date, reactor, reaction, op, count, msg_out, preview, logged_at`; `op` 1 = added, 2 = taken back)
- One detector and one table feed three views, so they can't disagree: Reaction History (message menu, `VeyraMessageHistoryActivity`), the person's Action Log (Reactions tab) and the Group Action Log (Reactions tab). A row is written when any of them wants it (`VeyraReactions.wants`): private chat → the Action Log's reactions category; group → the Group Action Log scope; otherwise Reaction History (`reactionHistoryEnabled` + `VeyraScope.REACTIONS`, reactor rules included; your own reactions only with `reactionHistoryIncludeSelf`). Each view filters what it shows.
- Both additions and removals are recorded. Two hooks: `MessagesStorage.updateMessageReactions` (`TL_updateMessageReactions`, stored state vs. new) and the `MessagesController` live-edit runnable (`onMessageEdited`: private chats and basic groups get reaction changes as hidden edits; a visible edit without a reactions field is ignored, it says nothing about reactions). An in-memory last state per message (LRU) keeps the two paths from logging the same change twice. A message that was never stored on the device is only remembered, not compared (no false "added").
- The reactor is exact while `recent_reactions` lists everyone; otherwise the count delta decides (known reactors first, the rest one row with reactor 0 and a count). In a private chat every reaction that isn't yours is the other person's. Paid ⭐ reactions are skipped. Channels and bots are never logged for Reaction History (locked scope options).
- Matched by the exact dialog id (never `did OR -did`: user and chat ids can be equal). Rows go only when the chat is deleted (`MessagesStorage.deleteDialog`, `messagesOnly == 0`), the user clears them (Storage, a log's *Clear*, *Clear All Group Logs* = `clearGroups`), on logout, or by `reactionRetentionDays`; clearing a chat's history keeps them, the logs still show them.
- Older data is moved once per account and process (`migrate`): Action Log rows of types 4/5 and the edit-history DB's `reaction_history` (`VeyraEditHistoryManager.readLegacyReactions` / `deleteLegacyReactions`), skipping duplicates. `VeyraEditHistoryManager`'s reaction methods (`getReactionHistory`, `hasReactionHistory`, clears, retention, storage counts) delegate to `VeyraReactions`. The menu entry "Reaction History" still shows only for messages with a reaction taken back; the screen lists additions and removals.

**Action Log** (`VeyraActionLog`, `VeyraUIConfig.actionLogEnabled` + one switch per category: `actionLogMessages`, `actionLogReactions`, `actionLogProfile`, `actionLogTyping`, `actionLogLastSeen`, `actionLogStories`, `actionLogOnline`)
- Per private chat with a person (no bots, self, 777000, 42777): deleted messages (one entry per message, or one "deleted N" entry above 10), edits, reactions added/removed, name, username, photo, phone, bio, Premium, contact (mutual), emoji status, birthday changes, last seen hidden/shown (`by_me` statuses ignored: they only reflect your own setting), new stories (story ids grow by one, so new − old = count), typing/recording that ended without a message (`TL_updateUserTyping`; after 30 s idle or 12 s after a cancel, `messages_v2` is checked for an incoming message since the start), online/offline, chat deleted for both sides.
- A category switched off still updates the baseline in the profile table, so turning it back on doesn't log stale changes (`compare` → `insert` gate `isTypeEnabled`). *Keep Entries For* (`actionLogRetentionDays`: forever/30/90/365) deletes older rows at most every 6 h per account and right after a change (`applyRetention`).
- How fast they read your messages is not a log entry: `TL_updateReadHistoryOutbox` (not from getDifference, which says nothing about timing) adds the delay to a running average in the profile table (key 22, `reads:seconds:lastMaxId`), shown in Stats.
- Profile photos are copied (cached avatar, else the blurred thumbnail, upgraded later) to `files/veyra_avatars/hist_<account>_<uid>_<photoId>.jpg`, both the old one (still in the controller when the update arrives) and the new one; deleted with the person's log. The Profile tab starts with a *Profile History* card: every name, username, bio, phone and birthday with its dates, and the saved photos. Reads of your messages are deliberately **not** logged (low value, very frequent); old `TYPE_READ` rows are deleted once per account and filtered out of `load`/`count`.
- Tables `veyra_action_log` and `veyra_action_profile` in the account's `veyra.db` (via `VeyraDatabase.runLocked`). The profile table keeps the last known values, so changes made while the app was closed are caught; the first value seen is only a baseline.
- Hooks (all one line): `MessagesController.putUser` (non-min, not from cache; gets the controller passed in, see Section 10), `loadFullUser` (bio, birthday), the top of the `processUpdateArray` loop (`onUpdate(..., fromGetDifference)`: name, photo, phone, status/last seen, emoji status, typing, outbox reads, stories), the deleted-messages storage runnable (before the messages are marked), both edit paths (`MessagesController` live edit, `MessagesStorage.logEditsFromStoredMessages`), `MessagesStorage.updateMessageReactions`, `VeyraDatabase.markChatAsPeerDeletedIfAllDeleted`.
- A contact's name from `putUser` is the name you saved, so names of contacts only come from `TL_updateUserName`.
- Writes run on the log's own `DispatchQueue`, never on the UI thread. Reaction entries are not in `veyra_action_log`: `load` / `loadRecent` / `loadPeople` / `count` merge the person's rows of `VeyraReactions` (`fromReaction`, negative ids), and `VeyraReactions` posts their watch notifications.
- UI: the person's **Observation** screen (`VeyraActionLogActivity`, title "Observation"), opened from the chat's ⋮ > Observation (the profile's clock icons were removed on request; `ProfileActivity` has no Action Log hook any more). Layout like a profile (`VeyraLogHeader`): the profile card `VeyraProfileCard` (Telegram-style header in the person's profile colours (or collectible / avatar colour) with photo, name, status, ID / username / phone chips that copy on tap, and the period's events / deleted / edited / reactions) sits behind a transparent action bar; the tabs are a sheet with rounded top corners below it (frosted blur of the content behind on Android 12+ with Telegram's blur setting, opaque otherwise) that sticks under the action bar while scrolling. Scrolling collapses the card like Telegram's profile (`VeyraProfileCard.setCollapse`): the photo, on its own full-screen layer (`getAvatarLayer`, Telegram's `ProfileGooeyView`, added by the header above the card), rises and shrinks into the top edge or a round camera cutout and melts away; name and status move into the bar and stay centred there (shifted left and cut before the menu icons only when too long); chips and numbers fade; the bar's own title stays hidden, and an open search field takes the bar. The card's content doesn't clip its children (the status used to be cut off). Pages always get enough bottom padding to scroll the tabs up to the bar; the header's position is the reference: a tab switch or new content scrolls the shown page to it (`syncActivePage`, after its padding is known), and layout passes (`onScrolled(0, 0)`) never move the header, so a short tab no longer opens with its items pushed to the middle. List pages must use `VeyraLogHeader.newLayoutManager` (like Telegram's profile list, it also lays out rows in the top and bottom padding; a plain `LinearLayoutManager` leaves a short list's rows in the bottom padding unplaced, its height unmeasurable, and the list jumps back to its top). **Search and calendar only show once the tabs stick** (`VeyraLogHeader.setOnStuckChanged` / `showMenuItem`), never on Settings. Each tab's list scrolls the header; the card belongs to the screen, not to a tab. Tabs: *General* (the period chips, the numbers and charts; while searching it lists matches of every category instead), then the timelines **only once they have entries**: *Messages* (starts with a *Deleted Messages* row → `VeyraDeletedMessagesActivity(uid, name)`, also in ⋮), *Reactions*, *Profile*, *Activity* (online, typing, last seen, stories); and *Settings* (always; see Scopes). The timeline tabs are day-grouped with per-type bodies (quoted message, Before/After of edits, old → new of profile fields); online/offline pairs are merged into one session row.
- **Media and opening messages** (shared by the Group Action Log): a stored preview `[Kind] caption` (`VeyraActionLog.preview`) is drawn by `VeyraActionLogActivity.messageText` as the kind's icon + name, then the caption; media is never loaded in the log. Tapping a message row (deleted, edited, reactions) opens the message; there is no "Show in chat" link (removed on request). Deleted ones are first checked against `messages_v2` (`VeyraActionLog.findInChat`, storage queue): if the chat doesn't have it (anti-delete off / out of scope when it was deleted, or the history was reloaded), the row says *Not kept in the chat* (`setChatLink`, only for that state) and a tap explains. That line is not clickable on its own: `RecyclerListView` only skips the row click for clickable direct children.
- Every entry shows its full date and time; day headers carry weekday and year. A period (`VeyraPeriodSheet`: a bottom sheet with preset chips and a month calendar, tap the first and the last day; also used by the group, channel and All Deleted Messages screens) limits the timeline and General; ⋮ > *Jump to Date* scrolls the timeline (hidden on General).
- Search (action bar) filters a person's timeline; ⋮ (short titles) has *Jump to Date*, *Deleted Messages*, *Export CSV / JSON* (`VeyraActionExport`: the current period, file in `AndroidUtilities.getCacheDir()`, shared through the app's FileProvider), *Share*, *Copy* and *Everyone* (the dashboard). Watching and clearing are on the Settings tab.
- **Watch** (`VeyraActionWatch`, SharedPreferences `veyra_action_watch`, key `<account>_<uid>`): every new entry of a watched person (not "went offline") posts a local notification on channel `veyra_action_watch`, one per person, tapping opens the chat. Checked in `insert` (not for merged rows). Cleared on logout (via `VeyraDeletedAccounts.clearAccount`) and when the person's log is forgotten.
- **Everyone's Action Log** (`VeyraActionLogDashboardActivity`, Settings > Message History or ⋮ in a log): *Feed* = the newest 1000 events of all people by day; *People* = leaderboard from `VeyraActionLog.loadPeople` (most events / deletions / edits / latest; watched people get a bell); search over names and events; ⋮ exports everything.
- **Stats on General** (`VeyraActionStats` + `VeyraStatsViews`, no chart library; the former Stats tab): a *Highlights* card of generated sentences (who writes more, reply speed compared, who starts, most active weekday and hour, trend = second half of the period vs. the first, longest run of days, deletions, night messages, online time); tiles: events, messages, active days and longest run, conversations (count, messages each, length), reply times (median / average / 90th percentile; a reply counts within 6 h, a longer silence starts a new conversation), who starts, busiest hour and weekday, busiest day, longest conversation, messages in a row, time since their last message, deletions (theirs/yours), edit rate, reactions, profile changes, read speed, typed-not-sent, stories, online time (average and longest session). Charts: *them vs. you* split bars, messages per day/week/month (by period length) with an average line, growth (cumulative lines), activity mix donut, reply-speed distribution (horizontal bars), deleted & edited, reactions & profile (lines), online time (line) and online by hour, messages by hour and by weekday, a weekday × hour heatmap, their top reactions. `VeyraStatsViews` has `BarChartView` (`withAverage`), `LineChartView`, `DonutView`, `SplitBarsView`, `HBarsView`, `HeatmapView`, `KpiGrid` and `insights`. Messages come from `messages_v2` (`date`, `out` only), so only history stored on the device counts; everything else comes from the log.
- **Watch rules**: the stored value is an int mask of `WATCH_*` categories (messages, reactions, profile, coming online, typing, last seen, stories, account deleted); a boolean `true` from older versions means all. *Watch This Person* / *Notify Me About…* on the Observation Settings tab (the latter opens a checklist); `onEvent` drops events outside the mask.

**Group Action Log** (`VeyraGroupLog`, `VeyraUIConfig.groupLogEnabled`, **off by default**, scope `VeyraScope.GROUP_LOG`: by default small private groups, skipping groups you own or admin)
- Members joined (self / link / request), added, left, removed; title, photo, pins (from service messages in `MessagesStorage.putMessagesInternal` → `onMessagesStored`, `MODE_DEFAULT` only, so live updates, getDifference and history loads all count; dated by the service message, logged once per gid + type + mid + target); deleted messages with sender and preview (deleted-messages storage runnable, next to the Action Log hook; more than 20 at once = one summary row); edits (both edit paths).
- Table `veyra_group_log` in `veyra.db`, written on its own queue; actor and target names are saved with the entry. Max 10 000 rows per group.
- UI: `VeyraGroupLogActivity` (one group = the group's **Observation**, title "Observation", from the chat's ⋮ > Observation; every group with gid 0, title "Group Action Log", from Message History). Search and calendar show once the tabs stick, as on the person screen. Tabs (*Activity*, *Messages*, *Reactions* only once they have entries; *Settings* for one group): *General* (period chips, numbers: messages stored on the device (`loadStoredMessageStats`, storage queue: counted per hour in SQL, then spread to local days and hours; others / yours, active days, busiest hour), events since the first one, deleted, edited, reactions added / taken back, joined, left / removed, member change, group changes; a *Highlights* card (messages and your share, most active weekday and hour, trend, deletions, member change, favourite reaction); more tiles (busiest weekday, night share, your share, deletion rate); charts: messages over time (average line) and growth, events over time and an events-by-kind donut, deleted & edited, members (joined / left / removed) and the member trend, reactions (added / taken back), top reactions and what was deleted (by media kind) as horizontal bars, events by hour, messages by hour and by weekday and a weekday × hour heatmap (`Buckets`: per day / week / month by period length); one group has the same `VeyraLogHeader` with a `VeyraProfileCard` (title, members, ID, username; messages / events / deleted / member change); no most-active list, removed on request; while searching it lists matches of every category), *Activity* (members and group changes: joins, adds, leaves, removals, title, photo, pins), *Messages* (deleted and edited, with the sender's photo and the kind as a badge; one group: a *Deleted Messages in This Group* row on top, also in ⋮), *Reactions* (`VeyraGroupLog.loadReactions`: rows of `VeyraReactions` as entries of the UI-only types `TYPE_REACTION_ADDED` / `_REMOVED` (11/12), never stored in `veyra_group_log`; the reactor's photo). Search, period (`VeyraPeriodSheet`, presets or any from/to) and the person filter (actors, targets and reactors; any number of people) apply to every tab. *Filter by Person* (`VeyraMemberPicker`) is a full-height Telegram-style sheet (no swipe-to-close, so dragging the list scrolls it; a close button instead): an *Enter a User ID* action row (tinted round icon, ripple) above the members with photo, status and a check box (basic group: its full info; supergroup: `channels.getParticipants` recent, plus the server's member search while typing), people from the log with their event count, and a search field; when the group hides its members (`participants_hidden`, not admin) or can't be reached, it asks for user IDs instead. Reaction rows (in both logs) are one line ("X reacted 👍" / "took back"), without the message, and in the group log the reactor's user ID after the date (searchable); tapping opens it. Reaction History names the reactor with its ID too, also when the name is unknown. Rows look like the person Action Log's timeline (coloured icon per type on a line, full date, deleted text in a red block, edits as Before / After, renames old → new), reusing `VeyraActionLogActivity.quoteView` / `labeled` / `change` / `QuoteDrawable` / `messageText` / `setChatLink`. Tapping a deleted / edited / reaction row opens the message in the chat (or explains *Not kept in the chat*, see the Action Log); other rows, and long-press, show the options. The group log logs deletions under its own scope, so it can list messages anti-delete didn't keep. Entry: the chat's ⋮ > Observation (the profile's clock icon was removed); a group outside the scope shows General's stored-message numbers and turns logging on with Settings > *Group Action Log* (a per-chat override). Message History > Group Action Log opens every group.

**Channel Observation** (`VeyraChannelObservationActivity` + `org.veyra.client.VeyraChannelStats`)
- Veyra logs **nothing** for channels. *General* analyses the channel's posts as stored in Telegram's `messages_v2` (deserialized on the storage queue, at most 20 000 per period): posts per day, active days, average / median / total views, reactions, forwards, comments (each per post), engagement (interactions per view), busiest hour and weekday, time between posts and the longest pause, edited posts (Telegram's `edit_date`, not `edit_hide`); a *Highlights* card (posting rate, reach and the top post, engagement, posting time, views trend newer vs. older half, most common post type, favourite reaction, edits); charts: posts over time (average line), views per post, interactions (reactions / forwards / comments), post types donut, top posts by views, top reactions, authors (signatures), posting hour, weekday, weekday × hour heatmap. Paid reactions are skipped.
- *Messages* (only while anti-delete is on or edited posts with history exist): *Deleted Messages* → `VeyraDeletedMessagesActivity`, and the posts with earlier versions (`VeyraEditHistoryManager.getEditedMessages`, exact dialog id) → tap opens `VeyraMessageHistoryActivity`, long-press the post. Search lists matching posts. *Settings*: the channel's per-chat switches. Same header and period sheet as the other Observation screens; the card shows subscribers and posts / average views / reactions / forwards.

**Retention** (`VeyraRetention`, Message History > *Keep … For*; days, **0 = Forever, the default**: nothing is ever deleted automatically unless the user picks a period)
- `deletedRetentionDays` (kept messages, by deletion time), `editRetentionDays` / `reactionRetentionDays` (by `logged_at`), `groupLogRetentionDays`; the Action Log keeps its own `actionLogRetentionDays`. Runs 20 s after start, then at most every 6 h per account on new data, and at once after the user shortens a period (after a confirmation).

**Deleted accounts** (`VeyraDeletedAccounts`)
- When a person you have a private chat with deletes their Telegram account, `VeyraActionLog.onUserObject` (in `putUser`, *before* the new object replaces the old one) hands the old user object to `VeyraDeletedAccounts`, which remembers name, username and photo (avatar file copied to `files/veyra_avatars`, or the stripped thumbnail). Without an old object, the Action Log's last values are used. An Action Log event `TYPE_ACCOUNT_DELETED` is written once.
- Stored in SharedPreferences `veyra_deleted_accounts` (key `<account>_<uid>`, JSON) and kept in memory: the hooks run while lists draw. Independent of the Action Log toggle.
- Hooks: `UserObject.getUserName` / `getFirstName` / `getPublicUsername`, `ImageLocation.getForUser` (photo), `ProfileActivity` (name icon in the `rightDrawable2` slot when not scam/verified; username row), `DialogCell` (red `msg_user_remove` mark after the mute icon — the only Veyra mark in the chat list), chat header via `VeyraChatBadges`.
- Kept messages, edit history and the log stay. Deleting the chat yourself (`MessagesStorage.deleteDialog`, `messagesOnly == 0`, e.g. the "Delete This Chat" button) calls `onDialogDeleted`, which also drops the remembered identity, the photo and the person's Action Log. Logout clears the account's entries.

**Veyra database backup** (`VeyraDatabaseBackup`, Data & Storage > Database Backup)
- Export: a .zip with `manifest.json`, `settings.json` and `accounts/<user id>.db` per logged-in account (kept messages and their deletion times, deleted chats, Action Log, Group Action Log, edit history, `veyra_reactions`; the old `reaction_history` table too, which import moves into `veyra_reactions`). Media files of kept messages are not included. Tables added later must be optional on import (`hasTable`), since older backups lack them.
- Import merges (`INSERT OR IGNORE` / duplicate checks), never deletes, and only into the account with the same user id. Afterwards kept messages are restored into Telegram's storage (`restoreDeletedMessagesToStorage`) and dialogs reload. Zip entries are accepted only by exact name (`accounts/<digits>.db`).

**Privacy / identity**
- `VeyraFakeIdentity`: per-account device model, system version, app version, language and fingerprint in `ConnectionsManager`.
- Per-account custom API ID/hash: `VeyraUIConfig.getApiId/getApiHash`.
- Also: hide phone number (`SettingsActivity`, `ProfileActivity`), 8-digit passcode PINs (`PasscodeActivity`), secret-chat request handling (`VeyraSecretChatRequests`), secret media export.
- **Duress code** (`VeyraDuress`, row only in `PasscodeActivity` (Privacy and Security > Passcode Lock), not in the Veyra settings; needs a passcode): a second passcode. Entered on the lock screen (`PasscodeView`: both PIN auto-checks and `processDone`, before the real check), it sends `auth.logOut` for every account (waits at most 5 s) and then calls `ActivityManager.clearApplicationUserData()`, which erases all app data and kills the app (fallback: delete the data dirs and kill the process). Stored as a salted SHA-256 in SharedPreferences `veyra_duress` with the passcode type; setting a new passcode or turning it off clears it. Setup asks for the current passcode, so a duress PIN can be rejected when one code begins with the other (PINs are checked while typing). Never add `veyra_duress` to the settings backup.
- Secret-chat requests: held while *auto-accept* is off and shown as a chat-list alert (Accept / Decline); cleared when the requester cancels (`TL_encryptedChatDiscarded`) or the account logs out. If accepting fails (`SecretChatHelper.acceptSecretChat` → `onAcceptFailed`), the request goes back on the list (also with auto-accept on), or the chat is marked discarded when the server says it no longer exists. `acceptRequestedSecretChat` must stay safe to call again for the same chat.

**Ads / limits**
- `getSponsoredMessages` and `help.getPromoData` are answered locally with empty results in `ConnectionsManager`.
- Promo dialog disabled in `MessagesController`.
- `lockFiltersInternal()` is intentionally a no-op.
- Folder limits use the premium values (`FilterCreateActivity`, `FiltersSetupActivity`).
- Folder tags also show for folders without a picked colour (`DialogCellTags`).

**UI / behaviour**
- Veyra settings hub, reached from `SettingsActivity`. Categories: Privacy & Security, Message History, Chat Scopes, Chats, Media, Data & Storage, General. Explanations go in `VeyraSettingsRow.info(...)` rows.
- Indicators (`VeyraChatBadges`): in the chat header, right after the mute icon next to the title (the chat list only shows the deleted-account mark, see *Deleted accounts*): red trash for chats the other person deleted for both sides, ghost for hidden read receipts, shield for kept deleted messages; none for Saved Messages. `ChatActivity.updateTitleIcons` passes the mute icon through `VeyraChatBadges.headerIcons`, which returns one drawable for the title's mute slot (so, like the mute icon, they're hidden behind a verified/scam badge). Not in the chat list (`DialogCell` stays upstream): the maintainer found the rows too busy. Toggles: `VeyraUIConfig.showChatFeatureBadges`, `markPeerDeletedChats`. The profile marks the person too (`VeyraChatBadges.profileIcon`, `ProfileActivity` name's `rightDrawable2` slot when not scam/verified): a deleted account keeps its own mark; someone who deleted the chat for both sides gets a red round badge with a trash glyph (also follows `markPeerDeletedChats`).
- Settings backup (`VeyraSettingsBackup`, General > Backup): JSON export/import of `veyra_ui_config`, `veyra_ghost`, `veyra_scope` and the updater's `autoCheck` / `betaChannel`. Never include `veyra_credentials_*`, local read marks, secret chat requests or the member-count cache.
- Bottom filter tabs option (`VeyraUIConfig.bottomFilterTabs`). Filter tabs use `WRAP_CONTENT` height as upstream does.
- Confirm before sending media (`VeyraMediaConfirm`; the dialog is shown on its own, never via `fragment.showDialog`, which would first dismiss the attach menu and make it ask "Discard selection?"), ask before calling, ignore blocked users in groups, message filter, forwarder, QR helper.
- Forwarder (`VeyraForwarder`): protected chats and messages, secret chats, view-once media and kept deleted messages are re-sent instead of forwarded (`isVeyraForwardNeeded`, hook in `SendMessagesHelper`). `canResend` lists what that can rebuild (text, photos, videos, GIFs, files, music, voice, round messages, stickers); `canForward` gates `ChatActivity`'s Forward option and the selection bar's forward button (disabled at 50 % alpha, as upstream), so polls, contacts, locations, dice, games, paid media and the like in a protected chat can't be picked and silently dropped.
- Download speed boost (`FileLoadOperation`).
- In-app browser and mini apps (`VeyraBrowser`): *Copy URL* in every mini app ⋮ menu (`BotWebViewSheet` ItemOptions; `BotWebViewAttachedSheet`, `ChatAttachAlertBotWebViewLayout`, `BotWebViewMenuContainer` subitem id `MENU_COPY_URL` = 9701). The copied address drops a `#…` fragment that carries `tgWebApp` data (it holds the login data). Swiping right no longer closes web pages in the browser (`ArticleViewer.WindowView` drag and fling, `allowSwipeBack`); Instant View articles still close by swipe. Toggle `VeyraUIConfig.browserSwipeToClose` (Chats › *Swipe to Close Browser*, default off).
- Storage explorer (`VeyraStorageExplorerActivity`) and the Veyra Storage manager (`VeyraStorageActivity`, data from `VeyraDatabase.calculateDetailedStats`). It shows each category (kept deleted messages, their media, edit history, reaction history) and each chat, and each can be cleared on its own.
- No watermark on round video messages. It was removed on purpose: do not bring it back.

**In-app updater** (`VeyraUpdater`, see Section 7.3)
- Updates come from this repository's GitHub releases, never from Telegram's `help.getAppUpdate`, which only knows the official app and would offer the official APK.

## 5. Coding conventions

- Java 17 source level, Android `minSdk 23`, `targetSdk 36`. Guard newer APIs with `Build.VERSION.SDK_INT` checks.
- Veyra UI text is plain English string literals in Veyra classes. Do **not** add Veyra strings to upstream `res/values/strings.xml`: it conflicts on every upstream merge.
- Put Veyra preferences in Veyra-specific SharedPreferences, not in upstream preference keys.
- Threads:
  - `MessagesController` read/dialog logic runs on `Utilities.stageQueue`;
  - storage runs on `MessagesStorage.getStorageQueue()`;
  - UI work goes through `AndroidUtilities.runOnUIThread`.
  - Respect them. Never do network I/O on the UI thread.
- Upstream 13.4.0 moved many `MessagesController` server-config fields into `MessagesController.config` (`AppGlobalConfig`, values read with `.get()`). New code must use `getMessagesController().config.<name>.get()`.
- When you add an upstream hook, keep the upstream code path intact for the "feature off" case.
- Don't reformat or reorder upstream code you didn't need to change.

## 6. Upstream sync & merge conflicts

- `upstream-sync.yml` merges upstream into **`dev`** automatically (merge, never rebase); it never touches `master`. On a new Telegram version it starts a beta build of `dev`. On a conflict it opens an issue (`rebase-conflict`) and does nothing else; the issue closes once `dev` contains upstream.
- While `dev` has an upstream commit that `master` lacks, an `upstream-review` issue stays open. The maintainer tests the beta and brings it to `master` by hand (usually by merging `dev`); the issue closes on the next run after `master` contains it. Agents don't push that to `master` without the maintainer's explicit permission (Section 2).
- Scheduled workflows run from the default branch (`master`), so a change to `upstream-sync.yml` takes effect only once it is on `master`.
- **Expect `dev` to move under you.** Fetch before you push.
- Resolving a conflict by hand:
  1. Merge upstream (`git fetch https://github.com/TelegramMessenger/Telegram-Android.git master`) into `dev`. Never rebase `dev` or `master`.
  2. In every conflicted file, take upstream's new structure, then re-apply each Veyra hook (Section 4).
  3. If upstream deletes a file Veyra had modified, find where the code moved and port the hook. Accept the deletion only when the feature is intentionally gone.
  4. Keep `APP_PACKAGE=org.veyra.messenger`. Take upstream's `APP_VERSION_CODE` / `APP_VERSION_NAME`.
  5. Update the version defaults in `veyra-build.yml` (`veyra-version` default, run-name, `VERSION_NAME`, release text) and the version badge in `README.md`.
  6. Verify nothing Veyra-specific was lost. For each file Veyra changed relative to the merge base, check that the lines Veyra added are still present; justify every line that is missing.
  7. Watch for build-system changes (AGP, Gradle properties, the `buildSrc` plugin). Example: AGP 9 removed `android.defaults.buildfeatures.buildconfig` and fails the build if that line is present.
- Upstream commits never touch `.github/workflows`, which is why `GITHUB_TOKEN` can push the merge. Keep it that way: don't move Veyra logic into files upstream owns when a Veyra file will do.

## 7. Build, CI, releases

### 7.1 Build
- Toolchain: JDK 21, Gradle wrapper 9.x (`gradle/wrapper/gradle-wrapper.properties`; always build with `./gradlew`), AGP 9.x (`build.gradle`, `buildSrc/build.gradle.kts`), NDK `27.2.12479018`, CMake `3.22.1`.
- Local build: `./gradlew :TMessagesProj_AppStandalone:assembleAfatStandaloneRelease` (needs `local.properties` with `sdk.dir` / `cmake.dir`).
- ABI handling (`TMessagesProj_AppStandalone/build.gradle` + `TelegramBuildAppPlugin.kt`):
  - `TARGET_ARCH=all|auto` → split APKs `app-arm64-v8a.apk`, `app-armeabi-v7a.apk`, `app-x86_64.apk` plus `app-universal.apk`.
  - `TARGET_ARCH=arm64-v8a,armeabi-v7a` → those two plus universal.
  - A single ABI → one `app.apk`.
  - Version code = `APP_VERSION_CODE * 10 + digit`. Split digits: armeabi-v7a 1, x86 2, x86_64 8, arm64-v8a 9. Unsplit/universal outputs use the flavor digit (afat 9).
- `buildFeatures.resValues = true` is required in the app module (AGP 9 turns it off by default); it carries `veyra_build`.

### 7.2 CI (`veyra-build.yml`)
- Runs only on manual `workflow_dispatch`. Pushing doesn't build. Builds are started by the maintainer.
- Release channels (`VEYRA_CHANNEL`):
  - `master` (or `main` / `veyra`) → **stable**: all ABIs, normal release.
  - `dev` → **beta**: arm64-v8a + armeabi-v7a + universal, marked pre-release. `dev` is the agents' working branch.
  - Any other branch → **preview**: arm64 only, pre-release, never offered by the in-app updater.
- Secrets injected at build time (via `sed` into `BuildVars.java` / `google-services.json`):
  - `APP_ID` / `APP_HASH`;
  - `GOOGLE_API_KEY`;
  - `DEVELOPER_USER_ID`, `SPECIAL_TITLE_USER_ID`, `SPECIAL_TITLE_TEXT`;
  - keystore: `VEYRA_KEYSTORE_BASE64`, `VEYRA_RELEASE_*`.
- Signing mode **Korben Dallas** uses the Veyra keystore. **Multipass** uses the repo's default keystore; such APKs can't update a Veyra-signed install.
- Release:
  - Tag: `v<version>` for stable, `v<version>-<channel>.<run_number>` for beta/preview (so they never touch the stable release).
  - Assets: `Veyra.<version>-<abi>.apk`, `Veyra.<version>-universal.apk`, `SHA256SUMS.txt`.
  - The body starts with `<!-- veyra-build: <run_number> -->` and `<!-- veyra-channel: stable|beta|preview -->`.
- Build-speed settings (keep them; each one was measured):
  - Submodules are fetched in a separate step: shallow, 8 in parallel, with retries. Checkout itself runs with `submodules: false`.
  - Gradle comes from the wrapper. `setup-gradle` only caches; don't pin another `gradle-version` there.
  - Gradle build cache plus ccache. ccache is restored before the build and saved with `if: always()`, so a failed run still keeps its objects. Changing ccache hash inputs (for example `CCACHE_BASEDIR`, or the compiler flags) invalidates the whole cache once.
  - Daemon JVM args are passed on the `gradlew` command line (`-Dorg.gradle.jvmargs=...`, ParallelGC), not in `gradle.properties`, which upstream owns.
  - `VEYRA_NATIVE_DEBUG_SYMBOLS=NONE` skips native symbol tables. They are only useful for Play bundles.
  - R8 (~4.5 min) is the largest remaining cost. It is deliberately left on (full mode, as upstream).

### 7.3 Updater contract (don't break it)
- `VeyraUpdater` reads `https://api.github.com/repos/x1cen/Veyra/releases`. A release is newer if its tag version is higher, or the version is equal and its `veyra-build` marker is higher than the installed `veyra_build` resource (= `VEYRA_BUILD_NUMBER` = `github.run_number`).
- Channel: the *Beta Channel* setting (`VeyraUpdater.betaChannel`). Turning it off drops a pending beta update at once; every change re-checks, and a check that finishes for the old channel is discarded and re-run. Off: only stable releases. On: stable and beta releases, newest build wins. Preview releases are always skipped. Releases without a channel marker count as stable unless they're pre-releases. The tag suffix after `-` is ignored for version comparison.
- If you rename assets, the tag format, the `SHA256SUMS.txt` name or the marker, update `VeyraUpdater.pickRelease` in the same change.
- Before installing, the downloaded APK is verified: SHA-256 from `SHA256SUMS.txt`, same package name, same signing key.
- The standalone `ApplicationLoaderImpl.isCustomUpdate()` must stay `true`.
- The update button lives in `UpdateLayoutWrapper` (bottom of the main tabs), which takes its size and blue background from the button's visibility. `VeyraUpdateLayout` must `requestLayout()` the container on every show/hide, or an empty bar stays behind.

## 8. Verifying changes

- Cloud agent containers usually have **no Android SDK**, so you can't run a full Gradle build there. Still do the following:
  - **Parse check** (catches syntax errors):
    `javac -XDshould-stop.ifNoError=PARSE -XDshould-stop.ifError=PARSE -proc:none -d /tmp/out <files>`
  - For new self-contained classes, type-check against small stubs of the Android/Telegram classes they use.
  - Check that every new reference resolves: grep for the field/method, and confirm it is not one of the fields moved into `config` (Section 5).
  - Re-read your diff of every upstream file, and check that existing Veyra hooks around it are untouched.
- If a CI build fails, read the job log (`gh api repos/x1cen/Veyra/actions/runs/<id>/jobs`, then the job's logs) and fix the root cause. Don't disable checks.
- Say clearly in your report what was verified, and how.

## 9. Git

- Commit messages: conventional style (`feat(scope): ...`, `fix: ...`, `build: ...`, `chore(upstream): ...`). Explain *why* in the body.
- Never force-push shared branches; never rewrite `master`.
- If a push is rejected because the remote moved, fetch and merge, then push again.
- Don't commit build outputs, `local.properties`, keystores or real secrets.

## 10. Known pitfalls

- `loadDialogs(folder, 0, n, false)` continues from stored offsets; it does not reload from the top.
- A dialog loaded from the local DB already contains locally applied read state. Don't treat "equal to our mark" as "server caught up".
- `fillMessageMenu` has many branches per message type. Add cross-cutting menu entries once, at the end, guarded against duplicates.
- Large upstream files (`ChatActivity` ~48k lines, `MessagesController`, `MessagesStorage`): edit by unique anchors, never by line number. Re-check brace balance after edits.
- Option ids in `ChatActivity` (`OPTION_*`) can collide with new upstream ids after a merge. Veyra's `OPTION_VIEW_RAW` was renumbered to 120 when upstream took 119.
- Gradle build cache: values that change every CI run (like the build number) belong in the small app module (`resValue`), not in a `TMessagesProj` `BuildConfig` constant, which would force a full recompile.
- Never enable Gradle configure-on-demand (`org.gradle.configureondemand`, also not via `GRADLE_OPTS`). Since 13.4.0, media3 (`TMessagesProj_Modules/media`) is an included build, and with configure-on-demand the build fails with "Plugin org.jetbrains.kotlin.plugin.compose was not found".
- Never call `MessagesController.getInstance(account)` (or code that does, like `VeyraScope.findUser`) from a hook inside `MessagesController.putUser` / `putChat` or anything else the `MessagesController` constructor reaches. The constructor calls `addSupportUser()`, and `putUser` forces `fromCache = false` for the 333xxx / 777000 users, so `!fromCache` hooks run before the instance is stored: `getInstance` then builds another controller, endlessly, until the app runs out of memory at start-up. Pass `this` from the hook instead (see `VeyraActionLog.onUserObject`).
- `shrinkResources` is on for release builds. Resources read via `getIdentifier` need a `tools:keep` entry (`res/raw/veyra_keep.xml`).

## 11. Before you finish — checklist

- [ ] All Veyra features in Section 4 still work, or the change was explicitly requested.
- [ ] Upstream files touched only with minimal, fully qualified, commented hooks.
- [ ] No secrets, no model identifiers, no stray build files committed.
- [ ] Parse/type checks run on all changed Java files; you stated what could not be verified.
- [ ] Workflow defaults, README and updater contract still consistent if versions, assets or release format changed.
- [ ] Pushed only to the allowed branch; `master` only with explicit permission.
- [ ] Your final report states plainly what changed, what was verified, and what remains open.
