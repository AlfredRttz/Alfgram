package org.telegram.messenger;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.core.content.pm.PackageInfoCompat;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;
import org.telegram.utils.proxy.ProxySettings;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-app GitHub Releases updater for Alfgram (AlfredRttz/Alfgram).
 * Checks latest release (with optional alfgram-update.json manifest / SHA256SUMS.txt),
 * verifies SHA-256 + package name + signing certificate against the installed APK,
 * and launches Android's package installer via FileProvider.
 */
public final class AlfgramUpdater {

    public static final String REPOSITORY = "AlfredRttz/Alfgram";
    public static final String RELEASES_PAGE = "https://github.com/" + REPOSITORY + "/releases";
    private static final String LATEST_RELEASE_API = "https://api.github.com/repos/" + REPOSITORY + "/releases/latest";
    private static final String RELEASES_LIST_API = "https://api.github.com/repos/" + REPOSITORY + "/releases?per_page=10";
    private static final String MANIFEST_NAME = "alfgram-update.json";
    private static final String PREFS_NAME = "alfgram_updater";
    private static final String KEY_LAST_CHECK_MS = "last_check_ms";
    private static final String KEY_SNOOZED_KEY = "snoozed_key";
    private static final String KEY_SNOOZED_AT_MS = "snoozed_at_ms";

    private static final long AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private static final long SNOOZE_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final long AUTO_DEBOUNCE_MS = 30_000L;
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_JSON_BYTES = 512 * 1024;
    private static final int MAX_REDIRECTS = 5;

    private static final Pattern SEMVER_PATTERN = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?");
    private static final Pattern BUILD_B_PATTERN = Pattern.compile("(?i)(?:^|[^a-z0-9])b(\\d+)");
    private static final Pattern BUILD_HASH_PATTERN = Pattern.compile("(?i)build\\s*#\\s*(\\d+)");
    private static final Pattern HEX64_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    private static final AtomicBoolean CHECKING = new AtomicBoolean(false);
    private static final AtomicBoolean DOWNLOADING = new AtomicBoolean(false);
    private static volatile long lastAutoTriggerMs = 0L;

    private AlfgramUpdater() {}

    public static final class Asset {
        public final String name;
        public final String url;
        public final long size;

        public Asset(String name, String url, long size) {
            this.name = name != null ? name : "";
            this.url = url != null ? url : "";
            this.size = Math.max(0L, size);
        }
    }

    public static final class UpdateInfo {
        public final String tagName;
        public final String versionName;
        public final int buildNumber;
        public final long versionCode;
        public final String title;
        public final String notes;
        public final String apkName;
        public final String apkUrl;
        public final long apkSize;
        public final String expectedSha256;
        public final String releaseUrl;

        public UpdateInfo(
                String tagName,
                String versionName,
                int buildNumber,
                long versionCode,
                String title,
                String notes,
                String apkName,
                String apkUrl,
                long apkSize,
                String expectedSha256,
                String releaseUrl
        ) {
            this.tagName = tagName;
            this.versionName = versionName;
            this.buildNumber = buildNumber;
            this.versionCode = versionCode;
            this.title = title;
            this.notes = notes;
            this.apkName = apkName;
            this.apkUrl = apkUrl;
            this.apkSize = apkSize;
            this.expectedSha256 = expectedSha256;
            this.releaseUrl = releaseUrl;
        }

        public String releaseKey() {
            return tagName + ":" + versionCode + ":" + buildNumber;
        }
    }

    // -------------------------------------------------------------------------
    // Pure static logic (unit-tested on JVM without Android framework mocks)
    // -------------------------------------------------------------------------

    static int[] parseSemver(String raw) {
        if (raw == null) return null;
        Matcher m = SEMVER_PATTERN.matcher(raw.trim());
        if (!m.find()) return null;
        try {
            int major = Integer.parseInt(m.group(1));
            int minor = Integer.parseInt(m.group(2));
            int patch = m.group(3) != null ? Integer.parseInt(m.group(3)) : 0;
            return new int[]{major, minor, patch};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static int compareSemver(String a, String b) {
        int[] pa = parseSemver(a);
        int[] pb = parseSemver(b);
        if (pa == null || pb == null) return 0;
        for (int i = 0; i < 3; i++) {
            int diff = Integer.compare(pa[i], pb[i]);
            if (diff != 0) return diff;
        }
        return 0;
    }

    static int parseBuildNumber(String text) {
        if (text == null || text.isEmpty()) return 0;
        Matcher m = BUILD_B_PATTERN.matcher(text);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignore) {
            }
        }
        Matcher m2 = BUILD_HASH_PATTERN.matcher(text);
        if (m2.find()) {
            try {
                return Integer.parseInt(m2.group(1));
            } catch (NumberFormatException ignore) {
            }
        }
        return 0;
    }

    public static boolean isRemoteNewer(
            String remoteVersion,
            int remoteBuild,
            long remoteVersionCode,
            String currentVersion,
            int currentBuild,
            long currentVersionCode
    ) {
        int sem = compareSemver(remoteVersion, currentVersion);
        if (sem > 0) return true;
        if (sem < 0) return false;
        if (remoteVersionCode > 0 && currentVersionCode > 0) {
            return remoteVersionCode > currentVersionCode;
        }
        if (remoteBuild > 0 && currentBuild > 0) {
            return remoteBuild > currentBuild;
        }
        return false;
    }

    public static Asset selectBestApk(List<Asset> assets, String installedAbi, String[] supportedAbis) {
        if (assets == null || assets.isEmpty()) return null;
        List<String> preferredNames = new ArrayList<>();
        if (installedAbi != null && !installedAbi.isEmpty()) {
            preferredNames.add("Alfgram-" + installedAbi + ".apk");
        }
        if (supportedAbis != null) {
            for (String abi : supportedAbis) {
                if (abi != null && !abi.isEmpty()) {
                    String candidate = "Alfgram-" + abi + ".apk";
                    if (!containsIgnoreCase(preferredNames, candidate)) {
                        preferredNames.add(candidate);
                    }
                }
            }
        }
        preferredNames.add("Alfgram-universal.apk");

        for (String target : preferredNames) {
            for (Asset asset : assets) {
                if (asset.name.equalsIgnoreCase(target)) {
                    return asset;
                }
            }
        }

        if (installedAbi != null && !installedAbi.isEmpty()) {
            String lowerAbi = installedAbi.toLowerCase(Locale.US);
            for (Asset asset : assets) {
                String lower = asset.name.toLowerCase(Locale.US);
                if (lower.endsWith(".apk") && lower.contains(lowerAbi)) {
                    return asset;
                }
            }
        }

        for (Asset asset : assets) {
            String lower = asset.name.toLowerCase(Locale.US);
            if (lower.endsWith(".apk") && lower.contains("universal")) {
                return asset;
            }
        }

        List<Asset> apks = new ArrayList<>();
        for (Asset asset : assets) {
            if (asset.name.toLowerCase(Locale.US).endsWith(".apk")) {
                apks.add(asset);
            }
        }
        return apks.size() == 1 ? apks.get(0) : null;
    }

    private static boolean containsIgnoreCase(List<String> list, String value) {
        for (String item : list) {
            if (item.equalsIgnoreCase(value)) return true;
        }
        return false;
    }

    public static String parseSha256FromSums(String sumsText, String targetFileName) {
        if (sumsText == null || targetFileName == null || targetFileName.isEmpty()) return null;
        String[] lines = sumsText.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split("\\s+", 2);
            if (parts.length < 2) continue;
            String hash = parts[0].trim();
            if (!HEX64_PATTERN.matcher(hash).matches()) continue;
            String filePart = parts[1].trim();
            if (filePart.startsWith("*")) {
                filePart = filePart.substring(1);
            }
            int slash = Math.max(filePart.lastIndexOf('/'), filePart.lastIndexOf('\\'));
            String baseName = slash >= 0 ? filePart.substring(slash + 1) : filePart;
            if (filePart.equalsIgnoreCase(targetFileName) || baseName.equalsIgnoreCase(targetFileName)) {
                return hash.toLowerCase(Locale.US);
            }
        }
        return null;
    }

    public static boolean isTrustedDownloadUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        try {
            URI uri = URI.create(url.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            String lower = host.toLowerCase(Locale.US);
            return lower.equals("github.com")
                    || lower.endsWith(".github.com")
                    || lower.equals("githubusercontent.com")
                    || lower.endsWith(".githubusercontent.com");
        } catch (Exception e) {
            return false;
        }
    }

    public static String formatSize(long bytes) {
        if (bytes <= 0L) return "";
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024L) {
            return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    // -------------------------------------------------------------------------
    // Android entry points & UI flow
    // -------------------------------------------------------------------------

    public static void checkForUpdate(Activity activity, boolean force, Browser.Progress progress) {
        final Context appContext = ApplicationLoader.applicationContext;
        if (appContext == null) {
            if (progress != null) progress.end();
            return;
        }

        if (!force) {
            long now = System.currentTimeMillis();
            if (now - lastAutoTriggerMs < AUTO_DEBOUNCE_MS) {
                return;
            }
            if (!ApplicationLoader.isNetworkOnline()) {
                return;
            }
            SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0L);
            if (lastCheck > 0L && Math.abs(now - lastCheck) < AUTO_CHECK_INTERVAL_MS) {
                return;
            }
            lastAutoTriggerMs = now;
        }

        if (!CHECKING.compareAndSet(false, true)) {
            if (force && activity != null) {
                showToastOrBulletin(activity, AlfgramStrings.checkingUpdates());
            }
            return;
        }

        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final AlertDialog[] checkingDialog = new AlertDialog[1];
        if (force) {
            if (progress != null) {
                progress.init();
            } else if (isActivityUsable(activity)) {
                try {
                    AlertDialog d = new AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER);
                    d.setCanCancel(true);
                    d.show();
                    checkingDialog[0] = d;
                } catch (Throwable ignore) {
                }
            }
        }

        Thread worker = new Thread(() -> {
            UpdateInfo found = null;
            Exception error = null;
            try {
                found = fetchUpdateInfo(appContext);
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis())
                        .apply();
            } catch (Exception e) {
                error = e;
                FileLog.e("AlfgramUpdater check failed", e);
            } finally {
                CHECKING.set(false);
            }

            final UpdateInfo result = found;
            final Exception err = error;
            AndroidUtilities.runOnUIThread(() -> {
                dismissQuietly(checkingDialog[0]);
                if (progress != null) {
                    progress.end();
                }
                Activity act = actRef.get();
                if (!isActivityUsable(act)) {
                    act = LaunchActivity.instance;
                }
                if (!isActivityUsable(act)) {
                    return;
                }

                if (err != null) {
                    if (force) {
                        showToastOrBulletin(act, AlfgramStrings.updateCheckFailed());
                    }
                    return;
                }

                if (result == null) {
                    if (force) {
                        showToastOrBulletin(act, AlfgramStrings.updateUpToDate());
                    }
                    return;
                }

                if (!force && isSnoozed(appContext, result)) {
                    return;
                }

                showUpdateDialog(act, result);
            });
        }, "alfgram-updater-check");
        worker.setDaemon(true);
        worker.start();
    }

    private static boolean isSnoozed(Context context, UpdateInfo info) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String key = prefs.getString(KEY_SNOOZED_KEY, "");
        long at = prefs.getLong(KEY_SNOOZED_AT_MS, 0L);
        return info.releaseKey().equals(key)
                && at > 0L
                && Math.abs(System.currentTimeMillis() - at) < SNOOZE_INTERVAL_MS;
    }

    private static void saveSnooze(Context context, UpdateInfo info) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SNOOZED_KEY, info.releaseKey())
                .putLong(KEY_SNOOZED_AT_MS, System.currentTimeMillis())
                .apply();
    }

    private static void showUpdateDialog(Activity activity, UpdateInfo info) {
        if (!isActivityUsable(activity)) return;
        Context appContext = ApplicationLoader.applicationContext;
        File cachedApk = getReadyCachedApk(appContext, info);

        StringBuilder msg = new StringBuilder();
        String notes = info.notes != null ? info.notes.trim() : "";
        if (!notes.isEmpty()) {
            if (notes.length() > 750) {
                notes = notes.substring(0, 750).trim() + "…";
            }
            msg.append(notes);
        }
        String meta = info.apkName;
        String sizeLabel = formatSize(info.apkSize);
        if (!sizeLabel.isEmpty()) {
            meta = meta + " · " + sizeLabel;
        }
        if (msg.length() > 0) {
            msg.append("\n\n");
        }
        msg.append(meta);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(AlfgramStrings.updateAvailableTitle(info.versionName));
        builder.setMessage(msg.toString());
        builder.setPositiveButton(
                cachedApk != null ? AlfgramStrings.installUpdate() : AlfgramStrings.updateNow(),
                (dialog, which) -> {
                    if (cachedApk != null && cachedApk.exists()) {
                        verifyCachedAndInstall(activity, cachedApk, info);
                    } else {
                        downloadAndInstall(activity, info);
                    }
                }
        );
        builder.setNeutralButton(AlfgramStrings.openGithub(), (dialog, which) -> {
            if (isActivityUsable(activity)) {
                Browser.openUrl(activity, info.releaseUrl);
            }
        });
        builder.setNegativeButton(AlfgramStrings.later(), (dialog, which) -> {
            if (appContext != null) {
                saveSnooze(appContext, info);
            }
        });
        try {
            builder.show();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void verifyCachedAndInstall(Activity activity, File cachedApk, UpdateInfo info) {
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext == null || !isActivityUsable(activity)) return;
        WeakReference<Activity> actRef = new WeakReference<>(activity);
        Thread t = new Thread(() -> {
            boolean valid = false;
            try {
                if (info.expectedSha256 != null && !info.expectedSha256.isEmpty()) {
                    String actual = sha256File(cachedApk);
                    if (!actual.equalsIgnoreCase(info.expectedSha256)) {
                        cachedApk.delete();
                        valid = false;
                    } else {
                        valid = verifyApkArchive(appContext, cachedApk);
                    }
                } else {
                    valid = verifyApkArchive(appContext, cachedApk);
                }
            } catch (Throwable e) {
                FileLog.e(e);
                cachedApk.delete();
            }
            final boolean ok = valid;
            AndroidUtilities.runOnUIThread(() -> {
                Activity act = actRef.get();
                if (!isActivityUsable(act)) return;
                if (ok) {
                    launchApkInstaller(act, cachedApk, info);
                } else {
                    cachedApk.delete();
                    downloadAndInstall(act, info);
                }
            });
        }, "alfgram-updater-verify");
        t.setDaemon(true);
        t.start();
    }

    private static void downloadAndInstall(Activity activity, UpdateInfo info) {
        final Context appContext = ApplicationLoader.applicationContext;
        if (appContext == null || !isActivityUsable(activity)) return;
        if (!DOWNLOADING.compareAndSet(false, true)) {
            showToastOrBulletin(activity, AlfgramStrings.downloadingUpdate());
            return;
        }

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final AlertDialog progressDialog = new AlertDialog(activity, AlertDialog.ALERT_TYPE_LOADING);
        progressDialog.setTitle(AlfgramStrings.downloadingUpdate());
        progressDialog.setMessage(info.apkName);
        progressDialog.setCanCancel(true);
        progressDialog.setCanceledOnTouchOutside(false);
        progressDialog.setNegativeButton(AlfgramStrings.cancel(), (dialog, which) -> {
            cancelled.set(true);
            dismissQuietly(dialog);
        });
        progressDialog.setOnCancelListener(dialog -> cancelled.set(true));
        try {
            progressDialog.show();
        } catch (Throwable e) {
            DOWNLOADING.set(false);
            FileLog.e(e);
            return;
        }

        Thread worker = new Thread(() -> {
            File partFile = null;
            try {
                if (!isTrustedDownloadUrl(info.apkUrl)) {
                    throw new SecurityException("Untrusted update URL");
                }
                File dir = new File(appContext.getCacheDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IOException("Cannot create update cache directory");
                }
                File[] existing = dir.listFiles();
                if (existing != null) {
                    for (File old : existing) {
                        if (!old.getName().equals(info.apkName)) {
                            old.delete();
                        }
                    }
                }

                File finalFile = new File(dir, info.apkName);
                partFile = new File(dir, info.apkName + ".part");
                if (partFile.exists()) {
                    partFile.delete();
                }

                HttpURLConnection conn = openConnection(info.apkUrl, "application/octet-stream");
                try {
                    int code = conn.getResponseCode();
                    if (code < 200 || code >= 300) {
                        throw new IOException("HTTP " + code);
                    }
                    long contentLength = conn.getContentLengthLong();
                    final long total = contentLength > 0L ? contentLength : info.apkSize;
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    long downloaded = 0L;
                    long lastUiUpdate = 0L;

                    try (InputStream in = conn.getInputStream();
                         FileOutputStream out = new FileOutputStream(partFile)) {
                        byte[] buf = new byte[32 * 1024];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (cancelled.get()) {
                                throw new CancelledException();
                            }
                            out.write(buf, 0, n);
                            md.update(buf, 0, n);
                            downloaded += n;

                            long now = System.currentTimeMillis();
                            if (now - lastUiUpdate >= 150L || (total > 0L && downloaded >= total)) {
                                lastUiUpdate = now;
                                final long dlSnap = downloaded;
                                final int pct = total > 0L
                                        ? (int) Math.min(100L, Math.max(0L, (dlSnap * 100L) / total))
                                        : 0;
                                final String detail = total > 0L
                                        ? formatSize(dlSnap) + " / " + formatSize(total)
                                        : formatSize(dlSnap);
                                AndroidUtilities.runOnUIThread(() -> {
                                    try {
                                        if (progressDialog.isShowing()) {
                                            progressDialog.setProgress(pct);
                                            progressDialog.setMessage(detail);
                                        }
                                    } catch (Throwable ignore) {
                                    }
                                });
                            }
                        }
                        out.getFD().sync();
                    }

                    if (cancelled.get()) {
                        throw new CancelledException();
                    }

                    AndroidUtilities.runOnUIThread(() -> {
                        try {
                            if (progressDialog.isShowing()) {
                                progressDialog.setProgress(100);
                                progressDialog.setMessage(AlfgramStrings.verifyingUpdate());
                            }
                        } catch (Throwable ignore) {
                        }
                    });

                    if (info.apkSize > 0L && downloaded != info.apkSize) {
                        throw new SecurityException("Downloaded APK size mismatch");
                    }

                    String actualSha = bytesToHex(md.digest());
                    if (info.expectedSha256 != null && !info.expectedSha256.isEmpty()
                            && !actualSha.equalsIgnoreCase(info.expectedSha256)) {
                        throw new SecurityException("APK SHA-256 mismatch");
                    }

                    if (!verifyApkArchive(appContext, partFile)) {
                        throw new SecurityException("APK package/signature verification failed");
                    }

                    if (finalFile.exists()) {
                        finalFile.delete();
                    }
                    if (!partFile.renameTo(finalFile)) {
                        copyFile(partFile, finalFile);
                        partFile.delete();
                    }
                    partFile = null;

                    final File readyFile = finalFile;
                    AndroidUtilities.runOnUIThread(() -> {
                        dismissQuietly(progressDialog);
                        Activity act = actRef.get();
                        if (!isActivityUsable(act)) {
                            act = LaunchActivity.instance;
                        }
                        if (isActivityUsable(act)) {
                            launchApkInstaller(act, readyFile, info);
                        }
                    });
                } finally {
                    conn.disconnect();
                }
            } catch (CancelledException ignore) {
                if (partFile != null) partFile.delete();
                AndroidUtilities.runOnUIThread(() -> dismissQuietly(progressDialog));
            } catch (SecurityException se) {
                if (partFile != null) partFile.delete();
                FileLog.e("AlfgramUpdater verification failed", se);
                AndroidUtilities.runOnUIThread(() -> {
                    dismissQuietly(progressDialog);
                    Activity act = actRef.get();
                    if (isActivityUsable(act)) {
                        showErrorDialog(act, AlfgramStrings.updateVerifyFailed(), info);
                    }
                });
            } catch (Throwable t) {
                if (partFile != null) partFile.delete();
                FileLog.e("AlfgramUpdater download failed", t);
                AndroidUtilities.runOnUIThread(() -> {
                    dismissQuietly(progressDialog);
                    Activity act = actRef.get();
                    if (isActivityUsable(act)) {
                        showErrorDialog(act, AlfgramStrings.updateDownloadFailed(), info);
                    }
                });
            } finally {
                DOWNLOADING.set(false);
            }
        }, "alfgram-updater-dl");
        worker.setDaemon(true);
        worker.start();
    }

    private static void showErrorDialog(Activity activity, String message, UpdateInfo info) {
        if (!isActivityUsable(activity)) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(AlfgramStrings.updateAvailableTitle(info.versionName));
        builder.setMessage(message);
        builder.setPositiveButton(AlfgramStrings.retry(), (d, w) -> downloadAndInstall(activity, info));
        builder.setNeutralButton(AlfgramStrings.openGithub(), (d, w) -> {
            if (isActivityUsable(activity)) {
                Browser.openUrl(activity, info.releaseUrl);
            }
        });
        builder.setNegativeButton(AlfgramStrings.later(), null);
        try {
            builder.show();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void launchApkInstaller(Activity activity, File apkFile, UpdateInfo info) {
        Context appContext = ApplicationLoader.applicationContext;
        if (appContext == null || apkFile == null || !apkFile.exists() || !isActivityUsable(activity)) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !appContext.getPackageManager().canRequestPackageInstalls()) {
            AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle(AlfgramStrings.updateAvailableTitle(info.versionName));
            builder.setMessage(AlfgramStrings.installPermissionNeeded());
            builder.setPositiveButton(AlfgramStrings.installUpdate(), (d, w) -> {
                try {
                    Intent permIntent = new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + appContext.getPackageName())
                    );
                    activity.startActivity(permIntent);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            });
            builder.setNegativeButton(AlfgramStrings.later(), null);
            try {
                builder.show();
            } catch (Throwable e) {
                FileLog.e(e);
            }
            return;
        }

        try {
            Uri contentUri = FileProvider.getUriForFile(
                    appContext,
                    ApplicationLoader.getApplicationId() + ".provider",
                    apkFile
            );
            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.setDataAndType(contentUri, "application/vnd.android.package-archive");
            installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            installIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(installIntent);
        } catch (Throwable e) {
            FileLog.e("AlfgramUpdater launch installer failed", e);
            showErrorDialog(activity, AlfgramStrings.updateDownloadFailed(), info);
        }
    }

    private static File getReadyCachedApk(Context context, UpdateInfo info) {
        if (context == null || info == null || info.apkName == null || info.apkName.isEmpty()) {
            return null;
        }
        File file = new File(new File(context.getCacheDir(), "updates"), info.apkName);
        if (!file.exists() || !file.isFile()) return null;
        if (info.apkSize > 0L && file.length() != info.apkSize) {
            return null;
        }
        return file;
    }

    // -------------------------------------------------------------------------
    // GitHub API & manifest parsing
    // -------------------------------------------------------------------------

    private static UpdateInfo fetchUpdateInfo(Context context) throws Exception {
        JSONObject release = fetchLatestReleaseJson();
        if (release == null) return null;
        if (release.optBoolean("draft", false)) return null;

        String tag = release.optString("tag_name", "").trim();
        if (tag.isEmpty()) return null;
        String title = release.optString("name", tag).trim();
        String notes = release.optString("body", "").trim();
        String releaseUrl = release.optString("html_url", RELEASES_PAGE).trim();
        if (releaseUrl.isEmpty()) releaseUrl = RELEASES_PAGE;

        JSONArray assetsArr = release.optJSONArray("assets");
        if (assetsArr == null || assetsArr.length() == 0) return null;

        List<Asset> assets = new ArrayList<>();
        Asset manifestAsset = null;
        Asset sumsAsset = null;
        for (int i = 0; i < assetsArr.length(); i++) {
            JSONObject a = assetsArr.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name", "").trim();
            String url = a.optString("browser_download_url", "").trim();
            long size = a.optLong("size", 0L);
            if (name.isEmpty() || url.isEmpty()) continue;
            Asset asset = new Asset(name, url, size);
            assets.add(asset);
            if (name.equalsIgnoreCase(MANIFEST_NAME)) {
                manifestAsset = asset;
            } else if (name.equalsIgnoreCase("SHA256SUMS.txt") || name.equalsIgnoreCase("SHA256SUMS")) {
                sumsAsset = asset;
            }
        }

        String currentVersion = BuildConfig.ALFGRAM_VERSION_NAME;
        int currentBuild = BuildConfig.ALFGRAM_BUILD_NUMBER;
        long currentVersionCode = getInstalledVersionCode(context);
        String installedAbi = getInstalledAbi(context);

        if (manifestAsset != null && isTrustedDownloadUrl(manifestAsset.url)) {
            boolean[] authoritative = new boolean[]{false};
            UpdateInfo fromManifest = tryParseManifestUpdate(
                    context,
                    manifestAsset,
                    tag,
                    title,
                    notes,
                    releaseUrl,
                    assets,
                    installedAbi,
                    currentVersion,
                    currentBuild,
                    currentVersionCode,
                    authoritative
            );
            if (fromManifest != null) {
                return fromManifest;
            }
            if (authoritative[0]) {
                return null;
            }
        }

        String remoteVersion = extractSemverOrFallback(tag, title, notes);
        int remoteBuild = parseBuildNumber(tag);
        if (remoteBuild == 0) {
            remoteBuild = parseBuildNumber(title);
        }

        if (!isRemoteNewer(remoteVersion, remoteBuild, 0L, currentVersion, currentBuild, currentVersionCode)) {
            return null;
        }

        Asset chosen = selectBestApk(assets, installedAbi, Build.SUPPORTED_ABIS);
        if (chosen == null || !isTrustedDownloadUrl(chosen.url)) {
            return null;
        }

        String expectedSha = null;
        if (sumsAsset != null && isTrustedDownloadUrl(sumsAsset.url)) {
            try {
                String sumsText = fetchText(sumsAsset.url, "text/plain");
                expectedSha = parseSha256FromSums(sumsText, chosen.name);
            } catch (Exception e) {
                FileLog.e("AlfgramUpdater failed to fetch SHA256SUMS", e);
            }
        }

        return new UpdateInfo(
                tag,
                remoteVersion,
                remoteBuild,
                0L,
                title,
                notes,
                chosen.name,
                chosen.url,
                chosen.size,
                expectedSha,
                releaseUrl
        );
    }

    private static UpdateInfo tryParseManifestUpdate(
            Context context,
            Asset manifestAsset,
            String tag,
            String title,
            String notes,
            String releaseUrl,
            List<Asset> releaseAssets,
            String installedAbi,
            String currentVersion,
            int currentBuild,
            long currentVersionCode,
            boolean[] authoritative
    ) {
        try {
            String raw = fetchText(manifestAsset.url, "application/json");
            JSONObject manifest = new JSONObject(raw);
            if (manifest.optInt("schema", 0) != 1) return null;
            authoritative[0] = true;
            String pkg = manifest.optString("packageName", "");
            if (!pkg.isEmpty() && !pkg.equals(context.getPackageName())) {
                return null;
            }
            int minSdk = manifest.optInt("minSdk", 1);
            if (minSdk > Build.VERSION.SDK_INT) {
                return null;
            }

            String remoteVersion = manifest.optString("versionName", "").trim();
            if (remoteVersion.isEmpty()) {
                remoteVersion = extractSemverOrFallback(tag, title, notes);
            }
            int remoteBuild = manifest.optInt("buildNumber", 0);
            if (remoteBuild <= 0) {
                remoteBuild = parseBuildNumber(tag);
            }
            long remoteVersionCode = manifest.optLong("versionCode", 0L);

            if (!isRemoteNewer(remoteVersion, remoteBuild, remoteVersionCode, currentVersion, currentBuild, currentVersionCode)) {
                return null;
            }

            JSONObject assetsObj = manifest.optJSONObject("assets");
            if (assetsObj == null) return null;

            JSONObject chosenEntry = null;
            if (installedAbi != null && assetsObj.has(installedAbi)) {
                chosenEntry = assetsObj.optJSONObject(installedAbi);
            }
            if (chosenEntry == null && Build.SUPPORTED_ABIS != null) {
                for (String abi : Build.SUPPORTED_ABIS) {
                    if (abi != null && assetsObj.has(abi)) {
                        chosenEntry = assetsObj.optJSONObject(abi);
                        if (chosenEntry != null) break;
                    }
                }
            }
            if (chosenEntry == null && assetsObj.has("universal")) {
                chosenEntry = assetsObj.optJSONObject("universal");
            }
            if (chosenEntry == null) return null;

            String expectedName = chosenEntry.optString("name", "").trim();
            long expectedSize = chosenEntry.optLong("size", 0L);
            String expectedSha = chosenEntry.optString("sha256", "").trim().toLowerCase(Locale.US);
            if (expectedName.isEmpty()) return null;

            Asset matched = null;
            for (Asset a : releaseAssets) {
                if (a.name.equalsIgnoreCase(expectedName)) {
                    matched = a;
                    break;
                }
            }
            if (matched == null || !isTrustedDownloadUrl(matched.url)) return null;
            if (expectedSize > 0L && matched.size > 0L && expectedSize != matched.size) {
                return null;
            }

            return new UpdateInfo(
                    tag,
                    remoteVersion,
                    remoteBuild,
                    remoteVersionCode,
                    title,
                    notes,
                    matched.name,
                    matched.url,
                    expectedSize > 0L ? expectedSize : matched.size,
                    HEX64_PATTERN.matcher(expectedSha).matches() ? expectedSha : null,
                    releaseUrl
            );
        } catch (Exception e) {
            FileLog.e("AlfgramUpdater manifest parse failed, falling back", e);
            return null;
        }
    }

    private static String extractSemverOrFallback(String tag, String title, String notes) {
        int[] v = parseSemver(tag);
        if (v != null) return v[0] + "." + v[1] + "." + v[2];
        v = parseSemver(title);
        if (v != null) return v[0] + "." + v[1] + "." + v[2];
        v = parseSemver(notes);
        if (v != null) return v[0] + "." + v[1] + "." + v[2];
        return tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
    }

    private static JSONObject fetchLatestReleaseJson() throws Exception {
        HttpURLConnection conn = openConnection(LATEST_RELEASE_API, "application/vnd.github+json");
        try {
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                return new JSONObject(readStreamLimited(conn.getInputStream(), MAX_JSON_BYTES));
            }
            if (code != HttpURLConnection.HTTP_NOT_FOUND) {
                throw new IOException("GitHub API HTTP " + code);
            }
        } finally {
            conn.disconnect();
        }

        // Fallback if /releases/latest returns 404
        HttpURLConnection listConn = openConnection(RELEASES_LIST_API, "application/vnd.github+json");
        try {
            int code = listConn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("GitHub API HTTP " + code);
            }
            JSONArray arr = new JSONArray(readStreamLimited(listConn.getInputStream(), MAX_JSON_BYTES));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null && !item.optBoolean("draft", false) && !item.optBoolean("prerelease", false)) {
                    return item;
                }
            }
            return null;
        } finally {
            listConn.disconnect();
        }
    }

    private static String fetchText(String url, String accept) throws IOException {
        HttpURLConnection conn = openConnection(url, accept);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            return readStreamLimited(conn.getInputStream(), MAX_JSON_BYTES);
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openConnection(String urlStr, String accept) throws IOException {
        try {
            return openConnectionWithProxy(urlStr, accept, null);
        } catch (IOException directErr) {
            Proxy socks = getOptionalSocksProxy();
            if (socks != null) {
                try {
                    return openConnectionWithProxy(urlStr, accept, socks);
                } catch (IOException proxyErr) {
                    throw directErr;
                }
            }
            throw directErr;
        }
    }

    private static Proxy getOptionalSocksProxy() {
        try {
            if (!SharedConfig.isProxyEnabled() || SharedConfig.currentProxy == null) return null;
            ProxySettings s = SharedConfig.currentProxy.settings;
            if (s == null || s.getType() != ProxySettings.Type.SOCKS5) return null;
            if (s.getAddress() == null || s.getAddress().isEmpty() || s.getPort() <= 0) return null;
            if ((s.getUser() != null && !s.getUser().isEmpty())
                    || (s.getPassword() != null && !s.getPassword().isEmpty())) {
                return null;
            }
            return new Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(s.getAddress(), s.getPort()));
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static HttpURLConnection openConnectionWithProxy(String urlStr, String accept, Proxy proxy) throws IOException {
        String current = urlStr;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            if (!isTrustedDownloadUrl(current)) {
                throw new IOException("Blocked untrusted redirect URL");
            }
            URL url = new URL(current);
            HttpURLConnection conn = (HttpURLConnection) (proxy != null ? url.openConnection(proxy) : url.openConnection());
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "Alfgram-Android/" + BuildConfig.ALFGRAM_VERSION_NAME);

            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                current = new URL(url, location).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static String readStreamLimited(InputStream in, int maxBytes) throws IOException {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = stream.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > maxBytes) {
                    throw new IOException("Response exceeds limit (" + maxBytes + " bytes)");
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    // -------------------------------------------------------------------------
    // Package / signature / hash verification
    // -------------------------------------------------------------------------

    private static long getInstalledVersionCode(Context context) {
        try {
            PackageInfo info = getInstalledPackageInfo(context.getPackageManager(), context.getPackageName(), 0);
            return info != null ? PackageInfoCompat.getLongVersionCode(info) : 0L;
        } catch (Throwable e) {
            return 0L;
        }
    }

    private static String getInstalledAbi(Context context) {
        try {
            String dir = context.getApplicationInfo().nativeLibraryDir;
            if (dir == null) return null;
            String name = new File(dir).getName();
            if ("arm64".equals(name)) return "arm64-v8a";
            if ("arm".equals(name)) return "armeabi-v7a";
            if ("x86_64".equals(name)) return "x86_64";
            if ("x86".equals(name)) return "x86";
        } catch (Throwable ignore) {
        }
        return null;
    }

    @SuppressLint("InlinedApi")
    @SuppressWarnings("deprecation")
    private static boolean verifyApkArchive(Context context, File apkFile) {
        try {
            PackageManager pm = context.getPackageManager();
            int sigFlag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;

            PackageInfo archive = getArchivePackageInfo(pm, apkFile.getAbsolutePath(), sigFlag);
            if (archive == null) return false;
            if (!context.getPackageName().equals(archive.packageName)) return false;

            long archiveCode = PackageInfoCompat.getLongVersionCode(archive);
            long installedCode = getInstalledVersionCode(context);
            if (installedCode > 0L && archiveCode < installedCode) {
                return false;
            }

            PackageInfo installed = getInstalledPackageInfo(pm, context.getPackageName(), sigFlag);
            Set<String> archiveSigners = extractSignerDigests(archive);
            Set<String> installedSigners = extractSignerDigests(installed);
            if (archiveSigners.isEmpty() || installedSigners.isEmpty()) {
                return false;
            }
            return archiveSigners.equals(installedSigners);
        } catch (Throwable e) {
            FileLog.e("AlfgramUpdater verifyApkArchive error", e);
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getArchivePackageInfo(PackageManager pm, String path, int flags) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags));
        }
        return pm.getPackageArchiveInfo(path, flags);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getInstalledPackageInfo(PackageManager pm, String pkg, int flags) throws PackageManager.NameNotFoundException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags));
        }
        return pm.getPackageInfo(pkg, flags);
    }

    @SuppressWarnings("deprecation")
    private static Set<String> extractSignerDigests(PackageInfo info) {
        if (info == null) return Collections.emptySet();
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            SigningInfo si = info.signingInfo;
            if (si != null) {
                sigs = si.getApkContentsSigners();
                if (sigs == null || sigs.length == 0) {
                    sigs = si.getSigningCertificateHistory();
                }
            }
        } else {
            sigs = info.signatures;
        }
        if (sigs == null || sigs.length == 0) return Collections.emptySet();
        Set<String> digests = new HashSet<>();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature sig : sigs) {
                if (sig != null) {
                    md.reset();
                    digests.add(bytesToHex(md.digest(sig.toByteArray())));
                }
            }
        } catch (Exception e) {
            return Collections.emptySet();
        }
        return digests;
    }

    private static String sha256File(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return bytesToHex(md.digest());
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }

    private static boolean isActivityUsable(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static void dismissQuietly(AlertDialog dialog) {
        if (dialog == null) return;
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Throwable ignore) {
        }
    }

    private static void showToastOrBulletin(Activity activity, String text) {
        if (!isActivityUsable(activity) || text == null || text.isEmpty()) return;
        try {
            BaseFragment fragment = LaunchActivity.getLastFragment();
            if (fragment != null) {
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.chats_infotip, text).show();
                return;
            }
        } catch (Throwable ignore) {
        }
        try {
            Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignore) {
        }
    }

    private static final class CancelledException extends RuntimeException {}
}
