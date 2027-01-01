package org.veyra.client;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.TextUtils;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.File;

/**
 * Unified storage folder names and migration helpers for Veyra.
 *
 * Public save directories use {@code Pictures/Veyra}, {@code Movies/Veyra},
 * {@code Music/Veyra} and {@code Download/Veyra}.
 *
 * App-private external storage ({@code Android/data/<pkg>/files/Veyra/...}) and
 * public app media ({@code Android/media/<pkg>/Veyra/...}) use {@code Veyra} and
 * {@code Veyra Images|Video|Audio|Documents|Files|Stories} instead of upstream's
 * {@code Telegram} names, automatically migrating any existing package-owned
 * {@code Telegram} directories and {@code file_to_path.db} entries in place.
 */
public final class VeyraSaveDirs {

    public static final String FOLDER = "Veyra";
    public static final String LEGACY_FOLDER = "Telegram";

    public static final String IMAGES_FOLDER = "Veyra Images";
    public static final String VIDEO_FOLDER = "Veyra Video";
    public static final String AUDIO_FOLDER = "Veyra Audio";
    public static final String DOCUMENTS_FOLDER = "Veyra Documents";
    public static final String FILES_FOLDER = "Veyra Files";
    public static final String STORIES_FOLDER = "Veyra Stories";

    private static final String[][] LEGACY_SUBFOLDERS = {
            {"Telegram Images", IMAGES_FOLDER},
            {"Telegram Video", VIDEO_FOLDER},
            {"Telegram Audio", AUDIO_FOLDER},
            {"Telegram Documents", DOCUMENTS_FOLDER},
            {"Telegram Files", FILES_FOLDER},
            {"Telegram Stories", STORIES_FOLDER},
    };

    private static final Object MIGRATION_LOCK = new Object();

    private VeyraSaveDirs() {
    }

    /**
     * Resolves {@code <parentDir>/Veyra}, migrating any legacy package-owned
     * {@code <parentDir>/Telegram} directory and its {@code Telegram *} subfolders first.
     */
    public static File appRoot(File parentDir) {
        if (parentDir == null) {
            return new File((File) null, FOLDER);
        }
        migrateLegacyStorage(parentDir);
        return new File(parentDir, FOLDER);
    }

    /**
     * Atomically renames (or merges) legacy {@code Telegram} folders inside an app-owned
     * storage parent (such as {@code Android/data/org.veyra.messenger/files} or
     * {@code Android/media/org.veyra.messenger}) into {@code Veyra} and {@code Veyra *}
     * subfolders so no leftover {@code Telegram} folders remain and existing downloads stay intact.
     *
     * Never touches shared external root folders (e.g. {@code /sdcard/Telegram}) that may
     * belong to a separate official Telegram installation on older Android versions.
     */
    public static void migrateLegacyStorage(File parentDir) {
        if (!isAppScopedParent(parentDir) || !parentDir.isDirectory()) {
            return;
        }
        File oldRoot = new File(parentDir, LEGACY_FOLDER);
        File newRoot = new File(parentDir, FOLDER);
        boolean hasLegacyRoot = oldRoot.exists();
        boolean hasLegacySub = false;
        if (!hasLegacyRoot && newRoot.isDirectory()) {
            for (String[] pair : LEGACY_SUBFOLDERS) {
                if (new File(newRoot, pair[0]).exists()) {
                    hasLegacySub = true;
                    break;
                }
            }
        }
        if (!hasLegacyRoot && !hasLegacySub) {
            return;
        }
        synchronized (MIGRATION_LOCK) {
            try {
                if (oldRoot.exists() && oldRoot.isDirectory()) {
                    if (!newRoot.exists()) {
                        if (!oldRoot.renameTo(newRoot)) {
                            mergeDirectory(oldRoot, newRoot, true);
                        }
                    } else {
                        mergeDirectory(oldRoot, newRoot, true);
                    }
                }
                if (newRoot.isDirectory()) {
                    for (String[] pair : LEGACY_SUBFOLDERS) {
                        File oldSub = new File(newRoot, pair[0]);
                        File newSub = new File(newRoot, pair[1]);
                        if (oldSub.exists() && oldSub.isDirectory()) {
                            if (!newSub.exists()) {
                                if (!oldSub.renameTo(newSub)) {
                                    mergeDirectory(oldSub, newSub, false);
                                }
                            } else {
                                mergeDirectory(oldSub, newSub, false);
                            }
                        }
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    /**
     * Rewrites legacy package-owned {@code /Telegram/...} paths in Telegram's
     * {@code file_to_path.db} to {@code /Veyra/...} so previously downloaded files
     * remain linked after the directory rename.
     */
    public static void migrateFilePathDatabase(SQLiteDatabase database) {
        if (database == null) {
            return;
        }
        String pkg = getAppPackageName().replace("'", "");
        String where = "(path LIKE '%/" + pkg + "/%/Telegram/%' OR path LIKE '%/" + pkg + "/Telegram/%')";
        SQLiteCursor cursor = null;
        boolean needsPaths = false;
        boolean needsByDialog = false;
        try {
            cursor = database.queryFinalized("SELECT 1 FROM paths WHERE " + where + " LIMIT 1");
            needsPaths = cursor.next();
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (cursor != null) {
                cursor.dispose();
                cursor = null;
            }
        }
        try {
            cursor = database.queryFinalized("SELECT 1 FROM paths_by_dialog_id WHERE " + where + " LIMIT 1");
            needsByDialog = cursor.next();
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (cursor != null) {
                cursor.dispose();
            }
        }
        if (!needsPaths && !needsByDialog) {
            return;
        }
        String expr = "replace(replace(replace(replace(replace(replace(replace(path,"
                + "'/Telegram/Telegram Images/','/Veyra/Veyra Images/'),"
                + "'/Telegram/Telegram Video/','/Veyra/Veyra Video/'),"
                + "'/Telegram/Telegram Audio/','/Veyra/Veyra Audio/'),"
                + "'/Telegram/Telegram Documents/','/Veyra/Veyra Documents/'),"
                + "'/Telegram/Telegram Files/','/Veyra/Veyra Files/'),"
                + "'/Telegram/Telegram Stories/','/Veyra/Veyra Stories/'),"
                + "'/Telegram/','/Veyra/')";
        boolean inTx = false;
        try {
            database.beginTransaction();
            inTx = true;
            if (needsPaths) {
                database.executeFast("UPDATE paths SET path = " + expr + " WHERE " + where).stepThis().dispose();
            }
            if (needsByDialog) {
                database.executeFast("UPDATE OR IGNORE paths_by_dialog_id SET path = " + expr + " WHERE " + where).stepThis().dispose();
                database.executeFast("DELETE FROM paths_by_dialog_id WHERE " + where).stepThis().dispose();
            }
            database.commitTransaction();
            inTx = false;
            FileLog.d("VeyraSaveDirs: migrated file_to_path.db legacy /Telegram/ paths to /Veyra/");
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (inTx) {
                try {
                    database.commitTransaction();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String getAppPackageName() {
        String pkg = ApplicationLoader.applicationContext != null
                ? ApplicationLoader.applicationContext.getPackageName()
                : null;
        return TextUtils.isEmpty(pkg) ? "org.veyra.messenger" : pkg;
    }

    private static boolean isAppScopedParent(File parentDir) {
        if (parentDir == null) {
            return false;
        }
        String pkg = getAppPackageName();
        String abs = parentDir.getAbsolutePath();
        return abs.contains("/" + pkg + "/") || abs.endsWith("/" + pkg);
    }

    private static String mapSubfolderName(String name) {
        for (String[] pair : LEGACY_SUBFOLDERS) {
            if (pair[0].equals(name)) {
                return pair[1];
            }
        }
        return name;
    }

    private static void mergeDirectory(File src, File dst, boolean mapRootChildren) {
        if (src == null || !src.exists()) {
            return;
        }
        if (!dst.exists() && !dst.mkdirs()) {
            return;
        }
        File[] children = src.listFiles();
        if (children != null) {
            for (File child : children) {
                String targetName = (mapRootChildren && child.isDirectory())
                        ? mapSubfolderName(child.getName())
                        : child.getName();
                File target = new File(dst, targetName);
                if (child.isDirectory()) {
                    if (!target.exists() && child.renameTo(target)) {
                        continue;
                    }
                    mergeDirectory(child, target, false);
                } else {
                    if (target.exists()) {
                        if (target.length() > 0 || ".nomedia".equals(child.getName())) {
                            child.delete();
                        } else if (!child.renameTo(target)) {
                            try {
                                if (AndroidUtilities.copyFile(child, target)) {
                                    child.delete();
                                }
                            } catch (Throwable e) {
                                FileLog.e(e);
                            }
                        }
                    } else if (!child.renameTo(target)) {
                        try {
                            if (AndroidUtilities.copyFile(child, target)) {
                                child.delete();
                            }
                        } catch (Throwable e) {
                            FileLog.e(e);
                        }
                    }
                }
            }
        }
        src.delete();
    }

    /** MediaStore relative path inside a public directory, e.g. {@code Pictures/Veyra}. */
    public static File relative(String publicDirectory) {
        return new File(publicDirectory, FOLDER);
    }

    /** Absolute folder inside a public directory, for Android 9 and older. */
    public static File legacy(String publicDirectory) {
        return new File(Environment.getExternalStoragePublicDirectory(publicDirectory), FOLDER);
    }

    /** Download/Veyra, for files saved with Save to Downloads on Android 9 and older. */
    public static File legacyFiles() {
        return legacy(Environment.DIRECTORY_DOWNLOADS);
    }

    /** Sub-path inside {@link Environment#DIRECTORY_DOWNLOADS} for {@link android.app.DownloadManager}. */
    public static String downloadSubPath(String filename) {
        String name = filename == null ? "" : filename.replace('/', '_').replace('\\', '_').trim();
        if (name.isEmpty()) {
            name = "file";
        }
        return FOLDER + File.separator + name;
    }

    /**
     * Creates the MediaStore entry of a file saved with Save to Downloads (Android 10+), in
     * Download/Veyra. {@code values} carries the name, type and dates; the relative path is
     * set here. Falls back to the Files collection (same Download/Veyra path) if Downloads
     * ever refuses an entry.
     */
    public static Uri insertFile(ContentResolver resolver, ContentValues values) {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + File.separator + FOLDER + File.separator);
        try {
            Uri uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri != null) {
                return uri;
            }
        } catch (Exception e) {
            FileLog.e(e, false);
        }
        try {
            return resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        } catch (Exception e) {
            FileLog.e(e, false);
            return null;
        }
    }
}
