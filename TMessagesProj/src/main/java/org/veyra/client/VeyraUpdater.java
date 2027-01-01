package org.veyra.client;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BetaUpdate;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Veyra: in-app updates from the GitHub releases of the Veyra repository.
//
// Telegram's own updater (help.getAppUpdate) answers for the official app, so on Veyra it would offer
// the official Telegram APK. This replaces it through the custom-update hooks of ApplicationLoader that
// upstream uses for its beta builds.
//
// A release is newer when its version (tag "v13.4.0") is higher, or when the version is the same and its
// build number is higher. The build number is the GitHub Actions run number: the build workflow bakes it
// into the "veyra_build" resource and writes "<!-- veyra-build: N -->" into the release notes, so rebuilds of
// the same Telegram version are picked up too.
//
// Channels: "stable" releases come from master (tag "v13.4.0"), "beta" releases from dev (tag
// "v13.4.0-beta.N", pre-release). The workflow writes "<!-- veyra-channel: stable|beta -->" into the notes.
// Stable users only see stable releases; beta users see both and get whichever build is newest. Pre-releases
// from any other branch ("preview") are never offered.
//
// The APK that matches the installed architecture is downloaded (with HTTP Range resume across restarts
// or network interruptions), checked against SHA256SUMS.txt of the release, checked to be the same package
// signed with the same key, and handed to the system installer.
public class VeyraUpdater {

    public static final String GITHUB_REPO = "x1cen/Veyra";
    private static final String RELEASES_URL = "https://api.github.com/repos/" + GITHUB_REPO + "/releases?per_page=15";
    public static final String RELEASES_PAGE = "https://github.com/" + GITHUB_REPO + "/releases";

    private static final long CHECK_INTERVAL = 6 * 60 * 60 * 1000L;
    private static final long PROMPT_INTERVAL = 24 * 60 * 60 * 1000L;
    private static final Pattern BUILD_MARKER = Pattern.compile("veyra-build:\\s*(\\d+)");
    private static final Pattern CHANNEL_MARKER = Pattern.compile("veyra-channel:\\s*([A-Za-z]+)");
    public static final String CHANNEL_STABLE = "stable";
    public static final String CHANNEL_BETA = "beta";

    private static volatile VeyraUpdater instance;

    public static VeyraUpdater getInstance() {
        if (instance == null) {
            synchronized (VeyraUpdater.class) {
                if (instance == null) {
                    instance = new VeyraUpdater();
                }
            }
        }
        return instance;
    }

    // settings
    public boolean autoCheck;
    // false: stable channel (master), true: beta channel (dev)
    public boolean betaChannel;

    // pending update
    private String version;
    private int build;
    private String changelog;
    private String fileUrl;
    private String fileName;
    private long fileSize;
    private String sumsUrl;
    private String releaseUrl;
    private long publishedAt;
    private boolean prerelease;
    private String path;
    private String partialKey;
    private String partialEtag;
    private long lastCheck;
    private String promptedKey;
    private long promptedAt;

    private boolean checking;
    // the last check could not reach GitHub
    public boolean lastCheckFailed;
    private final ArrayList<Runnable> checkCallbacks = new ArrayList<>();
    private boolean downloading;
    private volatile boolean cancelRequested;
    private float downloadingProgress;
    private final Runnable scheduledCheck = () -> checkForUpdate(false, null);

    private VeyraUpdater() {
        load();
    }

    private SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("veyra_updater", Activity.MODE_PRIVATE);
    }

    private void load() {
        SharedPreferences p = prefs();
        autoCheck = p.getBoolean("autoCheck", true);
        betaChannel = p.getBoolean("betaChannel", false);
        version = p.getString("version", null);
        build = p.getInt("build", 0);
        changelog = p.getString("changelog", null);
        fileUrl = p.getString("fileUrl", null);
        fileName = p.getString("fileName", null);
        fileSize = p.getLong("fileSize", 0);
        sumsUrl = p.getString("sumsUrl", null);
        releaseUrl = p.getString("releaseUrl", null);
        publishedAt = p.getLong("publishedAt", 0);
        prerelease = p.getBoolean("prerelease", false);
        path = p.getString("path", null);
        partialKey = p.getString("partialKey", null);
        partialEtag = p.getString("partialEtag", null);
        lastCheck = p.getLong("lastCheck", 0);
        promptedKey = p.getString("promptedKey", null);
        promptedAt = p.getLong("promptedAt", 0);
        if (version != null && !isNewer(version, build) || !TextUtils.isEmpty(path) && !new File(path).exists()) {
            // installed already (or the file is gone): forget it
            if (version != null && !isNewer(version, build)) {
                clearPending();
            } else {
                path = null;
            }
            save();
        }
        if (TextUtils.isEmpty(path)) {
            downloadingProgress = getPartialProgress();
        }
    }

    private void save() {
        SharedPreferences.Editor e = prefs().edit();
        e.putBoolean("autoCheck", autoCheck);
        e.putBoolean("betaChannel", betaChannel);
        putOrRemove(e, "version", version);
        e.putInt("build", build);
        putOrRemove(e, "changelog", changelog);
        putOrRemove(e, "fileUrl", fileUrl);
        putOrRemove(e, "fileName", fileName);
        e.putLong("fileSize", fileSize);
        putOrRemove(e, "sumsUrl", sumsUrl);
        putOrRemove(e, "releaseUrl", releaseUrl);
        e.putLong("publishedAt", publishedAt);
        e.putBoolean("prerelease", prerelease);
        putOrRemove(e, "path", path);
        putOrRemove(e, "partialKey", partialKey);
        putOrRemove(e, "partialEtag", partialEtag);
        e.putLong("lastCheck", lastCheck);
        putOrRemove(e, "promptedKey", promptedKey);
        e.putLong("promptedAt", promptedAt);
        e.apply();
    }

    private static void putOrRemove(SharedPreferences.Editor e, String key, String value) {
        if (TextUtils.isEmpty(value)) {
            e.remove(key);
        } else {
            e.putString(key, value);
        }
    }

    private String currentReleaseKey() {
        if (TextUtils.isEmpty(version) || TextUtils.isEmpty(fileName)) {
            return null;
        }
        return version + "#" + build + "#" + fileName;
    }

    private void clearPartial() {
        if (!TextUtils.isEmpty(fileName)) {
            try {
                File f = new File(updatesDir(), fileName + ".part");
                if (f.exists()) {
                    f.delete();
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        partialKey = null;
        partialEtag = null;
    }

    private void clearPending() {
        deleteFile(path);
        clearPartial();
        version = null;
        build = 0;
        changelog = null;
        fileUrl = null;
        fileName = null;
        fileSize = 0;
        sumsUrl = null;
        releaseUrl = null;
        publishedAt = 0;
        prerelease = false;
        path = null;
        downloadingProgress = 0f;
    }

    private static void deleteFile(String p) {
        if (!TextUtils.isEmpty(p)) {
            try {
                new File(p).delete();
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    public void setAutoCheck(boolean value) {
        autoCheck = value;
        save();
        if (value) {
            checkForUpdate(false, null);
        } else {
            AndroidUtilities.cancelRunOnUIThread(scheduledCheck);
        }
    }

    public void setBetaChannel(boolean value) {
        if (betaChannel == value) {
            return;
        }
        betaChannel = value;
        lastCheck = 0;
        boolean dropped = false;
        if (!value && version != null && prerelease) {
            // A beta build found earlier is no longer on offer: drop it now (and stop its download)
            // so the update button goes away without waiting for the next check.
            if (downloading) {
                cancelRequested = true;
            }
            clearPending();
            dropped = true;
        }
        save();
        if (dropped) {
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
        }
        // Look again on the new channel; the callback keeps the update sheet from popping up over settings.
        checkForUpdate(true, () -> {});
    }

    // ---- versions ----

    private static int cachedBuild = -1;

    // Set by the app module from the CI run number (resValue "veyra_build"); 0 for local builds.
    public static int currentBuild() {
        if (cachedBuild < 0) {
            int b = 0;
            try {
                Context c = ApplicationLoader.applicationContext;
                int id = c.getResources().getIdentifier("veyra_build", "integer", c.getPackageName());
                if (id != 0) {
                    b = c.getResources().getInteger(id);
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            cachedBuild = Math.max(0, b);
        }
        return cachedBuild;
    }

    public static String currentVersion() {
        try {
            Context c = ApplicationLoader.applicationContext;
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            FileLog.e(e);
            return BuildConfig.BUILD_VERSION_STRING;
        }
    }

    public static String currentVersionLabel() {
        int b = currentBuild();
        return b > 0 ? currentVersion() + " (build " + b + ")" : currentVersion() + " (local build)";
    }

    // < 0: a is older, 0: same, > 0: a is newer
    static int compareVersions(String a, String b) {
        String[] pa = (a == null ? "" : a).split("[.\\-]");
        String[] pb = (b == null ? "" : b).split("[.\\-]");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = i < pa.length ? leadingInt(pa[i]) : 0;
            int y = i < pb.length ? leadingInt(pb[i]) : 0;
            if (x != y) {
                return x < y ? -1 : 1;
            }
        }
        return 0;
    }

    private static int leadingInt(String s) {
        int v = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                break;
            }
            v = v * 10 + (c - '0');
            if (v > 100_000_000) {
                break;
            }
        }
        return v;
    }

    private static boolean isNewer(String remoteVersion, int remoteBuild) {
        int cmp = compareVersions(remoteVersion, currentVersion());
        if (cmp != 0) {
            return cmp > 0;
        }
        int local = currentBuild();
        return remoteBuild > 0 && local > 0 && remoteBuild > local;
    }

    // ---- state for the UI ----

    public BetaUpdate getUpdate() {
        if (version == null) {
            return null;
        }
        return new BetaUpdate(version, build, changelog);
    }

    // Details of the pending update for the update sheet.
    public String getChangelog() {
        return changelog;
    }

    public long getFileSize() {
        return fileSize;
    }

    public long getPublishedAt() {
        return publishedAt;
    }

    public boolean isPrerelease() {
        return prerelease;
    }

    public String getReleaseUrl() {
        return !TextUtils.isEmpty(releaseUrl) ? releaseUrl : RELEASES_PAGE;
    }

    // GitHub timestamps look like 2026-12-02T21:13:28Z; returns unix seconds, 0 if unparsable.
    private static long parseIsoDate(String iso) {
        if (TextUtils.isEmpty(iso)) {
            return 0;
        }
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            java.util.Date d = f.parse(iso);
            return d != null ? d.getTime() / 1000 : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public boolean isDownloading() {
        return downloading;
    }

    public float getDownloadingProgress() {
        return downloading ? downloadingProgress : getPartialProgress();
    }

    public long getPartialDownloadedBytes() {
        if (TextUtils.isEmpty(fileName) || !TextUtils.isEmpty(path)) {
            return 0;
        }
        String relKey = currentReleaseKey();
        if (relKey == null) {
            return 0;
        }
        if (!TextUtils.isEmpty(partialKey) && !relKey.equals(partialKey)) {
            return 0;
        }
        try {
            File part = new File(updatesDir(), fileName + ".part");
            if (!part.exists()) {
                return 0;
            }
            long len = part.length();
            if (len <= 0 || (fileSize > 0 && len > fileSize)) {
                return 0;
            }
            return len;
        } catch (Exception e) {
            return 0;
        }
    }

    public float getPartialProgress() {
        long partial = getPartialDownloadedBytes();
        if (partial <= 0 || fileSize <= 0) {
            return 0f;
        }
        return Math.min(0.99f, partial / (float) fileSize);
    }

    public boolean hasPartialDownload() {
        return getPartialDownloadedBytes() > 0;
    }

    public File getDownloadedFile() {
        if (TextUtils.isEmpty(path)) {
            return null;
        }
        File f = new File(path);
        if (!f.exists()) {
            path = null;
            save();
            return null;
        }
        return f;
    }

    // The update sheet is shown at most once a day for the same release; the side menu button stays.
    public boolean shouldPrompt(BetaUpdate update) {
        if (update == null) {
            return false;
        }
        String key = update.version + "#" + update.versionCode;
        long now = System.currentTimeMillis();
        if (key.equals(promptedKey) && now - promptedAt < PROMPT_INTERVAL) {
            return false;
        }
        promptedKey = key;
        promptedAt = now;
        save();
        return true;
    }

    // ---- checking ----

    public void checkForUpdate(boolean force, Runnable whenDone) {
        // Telegram's own update offer (help.getAppUpdate) is for the official app; drop any stored one.
        if (SharedConfig.pendingAppUpdate != null) {
            SharedConfig.pendingAppUpdate = null;
            SharedConfig.saveConfig();
        }
        if (!force && (!autoCheck || System.currentTimeMillis() - lastCheck < CHECK_INTERVAL)) {
            if (autoCheck) {
                scheduleNext();
            }
            if (whenDone != null) {
                whenDone.run();
            }
            return;
        }
        if (whenDone != null) {
            checkCallbacks.add(whenDone);
        }
        if (checking) {
            return;
        }
        checking = true;
        final boolean beta = betaChannel;
        new Thread(() -> {
            Release best = null;
            boolean ok = false;
            try {
                String json = httpGetString(RELEASES_URL, true);
                if (json != null) {
                    best = pickRelease(new JSONArray(json), beta);
                    ok = true;
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            final Release result = best;
            final boolean success = ok;
            AndroidUtilities.runOnUIThread(() -> onChecked(result, success, beta));
        }, "VeyraUpdateCheck").start();
    }

    private void onChecked(Release release, boolean success, boolean beta) {
        checking = false;
        if (beta != betaChannel) {
            // The channel changed while this check ran: its result is for the other channel.
            checkForUpdate(true, null);
            return;
        }
        lastCheckFailed = !success;
        final String oldKey = version + "#" + build;
        if (success) {
            lastCheck = System.currentTimeMillis();
            if (release != null && isNewer(release.version, release.build)) {
                boolean same = release.version.equals(version) && release.build == build && TextUtils.equals(release.fileName, fileName);
                if (!same) {
                    deleteFile(path);
                    clearPartial();
                    path = null;
                    downloadingProgress = 0f;
                }
                version = release.version;
                build = release.build;
                changelog = release.changelog;
                fileUrl = release.fileUrl;
                fileName = release.fileName;
                fileSize = release.fileSize;
                sumsUrl = release.sumsUrl;
                releaseUrl = release.releaseUrl;
                publishedAt = release.publishedAt;
                prerelease = release.prerelease;
            } else if (!downloading) {
                clearPending();
            }
            save();
        }
        final boolean changed = !oldKey.equals(version + "#" + build);
        if (changed) {
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
        }
        scheduleNext();
        ArrayList<Runnable> callbacks = new ArrayList<>(checkCallbacks);
        checkCallbacks.clear();
        for (Runnable r : callbacks) {
            r.run();
        }
        if (callbacks.isEmpty() && changed && !ApplicationLoader.mainInterfacePaused) {
            BetaUpdate update = getUpdate();
            Context context = LaunchActivity.instance;
            if (update != null && context != null) {
                // showCustomUpdateAppPopup applies shouldPrompt()
                ApplicationLoader.applicationLoaderInstance.showCustomUpdateAppPopup(context, update, UserConfig.selectedAccount);
            }
        }
    }

    private void scheduleNext() {
        AndroidUtilities.cancelRunOnUIThread(scheduledCheck);
        if (autoCheck) {
            long wait = Math.max(60_000L, CHECK_INTERVAL - (System.currentTimeMillis() - lastCheck));
            AndroidUtilities.runOnUIThread(scheduledCheck, wait);
        }
    }

    private static class Release {
        String version;
        int build;
        String changelog;
        String fileUrl;
        String fileName;
        long fileSize;
        String sumsUrl;
        String releaseUrl;
        long publishedAt;
        boolean prerelease;
    }

    // Channel of a release: its marker, or for older releases without one, stable unless it's a pre-release.
    private static String releaseChannel(JSONObject r, String body) {
        Matcher m = CHANNEL_MARKER.matcher(body);
        if (m.find()) {
            return m.group(1).toLowerCase(Locale.US);
        }
        return r.optBoolean("prerelease") ? "preview" : CHANNEL_STABLE;
    }

    private static Release pickRelease(JSONArray releases, boolean beta) {
        ArrayList<String> abis = preferredAbis();
        Release best = null;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject r = releases.optJSONObject(i);
            if (r == null || r.optBoolean("draft")) {
                continue;
            }
            String body = r.optString("body", "");
            String channel = releaseChannel(r, body);
            if (!CHANNEL_STABLE.equals(channel) && !(beta && CHANNEL_BETA.equals(channel))) {
                continue;
            }
            String tag = r.optString("tag_name", "");
            String ver = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
            int dash = ver.indexOf('-');
            if (dash > 0) {
                ver = ver.substring(0, dash); // "13.4.0-beta.42" -> "13.4.0"; the build marker orders builds
            }
            if (TextUtils.isEmpty(ver) || !Character.isDigit(ver.charAt(0))) {
                continue;
            }
            int b = 0;
            Matcher m = BUILD_MARKER.matcher(body);
            if (m.find()) {
                try {
                    b = Integer.parseInt(m.group(1));
                } catch (NumberFormatException ignore) {
                }
            }
            JSONArray assets = r.optJSONArray("assets");
            if (assets == null) {
                continue;
            }
            JSONObject apk = null;
            String sums = null;
            int apkRank = Integer.MAX_VALUE;
            for (int j = 0; j < assets.length(); j++) {
                JSONObject a = assets.optJSONObject(j);
                if (a == null) {
                    continue;
                }
                String name = a.optString("name", "");
                if ("SHA256SUMS.txt".equals(name)) {
                    sums = a.optString("browser_download_url", null);
                    continue;
                }
                if (!name.toLowerCase(Locale.US).endsWith(".apk")) {
                    continue;
                }
                for (int k = 0; k < abis.size(); k++) {
                    if (name.endsWith("-" + abis.get(k) + ".apk") && k < apkRank) {
                        apkRank = k;
                        apk = a;
                    }
                }
            }
            if (apk == null) {
                continue;
            }
            Release rel = new Release();
            rel.version = ver;
            rel.build = b;
            rel.changelog = cleanChangelog(body);
            rel.fileUrl = apk.optString("browser_download_url", null);
            rel.fileName = apk.optString("name", null);
            rel.fileSize = apk.optLong("size", 0);
            rel.sumsUrl = sums;
            rel.releaseUrl = r.optString("html_url", null);
            rel.publishedAt = parseIsoDate(r.optString("published_at", null));
            rel.prerelease = CHANNEL_BETA.equals(channel);
            if (TextUtils.isEmpty(rel.fileUrl) || TextUtils.isEmpty(rel.fileName)) {
                continue;
            }
            if (best == null) {
                best = rel;
            } else {
                int cmp = compareVersions(rel.version, best.version);
                if (cmp > 0 || cmp == 0 && rel.build > best.build) {
                    best = rel;
                }
            }
        }
        return best;
    }

    // The APK variant to download, best first: the architecture the app is installed as, then universal.
    private static ArrayList<String> preferredAbis() {
        ArrayList<String> out = new ArrayList<>();
        String installed = null;
        try {
            String dir = ApplicationLoader.applicationContext.getApplicationInfo().nativeLibraryDir;
            if (dir != null) {
                String last = new File(dir).getName();
                switch (last) {
                    case "arm64": installed = "arm64-v8a"; break;
                    case "arm": installed = "armeabi-v7a"; break;
                    case "x86_64": installed = "x86_64"; break;
                    case "x86": installed = "x86"; break;
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (installed != null) {
            out.add(installed);
        } else if (Build.SUPPORTED_ABIS != null) {
            for (String abi : Build.SUPPORTED_ABIS) {
                if (!out.contains(abi)) {
                    out.add(abi);
                }
            }
        }
        out.add("universal");
        return out;
    }

    private static String cleanChangelog(String body) {
        if (body == null) {
            return null;
        }
        String s = body.replaceAll("(?s)<!--.*?-->", "")
                .replace("**", "")
                .replace("`", "")
                .replace("\r", "")
                .trim();
        if (s.length() > 3000) {
            s = s.substring(0, 3000) + "…";
        }
        return TextUtils.isEmpty(s) ? null : s;
    }

    // ---- downloading ----

    public void downloadUpdate() {
        downloadUpdate(false);
    }

    private void downloadUpdate(boolean refreshed) {
        if (downloading || getDownloadedFile() != null || version == null) {
            return;
        }
        if (TextUtils.isEmpty(fileUrl)) {
            if (!refreshed) {
                checkForUpdate(true, () -> downloadUpdate(true));
            }
            return;
        }
        downloading = true;
        cancelRequested = false;
        downloadingProgress = getPartialProgress();
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);

        final String url = fileUrl;
        final String name = fileName;
        final long size = fileSize;
        final String sums = sumsUrl;
        final String relKey = currentReleaseKey();
        final String savedKey = partialKey;
        final String savedEtag = partialEtag;
        new Thread(() -> {
            String error = null;
            File result = null;
            try {
                result = download(url, name, size, sums, relKey, savedKey, savedEtag);
            } catch (CancelledException e) {
                error = null;
            } catch (Throwable e) {
                FileLog.e(e);
                error = e.getMessage() != null ? e.getMessage() : "Download failed";
            }
            final File file = result;
            final String err = error;
            AndroidUtilities.runOnUIThread(() -> {
                downloading = false;
                if (file != null && TextUtils.equals(name, fileName)) {
                    path = file.getAbsolutePath();
                    partialKey = null;
                    partialEtag = null;
                    downloadingProgress = 1f;
                    save();
                } else if (file != null) {
                    deleteFile(file.getAbsolutePath());
                } else {
                    downloadingProgress = getPartialProgress();
                }
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
                if (err != null) {
                    try {
                        BulletinFactory.global().createErrorBulletin("Veyra update: " + err).show();
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                }
            });
        }, "VeyraUpdateDownload").start();
    }

    public void cancelDownloadingUpdate() {
        if (!downloading) {
            return;
        }
        cancelRequested = true;
    }

    private static class CancelledException extends Exception {
    }

    private static File updatesDir() {
        Context c = ApplicationLoader.applicationContext;
        File base = c.getExternalCacheDir();
        if (base == null) {
            base = new File(c.getFilesDir(), "cache");
        }
        File dir = new File(base, "veyra_update");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private void savePartialMeta(String relKey, String etag) {
        AndroidUtilities.runOnUIThread(() -> {
            if (!TextUtils.equals(relKey, currentReleaseKey())) {
                return;
            }
            partialKey = relKey;
            partialEtag = etag;
            save();
        });
    }

    private void clearPartialMeta() {
        AndroidUtilities.runOnUIThread(() -> {
            partialKey = null;
            partialEtag = null;
            save();
        });
    }

    private File download(String url, String name, long expectedSize, String sums, String relKey, String savedKey, String savedEtag) throws Exception {
        String expectedSha = null;
        if (!TextUtils.isEmpty(sums)) {
            String text = httpGetString(sums, false);
            if (text != null) {
                for (String line : text.split("\n")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2 && parts[parts.length - 1].replace("*", "").equals(name)) {
                        expectedSha = parts[0].toLowerCase(Locale.US);
                        break;
                    }
                }
            }
        }

        File dir = updatesDir();
        File part = new File(dir, name + ".part");
        File target = new File(dir, name);

        boolean canKeepPartial = part.exists()
                && part.length() > 0
                && (TextUtils.isEmpty(savedKey) || TextUtils.equals(savedKey, relKey))
                && (expectedSize <= 0 || part.length() <= expectedSize);
        String etag = canKeepPartial ? savedEtag : null;

        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) {
                if (canKeepPartial && f.equals(part)) {
                    continue;
                }
                f.delete();
            }
        }

        // If a previous session already wrote all bytes before the app closed, verify and finish directly.
        if (canKeepPartial && expectedSize > 0 && part.length() == expectedSize) {
            try {
                File verified = verifyAndFinalize(part, target, expectedSize, expectedSha);
                if (verified != null) {
                    return verified;
                }
            } catch (Exception ignore) {
            }
            part.delete();
            etag = null;
            clearPartialMeta();
        }

        // Up to 2 attempts in case a stale Range triggers HTTP 416 or Content-Range mismatch.
        for (int attempt = 0; attempt < 2; attempt++) {
            long resumeOffset = part.exists() ? part.length() : 0;
            if (expectedSize > 0 && resumeOffset > expectedSize) {
                part.delete();
                resumeOffset = 0;
                etag = null;
            }

            HttpURLConnection conn = openFollowingRedirects(url, false, resumeOffset, etag);
            boolean append = false;
            long total = expectedSize;
            long done = 0;
            try {
                int code = conn.getResponseCode();
                if (code == 416 && resumeOffset > 0) {
                    long remoteTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"));
                    if (remoteTotal > 0 && resumeOffset == remoteTotal) {
                        break;
                    }
                    part.delete();
                    etag = null;
                    clearPartialMeta();
                    continue;
                }
                if (code == 206 && resumeOffset > 0) {
                    long rangeStart = parseContentRangeStart(conn.getHeaderField("Content-Range"));
                    if (rangeStart >= 0 && rangeStart != resumeOffset) {
                        part.delete();
                        etag = null;
                        clearPartialMeta();
                        continue;
                    }
                    append = true;
                    done = resumeOffset;
                    long rangeTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"));
                    long contentLen = Build.VERSION.SDK_INT >= 24 ? conn.getContentLengthLong() : conn.getContentLength();
                    if (rangeTotal > 0) {
                        total = rangeTotal;
                    } else if (contentLen > 0) {
                        total = resumeOffset + contentLen;
                    }
                } else if (code == 200) {
                    append = false;
                    done = 0;
                    long contentLen = Build.VERSION.SDK_INT >= 24 ? conn.getContentLengthLong() : conn.getContentLength();
                    if (contentLen > 0) {
                        total = contentLen;
                    }
                } else {
                    // Keep any partial file intact so transient 5xx/rate-limit errors can resume later.
                    throw new Exception("server returned " + code);
                }

                String respEtag = conn.getHeaderField("ETag");
                if (!TextUtils.isEmpty(respEtag) && !respEtag.startsWith("W/")) {
                    etag = respEtag;
                }
                savePartialMeta(relKey, etag);

                int lastPercent = -1;
                if (total > 0 && done > 0) {
                    lastPercent = (int) (done * 100 / total);
                    final float initialP = Math.min(0.99f, done / (float) total);
                    AndroidUtilities.runOnUIThread(() -> {
                        downloadingProgress = initialP;
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);
                    });
                }

                try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(part, append)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelRequested) {
                            out.flush();
                            throw new CancelledException();
                        }
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int percent = (int) (done * 100 / total);
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                final float p = Math.min(1f, done / (float) total);
                                AndroidUtilities.runOnUIThread(() -> {
                                    downloadingProgress = p;
                                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);
                                });
                            }
                        }
                    }
                    out.flush();
                }
                // Reached EOF without exception; exit retry loop and verify the completed file.
                break;
            } finally {
                conn.disconnect();
            }
        }

        long actualLen = part.exists() ? part.length() : 0;
        if (expectedSize > 0 && actualLen < expectedSize) {
            // Stream ended early (connection drop): keep the partial file so the user can resume.
            throw new Exception("connection interrupted, tap to resume");
        }
        if (expectedSize > 0 && actualLen > expectedSize) {
            part.delete();
            clearPartialMeta();
            throw new Exception("incomplete download");
        }
        File verified = verifyAndFinalize(part, target, expectedSize, expectedSha);
        if (verified == null) {
            part.delete();
            clearPartialMeta();
            throw new Exception("verification failed");
        }
        return verified;
    }

    // Verifies size, SHA-256 over the full file on disk, and APK signature; renames to target on success.
    // Throws descriptive error after deleting corrupt part file.
    private File verifyAndFinalize(File part, File target, long expectedSize, String expectedSha) throws Exception {
        if (expectedSize > 0 && part.length() != expectedSize) {
            return null;
        }
        if (expectedSha != null) {
            String actual = sha256File(part);
            if (!expectedSha.equals(actual)) {
                part.delete();
                clearPartialMeta();
                throw new Exception("checksum mismatch");
            }
        }
        String problem = verifyApk(part);
        if (problem != null) {
            part.delete();
            clearPartialMeta();
            throw new Exception(problem);
        }
        if (target.exists()) {
            target.delete();
        }
        if (!part.renameTo(target)) {
            part.delete();
            clearPartialMeta();
            throw new Exception("could not save the file");
        }
        clearPartialMeta();
        return target;
    }

    private static String sha256File(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return hex(digest.digest());
    }

    // Parses "bytes <start>-<end>/<total>" -> start, or -1 if unparseable.
    private static long parseContentRangeStart(String header) {
        if (TextUtils.isEmpty(header)) {
            return -1;
        }
        String s = header.trim();
        if (!s.toLowerCase(Locale.US).startsWith("bytes ")) {
            return -1;
        }
        int dash = s.indexOf('-', 6);
        if (dash <= 6) {
            return -1;
        }
        try {
            return Long.parseLong(s.substring(6, dash).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // Parses "bytes <start>-<end>/<total>" or "bytes */<total>" -> total, or -1 if unknown/"*".
    private static long parseContentRangeTotal(String header) {
        if (TextUtils.isEmpty(header)) {
            return -1;
        }
        int slash = header.lastIndexOf('/');
        if (slash < 0 || slash + 1 >= header.length()) {
            return -1;
        }
        String tail = header.substring(slash + 1).trim();
        if ("*".equals(tail)) {
            return -1;
        }
        try {
            return Long.parseLong(tail);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // Returns null when the APK can replace the installed app, otherwise the reason it can't.
    @SuppressWarnings("deprecation")
    private static String verifyApk(File apk) {
        Context c = ApplicationLoader.applicationContext;
        PackageManager pm = c.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        if (archive == null) {
            return "the downloaded file is not a valid APK";
        }
        if (!c.getPackageName().equals(archive.packageName)) {
            return "the APK is for another app (" + archive.packageName + ")";
        }
        try {
            PackageInfo installed = pm.getPackageInfo(c.getPackageName(), flags);
            HashSet<String> mine = signatures(installed, true);
            HashSet<String> theirs = signatures(archive, false);
            // some Android versions don't read certificates from an archive; the installer still checks them
            if (!mine.isEmpty() && !theirs.isEmpty()) {
                boolean match = false;
                for (String s : theirs) {
                    if (mine.contains(s)) {
                        match = true;
                        break;
                    }
                }
                if (!match) {
                    return "the APK is signed with a different key than this installation";
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private static HashSet<String> signatures(PackageInfo info, boolean withHistory) {
        HashSet<String> out = new HashSet<>();
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
            if (info.signingInfo.hasMultipleSigners()) {
                sigs = info.signingInfo.getApkContentsSigners();
            } else {
                sigs = withHistory ? info.signingInfo.getSigningCertificateHistory() : info.signingInfo.getApkContentsSigners();
            }
        } else {
            sigs = info.signatures;
        }
        if (sigs != null) {
            for (Signature s : sigs) {
                if (s != null) {
                    out.add(s.toCharsString());
                }
            }
        }
        return out;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static HttpURLConnection open(String url, boolean api) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(20_000);
        conn.setReadTimeout(60_000);
        conn.setRequestProperty("User-Agent", "Veyra-Updater");
        if (api) {
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        }
        return conn;
    }

    // Follows redirects manually so Range and If-Range headers are preserved across GitHub -> CDN hops.
    private static HttpURLConnection openFollowingRedirects(String url, boolean api, long rangeStart, String ifRange) throws Exception {
        String current = url;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(60_000);
            conn.setRequestProperty("User-Agent", "Veyra-Updater");
            if (api) {
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            }
            if (rangeStart > 0) {
                conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
                if (!TextUtils.isEmpty(ifRange) && !ifRange.startsWith("W/")) {
                    conn.setRequestProperty("If-Range", ifRange);
                }
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (TextUtils.isEmpty(loc)) {
                    throw new Exception("redirect without location");
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return conn;
        }
        throw new Exception("too many redirects");
    }

    private static String httpGetString(String url, boolean api) throws Exception {
        HttpURLConnection conn = open(url, api);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                FileLog.d("veyra updater: " + url + " returned " + code);
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 4 * 1024 * 1024) {
                        throw new Exception("response too large");
                    }
                }
                return bos.toString("UTF-8");
            }
        } finally {
            conn.disconnect();
        }
    }
}
