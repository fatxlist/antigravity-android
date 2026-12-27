package com.agy.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.ProgressBar;
import android.widget.Toast;

import com.agy.runtime.RuntimeConfig;
import com.agy.util.IoUtil;
import com.agy.util.Sha256;
import com.agy.util.UriDispatcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Passive GitHub Release update checker targeting {@code fatxlist/antigravity-android}.
 * Runs at most once every 24 hours after UI ready and respects skipped versions.
 */
public final class UpdateChecker {

    private static final String TAG = "UpdateChecker";
    private static final String RELEASES_API_URL =
            "https://api.github.com/repos/fatxlist/antigravity-android/releases/latest";
    private static final String RELEASES_PAGE_URL =
            "https://github.com/fatxlist/antigravity-android/releases";
    private static final String PREFS_NAME = "agy_update_checker";
    private static final String KEY_LAST_CHECK_MS = "last_check_ms";
    private static final String KEY_SKIPPED_TAG = "skipped_tag";
    private static final long AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final int OTA_READ_TIMEOUT_MS = 30000;
    private static final long MAX_OTA_APK_BYTES = 512L * 1024L * 1024L;
    private static final long MAX_CHECKSUM_BYTES = 256L * 1024L;
    private static final long STALE_APK_MAX_AGE_MS = 24L * 60L * 60L * 1000L;
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean OTA_IN_FLIGHT = new AtomicBoolean(false);
    private static final Pattern HTML_COMMENT_RE = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern MD_LINK_RE = Pattern.compile("!?\\[([^\\]]+)\\]\\([^)]+\\)");
    private static final Pattern HEX64_RE = Pattern.compile("(?<![0-9a-fA-F])([0-9a-fA-F]{64})(?![0-9a-fA-F])");
    private static final Pattern LABELED_SHA256_RE = Pattern.compile(
            "(?i)sha-?256\\s*[:=]?\\s*([0-9a-f]{64})(?![0-9a-f])");

    private UpdateChecker() {
    }

    /** Performs a background GitHub release check at most once per 24 hours. */
    public static void checkSilentlyIfDue(final Activity activity) {
        if (activity == null) {
            return;
        }
        final Context appCtx = activity.getApplicationContext();
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long last = prefs.getLong(KEY_LAST_CHECK_MS, 0L);
        if ((now - last) < AUTO_CHECK_INTERVAL_MS) {
            return;
        }
        startCheck(activity, false);
    }

    private static void startCheck(final Activity activity, final boolean interactive) {
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        final Context appCtx = activity.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply();

                    JSONObject release = fetchLatestRelease();
                    if (release == null || release.optBoolean("draft", false)
                            || release.optBoolean("prerelease", false)) {
                        notifyUpToDateIfInteractive(activity, interactive);
                        return;
                    }
                    final String tag = release.optString("tag_name", "").trim();
                    if (tag.isEmpty()) {
                        notifyUpToDateIfInteractive(activity, interactive);
                        return;
                    }
                    if (!interactive) {
                        String skipped = prefs.getString(KEY_SKIPPED_TAG, "");
                        if (tag.equalsIgnoreCase(skipped)) {
                            return;
                        }
                    }
                    if (compareSemver(tag, RuntimeConfig.APP_VERSION_NAME) <= 0) {
                        notifyUpToDateIfInteractive(activity, interactive);
                        return;
                    }
                    final String apkUrl = pickApkAssetUrl(release);
                    final String apkName = pickApkAssetName(release);
                    final String releaseUrl = pickReleasePageUrl(release);
                    final String notes = release.optString("body", "").trim();
                    final String inlineSha256 = extractAssetSha256(release, apkName);
                    final String checksumUrl = inlineSha256 == null ? pickChecksumAssetUrl(release, apkName) : null;
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override
                        public void run() {
                            showUpdateDialog(activity, tag, notes, apkUrl, apkName, releaseUrl, inlineSha256, checksumUrl);
                        }
                    });
                } catch (Exception e) {
                    Log.d(TAG, "update check skipped: " + e.getMessage());
                    if (interactive) {
                        new Handler(Looper.getMainLooper()).post(new Runnable() {
                            @Override
                            public void run() {
                                if (!activity.isFinishing() && !activity.isDestroyed()) {
                                    Toast.makeText(activity, "Could not check for updates", Toast.LENGTH_SHORT).show();
                                }
                            }
                        });
                    }
                } finally {
                    IN_FLIGHT.set(false);
                }
            }
        }, "agy-update-check");
        t.setDaemon(true);
        t.start();
    }

    private static void notifyUpToDateIfInteractive(final Activity activity, boolean interactive) {
        if (!interactive) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (!activity.isFinishing() && !activity.isDestroyed()) {
                    Toast.makeText(activity,
                            "Antigravity v" + RuntimeConfig.APP_VERSION_NAME + " is up to date",
                            Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    private static JSONObject fetchLatestRelease() throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(RELEASES_API_URL).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setUseCaches(false);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "Antigravity-Android/" + RuntimeConfig.APP_VERSION_NAME);
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                byte[] bytes = readBoundedBytes(in, 1024 * 1024);
                return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            }
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] readBoundedBytes(InputStream in, int maxBytes) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new java.io.IOException("Release metadata exceeded " + maxBytes + " bytes");
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static void showUpdateDialog(final Activity activity, final String tag,
                                         String notes, final String apkOrPageUrl,
                                         final String apkName, final String releaseUrl,
                                         final String inlineSha256, final String checksumUrl) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        String summary = extractChangelogPreview(notes, 600);
        String msg = "Installed: v" + RuntimeConfig.APP_VERSION_NAME + "\nAvailable: " + tag
                + (summary.isEmpty() ? "" : "\n\n" + summary);

        boolean hasDirectApk = apkOrPageUrl != null
                && apkOrPageUrl.startsWith("https://")
                && apkOrPageUrl.toLowerCase(Locale.US).endsWith(".apk");
        final String fallbackUrl = (releaseUrl != null && releaseUrl.startsWith("https://"))
                ? releaseUrl
                : RELEASES_PAGE_URL;

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("Update available (" + tag + ")")
                .setMessage(msg);

        if (hasDirectApk) {
            builder.setPositiveButton("Install Update", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    startOtaDownloadAndInstall(activity, tag, apkOrPageUrl, apkName,
                            inlineSha256, checksumUrl, fallbackUrl);
                }
            });
            builder.setNeutralButton("Open Release", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    UriDispatcher.open(activity, fallbackUrl);
                }
            });
            builder.setNegativeButton("Later", null);
        } else {
            builder.setPositiveButton("Open Release", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    UriDispatcher.open(activity, fallbackUrl);
                }
            });
            builder.setNegativeButton("Later", null);
        }
        builder.show();
    }

    private static void startOtaDownloadAndInstall(final Activity activity, final String tag,
                                                   final String apkUrl, final String apkName,
                                                   final String inlineSha256,
                                                   final String checksumUrl,
                                                   final String fallbackUrl) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (!OTA_IN_FLIGHT.compareAndSet(false, true)) {
            Toast.makeText(activity, "Update download already in progress", Toast.LENGTH_SHORT).show();
            return;
        }

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final Handler main = new Handler(Looper.getMainLooper());
        ProgressBar spinner = new ProgressBar(activity);
        int pad = Math.round(16 * activity.getResources().getDisplayMetrics().density);
        spinner.setPadding(pad, pad, pad, pad);

        final AlertDialog progressDialog = new AlertDialog.Builder(activity)
                .setTitle("Downloading update " + tag)
                .setMessage("Downloading and verifying APK signature...")
                .setView(spinner)
                .setCancelable(false)
                .setNegativeButton("Cancel", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        cancelled.set(true);
                    }
                })
                .create();
        progressDialog.show();

        final Context appCtx = activity.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                File tmpFile = null;
                try {
                    String expectedSha = inlineSha256;
                    if (expectedSha == null && checksumUrl != null && checksumUrl.startsWith("https://")) {
                        expectedSha = fetchChecksumSha256(checksumUrl, apkName);
                    }
                    if (!isValidSha256Hex(expectedSha)) {
                        throw new IOException("Release SHA-256 checksum unavailable");
                    }

                    File updatesDir = new File(appCtx.getCacheDir(), "updates");
                    pruneStaleApks(updatesDir, System.currentTimeMillis());
                    if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                        throw new IOException("Cannot prepare update cache directory");
                    }

                    String safeTag = sanitizeTag(tag);
                    File targetApk = new File(updatesDir, "agy-" + safeTag + ".apk");
                    tmpFile = new File(updatesDir, "agy-" + safeTag + ".apk.tmp");
                    if (tmpFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        tmpFile.delete();
                    }

                    downloadHttpsFile(apkUrl, tmpFile, MAX_OTA_APK_BYTES, cancelled);
                    if (cancelled.get()) {
                        if (tmpFile.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            tmpFile.delete();
                        }
                        dismissSafely(main, activity, progressDialog);
                        return;
                    }

                    String actualSha = Sha256.of(tmpFile);
                    if (!expectedSha.equalsIgnoreCase(actualSha)) {
                        throw new IOException("SHA-256 verification failed");
                    }

                    if (targetApk.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        targetApk.delete();
                    }
                    if (!tmpFile.renameTo(targetApk)) {
                        throw new IOException("Failed to finalize update package");
                    }
                    tmpFile = null;

                    final File finalApk = targetApk;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (progressDialog.isShowing()) {
                                progressDialog.dismiss();
                            }
                            if (activity.isFinishing() || activity.isDestroyed() || cancelled.get()) {
                                return;
                            }
                            launchVerifiedApkInstaller(activity, finalApk);
                        }
                    });
                } catch (final Exception e) {
                    if (tmpFile != null && tmpFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        tmpFile.delete();
                    }
                    Log.w(TAG, "OTA update failed: " + e.getMessage());
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (progressDialog.isShowing()) {
                                progressDialog.dismiss();
                            }
                            if (activity.isFinishing() || activity.isDestroyed() || cancelled.get()) {
                                return;
                            }
                            showOtaErrorDialog(activity, e.getMessage(), fallbackUrl);
                        }
                    });
                } finally {
                    OTA_IN_FLIGHT.set(false);
                }
            }
        }, "agy-ota-download");
        t.setDaemon(true);
        t.start();
    }

    private static void dismissSafely(Handler main, final Activity activity, final AlertDialog dialog) {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!activity.isFinishing() && !activity.isDestroyed() && dialog.isShowing()) {
                        dialog.dismiss();
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void launchVerifiedApkInstaller(final Activity activity, File apkFile) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity)
                    .setTitle("Allow app installs")
                    .setMessage("Grant permission to install app updates, then tap Install Update again.")
                    .setPositiveButton("Open Settings", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            try {
                                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + activity.getPackageName()));
                                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                activity.startActivity(intent);
                            } catch (Exception e) {
                                Toast.makeText(activity, "Cannot open install settings", Toast.LENGTH_SHORT).show();
                            }
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        if (!UriDispatcher.installApk(activity, apkFile)) {
            Toast.makeText(activity, "Could not launch package installer", Toast.LENGTH_SHORT).show();
        }
    }

    private static void showOtaErrorDialog(final Activity activity, String reason, final String fallbackUrl) {
        String detail = (reason == null || reason.trim().isEmpty())
                ? "Download or integrity verification failed."
                : reason.trim();
        new AlertDialog.Builder(activity)
                .setTitle("Update failed")
                .setMessage(detail)
                .setPositiveButton("Open in Browser", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        UriDispatcher.open(activity, fallbackUrl);
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private static String fetchChecksumSha256(String checksumUrl, String apkName) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(checksumUrl).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setUseCaches(false);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "Antigravity-Android/" + RuntimeConfig.APP_VERSION_NAME);
        try {
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            return parseChecksumResponse(conn.getInputStream(), apkName);
        } finally {
            conn.disconnect();
        }
    }

    private static String parseChecksumResponse(InputStream stream, String apkName) throws IOException {
        return parseChecksumText(readBoundedUtf8Raw(stream, MAX_CHECKSUM_BYTES), apkName);
    }

    private static String readBoundedUtf8Raw(InputStream stream, long maxBytes) throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream;
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            long total = 0L;
            int n;
            while ((n = in.read(buf)) != -1) {
                int allowed = (int) Math.min((long) n, maxBytes - total);
                if (allowed > 0) {
                    out.write(buf, 0, allowed);
                    total += allowed;
                }
                if (total >= maxBytes) {
                    break;
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void downloadHttpsFile(String fileUrl, File destFile, long maxBytes,
                                          AtomicBoolean cancelled) throws Exception {
        if (fileUrl == null || !fileUrl.startsWith("https://")) {
            throw new IOException("Only HTTPS update URLs are allowed");
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(fileUrl).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(OTA_READ_TIMEOUT_MS);
        conn.setUseCaches(false);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "Antigravity-Android/" + RuntimeConfig.APP_VERSION_NAME);
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }
            URL finalUrl = conn.getURL();
            if (finalUrl != null && !"https".equalsIgnoreCase(finalUrl.getProtocol())) {
                throw new IOException("Redirected to non-HTTPS URL");
            }
            long contentLength = conn.getContentLengthLong();
            if (contentLength > maxBytes) {
                throw new IOException("APK exceeds maximum size limit");
            }
            long total = 0L;
            byte[] buf = new byte[32 * 1024];
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(destFile)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelled.get()) {
                        return;
                    }
                    total += n;
                    if (total > maxBytes) {
                        throw new IOException("APK exceeds maximum size limit");
                    }
                    out.write(buf, 0, n);
                }
                out.flush();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void pruneStaleApks(File dir, long nowMs) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (!f.isFile()) {
                continue;
            }
            String n = f.getName().toLowerCase(Locale.US);
            if ((n.endsWith(".apk") || n.endsWith(".tmp"))
                    && (nowMs - f.lastModified()) > STALE_APK_MAX_AGE_MS) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private static String sanitizeTag(String tag) {
        if (tag == null) {
            return "latest";
        }
        String cleaned = tag.replaceAll("[^0-9A-Za-z._-]", "_");
        return cleaned.isEmpty() ? "latest" : cleaned;
    }

    /** Formats Markdown release notes into a clean plain-text preview bounded by {@code maxChars}. */
    public static String extractChangelogPreview(String markdownBody, int maxChars) {
        if (markdownBody == null || maxChars <= 0) {
            return "";
        }
        String text = markdownBody.replace("\r\n", "\n").replace('\r', '\n');
        text = HTML_COMMENT_RE.matcher(text).replaceAll("");
        text = MD_LINK_RE.matcher(text).replaceAll("$1");

        StringBuilder out = new StringBuilder();
        String[] lines = text.split("\n", -1);
        int blankRun = 0;
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.startsWith("```") || line.startsWith("~~~")) {
                continue;
            }
            if (line.isEmpty()) {
                blankRun++;
                if (out.length() > 0 && blankRun == 1) {
                    out.append('\n');
                }
                continue;
            }
            blankRun = 0;
            // Strip leading Markdown heading markers
            int h = 0;
            while (h < line.length() && line.charAt(h) == '#') {
                h++;
            }
            if (h > 0 && h < line.length() && Character.isWhitespace(line.charAt(h))) {
                line = line.substring(h).trim();
            } else if (line.startsWith("- ") || line.startsWith("* ") || line.startsWith("+ ")) {
                line = "• " + line.substring(2).trim();
            }
            line = stripInlineEmphasis(line);
            if (line.isEmpty()) {
                continue;
            }
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(line);
        }

        String cleaned = out.toString().replaceAll("\\n{3,}", "\n\n").trim();
        if (cleaned.length() <= maxChars) {
            return cleaned;
        }
        int limit = Math.max(1, maxChars - 1);
        String slice = cleaned.substring(0, limit);
        int lastSpace = Math.max(slice.lastIndexOf('\n'), slice.lastIndexOf(' '));
        if (lastSpace > (limit * 2) / 3) {
            slice = slice.substring(0, lastSpace);
        }
        return slice.trim() + "…";
    }

    private static String stripInlineEmphasis(String line) {
        String s = line.replace("**", "").replace("__", "").replace("`", "");
        s = s.replaceAll("(^|\\s)[*_](?=\\S)", "$1");
        s = s.replaceAll("(?<=\\S)[*_](?=\\s|$|[.,;:!?])", "");
        return s.trim();
    }

    /** Extracts a validated lowercase 64-hex SHA-256 for {@code apkName} from release metadata/notes. */
    public static String extractAssetSha256(JSONObject release, String apkName) {
        if (release == null) {
            return null;
        }
        String targetName = (apkName != null && !apkName.trim().isEmpty())
                ? apkName.trim()
                : pickApkAssetName(release);

        JSONArray assets = release.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) {
                    continue;
                }
                String name = asset.optString("name", "").trim();
                boolean matched = !targetName.isEmpty()
                        ? name.equalsIgnoreCase(targetName)
                        : name.toLowerCase(Locale.US).endsWith(".apk");
                if (!matched) {
                    continue;
                }
                String digest = asset.optString("digest", "").trim();
                if (digest.toLowerCase(Locale.US).startsWith("sha256:")) {
                    String hex = digest.substring("sha256:".length()).trim().toLowerCase(Locale.US);
                    if (isValidSha256Hex(hex)) {
                        return hex;
                    }
                }
            }
        }

        String body = release.optString("body", "");
        if (!body.isEmpty()) {
            String fromBody = parseChecksumText(body, targetName);
            if (fromBody != null) {
                return fromBody;
            }
            Matcher labeled = LABELED_SHA256_RE.matcher(body);
            if (labeled.find()) {
                return labeled.group(1).toLowerCase(Locale.US);
            }
        }
        return null;
    }

    /** Parses a checksum text block or release body for a 64-hex SHA-256 matching {@code apkName}. */
    public static String parseChecksumText(String body, String apkName) {
        if (body == null || body.trim().isEmpty()) {
            return null;
        }
        String target = apkName != null ? apkName.trim().toLowerCase(Locale.US) : "";
        String[] lines = body.replace("\r\n", "\n").split("\n");
        if (!target.isEmpty()) {
            for (String line : lines) {
                if (line.toLowerCase(Locale.US).contains(target)) {
                    Matcher m = HEX64_RE.matcher(line);
                    if (m.find()) {
                        return m.group(1).toLowerCase(Locale.US);
                    }
                }
            }
        }
        String trimmed = body.trim();
        Matcher bare = HEX64_RE.matcher(trimmed);
        if (bare.find() && lines.length <= 2 && trimmed.length() <= 256) {
            return bare.group(1).toLowerCase(Locale.US);
        }
        return null;
    }

    /** Picks a matching {@code .sha256} or {@code checksums} asset URL for {@code apkName}. */
    public static String pickChecksumAssetUrl(JSONObject release, String apkName) {
        if (release == null) {
            return null;
        }
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) {
            return null;
        }
        String target = apkName != null ? apkName.trim().toLowerCase(Locale.US) : "";
        String exactMatch = null;
        String anyShaAsset = null;
        String manifestAsset = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) {
                continue;
            }
            String name = asset.optString("name", "").trim().toLowerCase(Locale.US);
            String url = asset.optString("browser_download_url", "").trim();
            if (!url.startsWith("https://") || name.isEmpty()) {
                continue;
            }
            if (!target.isEmpty() && (name.equals(target + ".sha256") || name.equals(target + ".sha256sum"))) {
                exactMatch = url;
                break;
            }
            if (anyShaAsset == null && (name.endsWith(".sha256") || name.endsWith(".sha256sum"))) {
                anyShaAsset = url;
            }
            if (manifestAsset == null && (name.equals("checksums.txt")
                    || name.equals("sha256sums") || name.equals("sha256sums.txt"))) {
                manifestAsset = url;
            }
        }
        if (exactMatch != null) {
            return exactMatch;
        }
        return anyShaAsset != null ? anyShaAsset : manifestAsset;
    }

    private static boolean isValidSha256Hex(String s) {
        if (s == null || s.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** Returns the primary release APK asset filename, or empty string if absent. */
    public static String pickApkAssetName(JSONObject releaseJson) {
        if (releaseJson == null) {
            return "";
        }
        JSONArray assets = releaseJson.optJSONArray("assets");
        if (assets == null) {
            return "";
        }
        String fallback = "";
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) {
                continue;
            }
            String name = asset.optString("name", "").trim();
            String lower = name.toLowerCase(Locale.US);
            String url = asset.optString("browser_download_url", "").trim();
            if (!url.startsWith("https://") || !lower.endsWith(".apk")) {
                continue;
            }
            if ("antigravity.apk".equals(lower)) {
                return name;
            }
            if (fallback.isEmpty()) {
                fallback = name;
            }
        }
        return fallback;
    }

    private static String pickReleasePageUrl(JSONObject releaseJson) {
        if (releaseJson == null) {
            return RELEASES_PAGE_URL;
        }
        String htmlUrl = releaseJson.optString("html_url", "").trim();
        return htmlUrl.startsWith("https://") ? htmlUrl : RELEASES_PAGE_URL;
    }

    /** Compares dotted numeric version strings (ignoring leading 'v' and pre-release suffixes). */
    public static int compareSemver(String a, String b) {
        int[] pa = parseVersionParts(a);
        int[] pb = parseVersionParts(b);
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) {
                return va < vb ? -1 : 1;
            }
        }
        return 0;
    }

    private static int[] parseVersionParts(String raw) {
        if (raw == null) {
            return new int[0];
        }
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1);
        }
        int dash = s.indexOf('-');
        if (dash >= 0) {
            s = s.substring(0, dash);
        }
        if (s.isEmpty()) {
            return new int[0];
        }
        String[] segs = s.split("\\.");
        int[] out = new int[segs.length];
        for (int i = 0; i < segs.length; i++) {
            String digits = segs[i].replaceAll("[^0-9]", "");
            try {
                out[i] = digits.isEmpty() ? 0 : Integer.parseInt(digits);
            } catch (NumberFormatException ignored) {
                out[i] = 0;
            }
        }
        return out;
    }

    /** Picks the primary {@code .apk} release asset download URL, falling back to {@code html_url}. */
    public static String pickApkAssetUrl(JSONObject releaseJson) {
        if (releaseJson == null) {
            return RELEASES_PAGE_URL;
        }
        JSONArray assets = releaseJson.optJSONArray("assets");
        String fallbackApk = null;
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) {
                    continue;
                }
                String name = asset.optString("name", "").toLowerCase(Locale.US);
                String url = asset.optString("browser_download_url", "").trim();
                if (!url.startsWith("https://") || !name.endsWith(".apk")) {
                    continue;
                }
                if ("antigravity.apk".equals(name)) {
                    return url;
                }
                if (fallbackApk == null) {
                    fallbackApk = url;
                }
            }
        }
        if (fallbackApk != null) {
            return fallbackApk;
        }
        String htmlUrl = releaseJson.optString("html_url", "").trim();
        return htmlUrl.startsWith("https://") ? htmlUrl : RELEASES_PAGE_URL;
    }
}
