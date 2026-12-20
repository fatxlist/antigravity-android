package com.agy.core;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.util.Log;

import com.agy.runtime.RuntimeManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;

/** Builds the environment for the glibc core child process. */
public final class CoreEnvironment {

    private static final String TAG = "CoreEnvironment";
    public static final String PREFS = "agy_prefs";
    public static final String KEY_SIDECARS_ENABLED = "enable_sidecars";
    private static final long SIDECAR_MIN_RAM_BYTES = 4200L * 1024L * 1024L;
    private static volatile CpuFeatures cachedCpuFeatures;
    private static volatile boolean cachedMemResolved = false;
    private static volatile boolean cachedLowRam = false;
    private static volatile long cachedTotalMem = 0L;
    private static volatile boolean forceSafeArmGodebug;

    public static final class CpuFeatures {
        public final boolean hasAes;
        public final boolean hasPmull;
        public final boolean hasSha1;
        public final boolean hasSha2;
        public final boolean hasAtomics;
        public final boolean isMt676x;
        public final boolean is64Bit;

        public CpuFeatures(boolean hasAes, boolean hasPmull, boolean hasSha1,
                           boolean hasSha2, boolean hasAtomics, boolean isMt676x, boolean is64Bit) {
            this.hasAes = hasAes;
            this.hasPmull = hasPmull;
            this.hasSha1 = hasSha1;
            this.hasSha2 = hasSha2;
            this.hasAtomics = hasAtomics;
            this.isMt676x = isMt676x;
            this.is64Bit = is64Bit;
        }
    }

    private CoreEnvironment() {
    }

    public static void apply(RuntimeManager rm, ProcessBuilder pb) {
        File files = rm.appContext().getFilesDir();
        File bin = rm.getBinDir();
        Map<String, String> env = pb.environment();
        // HOME is the app files dir and never a temp dir; it is stable across
        // builds so the core always finds $HOME/.gemini (token, config, chats).
        env.put("HOME", files.getAbsolutePath());
        env.put("TMPDIR", rm.appContext().getCacheDir().getAbsolutePath());
        Log.i(TAG, "core env: HOME=" + files.getAbsolutePath()
                + " appDataDir=" + rm.getAppDataDir().getAbsolutePath()
                + " projectsDir=" + rm.getProjectsDir().getAbsolutePath()
                + " TMPDIR=" + rm.appContext().getCacheDir().getAbsolutePath());
        File prefix = new File(files, com.agy.install.EnvPaths.PREFIX_DIR);
        File prefixCert = new File(prefix, "etc/tls/cert.pem");
        File certFile = prefixCert.isFile() ? prefixCert : rm.getCertFile();
        applyTlsEnv(env, certFile, new File(rm.appContext().getCacheDir(), "agy-ca-bundle.pem"));
        File opensslConf = new File(prefix, "etc/tls/openssl.cnf");
        if (opensslConf.isFile()) {
            env.put("OPENSSL_CONF", opensslConf.getAbsolutePath());
        }
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_ATTR_NOSYSTEM", "1");
        File prefixBin = new File(prefix, "bin");
        String inheritedPath = env.get("PATH");
        // Keep runtime/bin first so glibc language_server resolves Bionic tools
        // (node, python3, git, ...) through their clean LD_LIBRARY_PATH bridges,
        // followed by $PREFIX/bin so newly installed Termux binaries are always on PATH.
        env.put("PATH", bin.getAbsolutePath()
                + ":" + prefixBin.getAbsolutePath()
                + (inheritedPath == null || inheritedPath.isEmpty() ? "" : ":" + inheritedPath));
        // The core's PTY spawner uses $SHELL (or falls back to /bin/bash, which
        // does not exist on Android). Prefer the runtime/bin/bash bridge (which sets
        // Bionic LD_LIBRARY_PATH cleanly), falling back to Android's /system/bin/sh.
        File runtimeBash = new File(bin, "bash");
        if (runtimeBash.isFile() && runtimeBash.canExecute()) {
            env.put("SHELL", runtimeBash.getAbsolutePath());
        } else {
            env.put("SHELL", "/system/bin/sh");
        }
        // PTY children need a terminal type, and the bootstrap prefix ships the
        // terminfo database that resolves it.
        env.put("TERM", "xterm-256color");
        File terminfo = new File(prefix, "share/terminfo");
        if (terminfo.isDirectory()) {
            env.put("TERMINFO", terminfo.getAbsolutePath());
        }
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");

        // Pure-Go resolver keeps DNS independent of Android's missing /etc;
        // asyncpreemptoff=1 avoids Go signal preemption issues under seccomp/QEMU;
        // granular arm64.* flags keep hardware AES/SHA active on ARMv8.0-A chips lacking LSE atomics.
        String godebug = env.get("GODEBUG");
        StringBuilder gdb = new StringBuilder();
        if (godebug != null && !godebug.isEmpty()) {
            gdb.append(godebug).append(',');
        }
        gdb.append("netdns=go");
        CpuFeatures cpu = getCpuFeatures();
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R
                || cpu.isMt676x
                || isSafeArmGodebugFallbackEnabled()) {
            gdb.append(",asyncpreemptoff=1");
        }
        String armFlags = buildArmGodebugFlags(cpu);
        if (!armFlags.isEmpty()) {
            gdb.append(',').append(armFlags);
        }
        env.put("GODEBUG", gdb.toString());

        // Mobile Go runtime tuning: scale memory limit & parallelism with device class.
        long totalMemBytes = queryTotalDeviceMemoryBytes(rm.appContext());
        if (!env.containsKey("GOMEMLIMIT") || env.get("GOMEMLIMIT").isEmpty()) {
            long memMiB = computeGoMemLimitMiB(totalMemBytes);
            env.put("GOMEMLIMIT", memMiB + "MiB");
        }
        if (!env.containsKey("GOGC") || env.get("GOGC").isEmpty()) {
            env.put("GOGC", String.valueOf(computeGoGcPercent(totalMemBytes)));
        }
        if (!env.containsKey("GOMAXPROCS") || env.get("GOMAXPROCS").isEmpty()) {
            env.put("GOMAXPROCS", String.valueOf(computeGoMaxProcs(Runtime.getRuntime().availableProcessors())));
        }
        if (!env.containsKey("MALLOC_ARENA_MAX") || env.get("MALLOC_ARENA_MAX").isEmpty()) {
            env.put("MALLOC_ARENA_MAX", "2");
        }
        if (!env.containsKey("GLIBC_TUNABLES") || env.get("GLIBC_TUNABLES").isEmpty()) {
            env.put("GLIBC_TUNABLES", "glibc.malloc.arena_max=2:glibc.malloc.trim_threshold=131072:glibc.malloc.mmap_threshold=131072:glibc.malloc.tcache_count=32");
        }
        if (!env.containsKey("TCMALLOC_RELEASE_RATE") || env.get("TCMALLOC_RELEASE_RATE").isEmpty()) {
            env.put("TCMALLOC_RELEASE_RATE", "10");
        }
        if (!env.containsKey("TCMALLOC_MAX_TOTAL_THREAD_CACHE_BYTES") || env.get("TCMALLOC_MAX_TOTAL_THREAD_CACHE_BYTES").isEmpty()) {
            env.put("TCMALLOC_MAX_TOTAL_THREAD_CACHE_BYTES", "4194304");
        }
        if (!env.containsKey("NODE_OPTIONS") || env.get("NODE_OPTIONS").isEmpty()) {
            int nodeMaxMb = (totalMemBytes >= 10L * 1024L * 1024L * 1024L) ? 128 : 64;
            env.put("NODE_OPTIONS", "--max-old-space-size=" + nodeMaxMb);
        }
        if (!env.containsKey("UV_THREADPOOL_SIZE") || env.get("UV_THREADPOOL_SIZE").isEmpty()) {
            env.put("UV_THREADPOOL_SIZE", "2");
        }
        if (!env.containsKey("RUST_BACKTRACE") || env.get("RUST_BACKTRACE").isEmpty()) {
            env.put("RUST_BACKTRACE", "0");
        }
        // Emits "ANTIGRAVITY_OPEN_URL: <url>" directly to stdout from language_server
        // so OpenUrlWatcher captures the auth URL and opens the external browser reliably.
        env.put("ANTIGRAVITY_VSCODE_HOST", "1");
        // Configure browser and desktop environment so core OAuth/open tools find the browser
        File xdgOpen = new File(bin, "xdg-open");
        env.put("BROWSER", xdgOpen.getAbsolutePath());
        env.put("DISPLAY", ":0");
        env.put("WAYLAND_DISPLAY", "wayland-0");
        env.put("XDG_CURRENT_DESKTOP", "X-Generic");
        env.put("XDG_DATA_DIRS", rm.getRuntimeDir().getAbsolutePath());
        env.put("XDG_DATA_HOME", new File(files, ".local/share").getAbsolutePath());
        env.put("XDG_CONFIG_HOME", new File(files, ".config").getAbsolutePath());
        env.put("PREFIX", prefix.getAbsolutePath());
        env.put("AGY_GATEWAY_PORT", String.valueOf(com.agy.gateway.SystemGatewayServer.getActivePort()));
        env.put("AGY_GATEWAY_TOKEN_FILE", new File(files, "logs/gateway.token").getAbsolutePath());
        env.put("AGY_CORE_STATE_FILE", new File(files, CoreProcessSupervisor.CORE_STATE_REL_PATH).getAbsolutePath());
        String cloudProxyEndpoint = CloudProxySupervisor.getActiveEndpointUrl();
        if (cloudProxyEndpoint != null) {
            env.put("CLOUD_CODE_URL", cloudProxyEndpoint);
        } else {
            env.remove("CLOUD_CODE_URL");
        }
        // The glibc loader resolves libraries via --library-path; keep bionic's out of the way.
        env.remove("LD_LIBRARY_PATH");
        // Do NOT export LD_PRELOAD into the process environment!
        // liblse_compat.so is a GLIBC library; exporting it in env causes Bionic's
        // dynamic linker to crash when executing /system/bin/sh (xdg-open, bridges, termux).
        // RuntimeManager.coreCommand() already preloads it into language_server via the
        // glibc loader's CLI argument: --preload <path>/liblse_compat.so.
        env.remove("LD_PRELOAD");
    }

    /**
     * Points TLS-aware tools at {@code baseCert}, or at a merged bundle combining {@code baseCert}
     * with {@code NODE_EXTRA_CA_CERTS} / {@code REQUESTS_CA_BUNDLE} when either is set to an existing file.
     */
    public static void applyTlsEnv(Map<String, String> env, File baseCert, File mergedOut) {
        if (env == null || baseCert == null) {
            return;
        }
        String bundlePath = baseCert.getAbsolutePath();
        String extraNode = env.get("NODE_EXTRA_CA_CERTS");
        String extraReq = env.get("REQUESTS_CA_BUNDLE");
        File fNode = (extraNode != null && !extraNode.isEmpty()) ? new File(extraNode) : null;
        File fReq = (extraReq != null && !extraReq.isEmpty()) ? new File(extraReq) : null;
        if (fNode != null && (!fNode.isFile() || fNode.equals(baseCert))) fNode = null;
        if (fReq != null && (!fReq.isFile() || fReq.equals(baseCert) || fReq.equals(fNode))) fReq = null;

        if ((fNode != null || fReq != null) && mergedOut != null && baseCert.isFile()) {
            try {
                File parent = mergedOut.getParentFile();
                if (parent != null && !parent.isDirectory()) parent.mkdirs();
                File tmp = new File(mergedOut.getAbsolutePath() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    appendFile(baseCert, out);
                    if (fNode != null) {
                        out.write('\n');
                        appendFile(fNode, out);
                    }
                    if (fReq != null) {
                        out.write('\n');
                        appendFile(fReq, out);
                    }
                }
                if (tmp.renameTo(mergedOut)) {
                    bundlePath = mergedOut.getAbsolutePath();
                } else {
                    tmp.delete();
                }
            } catch (IOException e) {
                Log.w(TAG, "failed to merge proxy CA bundle; using base cert", e);
            }
        }
        env.put("SSL_CERT_FILE", bundlePath);
        env.put("CURL_CA_BUNDLE", bundlePath);
        env.put("GIT_SSL_CAINFO", bundlePath);
        env.put("REQUESTS_CA_BUNDLE", bundlePath);
        env.put("PIP_CERT", bundlePath);
        env.put("AWS_CA_BUNDLE", bundlePath);
        env.put("GRPC_DEFAULT_SSL_ROOTS_FILE_PATH", bundlePath);
        env.put("npm_config_cafile", bundlePath);
    }

    private static void appendFile(File src, FileOutputStream out) throws IOException {
        byte[] buf = new byte[8192];
        try (FileInputStream in = new FileInputStream(src)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        }
    }

    /** Computes a bounded Go soft memory limit (224..384 MiB, ~3.1% of device RAM, default 288 MiB). */
    public static long computeGoMemLimitMiB(long totalMemBytes) {
        if (totalMemBytes <= 0L) {
            return 288L;
        }
        long sliceMiB = (totalMemBytes / (1024L * 1024L)) / 32L;
        return Math.max(224L, Math.min(384L, sliceMiB));
    }

    /** Returns GOGC=45 on >=7 GiB/unknown devices (bounded by GOMEMLIMIT), else 35. */
    public static int computeGoGcPercent(long totalMemBytes) {
        if (totalMemBytes <= 0L || totalMemBytes >= 7L * 1024L * 1024L * 1024L) {
            return 45;
        }
        return 35;
    }

    /** Scales GOMAXPROCS between 2 and 5 cores (5 on >=8-core SoCs like Tensor G5, else <=4). */
    public static int computeGoMaxProcs(int availableCpus) {
        if (availableCpus <= 0) {
            return 4;
        }
        if (availableCpus >= 8) {
            return 5;
        }
        return Math.max(2, Math.min(availableCpus, 4));
    }

    private static long queryTotalDeviceMemoryBytes(Context context) {
        if (cachedMemResolved) {
            return cachedTotalMem;
        }
        if (context == null) {
            return 0L;
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                cachedLowRam = am.isLowRamDevice();
                cachedTotalMem = mi.totalMem;
                cachedMemResolved = true;
                return mi.totalMem;
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    /** Parses /proc/cpuinfo text and SoC identifiers into {@link CpuFeatures}. */
    public static CpuFeatures parseCpuFeatures(String cpuInfoText, boolean is64Bit,
                                               String hardware, String board) {
        if (!is64Bit) {
            return new CpuFeatures(false, false, false, false, false, false, false);
        }
        String hw = hardware != null ? hardware.toLowerCase(Locale.US) : "";
        String bd = board != null ? board.toLowerCase(Locale.US) : "";
        if (hw.startsWith("mt676") || bd.startsWith("mt676")
                || hw.contains("mt6761") || hw.contains("mt6762")) {
            return new CpuFeatures(false, false, false, false, false, true, true);
        }
        if (cpuInfoText != null) {
            for (String rawLine : cpuInfoText.split("\n")) {
                String lower = rawLine.toLowerCase(Locale.US).trim();
                if (lower.startsWith("features") || lower.startsWith("flags")) {
                    int colon = lower.indexOf(':');
                    if (colon >= 0) {
                        String flags = " " + lower.substring(colon + 1).trim() + " ";
                        return new CpuFeatures(
                                flags.contains(" aes "),
                                flags.contains(" pmull "),
                                flags.contains(" sha1 "),
                                flags.contains(" sha2 "),
                                flags.contains(" atomics "),
                                false,
                                true);
                    }
                }
            }
        }
        return new CpuFeatures(false, false, false, false, false, false, true);
    }

    /** Builds Go GODEBUG arm64 feature disablement flags for the detected CPU. */
    public static String buildArmGodebugFlags(CpuFeatures cpu) {
        return buildArmGodebugFlags(cpu, forceSafeArmGodebug);
    }

    /**
     * Builds Go GODEBUG arm64 feature disablement flags. {@code forceSafe} disables every
     * optional arm64 extension after repeated SIGILL crashes, so a misdetected CPU falls
     * back to the baseline instruction set instead of crash-looping.
     */
    public static String buildArmGodebugFlags(CpuFeatures cpu, boolean forceSafe) {
        if (cpu == null && !forceSafe) {
            return "";
        }
        if (forceSafe || cpu == null || !cpu.is64Bit || cpu.isMt676x) {
            return "cpu.all=off,arm64.aes=off,arm64.pmull=off,arm64.sha1=off,"
                    + "arm64.sha2=off,arm64.sha3=off,arm64.sha512=off,"
                    + "arm64.crc32=off,arm64.atomics=off,arm64.cpuid=off";
        }
        StringBuilder sb = new StringBuilder();
        if (!cpu.hasAes) sb.append(",arm64.aes=off");
        if (!cpu.hasPmull) sb.append(",arm64.pmull=off");
        if (!cpu.hasSha1) sb.append(",arm64.sha1=off");
        if (!cpu.hasSha2) sb.append(",arm64.sha2=off");
        if (!cpu.hasAtomics) sb.append(",arm64.atomics=off");
        return sb.length() > 0 ? sb.substring(1) : "";
    }

    /** Enables the baseline-instruction-set fallback for the rest of the process lifetime. */
    public static void enableSafeArmGodebugFallback() {
        forceSafeArmGodebug = true;
    }

    public static boolean isSafeArmGodebugFallbackEnabled() {
        return forceSafeArmGodebug;
    }

    public static void resetSafeArmGodebugFallbackForTests() {
        forceSafeArmGodebug = false;
    }

    /** Pure decision helper for sidecar gating on low-RAM / budget SoCs. */
    public static boolean isSidecarsSupported(CpuFeatures cpu, boolean isLowRamDevice, long totalMemBytes) {
        if (cpu == null || !cpu.is64Bit || cpu.isMt676x || isLowRamDevice) {
            return false;
        }
        return totalMemBytes <= 0L || totalMemBytes >= SIDECAR_MIN_RAM_BYTES;
    }

    public static boolean shouldLaunchSidecars(boolean hardwareSupported, boolean userEnabled) {
        return hardwareSupported && userEnabled;
    }

    public static boolean isSidecarsEnabled(Context context) {
        boolean userEnabled = false;
        if (context != null) {
            try {
                Boolean stored = CorePrefsStore.getOptionalBoolean(
                        context, CorePrefsStore.KEY_SIDECARS_ENABLED);
                if (stored != null) {
                    userEnabled = stored.booleanValue();
                } else {
                    userEnabled = context.getApplicationContext()
                            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .getBoolean(KEY_SIDECARS_ENABLED, false);
                }
            } catch (Throwable ignored) {
            }
        }
        return shouldLaunchSidecars(isSidecarsSupported(context), userEnabled);
    }

    public static boolean setSidecarsEnabled(Context context, boolean enabled) {
        if (context != null) {
            CorePrefsStore.putBoolean(context, CorePrefsStore.KEY_SIDECARS_ENABLED, enabled);
            try {
                context.getApplicationContext()
                        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_SIDECARS_ENABLED, enabled)
                        .apply();
            } catch (Throwable ignored) {
            }
        }
        return shouldLaunchSidecars(isSidecarsSupported(context), enabled);
    }

    /** Returns whether the current device can safely run background sidecars without LMKD pressure. */
    public static boolean isSidecarsSupported(Context context) {
        CpuFeatures cpu = getCpuFeatures();
        boolean lowRam = cachedLowRam;
        long totalMem = cachedTotalMem;
        if (!cachedMemResolved && context != null) {
            try {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    lowRam = am.isLowRamDevice();
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    totalMem = mi.totalMem;
                    cachedLowRam = lowRam;
                    cachedTotalMem = totalMem;
                    cachedMemResolved = true;
                }
            } catch (Throwable ignored) {
            }
        }
        return isSidecarsSupported(cpu, lowRam, totalMem);
    }

    private static CpuFeatures getCpuFeatures() {
        CpuFeatures cached = cachedCpuFeatures;
        if (cached != null) {
            return cached;
        }
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.US);
        if (!arch.contains("aarch64") && !arch.contains("arm64") && !arch.contains("arm")) {
            CpuFeatures host = new CpuFeatures(true, true, true, true, true, false, true);
            cachedCpuFeatures = host;
            return host;
        }
        boolean is64Bit = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            String[] abis64 = Build.SUPPORTED_64_BIT_ABIS;
            is64Bit = abis64 != null && abis64.length > 0;
        }
        StringBuilder cpuInfo = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/cpuinfo"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String lower = line.toLowerCase(Locale.US).trim();
                if (lower.startsWith("features") || lower.startsWith("flags")) {
                    cpuInfo.append(line).append('\n');
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not read /proc/cpuinfo for crypto probe: " + t.getMessage());
        }
        CpuFeatures resolved = parseCpuFeatures(cpuInfo.toString(), is64Bit, Build.HARDWARE, Build.BOARD);
        cachedCpuFeatures = resolved;
        return resolved;
    }
}
