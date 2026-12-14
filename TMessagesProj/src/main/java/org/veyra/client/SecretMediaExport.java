/* Veyra Project */

package org.veyra.client;

import android.text.TextUtils;

import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;

public final class SecretMediaExport implements AutoCloseable {

    private final File file;
    private final boolean temporary;

    private SecretMediaExport(File file, boolean temporary) {
        this.file = file;
        this.temporary = temporary;
    }

    public File getFile() {
        return file;
    }

    @Override
    public void close() {
        if (temporary && file != null && file.exists() && !file.delete()) {
            FileLog.e("SecretMediaExport: failed to delete temp export " + file.getName() + ", startup cleanup will remove it");
        }
    }

    // Removes decrypted exports left behind when the process died before the delayed cleanup ran.
    public static void cleanupStaleExports() {
        java.util.ArrayList<File> dirs = new java.util.ArrayList<>();
        try {
            dirs.add(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE));
        } catch (Throwable ignore) {}
        try {
            dirs.add(org.telegram.messenger.ApplicationLoader.applicationContext.getExternalCacheDir());
        } catch (Throwable ignore) {}
        try {
            dirs.add(org.telegram.messenger.ApplicationLoader.applicationContext.getCacheDir());
        } catch (Throwable ignore) {}
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) {
                continue;
            }
            File[] files = dir.listFiles();
            if (files == null) {
                continue;
            }
            for (File f : files) {
                if (f.isFile() && f.getName().startsWith("veyra_ttl_")) {
                    f.delete();
                }
            }
        }
    }

    public static File stageExternalCopy(File src, String preferredExt) throws IOException {
        if (src == null || !src.isFile() || src.length() <= 0) {
            throw new IOException("media file is not on disk");
        }
        if (!org.telegram.messenger.AndroidUtilities.isInternalUri(android.net.Uri.fromFile(src))) {
            return src;
        }
        File extDir = org.telegram.messenger.ApplicationLoader.applicationContext != null
                ? org.telegram.messenger.ApplicationLoader.applicationContext.getExternalCacheDir()
                : null;
        if (extDir == null || (!extDir.exists() && !extDir.mkdirs())) {
            throw new IOException("no external cache");
        }
        String srcName = src.getName();
        int dot = srcName.lastIndexOf('.');
        String ext = (dot >= 0 && dot < srcName.length() - 1) ? srcName.substring(dot + 1) : "";
        if (TextUtils.isEmpty(ext) || "temp".equalsIgnoreCase(ext)) {
            ext = !TextUtils.isEmpty(preferredExt) ? preferredExt : "bin";
        }
        File dst = File.createTempFile("veyra_ttl_", "." + ext, extDir);
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        } catch (IOException | RuntimeException e) {
            dst.delete();
            throw e;
        }
        return dst;
    }

    public static SecretMediaExport open(int account, MessageObject message) throws IOException {
        if (message == null || message.messageOwner == null) {
            throw new IOException("no message");
        }
        if (VeyraProtection.isProtectedSecretMedia(account, message)) {
            throw new IOException("protected media");
        }

        File found = findMediaFile(account, message);
        if (found != null && found.isFile() && found.length() > 0) {
            if (!found.getName().endsWith(".enc")) {
                return new SecretMediaExport(found, false);
            }
            File keyFile = findKeyFile(found);
            if (keyFile != null && keyFile.isFile()) {
                File tmpDir = org.telegram.messenger.ApplicationLoader.applicationContext != null
                        ? org.telegram.messenger.ApplicationLoader.applicationContext.getExternalCacheDir()
                        : null;
                if (tmpDir == null || (!tmpDir.exists() && !tmpDir.mkdirs())) {
                    tmpDir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE);
                }
                File tmp = File.createTempFile("veyra_ttl_", "." + extension(message, found), tmpDir);
                try {
                    decryptCtrCopy(found, keyFile, tmp);
                } catch (IOException | RuntimeException e) {
                    tmp.delete();
                    throw e;
                }
                return new SecretMediaExport(tmp, true);
            }
        }

        throw new IOException("ttl media file is not on disk");
    }

    private static File checkPlainOrEnc(File f) {
        if (f == null) return null;
        if (f.isFile() && f.length() > 0) return f;
        File enc = new File(f.getAbsolutePath() + ".enc");
        if (enc.isFile() && enc.length() > 0) return enc;
        return null;
    }

    private static File findMediaFile(int account, MessageObject message) {
        if (!TextUtils.isEmpty(message.messageOwner.attachPath)) {
            File f = checkPlainOrEnc(new File(message.messageOwner.attachPath));
            if (f != null) return f;
        }

        FileLoader fl = FileLoader.getInstance(account);
        File plain = fl.getPathToMessage(message.messageOwner);
        File match = checkPlainOrEnc(plain);
        if (match != null) return match;
        if (plain != null) {
            match = checkPlainOrEnc(new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), plain.getName()));
            if (match != null) return match;
        }

        match = checkPlainOrEnc(fl.getPathToMessage(message.messageOwner, true, true));
        if (match != null) return match;
        match = checkPlainOrEnc(fl.getPathToMessage(message.messageOwner, false, true));
        if (match != null) return match;

        if (message.isPhoto() && message.photoThumbs != null) {
            for (int i = 0; i < message.photoThumbs.size(); i++) {
                TLRPC.PhotoSize size = message.photoThumbs.get(i);
                match = checkPlainOrEnc(fl.getPathToAttach(size, null, true, true));
                if (match != null) return match;
                match = checkPlainOrEnc(fl.getPathToAttach(size, null, false, true));
                if (match != null) return match;
            }
        }

        if (message.getDocument() != null) {
            match = checkPlainOrEnc(fl.getPathToAttach(message.getDocument(), null, true, true));
            if (match != null) return match;
            match = checkPlainOrEnc(fl.getPathToAttach(message.getDocument(), null, false, true));
            if (match != null) return match;
        }
        return null;
    }

    private static File findKeyFile(File mediaFile) {
        if (mediaFile == null) return null;
        String name = mediaFile.getName();
        File internalDir = FileLoader.getInternalCacheDir();

        File k1 = new File(internalDir, name + ".key");
        if (k1.isFile() && k1.length() >= 48) return k1;

        if (name.endsWith(".enc")) {
            String withoutEnc = name.substring(0, name.length() - 4);
            File k2 = new File(internalDir, withoutEnc + ".key");
            if (k2.isFile() && k2.length() >= 48) return k2;
            File k3 = new File(internalDir, withoutEnc + ".enc.key");
            if (k3.isFile() && k3.length() >= 48) return k3;
        }

        String base = baseName(name);
        File[] files = internalDir.listFiles();
        if (files != null) {
            for (File f : files) {
                String fn = f.getName();
                if (fn.endsWith(".key") && f.length() >= 48 && base.equals(baseName(fn))) {
                    return f;
                }
            }
        }
        return null;
    }

    // File name without trailing .enc/.key extensions, used to match a media file to its own key.
    private static String baseName(String fileName) {
        String s = fileName;
        while (s.endsWith(".enc") || s.endsWith(".key")) {
            s = s.substring(0, s.length() - 4);
        }
        return s;
    }

    private static void decryptCtrCopy(File enc, File keyFile, File out) throws IOException {
        final byte[] key = new byte[32];
        final byte[] iv = new byte[16];
        try (RandomAccessFile raf = new RandomAccessFile(keyFile, "r")) {
            raf.readFully(key);
            raf.readFully(iv);
        }
        try (FileInputStream in = new FileInputStream(enc);
             FileOutputStream os = new FileOutputStream(out)) {
            final byte[] buf = new byte[64 * 1024];
            int offset = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                Utilities.aesCtrDecryptionByteArray(buf, key, iv, 0, n, offset);
                os.write(buf, 0, n);
                offset += n;
            }
            os.getFD().sync();
        }
    }

    private static String extension(MessageObject message, File fallback) {
        String name = message.getFileName();
        int dot = name != null ? name.lastIndexOf('.') : -1;
        if (dot >= 0 && dot < name.length() - 1) {
            return name.substring(dot + 1);
        }
        String fromPath = FileLoader.getFileExtension(fallback);
        if (TextExists(fromPath)) {
            return fromPath;
        }
        TLRPC.Document doc = message.getDocument();
        if (doc != null && doc.mime_type != null) {
            if (doc.mime_type.contains("video")) {
                return "mp4";
            }
            if (doc.mime_type.contains("gif")) {
                return "mp4";
            }
            if (doc.mime_type.contains("png")) {
                return "png";
            }
        }
        return message.isVideo() ? "mp4" : "jpg";
    }

    private static boolean TextExists(String s) {
        return s != null && !s.isEmpty();
    }
}
