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
 * Movies/Telegram, Download/Telegram, Music/Telegram). Veyra uses "Veyra" instead, and files
 * saved with Save to Downloads go to Documents/Veyra. Photos, videos and music keep their
 * standard directories (Pictures, Movies, Music), so the gallery and music players still
 * find them.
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

    /** Documents/Veyra, for files saved with Save to Downloads on Android 9 and older. */
    public static File legacyFiles() {
        return legacy(Environment.DIRECTORY_DOCUMENTS);
    }

    /**
     * Creates the MediaStore entry of a file saved with Save to Downloads (Android 10+), in
     * Documents/Veyra. {@code values} carries the name, type and dates; the relative path is
     * set here. Only the Files collection may write to Documents; if MediaStore refuses it
     * for this file type (some Android 10 builds allow only Pictures/DCIM for images there),
     * the copy goes to Download/Veyra instead, so saving never fails because of the folder.
     */
    public static Uri insertFile(ContentResolver resolver, ContentValues values) {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }
        try {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + File.separator + FOLDER + File.separator);
            Uri uri = resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri != null) {
                return uri;
            }
        } catch (Exception e) {
            FileLog.e(e, false);
        }
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + File.separator + FOLDER + File.separator);
        return resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
    }
}
