package org.veyra.client;

import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLoader;
import org.telegram.tgnet.TLRPC;

import java.io.File;

/**
 * Keeps the player from downloading a video a second time.
 *
 * A tap on download saves the file in the media folder (cache type 0). The player and
 * auto-play ask for the same file with cache type 1, which is stored in the cache folder.
 * When that request comes after the download has finished (the cell often asks a few ms
 * later), the loader started a new operation and fetched the whole file again into the
 * cache, although the stream already read the saved copy.
 */
public final class VeyraDownloads {

    private VeyraDownloads() {
    }

    /**
     * The complete copy saved by a normal download, for a load that would otherwise go to
     * the cache folder; {@code null} if there is none (then the load runs as usual).
     */
    public static File savedCopy(FileLoader loader, TLRPC.Document document, int cacheType, boolean isStory,
                                 int type, long documentId, int dcId, String fileName, long size) {
        if (document == null || document.key != null || isStory || size <= 0 || fileName == null) {
            return null;
        }
        if (cacheType == 0 || cacheType == 10 || cacheType == ImageLoader.CACHE_TYPE_ENCRYPTED) {
            return null;
        }
        if (type != FileLoader.MEDIA_DIR_VIDEO && type != FileLoader.MEDIA_DIR_DOCUMENT) {
            return null;
        }
        try {
            if (documentId != 0) {
                String path = loader.getFileDatabase().getPath(documentId, dcId, type, true);
                if (path != null) {
                    File file = new File(path);
                    if (isComplete(file, size)) {
                        return file;
                    }
                }
            }
            File dir = FileLoader.getDirectory(type);
            if (dir != null) {
                File file = new File(dir, fileName);
                if (isComplete(file, size)) {
                    return file;
                }
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    private static boolean isComplete(File file, long size) {
        // Only an exact size match: a different size would make the loader delete the file.
        return file.isFile() && file.length() == size;
    }
}
