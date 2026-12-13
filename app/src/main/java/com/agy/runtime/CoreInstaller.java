package com.agy.runtime;

import android.content.Context;
import android.content.res.AssetManager;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import com.agy.install.EnvInstaller;
import com.agy.util.AssetUnpacker;
import com.agy.util.FileModeUtil;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

/** Phase 1: extract + verify the core runtime and the web UI (fail-closed). */
public final class CoreInstaller {

    private static final String TAG = "CoreInstaller";
    private static final String OVERLAY_VERSION_MARKER = ".agy-overlay-ver";
    private static final Object INSTALL_LOCK = new Object();
    private static volatile String cachedAssetManifestHash;
    private static volatile long cachedLastUpdateTime = -1L;

    private CoreInstaller() {
    }

    public static void installCore(RuntimeManager rm) {
        synchronized (INSTALL_LOCK) {
            installCoreLocked(rm);
        }
    }

    private static void installCoreLocked(RuntimeManager rm) {
        Context ctx = rm.appContext();
        File runtimeDir = rm.getRuntimeDir();
        String expectedHash = getAssetManifestHash(ctx);
        boolean upToDate = isRuntimeUpToDate(rm, expectedHash);
        boolean webUpToDate = isWebExtracted(rm);

        Thread webUnpackThread = null;
        final Throwable[] webUnpackError = new Throwable[1];
        if (!upToDate && !webUpToDate) {
            webUnpackThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        unpackWeb(ctx, rm);
                    } catch (Throwable t) {
                        webUnpackError[0] = t;
                    }
                }
            }, "AgyWebUnpack");
            webUnpackThread.start();
        }

        if (!upToDate) {
            Log.i(TAG, "extracting assets/runtime (first launch or runtime update)");
            boolean unpackedByManifest;
            try {
                wipe(rm, runtimeDir);
                unpackedByManifest = AssetUnpacker.unpackByManifest(
                        ctx.getAssets(), RuntimePaths.RUNTIME_ASSET, RuntimePaths.MANIFEST_ASSET, runtimeDir, true);
                if (!unpackedByManifest) {
                    AssetUnpacker.unpackTree(ctx.getAssets(), RuntimePaths.RUNTIME_ASSET, runtimeDir);
                }
            } catch (IOException e) {
                joinWebUnpackQuietly(webUnpackThread);
                throw new IllegalStateException(
                        "cannot unpack assets/runtime into " + runtimeDir
                                + ": " + e.getMessage(), e);
            }
            FileModeUtil.recursiveSetReadableExecutable(rm.getBinDir());
            FileModeUtil.recursiveSetReadableExecutable(rm.getLibDir());
            if (!unpackedByManifest) {
                String manifestError = ManifestVerifier.verifyError(ctx, runtimeDir);
                if (manifestError != null) {
                    joinWebUnpackQuietly(webUnpackThread);
                    throw new IllegalStateException(
                            "runtime integrity check failed: " + manifestError);
                }
            }
            writeMarker(rm.getRuntimeDir(), RuntimePaths.RUNTIME_MARKER, expectedHash);
        } else {
            Log.i(TAG, "runtime up to date (manifest hash matched); skipping extract");
        }

        if (webUnpackThread != null) {
            try {
                webUnpackThread.join();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted unpacking assets/web", ie);
            }
            if (webUnpackError[0] != null) {
                if (webUnpackError[0] instanceof RuntimeException) {
                    throw (RuntimeException) webUnpackError[0];
                }
                throw new IllegalStateException(
                        "cannot unpack assets/web into " + rm.getWebDir()
                                + ": " + webUnpackError[0].getMessage(), webUnpackError[0]);
            }
        } else if (!webUpToDate) {
            unpackWeb(ctx, rm);
        }

        // Exec bits are set once at extraction (and on every generated bridge), so
        // no recursive chmod is needed on a warm launch.
        rm.writeNetworkConfig();
        rm.startNetworkMonitor();

        final boolean envInstalled = EnvInstaller.isInstalled(ctx);
        if (upToDate && webUpToDate && isWarmLaunchFastPathReady(
                rm.getAppDataDir(), rm.getBinDir(), envInstalled)) {
            Thread postInit = new Thread(new Runnable() {
                @Override
                public void run() {
                    runPostInstallSync(ctx, rm, envInstalled);
                }
            }, "CoreWarmPostInit");
            postInit.setDaemon(true);
            postInit.start();
        } else {
            runPostInstallSync(ctx, rm, envInstalled);
        }
    }

    /** Pure-JVM testable check for whether warm launch can defer onboarding and bridge refresh. */
    public static boolean isWarmLaunchFastPathReady(File appDataDir, File binDir, boolean envInstalled) {
        if (appDataDir == null || binDir == null) {
            return false;
        }
        if (!new File(appDataDir, "jetski_state.pbtxt").isFile()
                || !new File(appDataDir, "antigravity_state.pbtxt").isFile()) {
            return false;
        }
        if (!new File(binDir, "bash").isFile()
                || !new File(binDir, "xdg-open").isFile()) {
            return false;
        }
        return !envInstalled || new File(binDir, ".agy-bridges").isFile();
    }

    private static void unpackWeb(Context ctx, RuntimeManager rm) {
        try {
            if (!AssetUnpacker.unpackByManifest(
                    ctx.getAssets(), RuntimePaths.WEB_ASSET, RuntimePaths.WEB_MANIFEST_ASSET, rm.getWebDir(), false)) {
                AssetUnpacker.unpackTree(ctx.getAssets(), RuntimePaths.WEB_ASSET, rm.getWebDir());
            }
            String[] legacyWebFiles = {
                "generated/main.js",
                "generated/patches/context_meter.js",
                "generated/patches/global_search.js"
            };
            for (String rel : legacyWebFiles) {
                File legacyFile = new File(rm.getWebDir(), rel);
                if (legacyFile.isFile()) {
                    try {
                        if (legacyFile.delete()) {
                            Log.i(TAG, "removed legacy web/" + rel);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            writeMarker(rm.getWebDir(), RuntimePaths.WEB_MARKER);
            final File cacheDir = ctx.getCacheDir();
            if (cacheDir != null) {
                Thread pruneThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        pruneStaleWebViewHttpCache(cacheDir);
                    }
                }, "AgyWebCachePrune");
                pruneThread.setDaemon(true);
                pruneThread.start();
            }
        } catch (IOException e) {
            throw new IllegalStateException(
                    "cannot unpack assets/web into " + rm.getWebDir()
                            + ": " + e.getMessage(), e);
        }
    }

    /** Removes stale Chromium WebView HTTP/V8 code cache on web asset upgrade. */
    public static boolean pruneStaleWebViewHttpCache(File cacheDir) {
        if (cacheDir == null) {
            return false;
        }
        File httpCache = new File(cacheDir, "WebView/Default/HTTP Cache");
        if (!httpCache.exists()) {
            return false;
        }
        return deleteRecursivelyQuietly(httpCache);
    }

    private static boolean deleteRecursivelyQuietly(File target) {
        if (target == null || !target.exists()) {
            return false;
        }
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursivelyQuietly(child);
                }
            }
        }
        return target.delete();
    }

    private static void joinWebUnpackQuietly(Thread t) {
        if (t == null) {
            return;
        }
        try {
            t.join();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void runPostInstallSync(Context ctx, RuntimeManager rm, boolean envInstalled) {
        OnboardingSeeder.seed(ctx, rm.getAppDataDir(), rm.getProjectsDir());
        syncBuiltinPluginOverlays(ctx, rm.getAppDataDir());
        // Always ensure fallback shells, open-url shims, and (when installed) Bionic
        // bridges are present without running duplicate passes on warm launches.
        if (envInstalled) {
            ShellBridgeInstaller.installIfStale(rm);
        } else {
            ShellBridgeInstaller.installFallbackBridges(rm.getBinDir(), ctx);
            ShellBridgeInstaller.installOpenUrlShims(rm.getBinDir(), ctx);
        }
    }

    public static boolean isOverlayUpToDate(File targetDir, String expectedVersion) {
        if (targetDir == null || expectedVersion == null || expectedVersion.isEmpty()) {
            return false;
        }
        File marker = new File(targetDir, OVERLAY_VERSION_MARKER);
        if (!marker.isFile()) {
            return false;
        }
        try (InputStream in = new FileInputStream(marker)) {
            if (!expectedVersion.equals(com.agy.util.IoUtil.readAll(in, "UTF-8").trim())) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        File sentinel = new File(targetDir, "sidecars/swarm_board/app.js");
        return sentinel.isFile() && sentinel.lastModified() <= marker.lastModified() + 2000L;
    }

    /**
     * Non-destructively overlays bundled mobile UI patches onto already-extracted
     * builtin plugins (for example {@code builtin/plugins/swarm}), preserving other
     * files in the target tree (such as {@code main.mjs} and {@code sidecar.json}).
     */
    public static void syncBuiltinPluginOverlays(Context context, File appDataDir) {
        if (context == null || appDataDir == null) {
            return;
        }
        File swarmTarget = new File(appDataDir, "builtin/plugins/swarm");
        if (!swarmTarget.isDirectory()) {
            return;
        }
        String expectedVersion = RuntimeConfig.APP_VERSION_CODE + ":" + RuntimeConfig.CORE_VERSION;
        if (isOverlayUpToDate(swarmTarget, expectedVersion)) {
            return;
        }
        try {
            AssetManager am = context.getAssets();
            if (am == null) {
                return;
            }
            overlayAssetTree(am, RuntimePaths.PLUGINS_ASSET + "/swarm", swarmTarget);
            writeMarker(swarmTarget, OVERLAY_VERSION_MARKER, expectedVersion);
        } catch (IOException e) {
            Log.w(TAG, "syncBuiltinPluginOverlays skipped for swarm: " + e.getMessage());
        }
    }

    private static void overlayAssetTree(AssetManager am, String assetPath, File target)
            throws IOException {
        String[] entries = am.list(assetPath);
        if (entries == null || entries.length == 0) {
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("mkdir failed: " + parent);
            }
            try (InputStream in = am.open(assetPath);
                 FileOutputStream out = new FileOutputStream(target)) {
                com.agy.util.IoUtil.pipe(in, out);
            }
            return;
        }
        if (!target.exists() && !target.mkdirs()) {
            throw new IOException("mkdir failed: " + target);
        }
        for (String name : entries) {
            if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                continue;
            }
            overlayAssetTree(am, assetPath + "/" + name, new File(target, name));
        }
    }

    /** Pure-JVM helper mirroring non-destructive directory overlay semantics for tests. */
    public static int overlayDirectory(File srcDir, File dstDir) throws IOException {
        if (srcDir == null || !srcDir.isDirectory() || dstDir == null) {
            return 0;
        }
        if (!dstDir.exists() && !dstDir.mkdirs()) {
            throw new IOException("mkdir failed: " + dstDir);
        }
        int copied = 0;
        File[] children = srcDir.listFiles();
        if (children == null) {
            return 0;
        }
        for (File child : children) {
            String name = child.getName();
            File target = new File(dstDir, name);
            if (child.isDirectory()) {
                copied += overlayDirectory(child, target);
            } else if (child.isFile()) {
                try (InputStream in = new FileInputStream(child);
                     FileOutputStream out = new FileOutputStream(target)) {
                    com.agy.util.IoUtil.pipe(in, out);
                }
                copied++;
            }
        }
        return copied;
    }

    private static boolean isRuntimeUpToDate(RuntimeManager rm, String expectedHash) {
        if (expectedHash == null || expectedHash.isEmpty()) {
            return false;
        }
        File marker = new File(rm.getRuntimeDir(), RuntimePaths.RUNTIME_MARKER);
        File core = new File(rm.getBinDir(), RuntimePaths.CORE_NAME);
        File loader = new File(rm.getBinDir(), RuntimePaths.LOADER_NAME);
        File lseCompat = new File(rm.getLibDir(), "liblse_compat.so");
        if (!marker.isFile() || !core.isFile() || !loader.isFile() || !lseCompat.isFile()) {
            return false;
        }
        try (java.io.FileInputStream in = new java.io.FileInputStream(marker)) {
            String actual = com.agy.util.IoUtil.readAll(in, "UTF-8").trim();
            return expectedHash.equals(actual);
        } catch (Exception e) {
            return false;
        }
    }

    private static String getAssetManifestHash(Context ctx) {
        String cached = cachedAssetManifestHash;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        try (java.io.InputStream in = ctx.getAssets().open(RuntimePaths.MANIFEST_ASSET)) {
            String hash = com.agy.util.Sha256.of(in);
            if (hash != null && !hash.isEmpty()) {
                cachedAssetManifestHash = hash;
            }
            return hash;
        } catch (Exception e) {
            Log.w(TAG, "cannot hash asset manifest: " + e.getMessage());
            return "";
        }
    }

    private static long getLastUpdateTime(Context ctx) {
        long cached = cachedLastUpdateTime;
        if (cached >= 0L) {
            return cached;
        }
        try {
            long t = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
            cachedLastUpdateTime = t;
            return t;
        } catch (Exception ignored) {
            return -1L;
        }
    }

    public static boolean isWebExtracted(RuntimeManager rm) {
        if (rm == null) {
            return false;
        }
        File marker = new File(rm.getWebDir(), RuntimePaths.WEB_MARKER);
        if (!marker.isFile() || !new File(rm.getWebDir(), "generated/main/main-00.js").isFile()) {
            return false;
        }
        long lastUpdate = getLastUpdateTime(rm.appContext());
        if (lastUpdate >= 0L && marker.lastModified() < lastUpdate) {
            Log.i(TAG, "APK updated; refreshing assets/web");
            return false;
        }
        return true;
    }

    private static void writeMarker(File dir, String name) {
        writeMarker(dir, name, "1");
    }

    private static void writeMarker(File dir, String name, String content) {
        try {
            com.agy.util.AtomicFileWriter.writeText(new File(dir, name), content + "\n");
        } catch (Exception e) {
            Log.w(TAG, "cannot write marker " + name + ": " + e.getMessage());
        }
    }

    private static void wipe(RuntimeManager rm, File dir) throws IOException {
        wipeDirectory(rm.appContext().getFilesDir(), dir);
    }

    /**
     * Recursively deletes {@code dir} under {@code filesDir} without following symlinks.
     * Unlinks dangling symlinks instead of skipping them via {@link File#exists()}.
     */
    public static void wipeDirectory(File filesDir, File dir) throws IOException {
        if (filesDir == null || dir == null) {
            return;
        }
        String filesPath = filesDir.getCanonicalPath();
        String geminiPath = new File(filesDir, RuntimePaths.GEMINI_DIR).getCanonicalPath();
        wipeDirectoryRecursive(filesPath, geminiPath, dir);
    }

    private static void wipeDirectoryRecursive(String filesPath, String geminiPath, File dir) throws IOException {
        boolean symlink = isSymlink(dir);
        assertSafeToWipe(filesPath, geminiPath, dir, symlink);
        if (symlink) {
            if (!dir.delete()) {
                throw new IOException("cannot delete " + dir);
            }
            return;
        }
        if (!dir.exists()) {
            return;
        }
        if (dir.isDirectory()) {
            File[] children = dir.listFiles();
            if (children != null) {
                for (File child : children) {
                    wipeDirectoryRecursive(filesPath, geminiPath, child);
                }
            }
        }
        if (!dir.delete()) {
            throw new IOException("cannot delete " + dir);
        }
    }

    private static boolean isSymlink(File file) {
        if (file == null) {
            return false;
        }
        try {
            StructStat st = Os.lstat(file.getAbsolutePath());
            if (st != null) {
                return OsConstants.S_ISLNK(st.st_mode);
            }
        } catch (Throwable ignored) {
        }
        try {
            return Files.isSymbolicLink(file.toPath());
        } catch (Throwable ignored) {
        }
        try {
            File parent = file.getParentFile();
            File canonParent = parent != null ? parent.getCanonicalFile() : null;
            File expected = canonParent != null ? new File(canonParent, file.getName()) : file;
            return !expected.getCanonicalFile().equals(expected.getAbsoluteFile());
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * Hard safety net: only regenerable state may be wiped. Refuses the app
     * files dir itself, the {@code $HOME/.gemini} user data, any ancestor of it,
     * and anything outside {@code getFilesDir()}.
     */
    private static void assertSafeToWipe(String filesPath, String geminiPath, File dir, boolean isSymlink) throws IOException {
        String target;
        if (isSymlink) {
            File parent = dir.getParentFile();
            String name = dir.getName();
            if (parent == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                throw new IOException("refusing to wipe invalid symlink: " + dir);
            }
            target = new File(parent.getCanonicalFile(), name).getPath();
        } else {
            target = dir.getCanonicalPath();
        }
        if (!target.startsWith(filesPath + File.separator)) {
            throw new IOException("refusing to wipe outside filesDir: " + dir);
        }
        if (target.equals(geminiPath)
                || target.startsWith(geminiPath + File.separator)
                || geminiPath.startsWith(target + File.separator)) {
            throw new IOException("refusing to wipe user data under .gemini: " + dir);
        }
    }
}
