package org.veyra.client;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Veyra: people who deleted their Telegram account. Telegram then sends the user as "Deleted Account"
// with no name, username or photo. Veyra remembers what you last saw (name, username, profile photo)
// and keeps showing it, marks such chats with an icon, and keeps their Action Log and kept messages.
// Deleting the chat yourself ("Delete This Chat") removes all of it.
//
// Stored per account in SharedPreferences "veyra_deleted_accounts" (key "<account>_<uid>", JSON),
// read into memory once: the name and photo hooks run on the UI thread while lists draw.
// The photo is copied into files/veyra_avatars, since the server copy is gone with the account.
public final class VeyraDeletedAccounts {

    public static final class Identity {
        public long uid;
        public int account;
        public String name;
        public String username;
        public String photoPath;
        public int date;
    }

    private static final String PREFS = "veyra_deleted_accounts";

    // "<account>_<uid>" -> identity, and uid -> identity for the hooks that have no account.
    private static final ConcurrentHashMap<String, Identity> byKey = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, Identity> byUser = new ConcurrentHashMap<>();
    private static volatile boolean loaded;

    private VeyraDeletedAccounts() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(int account, long uid) {
        return account + "_" + uid;
    }

    private static void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (VeyraDeletedAccounts.class) {
            if (loaded) {
                return;
            }
            try {
                for (Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
                    if (!(e.getValue() instanceof String)) {
                        continue;
                    }
                    try {
                        JSONObject o = new JSONObject((String) e.getValue());
                        Identity id = new Identity();
                        id.uid = o.optLong("uid");
                        id.account = o.optInt("account");
                        id.name = o.optString("name", null);
                        id.username = o.optString("username", null);
                        id.photoPath = o.optString("photo", null);
                        id.date = o.optInt("date");
                        if (id.uid > 0) {
                            byKey.put(e.getKey(), id);
                            byUser.put(id.uid, id);
                        }
                    } catch (Throwable ignore) {
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
            loaded = true;
        }
    }

    private static void save(Identity id) {
        try {
            JSONObject o = new JSONObject();
            o.put("uid", id.uid);
            o.put("account", id.account);
            if (id.name != null) o.put("name", id.name);
            if (id.username != null) o.put("username", id.username);
            if (id.photoPath != null) o.put("photo", id.photoPath);
            o.put("date", id.date);
            prefs().edit().putString(key(id.account, id.uid), o.toString()).apply();
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private static Identity of(TLGen_User user) {
        if (user == null || !user.deleted) {
            return null;
        }
        ensureLoaded();
        return byUser.get(user.id);
    }

    // ---- hooks that show the remembered identity ----

    // Hook: UserObject.getUserName / getFirstName. Null keeps Telegram's "Deleted Account".
    public static String nameOf(TLGen_User user) {
        Identity id = of(user);
        return id != null && !TextUtils.isEmpty(id.name) ? id.name : null;
    }

    // Hook: UserObject.getPublicUsername and the username row of the profile.
    public static String usernameOf(TLGen_User user) {
        Identity id = of(user);
        return id != null && !TextUtils.isEmpty(id.username) ? id.username : null;
    }

    // Hook: ImageLocation.getForUser. The saved photo, for the small and big avatar.
    public static ImageLocation avatarLocation(TLGen_User user, int type) {
        if (type != ImageLocation.TYPE_SMALL && type != ImageLocation.TYPE_BIG) {
            return null;
        }
        Identity id = of(user);
        if (id == null || TextUtils.isEmpty(id.photoPath) || !new File(id.photoPath).exists()) {
            return null;
        }
        return ImageLocation.getForPath(id.photoPath);
    }

    // Compares two ImageLocations safely when either may be a path-only local avatar (location == null).
    public static boolean sameImageLocation(ImageLocation a, ImageLocation b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.location != null && b.location != null) {
            return a.location.local_id == b.location.local_id && a.location.volume_id == b.location.volume_id;
        }
        if (a.location == null && b.location == null) {
            return !TextUtils.isEmpty(a.path) && TextUtils.equals(a.path, b.path);
        }
        return false;
    }

    public static boolean isDeletedAccount(TLGen_User user) {
        return user != null && user.deleted && !user.self;
    }

    public static boolean isDeletedAccountDialog(int account, long dialogId) {
        if (!DialogObject.isUserDialog(dialogId) || dialogId <= 0) {
            return false;
        }
        try {
            return isDeletedAccount(MessagesController.getInstance(account).getUser(dialogId));
        } catch (Throwable ignore) {
            return false;
        }
    }

    public static Drawable icon(int color) {
        try {
            Drawable d = ContextCompat.getDrawable(ApplicationLoader.applicationContext, R.drawable.msg_user_remove);
            if (d == null) {
                return null;
            }
            d = d.mutate();
            d.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
            return d;
        } catch (Throwable ignore) {
            return null;
        }
    }

    // Hook: ProfileActivity, the name's second right icon (null when the account isn't deleted).
    public static Drawable profileIcon(TLGen_User user, int color) {
        if (!isDeletedAccount(user)) {
            return null;
        }
        Drawable d = icon(color);
        if (d != null) {
            int size = AndroidUtilities.dp(20);
            d.setBounds(0, 0, size, size);
        }
        return d;
    }

    // ---- capturing ----

    // Called from VeyraActionLog.onUserObject (MessagesController.putUser) when a user arrives deleted.
    // `previous` is the object Telegram still holds, i.e. the account as it was before deletion.
    static void onUserDeleted(int account, TLGen_User deleted, TLGen_User previous, String fallbackName, String fallbackUsername) {
        if (deleted == null || VeyraProtection.isProtectedUser(account, deleted.id)) {
            return;
        }
        ensureLoaded();
        final long uid = deleted.id;
        if (byKey.containsKey(key(account, uid))) {
            return;
        }
        Identity id = new Identity();
        id.uid = uid;
        id.account = account;
        id.date = (int) (System.currentTimeMillis() / 1000);
        boolean usable = previous != null && !previous.deleted;
        if (usable) {
            String name = UserObject.getUserName(previous);
            id.name = TextUtils.isEmpty(name) ? fallbackName : name;
            String username = UserObject.getPublicUsername(previous);
            id.username = TextUtils.isEmpty(username) ? fallbackUsername : username;
        } else {
            id.name = fallbackName;
            id.username = fallbackUsername;
        }
        if (TextUtils.isEmpty(id.name) && TextUtils.isEmpty(id.username)) {
            return; // nothing known worth remembering
        }
        byKey.put(key(account, uid), id);
        byUser.put(uid, id);
        save(id);
        if (usable && previous.photo != null) {
            final TLRPC.UserProfilePhoto photo = previous.photo;
            Utilities.globalQueue.postRunnable(() -> {
                String path = savePhoto(account, photo, new File(avatarsDir(), "deleted_" + account + "_" + uid + ".jpg"), true);
                if (path != null) {
                    id.photoPath = path;
                    save(id);
                }
                refresh(account);
            });
        } else {
            refresh(account);
        }
    }

    static File avatarsDir() {
        File dir = new File(ApplicationLoader.getFilesDirFixed(), "veyra_avatars");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    // Copies the cached avatar (big if downloaded, else small) to `target`; falls back to the blurred
    // inline thumbnail when allowed. Returns the path, or null if nothing could be saved. Not on the UI thread.
    static String savePhoto(int account, TLRPC.UserProfilePhoto photo, File target, boolean allowStripped) {
        try {
            FileLoader loader = FileLoader.getInstance(account);
            File[] candidates = {
                    photo.photo_big != null ? loader.getPathToAttach(photo.photo_big, true) : null,
                    photo.photo_small != null ? loader.getPathToAttach(photo.photo_small, true) : null
            };
            for (File f : candidates) {
                if (f != null && f.exists() && f.length() > 0) {
                    copy(f, target);
                    return target.getAbsolutePath();
                }
            }
            if (allowStripped && photo.stripped_thumb != null) {
                Bitmap b = ImageLoader.getStrippedPhotoBitmap(photo.stripped_thumb, null);
                if (b != null) {
                    try (FileOutputStream out = new FileOutputStream(target)) {
                        b.compress(Bitmap.CompressFormat.JPEG, 90, out);
                    }
                    return target.getAbsolutePath();
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
        return null;
    }

    private static void copy(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    private static void refresh(int account) {
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account).postNotificationName(
                NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME | MessagesController.UPDATE_MASK_AVATAR));
    }

    // ---- forgetting ----

    // Hook: MessagesStorage.deleteDialog (you deleted the chat, storage queue). For a deleted account
    // this also drops what Veyra kept about the person: Action Log, remembered name/username/photo.
    // Kept messages and edit/reaction history are cleared by the same storage hook already.
    public static void onDialogDeleted(int account, long dialogId) {
        if (dialogId <= 0 || !DialogObject.isUserDialog(dialogId)) {
            return;
        }
        ensureLoaded();
        boolean remembered = byKey.containsKey(key(account, dialogId));
        if (!remembered && !isDeletedAccountDialog(account, dialogId)) {
            return;
        }
        forget(account, dialogId);
        VeyraActionLog.forgetUser(account, dialogId);
    }

    private static void forget(int account, long uid) {
        Identity id = byKey.remove(key(account, uid));
        if (id == null) {
            return;
        }
        prefs().edit().remove(key(account, uid)).apply();
        Identity other = null;
        for (Identity i : byKey.values()) {
            if (i.uid == uid) {
                other = i;
                break;
            }
        }
        if (other != null) {
            byUser.put(uid, other);
        } else {
            byUser.remove(uid);
        }
        if (!TextUtils.isEmpty(id.photoPath)) {
            try {
                //noinspection ResultOfMethodCallIgnored
                new File(id.photoPath).delete();
            } catch (Throwable ignore) {
            }
        }
        refresh(account);
    }

    // Logout of an account (also forgets whom you watched in the Action Log).
    public static void clearAccount(int account) {
        VeyraActionWatch.clearAccount(account);
        ensureLoaded();
        ArrayList<Long> uids = new ArrayList<>();
        for (Identity i : byKey.values()) {
            if (i.account == account) {
                uids.add(i.uid);
            }
        }
        for (long uid : uids) {
            forget(account, uid);
        }
    }
}
