package org.veyra.client;

import android.content.SharedPreferences;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Veyra: reusable per-feature scope model shared by Ghost read-hiding, anti-delete, and
// edit/reaction history. Each feature owns one instance keyed by a unique prefs prefix.
//
// Decision for a chat (isInScope):
//   1. chat types this feature never supports (locked options) -> never;
//   2. chat turned off by hand (Included Chats or the in-chat menu) -> off, also with Limit Scope off;
//   3. Limit Scope off -> on everywhere else;
//   4. chat turned on by hand -> on;
//   5. chat in a "Never" folder -> off; in an "Always" folder -> on;
//   6. otherwise the Chat Types options decide (isDefaultIncluded).
// Message-level checks (isMessageInScope) add sender rules first: "Never" senders are always
// skipped, "Always" senders are always kept, then the bot-sender filter of the Bots option.
//
// Chat Types:
//   Private Chats (parent) with Contacts / Non-Contacts; Bots;
//   Private Groups / Public Groups (parents), each with Small / Large sub-options that only
//   count while the parent is on; Skip My Groups (owner/admin);
//   Private Channels / Public Channels; Skip Channels I Own or Admin.
//
// Settings are shared by all accounts unless "Separate Settings per Account" is on; account 0
// keeps the original preference keys, so turning it off falls back to the first account's set.
public class VeyraScope {

    public static final String OPT_PRIVATE = "private";
    public static final String OPT_CONTACTS = "contacts";
    public static final String OPT_NON_CONTACTS = "nonContacts";
    public static final String OPT_BOTS = "bots";
    public static final String OPT_PRIVATE_GROUPS = "privGroups";
    public static final String OPT_PRIVATE_GROUPS_SMALL = "privGroupsSmall";
    public static final String OPT_PRIVATE_GROUPS_LARGE = "privGroupsLarge";
    public static final String OPT_PUBLIC_GROUPS = "pubGroups";
    public static final String OPT_PUBLIC_GROUPS_SMALL = "pubGroupsSmall";
    public static final String OPT_PUBLIC_GROUPS_LARGE = "pubGroupsLarge";
    public static final String OPT_PRIVATE_CHANNELS = "privChannels";
    public static final String OPT_PUBLIC_CHANNELS = "pubChannels";
    public static final String OPT_SKIP_GROUPS_OWN_ADMIN = "skipGroupsOwnAdmin";
    public static final String OPT_SKIP_CHANNELS_OWN_ADMIN = "skipChannelsOwnAdmin";

    private static final String[] ALL_OPTS = {
            OPT_PRIVATE, OPT_CONTACTS, OPT_NON_CONTACTS, OPT_BOTS,
            OPT_PRIVATE_GROUPS, OPT_PRIVATE_GROUPS_SMALL, OPT_PRIVATE_GROUPS_LARGE,
            OPT_PUBLIC_GROUPS, OPT_PUBLIC_GROUPS_SMALL, OPT_PUBLIC_GROUPS_LARGE,
            OPT_PRIVATE_CHANNELS, OPT_PUBLIC_CHANNELS,
            OPT_SKIP_GROUPS_OWN_ADMIN, OPT_SKIP_CHANNELS_OWN_ADMIN
    };

    // Buckets returned by classify(); group size is reported separately by groupSize().
    public static final int PEER_PRIVATE = 0;
    public static final int PEER_BOT = 1;
    public static final int PEER_PRIVATE_GROUP = 2;
    public static final int PEER_PUBLIC_GROUP = 3;
    public static final int PEER_PRIVATE_CHANNEL = 4;
    public static final int PEER_PUBLIC_CHANNEL = 5;
    public static final int PEER_COUNT = 6;

    public static final int SIZE_UNKNOWN = 0;
    public static final int SIZE_SMALL = 1;
    public static final int SIZE_LARGE = 2;

    // Default of Telegram's chatReadMarkSizeThreshold: the member count above which the
    // "Seen by" list is no longer shown. The server can change it; see largeGroupThreshold().
    public static final int LARGE_GROUP_MIN_MEMBERS = 100;

    // Choices for a feature's own Small/Large limit; 0 means "as Telegram" (the server value).
    public static final int[] THRESHOLD_CHOICES = {0, 50, 100, 200, 500, 1000, 5000, 20000};

    public static final int SCOPE_GHOST_READ = 0;
    public static final int SCOPE_ANTI_DELETE = 1;
    public static final int SCOPE_HISTORY = 2;
    public static final int SCOPE_REACTIONS = 3;
    public static final int SCOPE_GROUP_LOG = 4;

    private static final HashMap<Integer, VeyraScope> REGISTRY = new HashMap<>();
    private static final ArrayList<VeyraScope> ALL = new ArrayList<>();

    public static VeyraScope byId(int id) {
        return REGISTRY.get(id);
    }

    public static ArrayList<VeyraScope> all() {
        return new ArrayList<>(ALL);
    }

    private static SharedPreferences prefs;

    private static SharedPreferences prefs() {
        if (prefs == null && ApplicationLoader.applicationContext != null) {
            prefs = ApplicationLoader.applicationContext.getSharedPreferences("veyra_scope", 0);
        }
        return prefs;
    }

    // ---- separate settings per account ----

    private static volatile Boolean perAccount;

    public static boolean isPerAccount() {
        Boolean v = perAccount;
        if (v == null) {
            SharedPreferences p = prefs();
            if (p == null) {
                return false;
            }
            v = perAccount = p.getBoolean("perAccount", false);
        }
        return v;
    }

    // Turning it on gives every account that has no own set yet a copy of the shared settings.
    public static void setPerAccount(boolean value) {
        SharedPreferences p = prefs();
        if (value) {
            for (int i = 0; i < ALL.size(); i++) {
                VeyraScope s = ALL.get(i);
                State base = s.loadedState(0);
                for (int a = 1; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (s.hasOwnState(a)) {
                        continue;
                    }
                    State copy = s.new State(a);
                    copy.copyFrom(base, s);
                    copy.saveAll();
                    if (p != null) {
                        p.edit().putBoolean(s.prefix(a) + "_init", true).apply();
                    }
                    s.states[a] = copy;
                }
            }
        }
        perAccount = value;
        if (p != null) {
            p.edit().putBoolean("perAccount", value).apply();
        }
    }

    // All options off except the listed ones.
    private static HashMap<String, Boolean> defs(String... onKeys) {
        HashMap<String, Boolean> m = new HashMap<>();
        for (int i = 0; i < ALL_OPTS.length; i++) {
            m.put(ALL_OPTS[i], false);
        }
        for (int i = 0; i < onKeys.length; i++) {
            m.put(onKeys[i], true);
        }
        return m;
    }

    public final int id;
    private final String key;
    private final HashMap<String, Boolean> defaults;
    private final boolean defaultLimit;
    // Options this feature never supports: always off, can't be changed, and the chats they
    // describe are never in scope (even with Limit Scope off or a manual override).
    private final HashSet<String> locked = new HashSet<>();
    private final State[] states = new State[UserConfig.MAX_ACCOUNT_COUNT];

    // One account's settings for this feature (index 0 doubles as the shared set).
    private final class State {
        final int account;
        volatile boolean limitEnabled;
        volatile int threshold; // 0 = as Telegram
        final ConcurrentHashMap<String, Boolean> options = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, Boolean> overrides = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Integer, Boolean> folders = new ConcurrentHashMap<>(); // folder id -> always(true) / never(false)
        final ConcurrentHashMap<Long, Boolean> senders = new ConcurrentHashMap<>();    // user id -> always(true) / never(false)

        State(int account) {
            this.account = account;
            limitEnabled = defaultLimit;
            for (int i = 0; i < ALL_OPTS.length; i++) {
                Boolean def = defaults.get(ALL_OPTS[i]);
                options.put(ALL_OPTS[i], def != null && def && !locked.contains(ALL_OPTS[i]));
            }
        }

        void copyFrom(State o, VeyraScope from) {
            limitEnabled = o.limitEnabled;
            threshold = o.threshold;
            for (int i = 0; i < ALL_OPTS.length; i++) {
                String opt = ALL_OPTS[i];
                if (!locked.contains(opt)) {
                    Boolean v = o.options.get(opt);
                    options.put(opt, v != null && v && !from.locked.contains(opt));
                }
            }
            overrides.clear();
            overrides.putAll(o.overrides);
            folders.clear();
            folders.putAll(o.folders);
            senders.clear();
            if (supportsSenderRules() && from.supportsSenderRules()) {
                senders.putAll(o.senders);
            }
        }

        void saveAll() {
            SharedPreferences p = prefs();
            if (p == null) {
                return;
            }
            String prefix = prefix(account);
            SharedPreferences.Editor ed = p.edit();
            ed.putBoolean(prefix + "_limit", limitEnabled);
            ed.putInt(prefix + "_thr", threshold);
            for (Map.Entry<String, Boolean> e : options.entrySet()) {
                ed.putBoolean(prefix + "_o_" + e.getKey(), e.getValue());
            }
            ed.putString(prefix + "_ovr", joinLong(overrides));
            ed.putString(prefix + "_fld", joinInt(folders));
            ed.putString(prefix + "_snd", joinLong(senders));
            ed.apply();
        }
    }

    public VeyraScope(int id, String key, HashMap<String, Boolean> defaults) {
        this(id, key, defaults, false);
    }

    // defaultLimit: whether "Limit Scope" starts on (the chat-type defaults apply) until the user changes it.
    public VeyraScope(int id, String key, HashMap<String, Boolean> defaults, boolean defaultLimit) {
        this(id, key, defaults, defaultLimit, new String[0]);
    }

    public VeyraScope(int id, String key, HashMap<String, Boolean> defaults, boolean defaultLimit, String[] lockedOff) {
        for (int i = 0; i < lockedOff.length; i++) {
            locked.add(lockedOff[i]);
        }
        this.id = id;
        this.key = key;
        this.defaults = defaults;
        this.defaultLimit = defaultLimit;
        REGISTRY.put(id, this);
        ALL.add(this);
    }

    private String prefix(int account) {
        return account == 0 ? key : key + "_a" + account;
    }

    private boolean hasOwnState(int account) {
        if (account == 0 || states[account] != null) {
            return true;
        }
        SharedPreferences p = prefs();
        return p != null && p.contains(prefix(account) + "_init");
    }

    // The settings that apply to this account right now.
    private State state(int account) {
        if (!isPerAccount() || account < 0 || account >= states.length) {
            account = 0;
        }
        return loadedState(account);
    }

    private State loadedState(int account) {
        State s = states[account];
        if (s == null) {
            synchronized (this) {
                s = states[account];
                if (s == null) {
                    s = new State(account);
                    load(s);
                    states[account] = s;
                }
            }
        }
        return s;
    }

    // Re-reads the stored settings (after a restore from backup).
    public static void reloadAll() {
        perAccount = null;
        for (int i = 0; i < ALL.size(); i++) {
            VeyraScope scope = ALL.get(i);
            synchronized (scope) {
                for (int a = 0; a < scope.states.length; a++) {
                    scope.states[a] = null;
                }
            }
        }
        synchronized (memberCounts) {
            memberCounts.clear();
            memberCountsLoaded = false;
        }
    }

    private void load(State s) {
        SharedPreferences p = prefs();
        if (p == null) {
            return;
        }
        String prefix = prefix(s.account);
        s.limitEnabled = p.getBoolean(prefix + "_limit", defaultLimit);
        s.threshold = p.getInt(prefix + "_thr", 0);
        SharedPreferences.Editor ed = p.edit();
        boolean migrated = false;
        for (int i = 0; i < ALL_OPTS.length; i++) {
            String opt = ALL_OPTS[i];
            Boolean def = defaults.get(opt);
            boolean value = def != null && def;
            String k = prefix + "_o_" + opt;
            if (p.contains(k)) {
                value = p.getBoolean(k, value);
            } else if (s.account == 0) {
                Boolean legacy = legacyValue(p, opt);
                if (legacy != null) {
                    value = legacy;
                    ed.putBoolean(k, value);
                    migrated = true;
                }
            }
            s.options.put(opt, value && !locked.contains(opt));
        }
        if (migrated) {
            for (int i = 0; i < 5; i++) {
                ed.remove(key + "_peer" + i);
            }
            ed.remove(key + "_skipOwnAdmin");
            ed.apply();
        }
        String raw = p.getString(prefix + "_ovr", null);
        if (raw != null) {
            parseLongMap(raw, s.overrides);
        } else if (s.account == 0) {
            // Migration from the earlier Include/Exclude lists.
            addLegacy(s, p.getString(key + "_incl", ""), true);
            addLegacy(s, p.getString(key + "_excl", ""), false);
            if (!s.overrides.isEmpty()) {
                p.edit().putString(prefix + "_ovr", joinLong(s.overrides)).apply();
            }
            p.edit().remove(key + "_incl").remove(key + "_excl").apply();
        }
        parseIntMap(p.getString(prefix + "_fld", ""), s.folders);
        if (supportsSenderRules()) {
            parseLongMap(p.getString(prefix + "_snd", ""), s.senders);
        }
    }

    // Maps the previous Private/SmallGroup/LargeGroup/Channel/Bot switches onto the new options.
    private Boolean legacyValue(SharedPreferences p, String opt) {
        String k0 = key + "_peer0", k1 = key + "_peer1", k2 = key + "_peer2", k3 = key + "_peer3", k4 = key + "_peer4";
        String ks = key + "_skipOwnAdmin";
        switch (opt) {
            case OPT_PRIVATE:
                return p.contains(k0) ? p.getBoolean(k0, true) : null;
            case OPT_BOTS:
                return p.contains(k4) ? p.getBoolean(k4, false) : null;
            case OPT_PRIVATE_GROUPS_SMALL:
            case OPT_PUBLIC_GROUPS_SMALL:
                return p.contains(k1) ? p.getBoolean(k1, true) : null;
            case OPT_PRIVATE_GROUPS_LARGE:
            case OPT_PUBLIC_GROUPS_LARGE:
                return p.contains(k2) ? p.getBoolean(k2, false) : null;
            case OPT_PRIVATE_GROUPS:
            case OPT_PUBLIC_GROUPS:
                if (!p.contains(k1) && !p.contains(k2)) return null;
                return p.getBoolean(k1, false) || p.getBoolean(k2, false);
            case OPT_PRIVATE_CHANNELS:
            case OPT_PUBLIC_CHANNELS:
                return p.contains(k3) ? p.getBoolean(k3, false) : null;
            case OPT_SKIP_GROUPS_OWN_ADMIN:
            case OPT_SKIP_CHANNELS_OWN_ADMIN:
                return p.contains(ks) ? p.getBoolean(ks, false) : null;
            default:
                return null;
        }
    }

    private static void parseLongMap(String raw, ConcurrentHashMap<Long, Boolean> out) {
        if (raw == null || raw.length() == 0) {
            return;
        }
        String[] parts = raw.split(",");
        for (int i = 0; i < parts.length; i++) {
            String[] kv = parts[i].split(":");
            if (kv.length != 2) {
                continue;
            }
            try {
                out.put(Long.parseLong(kv[0].trim()), "1".equals(kv[1].trim()));
            } catch (NumberFormatException ignore) {
            }
        }
    }

    private static void parseIntMap(String raw, ConcurrentHashMap<Integer, Boolean> out) {
        if (raw == null || raw.length() == 0) {
            return;
        }
        String[] parts = raw.split(",");
        for (int i = 0; i < parts.length; i++) {
            String[] kv = parts[i].split(":");
            if (kv.length != 2) {
                continue;
            }
            try {
                out.put(Integer.parseInt(kv[0].trim()), "1".equals(kv[1].trim()));
            } catch (NumberFormatException ignore) {
            }
        }
    }

    private static String joinLong(Map<Long, Boolean> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Long, Boolean> e : m.entrySet()) {
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(e.getKey()).append(":").append(e.getValue() ? "1" : "0");
        }
        return sb.toString();
    }

    private static String joinInt(Map<Integer, Boolean> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Boolean> e : m.entrySet()) {
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(e.getKey()).append(":").append(e.getValue() ? "1" : "0");
        }
        return sb.toString();
    }

    private void addLegacy(State s, String raw, boolean value) {
        if (raw == null || raw.length() == 0) {
            return;
        }
        String[] parts = raw.split(",");
        for (int i = 0; i < parts.length; i++) {
            try {
                s.overrides.put(Long.parseLong(parts[i].trim()), value);
            } catch (NumberFormatException ignore) {
            }
        }
    }

    private void saveOverrides(State s) {
        SharedPreferences p = prefs();
        if (p != null) {
            p.edit().putString(prefix(s.account) + "_ovr", joinLong(s.overrides)).apply();
        }
    }

    private void saveFolders(State s) {
        SharedPreferences p = prefs();
        if (p != null) {
            p.edit().putString(prefix(s.account) + "_fld", joinInt(s.folders)).apply();
        }
    }

    private void saveSenders(State s) {
        SharedPreferences p = prefs();
        if (p != null) {
            p.edit().putString(prefix(s.account) + "_snd", joinLong(s.senders)).apply();
        }
    }

    // ---- Limit Scope and chat-type options ----

    public boolean isLimitEnabled(int account) {
        return state(account).limitEnabled;
    }

    public void setLimitEnabled(int account, boolean val) {
        State s = state(account);
        s.limitEnabled = val;
        SharedPreferences p = prefs();
        if (p != null) {
            p.edit().putBoolean(prefix(s.account) + "_limit", val).apply();
        }
    }

    public boolean isOn(int account, String opt) {
        return on(state(account), opt);
    }

    public void setOn(int account, String opt, boolean val) {
        if (locked.contains(opt)) {
            return;
        }
        State s = state(account);
        s.options.put(opt, val);
        SharedPreferences p = prefs();
        if (p != null) {
            p.edit().putBoolean(prefix(s.account) + "_o_" + opt, val).apply();
        }
    }

    private boolean on(State s, String opt) {
        if (locked.contains(opt)) {
            return false;
        }
        Boolean v = s.options.get(opt);
        return v != null && v;
    }

    public boolean isLocked(String opt) {
        return locked.contains(opt);
    }

    public boolean hasLockedOptions() {
        return !locked.isEmpty();
    }

    // Edit history, anti-delete and reaction history look at who sent or reacted; Ghost read-hiding doesn't.
    public boolean supportsSenderRules() {
        return id != SCOPE_GHOST_READ;
    }

    // ---- Small / Large groups ----

    // The server's current threshold, so "Small" and "Large" match when Telegram shows a Seen list.
    public static int largeGroupThreshold(int account) {
        try {
            int v = MessagesController.getInstance(account).config.chatReadMarkSizeThreshold.get();
            if (v > 0) {
                return v;
            }
        } catch (Throwable ignore) {
        }
        return LARGE_GROUP_MIN_MEMBERS;
    }

    // 0 = as Telegram.
    public int getCustomThreshold(int account) {
        return state(account).threshold;
    }

    public void setCustomThreshold(int account, int value) {
        State s = state(account);
        s.threshold = Math.max(0, value);
        SharedPreferences p = prefs();
        if (p != null) {
            p.edit().putInt(prefix(s.account) + "_thr", s.threshold).apply();
        }
    }

    public int effectiveThreshold(int account) {
        int custom = state(account).threshold;
        return custom > 0 ? custom : largeGroupThreshold(account);
    }

    // ---- per-chat overrides ----

    public Boolean getOverride(int account, long dialogId) {
        return state(account).overrides.get(dialogId);
    }

    public int getOverrideCount(int account) {
        return state(account).overrides.size();
    }

    public ArrayList<Long> getOverrideIds(int account) {
        return new ArrayList<>(state(account).overrides.keySet());
    }

    // "Sync with Chat Types": drop every manual change so all chats follow the rules again.
    public void clearOverrides(int account) {
        State s = state(account);
        s.overrides.clear();
        saveOverrides(s);
    }

    public void remove(int account, long dialogId) {
        State s = state(account);
        if (s.overrides.remove(dialogId) != null) {
            saveOverrides(s);
        }
    }

    // ---- folder rules ----

    // true = chats in the folder are always included, false = never, null = no rule.
    public Boolean getFolderRule(int account, int folderId) {
        return state(account).folders.get(folderId);
    }

    public void setFolderRule(int account, int folderId, Boolean rule) {
        State s = state(account);
        if (rule == null) {
            s.folders.remove(folderId);
        } else {
            s.folders.put(folderId, rule);
        }
        saveFolders(s);
    }

    public int getFolderRuleCount(int account, boolean always) {
        int n = 0;
        for (Boolean v : state(account).folders.values()) {
            if (v == always) {
                n++;
            }
        }
        return n;
    }

    // Never wins over Always when a chat is in folders of both kinds.
    private Boolean folderDecision(State s, int account, long dialogId) {
        if (s.folders.isEmpty()) {
            return null;
        }
        try {
            MessagesController mc = MessagesController.getInstance(account);
            ArrayList<MessagesController.DialogFilter> filters = mc.dialogFilters;
            TLGen_Dialog d = mc.dialogs_dict.get(dialogId);
            if (filters == null || d == null) {
                return null;
            }
            AccountInstance ai = AccountInstance.getInstance(account);
            boolean always = false;
            for (int i = 0, n = filters.size(); i < n; i++) {
                MessagesController.DialogFilter f = filters.get(i);
                if (f == null) {
                    continue;
                }
                Boolean rule = s.folders.get(f.id);
                if (rule == null || !f.includesDialog(ai, dialogId, d, true)) {
                    continue;
                }
                if (!rule) {
                    return false;
                }
                always = true;
            }
            return always ? Boolean.TRUE : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    // ---- sender rules ----

    // true = always (kept in every chat), false = never, null = no rule.
    public Boolean getSenderRule(int account, long userId) {
        if (id != SCOPE_GHOST_READ && VeyraProtection.isProtectedUser(account, userId)) {
            return null;
        }
        return supportsSenderRules() ? state(account).senders.get(userId) : null;
    }

    public ArrayList<Long> getSenders(int account, boolean always) {
        ArrayList<Long> out = new ArrayList<>();
        for (Map.Entry<Long, Boolean> e : state(account).senders.entrySet()) {
            if (e.getValue() == always) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    // Replaces the whole Always (or Never) list. A user can only be on one of the two.
    public void setSenders(int account, boolean always, ArrayList<Long> ids) {
        if (!supportsSenderRules()) {
            return;
        }
        State s = state(account);
        ArrayList<Long> remove = new ArrayList<>();
        for (Map.Entry<Long, Boolean> e : s.senders.entrySet()) {
            if (e.getValue() == always) {
                remove.add(e.getKey());
            }
        }
        for (int i = 0; i < remove.size(); i++) {
            s.senders.remove(remove.get(i));
        }
        if (ids != null) {
            for (int i = 0; i < ids.size(); i++) {
                Long uid = ids.get(i);
                if (uid != null && uid > 0) {
                    if (id != SCOPE_GHOST_READ && always && VeyraProtection.isProtectedUser(account, uid)) {
                        continue;
                    }
                    s.senders.put(uid, always);
                }
            }
        }
        saveSenders(s);
    }

    // ---- copy between features ----

    public void copyFrom(int account, VeyraScope other) {
        if (other == null || other == this) {
            return;
        }
        State s = state(account);
        s.copyFrom(other.state(account), other);
        s.saveAll();
    }

    // ---- lookups ----

    public static TLGen_User findUser(int account, long userId) {
        if (userId == 0) return null;
        TLGen_User user = null;
        try {
            user = MessagesController.getInstance(account).getUser(userId);
        } catch (Throwable ignored) {}
        if (user == null) {
            try {
                org.telegram.messenger.MessagesStorage storage = org.telegram.messenger.MessagesStorage.getInstance(account);
                if (storage != null) {
                    if (Thread.currentThread() == storage.getStorageQueue()) {
                        user = storage.getUser(userId);
                    } else {
                        user = storage.getUserSync(userId);
                    }
                }
            } catch (Throwable ignored) {}
        }
        return user;
    }

    public static TLGen_Chat findChat(int account, long chatId) {
        if (chatId == 0) return null;
        if (chatId < 0) chatId = -chatId;
        TLGen_Chat chat = null;
        try {
            chat = MessagesController.getInstance(account).getChat(chatId);
        } catch (Throwable ignored) {}
        if (chat == null) {
            try {
                org.telegram.messenger.MessagesStorage storage = org.telegram.messenger.MessagesStorage.getInstance(account);
                if (storage != null) {
                    if (Thread.currentThread() == storage.getStorageQueue()) {
                        chat = storage.getChat(chatId);
                    } else {
                        chat = storage.getChatSync(chatId);
                    }
                }
            } catch (Throwable ignored) {}
        }
        return chat;
    }

    // The other person of a private or secret chat, or null.
    private static TLGen_User peerUser(int account, long dialogId) {
        if (DialogObject.isEncryptedDialog(dialogId)) {
            try {
                TLRPC.EncryptedChat enc = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
                return enc != null ? findUser(account, enc.user_id) : null;
            } catch (Throwable ignore) {
                return null;
            }
        }
        return dialogId > 0 ? findUser(account, dialogId) : null;
    }

    private static boolean isContact(int account, TLGen_User user) {
        if (user.contact || user.mutual_contact) {
            return true;
        }
        try {
            return user.id == UserConfig.getInstance(account).getClientUserId(); // Saved Messages
        } catch (Throwable ignore) {
            return false;
        }
    }

    // True for a private or secret chat with someone in your contacts (or Saved Messages).
    public static boolean isContactChat(int account, long dialogId) {
        TLGen_User user = peerUser(account, dialogId);
        return user != null && !user.bot && isContact(account, user);
    }

    // What the Chat Types options say for this chat, ignoring manual changes and folders.
    public boolean isDefaultIncluded(int account, long dialogId, boolean unknownDefault) {
        return isDefaultIncluded(state(account), account, dialogId, unknownDefault);
    }

    private boolean isDefaultIncluded(State s, int account, long dialogId, boolean unknownDefault) {
        if (dialogId == 0) {
            return unknownDefault;
        }
        try {
            if (dialogId > 0 || DialogObject.isEncryptedDialog(dialogId)) {
                TLGen_User user = peerUser(account, dialogId);
                if (user != null && user.bot) {
                    return on(s, OPT_BOTS);
                }
                if (user == null && dialogId > 0 && !DialogObject.isEncryptedDialog(dialogId)) {
                    return unknownDefault;
                }
                if (!on(s, OPT_PRIVATE)) {
                    return false;
                }
                boolean contacts = on(s, OPT_CONTACTS);
                boolean others = on(s, OPT_NON_CONTACTS);
                if (user == null) {
                    return contacts == others ? contacts : unknownDefault;
                }
                return isContact(account, user) ? contacts : others;
            }
            TLGen_Chat chat = findChat(account, -dialogId);
            if (chat == null) {
                return unknownDefault;
            }
            boolean isPublic = ChatObject.isPublic(chat);
            boolean ownOrAdmin = ChatObject.hasAdminRights(chat);
            if (ChatObject.isChannelAndNotMegaGroup(chat)) {
                if (ownOrAdmin && on(s, OPT_SKIP_CHANNELS_OWN_ADMIN)) {
                    return false;
                }
                return on(s, isPublic ? OPT_PUBLIC_CHANNELS : OPT_PRIVATE_CHANNELS);
            }
            if (ownOrAdmin && on(s, OPT_SKIP_GROUPS_OWN_ADMIN)) {
                return false;
            }
            if (!on(s, isPublic ? OPT_PUBLIC_GROUPS : OPT_PRIVATE_GROUPS)) {
                return false;
            }
            int size = groupSize(account, dialogId, s.threshold > 0 ? s.threshold : largeGroupThreshold(account));
            if (size == SIZE_UNKNOWN) {
                boolean small = on(s, isPublic ? OPT_PUBLIC_GROUPS_SMALL : OPT_PRIVATE_GROUPS_SMALL);
                boolean large = on(s, isPublic ? OPT_PUBLIC_GROUPS_LARGE : OPT_PRIVATE_GROUPS_LARGE);
                if (small == large) {
                    return small;
                }
                return unknownDefault;
            }
            if (isPublic) {
                return on(s, size == SIZE_LARGE ? OPT_PUBLIC_GROUPS_LARGE : OPT_PUBLIC_GROUPS_SMALL);
            }
            return on(s, size == SIZE_LARGE ? OPT_PRIVATE_GROUPS_LARGE : OPT_PRIVATE_GROUPS_SMALL);
        } catch (Throwable ignore) {
            return unknownDefault;
        }
    }

    // True when the chat is of a type this feature never covers (bots / channels when locked).
    public boolean isLockedType(int account, long dialogId) {
        if (id != SCOPE_GHOST_READ && VeyraProtection.isProtectedDialog(account, dialogId)) {
            return true;
        }
        if (locked.isEmpty()) {
            return false;
        }
        int type = classify(account, dialogId);
        switch (type) {
            case PEER_PRIVATE:
                return locked.contains(OPT_PRIVATE);
            case PEER_BOT:
                return locked.contains(OPT_BOTS);
            case PEER_PRIVATE_CHANNEL:
                return locked.contains(OPT_PRIVATE_CHANNELS);
            case PEER_PUBLIC_CHANNEL:
                return locked.contains(OPT_PUBLIC_CHANNELS);
            default:
                return false;
        }
    }

    // What Limit Scope applies to this chat: manual change, folders, then Chat Types.
    public boolean isIncluded(int account, long dialogId, boolean unknownDefault) {
        if (isLockedType(account, dialogId)) {
            return false;
        }
        State s = state(account);
        Boolean o = s.overrides.get(dialogId);
        if (o != null) {
            return o;
        }
        Boolean folder = folderDecision(s, account, dialogId);
        if (folder != null) {
            return folder;
        }
        return isDefaultIncluded(s, account, dialogId, unknownDefault);
    }

    // What the chat would be without a manual change, in the current mode.
    private boolean baseline(State s, int account, long dialogId) {
        if (!s.limitEnabled) {
            return true;
        }
        Boolean folder = folderDecision(s, account, dialogId);
        if (folder != null) {
            return folder;
        }
        return isDefaultIncluded(s, account, dialogId, true);
    }

    // Turn the feature on or off for one chat (Included Chats and the in-chat menu). Matching what
    // the chat would be anyway removes the override, so the chat keeps following the rules.
    public void setIncluded(int account, long dialogId, boolean included) {
        if (isLockedType(account, dialogId)) {
            return;
        }
        State s = state(account);
        if (included == baseline(s, account, dialogId)) {
            s.overrides.remove(dialogId);
        } else {
            s.overrides.put(dialogId, included);
        }
        saveOverrides(s);
    }

    // Bucket of a dialog, or -1 when the chat isn't loaded yet.
    public static int classify(int account, long dialogId) {
        if (dialogId == 0) {
            return -1;
        }
        if (DialogObject.isEncryptedDialog(dialogId)) {
            return PEER_PRIVATE;
        }
        try {
            if (dialogId > 0) {
                TLGen_User user = findUser(account, dialogId);
                if (user != null) {
                    return user.bot ? PEER_BOT : PEER_PRIVATE;
                }
                return -1;
            }
            TLGen_Chat chat = findChat(account, -dialogId);
            if (chat == null) {
                return -1;
            }
            boolean isPublic = ChatObject.isPublic(chat);
            if (ChatObject.isChannelAndNotMegaGroup(chat)) {
                return isPublic ? PEER_PUBLIC_CHANNEL : PEER_PRIVATE_CHANNEL;
            }
            return isPublic ? PEER_PUBLIC_GROUP : PEER_PRIVATE_GROUP;
        } catch (Throwable ignore) {
            return -1;
        }
    }

    // ---- member counts ----

    // Last member count seen per group, so Small/Large still works for groups whose details
    // aren't loaded in this session.
    private static final HashMap<Long, Integer> memberCounts = new HashMap<>();
    private static boolean memberCountsLoaded;
    private static boolean memberCountsSaveScheduled;

    private static void ensureMemberCounts() {
        if (memberCountsLoaded) {
            return;
        }
        SharedPreferences p = prefs();
        if (p == null) {
            return;
        }
        memberCountsLoaded = true;
        String raw = p.getString("memberCounts", "");
        if (raw == null || raw.length() == 0) {
            return;
        }
        String[] parts = raw.split(",");
        for (int i = 0; i < parts.length; i++) {
            String[] kv = parts[i].split(":");
            if (kv.length != 2) {
                continue;
            }
            try {
                memberCounts.put(Long.parseLong(kv[0]), Integer.parseInt(kv[1]));
            } catch (NumberFormatException ignore) {
            }
        }
    }

    public static void rememberMemberCount(long chatId, int count) {
        if (chatId <= 0 || count <= 0) {
            return;
        }
        synchronized (memberCounts) {
            ensureMemberCounts();
            Integer old = memberCounts.put(chatId, count);
            if (old != null && old == count || memberCountsSaveScheduled) {
                return;
            }
            memberCountsSaveScheduled = true;
        }
        // Counts change often in big groups; write at most every few seconds.
        try {
            org.telegram.messenger.Utilities.globalQueue.postRunnable(VeyraScope::saveMemberCounts, 5000);
        } catch (Throwable t) {
            saveMemberCounts();
        }
    }

    private static void saveMemberCounts() {
        String raw;
        synchronized (memberCounts) {
            memberCountsSaveScheduled = false;
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<Long, Integer> e : memberCounts.entrySet()) {
                if (sb.length() > 0) {
                    sb.append(",");
                }
                sb.append(e.getKey()).append(":").append(e.getValue());
            }
            raw = sb.toString();
        }
        SharedPreferences p = prefs();
        if (p != null) {
            p.edit().putString("memberCounts", raw).apply();
        }
    }

    public static int cachedMemberCount(long chatId) {
        synchronized (memberCounts) {
            ensureMemberCounts();
            Integer v = memberCounts.get(chatId);
            return v != null ? v : 0;
        }
    }

    // Hook: a chat object arrived (MessagesController.putChat). Remembers its member count and
    // moves per-chat settings from a basic group to the supergroup it was upgraded to.
    public static void onChatUpdated(int account, TLGen_Chat chat) {
        if (chat == null) {
            return;
        }
        if (chat.participants_count > 0) {
            rememberMemberCount(chat.id, chat.participants_count);
        }
        if (chat.migrated_to != null && chat.migrated_to.channel_id != 0) {
            migrateChat(-chat.id, -chat.migrated_to.channel_id);
        }
    }

    // Hook: full chat info arrived (the member count of supergroups lives there).
    public static void onChatFullUpdated(long chatId, TLGen_ChatFull full) {
        if (full != null && full.participants_count > 0) {
            rememberMemberCount(chatId, full.participants_count);
        }
    }

    // Moves manual per-chat changes from the old dialog id to the new one, in every feature and account set.
    public static void migrateChat(long fromDialogId, long toDialogId) {
        if (fromDialogId == 0 || toDialogId == 0 || fromDialogId == toDialogId) {
            return;
        }
        for (int i = 0; i < ALL.size(); i++) {
            VeyraScope scope = ALL.get(i);
            for (int a = 0; a < scope.states.length; a++) {
                if (!scope.hasOwnState(a)) {
                    continue;
                }
                State s = scope.loadedState(a);
                Boolean v = s.overrides.remove(fromDialogId);
                if (v != null) {
                    s.overrides.putIfAbsent(toDialogId, v);
                    scope.saveOverrides(s);
                }
            }
        }
    }

    // SIZE_SMALL / SIZE_LARGE for groups, SIZE_UNKNOWN when the member count isn't known.
    public static int groupSize(int account, long dialogId) {
        return groupSize(account, dialogId, largeGroupThreshold(account));
    }

    public static int groupSize(int account, long dialogId, int threshold) {
        if (dialogId >= 0) {
            return SIZE_UNKNOWN;
        }
        try {
            TLGen_Chat chat = findChat(account, -dialogId);
            if (chat == null) {
                return SIZE_UNKNOWN;
            }
            if (chat.gigagroup) {
                return SIZE_LARGE; // broadcast groups never show a Seen list
            }
            int count = chat.participants_count;
            if (count <= 0) {
                TLGen_ChatFull full = MessagesController.getInstance(account).getChatFull(-dialogId);
                if (full != null) {
                    count = full.participants_count;
                }
            }
            if (count > 0) {
                rememberMemberCount(-dialogId, count);
            } else {
                count = cachedMemberCount(-dialogId);
            }
            if (count <= 0) {
                return SIZE_UNKNOWN;
            }
            return count > threshold ? SIZE_LARGE : SIZE_SMALL;
        } catch (Throwable ignore) {
            return SIZE_UNKNOWN;
        }
    }

    // ---- decisions ----

    // unknownDefault: returned when the chat can't be classified yet. All features pass
    // true: Ghost keeps hiding (privacy-safe), anti-delete and history keep data (data-safe).
    public boolean isInScope(int account, long dialogId, boolean unknownDefault) {
        State s = state(account);
        if (!s.limitEnabled) {
            if (isLockedType(account, dialogId)) {
                return false;
            }
            // Everywhere, except chats turned off by hand.
            return !Boolean.FALSE.equals(s.overrides.get(dialogId));
        }
        return isIncluded(account, dialogId, unknownDefault);
    }

    public boolean isMessageInScope(int account, long dialogId, long fromId, boolean unknownDefault) {
        if (id != SCOPE_GHOST_READ && VeyraProtection.isProtected(account, dialogId, fromId)) {
            return false;
        }
        if (isLockedType(account, dialogId)) {
            return false;
        }
        State s = state(account);
        TLGen_User sender = null;
        boolean senderLoaded = false;
        if (fromId > 0 && supportsSenderRules()) {
            Boolean rule = s.senders.get(fromId);
            if (rule != null) {
                if (!rule) {
                    return false;
                }
                sender = findUser(account, fromId);
                // "Always" covers every chat, except bot senders where Bots is a locked option.
                return sender == null || !sender.bot || !locked.contains(OPT_BOTS);
            }
        }
        if (!isInScope(account, dialogId, unknownDefault)) {
            return false;
        }
        // The Bots option filters bot senders in groups. In a bot's own chat the dialog decision
        // above already covers it, so a chat turned on by hand isn't undone here.
        if (fromId > 0 && fromId != dialogId) {
            if (!senderLoaded) {
                sender = findUser(account, fromId);
            }
            if (sender != null && sender.bot) {
                return s.limitEnabled ? on(s, OPT_BOTS) : !locked.contains(OPT_BOTS);
            }
        }
        return true;
    }

    // Per-feature instances (declared last so ALL_OPTS and REGISTRY are initialized first).
    public static final VeyraScope GHOST_READ = new VeyraScope(SCOPE_GHOST_READ, "ghostRead", defs(
            OPT_PRIVATE, OPT_CONTACTS, OPT_NON_CONTACTS,
            OPT_PRIVATE_GROUPS, OPT_PRIVATE_GROUPS_SMALL,
            OPT_PUBLIC_GROUPS, OPT_PUBLIC_GROUPS_SMALL));
    public static final VeyraScope ANTI_DELETE = new VeyraScope(SCOPE_ANTI_DELETE, "antiDelete", defs(
            OPT_PRIVATE, OPT_CONTACTS, OPT_NON_CONTACTS, OPT_BOTS,
            OPT_PRIVATE_GROUPS, OPT_PRIVATE_GROUPS_SMALL,
            OPT_PUBLIC_GROUPS, OPT_PUBLIC_GROUPS_SMALL,
            OPT_SKIP_GROUPS_OWN_ADMIN, OPT_SKIP_CHANNELS_OWN_ADMIN), true);
    public static final VeyraScope HISTORY = new VeyraScope(SCOPE_HISTORY, "history", defs(
            OPT_PRIVATE, OPT_CONTACTS, OPT_NON_CONTACTS, OPT_BOTS,
            OPT_PRIVATE_GROUPS, OPT_PRIVATE_GROUPS_SMALL,
            OPT_PUBLIC_GROUPS, OPT_PUBLIC_GROUPS_SMALL,
            OPT_SKIP_GROUPS_OWN_ADMIN, OPT_SKIP_CHANNELS_OWN_ADMIN), true);
    // Reaction history never covers channels or bots: those options are locked off.
    public static final VeyraScope REACTIONS = new VeyraScope(SCOPE_REACTIONS, "reactions", defs(
            OPT_PRIVATE, OPT_CONTACTS, OPT_NON_CONTACTS,
            OPT_PRIVATE_GROUPS, OPT_PRIVATE_GROUPS_SMALL,
            OPT_PUBLIC_GROUPS, OPT_PUBLIC_GROUPS_SMALL,
            OPT_SKIP_GROUPS_OWN_ADMIN), true, new String[]{
            OPT_BOTS, OPT_PRIVATE_CHANNELS, OPT_PUBLIC_CHANNELS, OPT_SKIP_CHANNELS_OWN_ADMIN});
    // Group Action Log: groups only. By default small private groups where you're not an admin.
    public static final VeyraScope GROUP_LOG = new VeyraScope(SCOPE_GROUP_LOG, "groupLog", defs(
            OPT_PRIVATE_GROUPS, OPT_PRIVATE_GROUPS_SMALL,
            OPT_SKIP_GROUPS_OWN_ADMIN), true, new String[]{
            OPT_PRIVATE, OPT_CONTACTS, OPT_NON_CONTACTS, OPT_BOTS,
            OPT_PRIVATE_CHANNELS, OPT_PUBLIC_CHANNELS, OPT_SKIP_CHANNELS_OWN_ADMIN});
}
