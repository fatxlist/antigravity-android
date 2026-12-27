package com.agy.core;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import com.agy.bridge.AgentNotifications;
import com.agy.gateway.handlers.NotificationHandler;
import com.agy.runtime.RuntimeManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Foreground host for the patched core (language_server). Holds a wake lock,
 * streams the process log to files/logs/core.log, and publishes serverUrl once
 * ready.
 */
public final class CoreServerService extends Service {

    private static final String TAG = "CoreServer";

    private static final java.util.regex.Pattern UUID_RE = java.util.regex.Pattern
            .compile("([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})");

    private RuntimeManager runtime;
    private WakeLockHolder wakeLock;
    private OpenUrlWatcher openUrlWatcher;
    private CoreEventWatcher coreEventWatcher;
    private volatile NativeAgentStateObserver nativeAgentObserver;
    private CoreProcessSupervisor supervisor;
    private com.agy.log.LogRingBuffer logBuffer;
    private com.agy.gateway.SystemGatewayServer gatewayServer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable bgTrimTask = new Runnable() {
        @Override
        public void run() {
            com.agy.gateway.SystemGatewayServer gs = gatewayServer;
            if (gs != null) {
                gs.trimMemory(false);
            }
        }
    };
    private final Runnable postLoadAssetTrimTask = new Runnable() {
        @Override
        public void run() {
            com.agy.gateway.SystemGatewayServer gs = gatewayServer;
            if (gs != null) {
                gs.clearStaticAssetCache();
            }
        }
    };
    private final Runnable bgReclaimTask = new Runnable() {
        @Override
        public void run() {
            if (destroyed || uiForeground || NativeAgentStateObserver.hasActiveAgents()) {
                return;
            }
            com.agy.gateway.SystemGatewayServer gs = gatewayServer;
            if (gs != null && gs.hasActiveWork()) {
                return;
            }
            CoreProcessSupervisor.setCoreBackgroundPriority(true, false, getFilesDir());
            CoreProcessSupervisor.reclaimCoreMemoryAsync(getFilesDir(), CoreRuntimeState.corePid, true);
        }
    };
    private volatile boolean destroyed;
    private volatile boolean uiForeground = false;
    private volatile int lastStartId = -1;
    private volatile boolean idleStopping = false;
    private CoreIdleController.Host idleHost;
    private volatile Future<?> daemonStarterFuture;
    private ExecutorService bgExecutor;
    private ScheduledExecutorService schedExecutor;
    private volatile boolean supervisorStarted = false;
    private BroadcastReceiver ipcCommandReceiver;
    private volatile AgentNotifications agentNotifications;
    private volatile NotificationHandler notificationHandler;
    private final Runnable ipcStateBroadcaster = new Runnable() {
        @Override
        public void run() {
            CoreIpc.broadcastCoreState(CoreServerService.this);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        bgExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(() -> {
                NativeProcessBridge.setTimerslack(10_000_000L);
                r.run();
            }, "CoreSvcBg");
            t.setDaemon(true);
            return t;
        });
        schedExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(() -> {
                NativeProcessBridge.setTimerslack(10_000_000L);
                r.run();
            }, "CoreSvcSched");
            t.setDaemon(true);
            return t;
        });
        idleStopping = false;
        CoreRuntimeState.idleStopping = false;
        ForegroundNotification.start(this);
        CoreRuntimeState.serviceActive = true;
        runtime = new RuntimeManager(this);
        logBuffer = new com.agy.log.LogRingBuffer();
        gatewayServer = new com.agy.gateway.SystemGatewayServer(this, logBuffer, com.agy.BuildConfig.GATEWAY_PORT);
        gatewayServer.start();

        Log.i(TAG, "state paths: HOME=" + getFilesDir().getAbsolutePath()
                + " appData=" + runtime.getAppDataDir().getAbsolutePath()
                + " projects=" + runtime.getProjectsDir().getAbsolutePath()
                + " runtime=" + runtime.getRuntimeDir().getAbsolutePath());
        CoreRuntimeState.httpsPort = runtime.getHttpsPort();
        CoreRuntimeState.restarting = false;
        CoreRuntimeState.lastError = null;
        CoreRuntimeState.serverUrl = null;
        CoreRuntimeState.notifyStateChanged();

        wakeLock = WakeLockHolder.getShared();
        wakeLock.setServiceActive(this, true);
        WakeLockHolder.releaseWakeupBridge();

        openUrlWatcher = new OpenUrlWatcher(this);
        openUrlWatcher.start();

        coreEventWatcher = new CoreEventWatcher(this);

        CoreRuntimeState.addStateListener(ipcStateBroadcaster);
        NativeAgentStateObserver.setActiveStateListener(new NativeAgentStateObserver.ActiveStateListener() {
            @Override
            public void onActiveStateChanged(boolean hasActiveAgents) {
                CoreIpc.broadcastActiveAgentsChanged(CoreServerService.this, hasActiveAgents);
                CoreIpc.broadcastCoreState(CoreServerService.this);
                if (!uiForeground) {
                    CoreProcessSupervisor.setCoreBackgroundPriority(true, hasActiveAgents, getFilesDir());
                    mainHandler.removeCallbacks(bgReclaimTask);
                    if (!hasActiveAgents) {
                        mainHandler.postDelayed(bgReclaimTask, 12_000L);
                    }
                }
            }
        });
        registerIpcCommandReceiver();

        bgExecutor.execute(() -> {
            com.agy.oauth.QuotaResetNotifier.checkAndNotify(CoreServerService.this);
            if (destroyed) {
                return;
            }
            NativeAgentStateObserver obs = new NativeAgentStateObserver(CoreServerService.this);
            nativeAgentObserver = obs;
            if (destroyed) {
                obs.stop();
                return;
            }
            obs.start();
        });

        startBackgroundDaemon();
        nudgeShizukuIfStopped();

        idleHost = new CoreIdleController.Host() {
            @Override
            public boolean isLocalSubsystemBusy() {
                return destroyed
                        || idleStopping
                        || CoreRuntimeState.serverUrl == null
                        || CoreRuntimeState.restarting
                        || VoiceForegroundService.isActive()
                        || NativeAgentStateObserver.hasActiveAgents()
                        || WakeLockHolder.getShared().shouldHold()
                        || com.agy.runtime.EnvInstallScheduler.isRunning()
                        || (gatewayServer != null && gatewayServer.hasActiveWork())
                        || ApprovalActionReceiver.hasRecentPendingApprovals(
                                CoreServerService.this, CoreIdlePolicy.RECENT_PENDING_APPROVAL_MS);
            }

            @Override
            public boolean checkOffThreadBusy() {
                long nowWallMs = System.currentTimeMillis();
                return CoreIdlePolicy.hasBlockingDaemonTasks(getFilesDir(), nowWallMs)
                        || CoreIdlePolicy.hasActiveDaemonWorkerChild(getFilesDir())
                        || CoreIdleProbe.hasActiveTrajectories(CoreServerService.this);
            }

            @Override
            public void requestIdleStop() {
                Runnable task = new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || idleStopping || CoreIdleController.getShared().isUiForeground()) {
                            return;
                        }
                        Log.i(TAG, "Stopping CoreServerService after complete idle");
                        idleStopping = true;
                        CoreRuntimeState.idleStopping = true;
                        boolean stopped;
                        if (lastStartId >= 0) {
                            stopped = stopSelfResult(lastStartId);
                        } else {
                            stopSelf();
                            stopped = true;
                        }
                        if (!stopped) {
                            idleStopping = false;
                            CoreRuntimeState.idleStopping = false;
                            CoreIdleController.getShared().noteActivity("stop_aborted_by_new_start");
                        }
                    }
                };
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    task.run();
                } else {
                    mainHandler.post(task);
                }
            }
        };
        CoreIdleController.getShared().attachService(idleHost, CoreIdlePolicy.getIdleTimeoutMs(this));
    }

    /**
     * Populates the full native linker and userspace environment required to run
     * Python and {@code agy-daemon} directly from {@code files/usr}.
     */
    public static void configureDaemonProcess(ProcessBuilder pb, File filesDir,
                                              String packageName, int gatewayPort) {
        File prefixDir = new File(filesDir, "usr");
        File binDir = new File(prefixDir, "bin");
        File libDir = new File(prefixDir, "lib");
        File tmpDir = new File(prefixDir, "tmp");
        tmpDir.mkdirs();

        Map<String, String> env = pb.environment();
        env.put("HOME", filesDir.getAbsolutePath());
        env.put("PREFIX", prefixDir.getAbsolutePath());
        env.put("TMPDIR", tmpDir.getAbsolutePath());

        String inheritedPath = env.get("PATH");
        if (inheritedPath == null || inheritedPath.isEmpty()) {
            inheritedPath = System.getenv("PATH");
        }
        String basePath = binDir.getAbsolutePath();
        if (inheritedPath != null && !inheritedPath.isEmpty()) {
            env.put("PATH", basePath + ":" + inheritedPath);
        } else {
            env.put("PATH", basePath + ":/system/bin:/vendor/bin");
        }

        String inheritedLd = env.get("LD_LIBRARY_PATH");
        if (inheritedLd != null && !inheritedLd.isEmpty()) {
            env.put("LD_LIBRARY_PATH", libDir.getAbsolutePath() + ":" + inheritedLd);
        } else {
            env.put("LD_LIBRARY_PATH", libDir.getAbsolutePath());
        }

        File preloadLib = new File(libDir, "libtermux-exec.so");
        if (preloadLib.isFile()) {
            env.put("LD_PRELOAD", preloadLib.getAbsolutePath());
        }

        File certPem = new File(prefixDir, "etc/tls/cert.pem");
        if (certPem.isFile()) {
            env.put("SSL_CERT_FILE", certPem.getAbsolutePath());
        }

        if (packageName != null && !packageName.isEmpty()) {
            env.put("AGY_APPLICATION_ID", packageName);
        }
        if (gatewayPort > 0) {
            env.put("AGY_GATEWAY_PORT", String.valueOf(gatewayPort));
        }
    }

    /** Returns true if either native {@code agy} or legacy {@code agy-daemon} is present. */
    public static boolean hasDaemonExecutable(File filesDir) {
        if (filesDir == null) {
            return false;
        }
        if (!"1".equals(System.getenv("AGY_DISABLE_NATIVE"))) {
            File nativePrefixAgy = new File(filesDir, "usr/bin/agy");
            if (nativePrefixAgy.isFile() && nativePrefixAgy.canExecute()) {
                return true;
            }
            File nativeRuntimeAgy = new File(filesDir, "runtime/bin/agy");
            if (nativeRuntimeAgy.isFile() && nativeRuntimeAgy.canExecute()) {
                return true;
            }
        }
        return new File(filesDir, "usr/bin/agy-daemon").isFile();
    }

    /** Builds the argv array to invoke native {@code agy daemon}, falling back to {@code agy-daemon}. */
    public static String[] buildDaemonCommand(File filesDir, String action) {
        File prefixDir = new File(filesDir, "usr");
        if (!"1".equals(System.getenv("AGY_DISABLE_NATIVE"))) {
            File nativePrefixAgy = new File(prefixDir, "bin/agy");
            if (nativePrefixAgy.isFile() && nativePrefixAgy.canExecute()) {
                return new String[]{nativePrefixAgy.getAbsolutePath(), "daemon", action};
            }
            File nativeRuntimeAgy = new File(filesDir, "runtime/bin/agy");
            if (nativeRuntimeAgy.isFile() && nativeRuntimeAgy.canExecute()) {
                return new String[]{nativeRuntimeAgy.getAbsolutePath(), "daemon", action};
            }
        }
        File daemonBin = new File(prefixDir, "bin/agy-daemon");
        File python3 = new File(prefixDir, "bin/python3");
        if (python3.isFile() && python3.canExecute()) {
            return new String[]{python3.getAbsolutePath(), daemonBin.getAbsolutePath(), action};
        }
        return new String[]{daemonBin.getAbsolutePath(), action};
    }

    private int resolveGatewayPort() {
        return gatewayServer != null ? gatewayServer.getPort() : com.agy.BuildConfig.GATEWAY_PORT;
    }

    private static String readBoundedProcessOutput(Process p, boolean allowWait) {
        try (InputStream in = p.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int total = 0;
            while (total < 4096) {
                int avail = in.available();
                if (avail <= 0 && (!allowWait || total > 0)) {
                    break;
                }
                int maxRead = avail > 0 ? Math.min(avail, 4096 - total) : Math.min(buf.length, 4096 - total);
                int n = in.read(buf, 0, maxRead);
                if (n <= 0) {
                    break;
                }
                out.write(buf, 0, n);
                total += n;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * Best-effort Shizuku auto-start nudge after service start: checks if rish is
     * reachable; if not and Shizuku is installed, broadcasts moe.shizuku.privileged.api.START.
     */
    private void nudgeShizukuIfStopped() {
        schedExecutor.schedule(() -> {
            try {
                if (destroyed) {
                    return;
                }
                try {
                    getPackageManager().getPackageInfo("moe.shizuku.privileged.api", 0);
                } catch (Exception notInstalled) {
                    return;
                }
                File filesDir = getFilesDir();
                File prefix = new File(filesDir, "usr");
                File rishBin = new File(prefix, "bin/rish");
                if (rishBin.isFile()) {
                    ProcessBuilder pb = new ProcessBuilder(
                            "/system/bin/sh",
                            rishBin.getAbsolutePath(),
                            "-c",
                            "echo ok");
                    pb.directory(filesDir);
                    pb.redirectErrorStream(true);
                    pb.environment().put("PREFIX", prefix.getAbsolutePath());
                    pb.environment().put("RISH_APPLICATION_ID", getPackageName());
                    pb.environment().put("AGY_APPLICATION_ID", getPackageName());
                    Process p = pb.start();
                    boolean finished = p.waitFor(5, TimeUnit.SECONDS);
                    if (finished && p.exitValue() == 0) {
                        return;
                    }
                    if (!finished) {
                        p.destroyForcibly();
                    }
                }
                if (destroyed) {
                    return;
                }
                Log.i(TAG, "Shizuku not running; broadcasting moe.shizuku.privileged.api.START");
                Intent startIntent = new Intent("moe.shizuku.privileged.api.START");
                startIntent.setPackage("moe.shizuku.privileged.api");
                sendBroadcast(startIntent);
            } catch (Throwable err) {
                Log.w(TAG, "Shizuku auto-start nudge skipped: " + err.getMessage());
            }
        }, 8, TimeUnit.SECONDS);
    }

    private void startBackgroundDaemon() {
        scheduleBackgroundDaemonAttempt(1);
    }

    private void scheduleBackgroundDaemonAttempt(final int attempt) {
        final int maxAttempts = 10;
        if (attempt > maxAttempts || !CoreRuntimeState.serviceActive || destroyed) {
            if (attempt > maxAttempts && CoreRuntimeState.serviceActive && !destroyed) {
                Log.w(TAG, "agy-daemon not started: binary missing or failed after retries");
            }
            return;
        }
        File nativeUsrAgy = new File(getFilesDir(), "usr/bin/agy");
        File nativeRtAgy = new File(getFilesDir(), "runtime/bin/agy");
        boolean hasNativeAgy = (!"1".equals(System.getenv("AGY_DISABLE_NATIVE")))
                && ((nativeUsrAgy.isFile() && nativeUsrAgy.canExecute())
                || (nativeRtAgy.isFile() && nativeRtAgy.canExecute()));
        long delayMs = attempt == 1 ? (hasNativeAgy ? 1500L : 3000L)
                : (attempt <= 4 ? 3000L : (attempt <= 7 ? 6000L : 10000L));
        daemonStarterFuture = schedExecutor.schedule(() -> {
            if (!CoreRuntimeState.serviceActive || destroyed) {
                return;
            }
            File filesDir = getFilesDir();
            File prefix = new File(filesDir, "usr");
            com.agy.runtime.ShellBridgeInstaller.repairPluginLaunchers(prefix, filesDir);
            File usrAgy = new File(filesDir, "usr/bin/agy");
            File rtAgy = new File(filesDir, "runtime/bin/agy");
            boolean nativeAvailable = (!"1".equals(System.getenv("AGY_DISABLE_NATIVE")))
                    && ((usrAgy.isFile() && usrAgy.canExecute())
                    || (rtAgy.isFile() && rtAgy.canExecute()));
            if (!nativeAvailable) {
                File daemonBin = new File(filesDir, "usr/bin/agy-daemon");
                if (!daemonBin.isFile()) {
                    scheduleBackgroundDaemonAttempt(attempt + 1);
                    return;
                }
                if (!daemonBin.canExecute() && !daemonBin.setExecutable(true, false)) {
                    Log.w(TAG, "agy-daemon exists but is not executable");
                    scheduleBackgroundDaemonAttempt(attempt + 1);
                    return;
                }
                File python3 = new File(filesDir, "usr/bin/python3");
                if (!python3.isFile()) {
                    scheduleBackgroundDaemonAttempt(attempt + 1);
                    return;
                }
            }
            try {
                Log.i(TAG, "Starting autonomous background daemon (attempt " + attempt + ")...");
                ProcessBuilder pb = new ProcessBuilder(buildDaemonCommand(filesDir, "start"));
                pb.directory(filesDir);
                pb.redirectErrorStream(true);
                configureDaemonProcess(pb, filesDir, getPackageName(), resolveGatewayPort());
                Process p = pb.start();
                boolean finished = p.waitFor(5000, TimeUnit.MILLISECONDS);
                if (!finished) {
                    Log.w(TAG, "agy-daemon start timed out after 5000ms (attempt " + attempt + ")");
                    p.destroyForcibly();
                    scheduleBackgroundDaemonAttempt(attempt + 1);
                    return;
                }
                int rc = p.exitValue();
                String output = readBoundedProcessOutput(p, rc != 0);
                if (rc == 0) {
                    Log.i(TAG, "agy-daemon started successfully"
                            + (output.isEmpty() ? "" : ": " + output));
                    return;
                }
                Log.w(TAG, "agy-daemon start exited with code " + rc
                        + " (attempt " + attempt + ")"
                        + (output.isEmpty() ? "" : ": " + output));
            } catch (Exception e) {
                Log.w(TAG, "Failed to start agy-daemon (attempt " + attempt + "): " + e.getMessage());
            }
            scheduleBackgroundDaemonAttempt(attempt + 1);
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static void stopBackgroundDaemon(File filesDir, String packageName, int gatewayPort) {
        try {
            if (hasDaemonExecutable(filesDir)) {
                Log.i(TAG, "Stopping autonomous background daemon...");
                ProcessBuilder pb = new ProcessBuilder(buildDaemonCommand(filesDir, "stop"));
                pb.directory(filesDir);
                pb.redirectErrorStream(true);
                configureDaemonProcess(pb, filesDir, packageName, gatewayPort);
                Process p = pb.start();
                if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "agy-daemon stop timed out after 1500ms; destroying forcibly");
                    p.destroyForcibly();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to stop agy-daemon: " + e.getMessage());
        }
    }

    private void pruneStaleHubFilesAsync() {
        final File daemonDir = new File(runtime.getAppDataDir(), "daemon");
        bgExecutor.execute(() -> pruneStaleHubFiles(daemonDir));
    }

    /** Removes stale {@code hub_*.json} files whose recorded PID is no longer a live core process. */
    public static int pruneStaleHubFiles(File daemonDir) {
        if (daemonDir == null || !daemonDir.isDirectory()) {
            return 0;
        }
        File[] files = daemonDir.listFiles();
        if (files == null) {
            return 0;
        }
        int removed = 0;
        for (File f : files) {
            String name = f.getName();
            if (!f.isFile() || !name.startsWith("hub_") || !name.endsWith(".json")) {
                continue;
            }
            if (!isHubFilePidAlive(f) && f.delete()) {
                removed++;
            }
        }
        if (removed > 0) {
            Log.i(TAG, "Pruned " + removed + " stale hub discovery file(s)");
        }
        return removed;
    }

    private static boolean isHubFilePidAlive(File hubFile) {
        try {
            byte[] buf = new byte[4096];
            int n;
            try (FileInputStream fis = new FileInputStream(hubFile)) {
                n = fis.read(buf);
            }
            if (n <= 0) {
                return false;
            }
            JSONObject obj = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
            int pid = obj.optInt("pid", -1);
            if (pid <= 0) {
                return false;
            }
            File cmdFile = new File("/proc/" + pid + "/cmdline");
            if (!cmdFile.isFile() || !cmdFile.canRead()) {
                return false;
            }
            byte[] cmdBuf = new byte[512];
            int cn;
            try (FileInputStream cfis = new FileInputStream(cmdFile)) {
                cn = cfis.read(cmdBuf);
            }
            if (cn <= 0) {
                return false;
            }
            String cmd = new String(cmdBuf, 0, cn, StandardCharsets.UTF_8);
            return cmd.contains("language_server") || cmd.contains("libloader");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void onSupervisorTerminated() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                CoreRuntimeState.serverUrl = null;
                CoreRuntimeState.restarting = false;
                CoreProcessSupervisor.clearCoreStateFile(getFilesDir());
                if (CoreRuntimeState.lastError == null) {
                    CoreRuntimeState.lastError = "core supervisor stopped unexpectedly";
                }
                CoreRuntimeState.notifyStateChanged();
                if (wakeLock != null) {
                    wakeLock.setServiceActive(null, false);
                }
                if (runtime != null) {
                    runtime.stopNetworkMonitor();
                }
                if (openUrlWatcher != null) {
                    openUrlWatcher.stop();
                }
                ForegroundNotification.update(CoreServerService.this,
                        "Core stopped — open app to retry");
            }
        });
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        mainHandler.removeCallbacks(bgTrimTask);
        mainHandler.removeCallbacks(postLoadAssetTrimTask);
        idleStopping = false;
        CoreRuntimeState.idleStopping = false;
        CoreRuntimeState.removeStateListener(ipcStateBroadcaster);
        NativeAgentStateObserver.setActiveStateListener(null);
        unregisterIpcCommandReceiver();
        CoreIdleController.getShared().detachService(idleHost);
        CoreRuntimeState.serviceActive = false;
        Future<?> starter = daemonStarterFuture;
        daemonStarterFuture = null;
        if (starter != null) {
            starter.cancel(true);
        }
        if (gatewayServer != null) {
            gatewayServer.stop();
        }
        mainHandler.removeCallbacksAndMessages(null);
        if (openUrlWatcher != null) {
            openUrlWatcher.stop();
        }
        if (nativeAgentObserver != null) {
            nativeAgentObserver.stop();
        }
        if (wakeLock != null) {
            wakeLock.setServiceActive(null, false);
        }
        if (runtime != null) {
            runtime.stopNetworkMonitor();
        }
        CoreRuntimeState.serverUrl = null;
        CoreRuntimeState.resetCsrfToken();
        CoreRuntimeState.lastError = null;
        CoreRuntimeState.restarting = false;
        CoreRuntimeState.notifyStateChanged();
        CoreIpc.broadcastCoreState(this);
        final File filesDir = getFilesDir();
        final String pkgName = getPackageName();
        final int gwPort = resolveGatewayPort();
        CoreProcessSupervisor.clearCoreStateFile(filesDir);
        final CoreProcessSupervisor oldSupervisor = supervisor;
        Thread teardown = new Thread(() -> {
            if (oldSupervisor != null) {
                oldSupervisor.stop();
            }
            if (!CoreRuntimeState.serviceActive) {
                stopBackgroundDaemon(filesDir, pkgName, gwPort);
            }
            if (!CoreRuntimeState.serviceActive) {
                CloudProxySupervisor.stop();
            }
        }, "AgyServiceTeardown");
        teardown.setDaemon(true);
        teardown.start();
        if (bgExecutor != null) {
            bgExecutor.shutdownNow();
        }
        if (schedExecutor != null) {
            schedExecutor.shutdownNow();
        }
        NativeProcessBridge.cleanup();
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        idleStopping = false;
        CoreRuntimeState.idleStopping = false;
        String seedCsrf = intent != null
                ? intent.getStringExtra(CoreServiceLauncher.EXTRA_SEED_CSRF_TOKEN)
                : null;
        ensureSupervisorStarted(seedCsrf);
        if (intent != null && DaemonAlarmReceiver.ACTION_DAEMON_WAKEUP.equals(intent.getAction())) {
            if (wakeLock != null) {
                wakeLock.renewLease(this, 30_000L);
            }
            CoreIdleController.getShared().noteDaemonWakeup();
        } else {
            CoreIdleController.getShared().noteActivity("service_start");
        }
        WakeLockHolder.releaseWakeupBridge();
        return START_STICKY;
    }

    private synchronized void ensureSupervisorStarted(String seedCsrf) {
        if (supervisorStarted || destroyed) {
            CoreIpc.broadcastCoreState(this);
            return;
        }
        supervisorStarted = true;
        CoreRuntimeState.adoptSeedCsrfToken(seedCsrf);
        CoreRuntimeState.csrfToken = runtime.getCsrfToken();
        pruneStaleHubFilesAsync();
        supervisor = new CoreProcessSupervisor(this, runtime, openUrlWatcher, coreEventWatcher, logBuffer,
                this::onSupervisorTerminated);
        supervisor.start();
        CoreIpc.broadcastCoreState(this);
    }

    private AgentNotifications getOrCreateAgentNotifications() {
        AgentNotifications existing = agentNotifications;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (agentNotifications == null) {
                agentNotifications = new AgentNotifications(this);
            }
            return agentNotifications;
        }
    }

    private NotificationHandler getOrCreateNotificationHandler() {
        NotificationHandler existing = notificationHandler;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (notificationHandler == null) {
                notificationHandler = new NotificationHandler(this);
            }
            return notificationHandler;
        }
    }

    private void registerIpcCommandReceiver() {
        if (ipcCommandReceiver != null) {
            return;
        }
        ipcCommandReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent == null || destroyed) {
                    return;
                }
                String cmd = intent.getStringExtra(CoreIpc.EXTRA_CMD);
                if (cmd == null) {
                    return;
                }
                handleIpcCommand(cmd, intent);
            }
        };
        CoreIpc.registerInternalReceiver(this, ipcCommandReceiver,
                new IntentFilter(CoreIpc.ACTION_CORE_COMMAND));
    }

    private void unregisterIpcCommandReceiver() {
        BroadcastReceiver receiver = ipcCommandReceiver;
        ipcCommandReceiver = null;
        if (receiver != null) {
            try {
                unregisterReceiver(receiver);
            } catch (Throwable ignored) {
            }
        }
    }

    private void handleIpcCommand(String cmd, Intent intent) {
        switch (cmd) {
            case CoreIpc.CMD_REQUEST_STATE_SYNC:
                CoreIpc.broadcastCoreState(this);
                break;
            case CoreIpc.CMD_UI_FOREGROUND: {
                boolean fg = intent.getBooleanExtra(CoreIpc.EXTRA_FOREGROUND, false);
                uiForeground = fg;
                CoreIdleController.getShared().setUiForeground(fg);
                boolean hasActive = NativeAgentStateObserver.hasActiveAgents();
                CoreProcessSupervisor.setCoreBackgroundPriority(!fg, hasActive, getFilesDir());
                getOrCreateAgentNotifications();
                AgentNotifications.setForegroundState(fg);
                mainHandler.removeCallbacks(bgTrimTask);
                mainHandler.removeCallbacks(postLoadAssetTrimTask);
                mainHandler.removeCallbacks(bgReclaimTask);
                if (!fg) {
                    mainHandler.postDelayed(bgTrimTask, 5000L);
                    if (!hasActive) {
                        mainHandler.postDelayed(bgReclaimTask, 12_000L);
                    }
                } else {
                    mainHandler.postDelayed(postLoadAssetTrimTask, 15000L);
                }
                if (!fg && wakeLock != null) {
                    wakeLock.renewLease(this, WakeLockHolder.PAUSE_GRACE_LEASE_MS);
                }
                break;
            }
            case CoreIpc.CMD_AGENT_STATE: {
                String convId = intent.getStringExtra(CoreIpc.EXTRA_CONVERSATION_ID);
                int status = intent.getIntExtra(CoreIpc.EXTRA_STATUS, 0);
                boolean fullyIdle = intent.getBooleanExtra(CoreIpc.EXTRA_FULLY_IDLE, false);
                String stage = intent.getStringExtra(CoreIpc.EXTRA_STAGE);
                if (convId != null) {
                    NativeAgentStateObserver.onUiState(convId, status, fullyIdle);
                    getOrCreateAgentNotifications().observe(convId, status, fullyIdle, stage);
                }
                break;
            }
            case CoreIpc.CMD_CONVERSATION_SUMMARY: {
                String convId = intent.getStringExtra(CoreIpc.EXTRA_CONVERSATION_ID);
                String summary = intent.getStringExtra(CoreIpc.EXTRA_SUMMARY);
                AgentNotifications.rememberTitle(convId, summary);
                break;
            }
            case CoreIpc.CMD_VISIBLE_CONVERSATION: {
                String convId = intent.getStringExtra(CoreIpc.EXTRA_CONVERSATION_ID);
                AgentNotifications.setVisibleConversation(convId);
                break;
            }
            case CoreIpc.CMD_WEB_NOTIFICATION: {
                if (AgentNotifications.isAppInForeground()) {
                    break;
                }
                String title = intent.getStringExtra(CoreIpc.EXTRA_TITLE);
                String body = intent.getStringExtra(CoreIpc.EXTRA_BODY);
                String tag = intent.getStringExtra(CoreIpc.EXTRA_TAG);
                boolean silent = intent.getBooleanExtra(CoreIpc.EXTRA_SILENT, false);
                postWebNotificationInCore(title, body, tag, silent);
                break;
            }
            case CoreIpc.CMD_WAKE_LEASE: {
                long dur = intent.getLongExtra(CoreIpc.EXTRA_DURATION_MS, WakeLockHolder.ACTIVITY_LEASE_MS);
                CoreIdleController.getShared().noteActivity("js_wake_lease");
                if (wakeLock != null) {
                    wakeLock.renewLeaseThrottled(this,
                            dur > 0 ? dur : WakeLockHolder.ACTIVITY_LEASE_MS, 5_000L);
                }
                break;
            }
            case CoreIpc.CMD_JS_AGENT_ACTIVE: {
                boolean active = intent.getBooleanExtra(CoreIpc.EXTRA_ACTIVE, false);
                CoreIdleController.getShared().setJsAgentActive(active);
                if (wakeLock != null) {
                    wakeLock.setTagHeld(this, "js_agent_turn", active);
                }
                break;
            }
            case CoreIpc.CMD_IDLE_TIMEOUT_CHANGED: {
                long timeoutMs = intent.getLongExtra(CoreIpc.EXTRA_TIMEOUT_MS, CoreIdlePolicy.DEFAULT_IDLE_TIMEOUT_MS);
                CoreIdleController.getShared().onTimeoutSettingChanged(timeoutMs);
                break;
            }
            case CoreIpc.CMD_CHECK_QUOTA_RESETS: {
                bgExecutor.execute(() -> com.agy.oauth.QuotaResetNotifier.checkAndNotify(CoreServerService.this));
                break;
            }
            case CoreIpc.CMD_TRIGGER_MCP_RECOVERY: {
                boolean resetBackoff = intent.getBooleanExtra(CoreIpc.EXTRA_ACTIVE, false);
                McpHealthMonitor.triggerRecovery(this, resetBackoff);
                break;
            }
            default:
                break;
        }
    }

    private void postWebNotificationInCore(String title, String body, String tag, boolean silent) {
        String cleanTitle = title != null ? title.trim() : "";
        if (cleanTitle.isEmpty()) {
            cleanTitle = "Antigravity";
        }
        String cleanBody = body != null ? body.trim() : "";
        String safeTag = (tag != null && !tag.trim().isEmpty()) ? tag.trim() : "agy_web_agent";
        String joined = (cleanTitle + " " + cleanBody + " " + safeTag).toLowerCase(java.util.Locale.US);
        boolean actionable = joined.contains("approval") || joined.contains("permission")
                || joined.contains("input") || joined.contains("question")
                || joined.contains("waiting") || joined.contains("attention")
                || joined.contains("error") || joined.contains("failed")
                || joined.contains("quota");
        if (!actionable) {
            java.util.regex.Matcher m = UUID_RE.matcher(safeTag);
            String convId = m.find() ? m.group(1) : "";
            if (!AgentNotifications.tryClaimCompletionSlot(convId, System.currentTimeMillis())) {
                return;
            }
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("action", "post");
            payload.put("tag", safeTag);
            payload.put("title", cleanTitle);
            payload.put("message", cleanBody);
            payload.put("channel", silent
                    ? NotificationHandler.CHANNEL_SUBAGENTS
                    : NotificationHandler.CHANNEL_ALERTS);
            payload.put("only_alert_once", true);
            getOrCreateNotificationHandler().handle(payload);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (gatewayServer != null && (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
                || level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                || level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)) {
            boolean critical = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
                    || level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL;
            gatewayServer.trimMemory(critical);
            com.agy.accessibility.AgyNotificationListenerService.trimMemoryCaches();
            if (!uiForeground && !NativeAgentStateObserver.hasActiveAgents()) {
                CoreProcessSupervisor.reclaimCoreMemoryAsync(getFilesDir(), CoreRuntimeState.corePid, true);
            }
            if (critical && logBuffer != null) {
                logBuffer.trimTo(100);
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
