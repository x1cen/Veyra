package org.veyra.client;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Synchronous crash recorder and log exporter for Veyra.
 *
 * Guarantees fatal Java crashes are written and fsynced to {@code <logsDir>/crashes/} before the
 * process terminates, captures recent in-memory {@link FileLog} breadcrumbs, mirrors crash files
 * into the public {@code Download/Veyra/crashes/} folder so users can retrieve them directly from
 * any file manager, and on Android 11+ also captures native crashes and ANRs from
 * {@link ApplicationExitInfo} on the next launch.
 */
public final class VeyraCrashLogger {

    private static final String PREFS = "veyra_crash_logger";
    private static final String KEY_EXPORTED = "exported_files";
    private static final String KEY_LAST_EXIT_TS = "last_exit_ts";
    private static final String KEY_LAST_JAVA_CRASH_TS = "last_java_crash_ts";

    private static final String CRASHES_SUBDIR = "crashes";
    private static final int MAX_INTERNAL_CRASHES = 30;
    private static final int MAX_EXPORTED_TRACKED = 60;
    private static final int BREADCRUMB_CAPACITY = 80;
    private static final int BREADCRUMB_MAX_LEN = 280;
    private static final int MAX_TRACE_BYTES = 256 * 1024;

    private static final AtomicBoolean installed = new AtomicBoolean(false);
    private static final AtomicBoolean handlingUncaught = new AtomicBoolean(false);
    private static final Object WRITE_LOCK = new Object();
    private static final Object BREADCRUMB_LOCK = new Object();

    private static final String[] breadcrumbs = new String[BREADCRUMB_CAPACITY];
    private static int breadcrumbHead = 0;
    private static int breadcrumbCount = 0;

    private static WeakReference<Throwable> lastRecordedThrowable;
    private static volatile long lastJavaCrashMs = 0L;

    private VeyraCrashLogger() {
    }

    /**
     * Installs the process-wide uncaught exception handler and schedules a background pass to
     * mirror any pending crash files (plus Android 11+ native/ANR exit reports) into
     * {@code Download/Veyra/crashes/}. Safe to call more than once.
     */
    public static void install(Context context) {
        if (!installed.compareAndSet(false, true)) {
            return;
        }
        final Context appCtx = context != null ? context.getApplicationContext() : ApplicationLoader.applicationContext;
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            if (handlingUncaught.compareAndSet(false, true)) {
                try {
                    recordCrash(thread, throwable, "UNCAUGHT_EXCEPTION", true);
                } catch (Throwable ignored) {
                }
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            }
        });
        if (appCtx != null) {
            Thread worker = new Thread(() -> {
                try {
                    Thread.sleep(1500L);
                } catch (InterruptedException ignored) {
                }
                try {
                    captureHistoricalExitReasons(appCtx);
                } catch (Throwable ignored) {
                }
                try {
                    exportPendingCrashes(appCtx);
                } catch (Throwable ignored) {
                }
                try {
                    pruneInternalCrashes();
                } catch (Throwable ignored) {
                }
            }, "VeyraCrashExport");
            worker.setDaemon(true);
            worker.start();
        }
    }

    /** Records a short in-memory log breadcrumb so recent events appear inside crash reports. */
    public static void recordBreadcrumb(char level, String message) {
        if (message == null) {
            return;
        }
        String clean = message.replace('\r', ' ').replace('\n', ' ').trim();
        if (clean.isEmpty()) {
            return;
        }
        if (clean.length() > BREADCRUMB_MAX_LEN) {
            clean = clean.substring(0, BREADCRUMB_MAX_LEN) + "...";
        }
        String line = formatTimeShort(System.currentTimeMillis()) + " " + level + ": " + clean;
        synchronized (BREADCRUMB_LOCK) {
            breadcrumbs[breadcrumbHead] = line;
            breadcrumbHead = (breadcrumbHead + 1) % BREADCRUMB_CAPACITY;
            if (breadcrumbCount < BREADCRUMB_CAPACITY) {
                breadcrumbCount++;
            }
        }
    }

    /** Records a short error breadcrumb with throwable summary. */
    public static void recordBreadcrumb(char level, String message, Throwable t) {
        StringBuilder sb = new StringBuilder();
        if (!TextUtils.isEmpty(message)) {
            sb.append(message);
        }
        if (t != null) {
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append(t.getClass().getSimpleName());
            if (!TextUtils.isEmpty(t.getMessage())) {
                sb.append(": ").append(t.getMessage());
            }
        }
        if (sb.length() > 0) {
            recordBreadcrumb(level, sb.toString());
        }
    }

    /** Synchronously records a fatal throwable reported through {@link FileLog#fatal}. */
    public static void recordFatal(Thread thread, Throwable throwable) {
        if (throwable == null) {
            return;
        }
        recordCrash(thread, throwable, "FATAL", false);
    }

    /** Directory for internal crash reports ({@code <logsDir>/crashes/}). */
    public static File getCrashesDir() {
        File logsDir = AndroidUtilities.getLogsDir();
        if (logsDir == null) {
            return null;
        }
        File dir = new File(logsDir, CRASHES_SUBDIR);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    /** Deletes internal crash files when the user clears logs. */
    public static void cleanupCrashes() {
        try {
            File dir = getCrashesDir();
            if (dir == null || !dir.isDirectory()) {
                return;
            }
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f != null && f.isFile()) {
                        f.delete();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static final long MAX_APP_LOG_ZIP_BYTES = 4L * 1024L * 1024L;
    private static final long MAX_NET_LOG_ZIP_BYTES = 2L * 1024L * 1024L;

    /**
     * Collects files for {@code logs.zip} in strict priority order:
     * 1) crash reports ({@code <logsDir>/crashes/}),
     * 2) Java app logs ({@code *.txt}, excluding {@code _net/_mtproto/_tonlib}),
     * 3) network/protocol logs ({@code *_net.txt}, {@code *_mtproto.txt}, {@code *_tonlib.txt}).
     * This guarantees huge {@code _net.txt} files can never crowd out crash or app logs.
     */
    public static ArrayList<File> collectLogFilesForZip(File logsDir, boolean last) {
        ArrayList<File> result = new ArrayList<>();
        if (logsDir == null) {
            return result;
        }
        long now = System.currentTimeMillis();

        // 1. Always include the latest crash files first.
        File crashesDir = new File(logsDir, CRASHES_SUBDIR);
        if (crashesDir.isDirectory()) {
            File[] crashFiles = crashesDir.listFiles();
            if (crashFiles != null && crashFiles.length > 0) {
                Arrays.sort(crashFiles, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                int maxCrashes = last ? 5 : 12;
                int addedCrashes = 0;
                for (File f : crashFiles) {
                    if (f == null || !f.isFile() || f.length() == 0) {
                        continue;
                    }
                    result.add(f);
                    addedCrashes++;
                    if (addedCrashes >= maxCrashes) {
                        break;
                    }
                }
            }
        }

        // 2 & 3. Split top-level logs into Java app logs vs. bulky network/protocol logs.
        File[] logFiles = logsDir.listFiles();
        if (logFiles != null && logFiles.length > 0) {
            Arrays.sort(logFiles, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            ArrayList<File> appLogs = new ArrayList<>();
            ArrayList<File> netLogs = new ArrayList<>();
            for (File f : logFiles) {
                if (f == null || !f.isFile() || "logs.zip".equals(f.getName())) {
                    continue;
                }
                if (isNetworkOrProtocolLog(f.getName())) {
                    netLogs.add(f);
                } else {
                    appLogs.add(f);
                }
            }

            long maxAge = last ? 6L * 60L * 60L * 1000L : 24L * 60L * 60L * 1000L;
            int maxApp = last ? 3 : 6;
            int addedApp = 0;
            for (File f : appLogs) {
                if (now - f.lastModified() > maxAge && addedApp > 0) {
                    continue;
                }
                result.add(f);
                addedApp++;
                if (addedApp >= maxApp) {
                    break;
                }
            }

            int maxNet = last ? 1 : 2;
            int addedNet = 0;
            for (File f : netLogs) {
                if (now - f.lastModified() > maxAge && addedNet > 0) {
                    continue;
                }
                result.add(f);
                addedNet++;
                if (addedNet >= maxNet) {
                    break;
                }
            }
        }
        return result;
    }

    /**
     * Writes {@code file} into {@code out}, tail-capping huge app/network logs so a 100+ MB
     * {@code _net.txt} never stalls zip creation or bloats {@code logs.zip}. Crash files are
     * always written in full.
     */
    public static void writeZipEntry(java.util.zip.ZipOutputStream out, File file, String entryName, byte[] buf) throws java.io.IOException {
        boolean isCrash = file.getParentFile() != null && CRASHES_SUBDIR.equals(file.getParentFile().getName());
        long maxBytes = isCrash ? Long.MAX_VALUE
                : (isNetworkOrProtocolLog(entryName) ? MAX_NET_LOG_ZIP_BYTES : MAX_APP_LOG_ZIP_BYTES);
        long length = file.length();
        long skip = length > maxBytes ? (length - maxBytes) : 0L;

        out.putNextEntry(new java.util.zip.ZipEntry(entryName));
        if (skip > 0) {
            byte[] header = ("--- truncated first " + (skip / 1024L) + " KB; showing last " + (maxBytes / 1024L) + " KB ---\n")
                    .getBytes(StandardCharsets.UTF_8);
            out.write(header);
        }
        try (FileInputStream fi = new FileInputStream(file)) {
            if (skip > 0) {
                fi.getChannel().position(skip);
            }
            try (BufferedInputStream origin = new BufferedInputStream(fi, buf.length)) {
                int count;
                while ((count = origin.read(buf, 0, buf.length)) != -1) {
                    out.write(buf, 0, count);
                }
            }
        }
        out.closeEntry();
    }

    private static boolean isNetworkOrProtocolLog(String name) {
        if (name == null) {
            return false;
        }
        return name.endsWith("_net.txt") || name.endsWith("_mtproto.txt") || name.endsWith("_tonlib.txt");
    }

    private static void recordCrash(Thread thread, Throwable throwable, String kind, boolean tryImmediateExport) {
        if (throwable == null) {
            return;
        }
        synchronized (WRITE_LOCK) {
            if (lastRecordedThrowable != null && lastRecordedThrowable.get() == throwable) {
                return;
            }
            lastRecordedThrowable = new WeakReference<>(throwable);
            long now = System.currentTimeMillis();
            lastJavaCrashMs = now;

            Context ctx = ApplicationLoader.applicationContext;
            String report = buildReport(ctx, thread, throwable, kind, now);
            String fileName = "crash_" + formatFileStamp(now) + ".txt";

            File written = writeInternalCrash(fileName, report);
            if (ctx != null) {
                try {
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .edit()
                            .putLong(KEY_LAST_JAVA_CRASH_TS, now)
                            .commit();
                } catch (Throwable ignored) {
                }
            }
            if (tryImmediateExport && ctx != null && written != null) {
                try {
                    if (exportBytesToPublicVeyra(ctx, fileName, report.getBytes(StandardCharsets.UTF_8))) {
                        markExported(ctx, fileName, true);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static File writeInternalCrash(String fileName, String content) {
        try {
            File dir = getCrashesDir();
            if (dir == null) {
                return null;
            }
            File out = new File(dir, fileName);
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(bytes);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {
                }
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String buildReport(Context ctx, Thread thread, Throwable throwable, String kind, long now) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("========== VEYRA CRASH REPORT ==========\n");
        sb.append("Kind: ").append(kind).append('\n');
        sb.append("Time (Local): ").append(formatIsoLocal(now)).append('\n');
        sb.append("Time (UTC): ").append(formatIsoUtc(now)).append('\n');
        appendAppAndDeviceInfo(sb, ctx);
        appendMemoryInfo(sb, ctx);
        if (thread != null) {
            boolean isMain = Looper.getMainLooper() != null && Looper.getMainLooper().getThread() == thread;
            sb.append("Thread: ").append(thread.getName())
                    .append(" (id=").append(thread.getId())
                    .append(", priority=").append(thread.getPriority())
                    .append(", state=").append(thread.getState())
                    .append(", main=").append(isMain).append(")\n");
        }
        sb.append("\n--- EXCEPTION ---\n");
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        throwable.printStackTrace(pw);
        pw.flush();
        sb.append(sw.toString());
        if (sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
        appendBreadcrumbs(sb);
        sb.append("========== END CRASH REPORT ==========\n");
        return sb.toString();
    }

    private static void appendAppAndDeviceInfo(StringBuilder sb, Context ctx) {
        if (ctx != null) {
            try {
                PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                long verCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
                sb.append("App: ").append(ctx.getPackageName())
                        .append(" v").append(info.versionName)
                        .append(" (").append(verCode).append(")\n");
            } catch (Throwable ignored) {
            }
        }
        sb.append("Build: ").append(BuildVars.BUILD_VERSION_STRING)
                .append(" | standalone=").append(ApplicationLoader.isStandaloneBuild())
                .append(" | debug=").append(BuildVars.DEBUG_VERSION)
                .append(" | logsEnabled=").append(BuildVars.LOGS_ENABLED).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (device=").append(Build.DEVICE)
                .append(", product=").append(Build.PRODUCT).append(")\n");
        if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
            sb.append("ABIs: ").append(TextUtils.join(", ", Build.SUPPORTED_ABIS)).append('\n');
        }
    }

    private static void appendMemoryInfo(StringBuilder sb, Context ctx) {
        try {
            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
            long totalMb = rt.totalMemory() / (1024L * 1024L);
            long maxMb = rt.maxMemory() / (1024L * 1024L);
            sb.append("Heap: used=").append(usedMb).append("MB, alloc=").append(totalMb)
                    .append("MB, max=").append(maxMb).append("MB\n");
            if (ctx != null) {
                ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    sb.append("RAM: avail=").append(mi.availMem / (1024L * 1024L))
                            .append("MB, total=").append(mi.totalMem / (1024L * 1024L))
                            .append("MB, lowMemory=").append(mi.lowMemory).append('\n');
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void appendBreadcrumbs(StringBuilder sb) {
        String[] snapshot;
        int count;
        synchronized (BREADCRUMB_LOCK) {
            count = breadcrumbCount;
            if (count == 0) {
                return;
            }
            snapshot = new String[count];
            int start = (breadcrumbHead - count + BREADCRUMB_CAPACITY) % BREADCRUMB_CAPACITY;
            for (int i = 0; i < count; i++) {
                snapshot[i] = breadcrumbs[(start + i) % BREADCRUMB_CAPACITY];
            }
        }
        sb.append("\n--- RECENT LOGS (last ").append(count).append(") ---\n");
        for (int i = 0; i < count; i++) {
            if (snapshot[i] != null) {
                sb.append(snapshot[i]).append('\n');
            }
        }
    }

    private static void captureHistoricalExitReasons(Context ctx) {
        if (Build.VERSION.SDK_INT < 30 || ctx == null) {
            return;
        }
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) {
            return;
        }
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long lastProcessedTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L);
        long lastJavaTs = Math.max(lastJavaCrashMs, prefs.getLong(KEY_LAST_JAVA_CRASH_TS, 0L));
        long newestTs = lastProcessedTs;

        List<ApplicationExitInfo> reasons = am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 10);
        if (reasons == null || reasons.isEmpty()) {
            return;
        }
        // Process oldest-to-newest so timestamps advance cleanly.
        for (int i = reasons.size() - 1; i >= 0; i--) {
            ApplicationExitInfo info = reasons.get(i);
            if (info == null) {
                continue;
            }
            long ts = info.getTimestamp();
            if (ts <= lastProcessedTs) {
                continue;
            }
            if (ts > newestTs) {
                newestTs = ts;
            }
            int reason = info.getReason();
            boolean interesting = reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                    || reason == ApplicationExitInfo.REASON_ANR
                    || reason == ApplicationExitInfo.REASON_CRASH;
            if (!interesting) {
                continue;
            }
            // Skip duplicate Java crash if our own handler already saved it around the same second.
            if (reason == ApplicationExitInfo.REASON_CRASH && lastJavaTs > 0 && Math.abs(ts - lastJavaTs) < 15_000L) {
                continue;
            }
            String kind;
            if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                kind = "NATIVE_CRASH";
            } else if (reason == ApplicationExitInfo.REASON_ANR) {
                kind = "ANR";
            } else {
                kind = "SYSTEM_CRASH";
            }
            StringBuilder sb = new StringBuilder(4096);
            sb.append("========== VEYRA EXIT REPORT ==========\n");
            sb.append("Kind: ").append(kind).append('\n');
            sb.append("Time (Local): ").append(formatIsoLocal(ts)).append('\n');
            sb.append("Time (UTC): ").append(formatIsoUtc(ts)).append('\n');
            appendAppAndDeviceInfo(sb, ctx);
            sb.append("Process: ").append(info.getProcessName())
                    .append(" (pid=").append(info.getPid())
                    .append(", reason=").append(reason)
                    .append(", status=").append(info.getStatus()).append(")\n");
            sb.append("PSS: ").append(info.getPss() / 1024L).append("MB, RSS: ").append(info.getRss() / 1024L).append("MB\n");
            if (!TextUtils.isEmpty(info.getDescription())) {
                sb.append("Description: ").append(info.getDescription()).append('\n');
            }
            String trace = readTrace(info);
            if (!TextUtils.isEmpty(trace)) {
                sb.append("\n--- SYSTEM TRACE ---\n").append(trace);
                if (!trace.endsWith("\n")) {
                    sb.append('\n');
                }
            }
            sb.append("========== END EXIT REPORT ==========\n");

            String prefix = reason == ApplicationExitInfo.REASON_CRASH_NATIVE ? "native_crash_"
                    : (reason == ApplicationExitInfo.REASON_ANR ? "anr_" : "crash_");
            String fileName = prefix + formatFileStamp(ts) + ".txt";
            writeInternalCrash(fileName, sb.toString());
        }
        if (newestTs > lastProcessedTs) {
            prefs.edit().putLong(KEY_LAST_EXIT_TS, newestTs).apply();
        }
    }

    private static String readTrace(ApplicationExitInfo info) {
        if (Build.VERSION.SDK_INT < 30) {
            return null;
        }
        try (InputStream is = info.getTraceInputStream()) {
            if (is == null) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while (total < MAX_TRACE_BYTES && (read = is.read(buf, 0, Math.min(buf.length, MAX_TRACE_BYTES - total))) > 0) {
                out.write(buf, 0, read);
                total += read;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void exportPendingCrashes(Context ctx) {
        File dir = getCrashesDir();
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            return;
        }
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        Set<String> exported = getExportedSet(ctx);
        for (File f : files) {
            if (f == null || !f.isFile() || f.length() == 0) {
                continue;
            }
            if (exported.contains(f.getName())) {
                continue;
            }
            byte[] bytes = readFileBytes(f);
            if (bytes == null || bytes.length == 0) {
                continue;
            }
            if (exportBytesToPublicVeyra(ctx, f.getName(), bytes)) {
                markExported(ctx, f.getName(), false);
                exported.add(f.getName());
            }
        }
    }

    private static boolean exportBytesToPublicVeyra(Context ctx, String fileName, byte[] bytes) {
        if (ctx == null || TextUtils.isEmpty(fileName) || bytes == null || bytes.length == 0) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver resolver = ctx.getContentResolver();
            if (resolver == null) {
                return false;
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + File.separator + VeyraSaveDirs.FOLDER + File.separator + CRASHES_SUBDIR + File.separator);
            long nowSec = System.currentTimeMillis() / 1000L;
            values.put(MediaStore.MediaColumns.DATE_ADDED, nowSec);
            values.put(MediaStore.MediaColumns.DATE_MODIFIED, nowSec);

            Uri uri = null;
            try {
                uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            } catch (Throwable ignored) {
            }
            if (uri == null) {
                try {
                    uri = resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
                } catch (Throwable ignored) {
                }
            }
            if (uri == null) {
                return false;
            }
            try (OutputStream os = resolver.openOutputStream(uri)) {
                if (os == null) {
                    resolver.delete(uri, null, null);
                    return false;
                }
                os.write(bytes);
                os.flush();
                return true;
            } catch (Throwable ignored) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored2) {
                }
                return false;
            }
        } else {
            try {
                File dir = new File(VeyraSaveDirs.legacyFiles(), CRASHES_SUBDIR);
                if (!dir.exists() && !dir.mkdirs()) {
                    return false;
                }
                File dst = new File(dir, fileName);
                try (FileOutputStream fos = new FileOutputStream(dst)) {
                    fos.write(bytes);
                    fos.flush();
                }
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static Set<String> getExportedSet(Context ctx) {
        Set<String> result = new LinkedHashSet<>();
        try {
            Set<String> stored = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_EXPORTED, null);
            if (stored != null) {
                result.addAll(stored);
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    private static void markExported(Context ctx, String fileName, boolean sync) {
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            Set<String> existing = prefs.getStringSet(KEY_EXPORTED, null);
            ArrayList<String> list = new ArrayList<>();
            if (existing != null) {
                list.addAll(existing);
            }
            if (!list.contains(fileName)) {
                list.add(fileName);
            }
            while (list.size() > MAX_EXPORTED_TRACKED) {
                list.remove(0);
            }
            SharedPreferences.Editor editor = prefs.edit().putStringSet(KEY_EXPORTED, new HashSet<>(list));
            if (sync) {
                editor.commit();
            } else {
                editor.apply();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void pruneInternalCrashes() {
        File dir = getCrashesDir();
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null || files.length <= MAX_INTERNAL_CRASHES) {
            return;
        }
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = MAX_INTERNAL_CRASHES; i < files.length; i++) {
            if (files[i] != null && files[i].isFile()) {
                files[i].delete();
            }
        }
    }

    private static byte[] readFileBytes(File file) {
        try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 1024 * 1024));
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String formatFileStamp(long ms) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US);
        return sdf.format(new Date(ms));
    }

    private static String formatTimeShort(long ms) {
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        return sdf.format(new Date(ms));
    }

    private static String formatIsoLocal(long ms) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US);
        return sdf.format(new Date(ms));
    }

    private static String formatIsoUtc(long ms) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(ms));
    }
}
