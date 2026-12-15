package org.veyra.client;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.telegram.messenger.FileLog;

import java.io.File;

/**
 * Where Save to Gallery, Save to Downloads and Save to Music put their copies.
 *
 * Upstream uses a folder named "Telegram" in each public directory (Pictures/Telegram,
 * Movies/Telegram, Download/Telegram, Music/Telegram). Veyra uses "Veyra" instead:
 * Pictures/Veyra, Movies/Veyra, Music/Veyra and Download/Veyra.
 *
 * Files saved before this change stay where they are.
 */
public final class VeyraSaveDirs {

    public static final String FOLDER = "Veyra";

    private VeyraSaveDirs() {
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
