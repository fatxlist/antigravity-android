package com.agy.core;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import com.agy.runtime.RuntimeManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Foreground host for the patched core (language_server). Holds a wake lock,
 * streams the process log to files/logs/core.log, and publishes serverUrl once
 * ready.
 */
public final class CoreServerService extends Service {

    private static final String TAG = "CoreServer";

    private RuntimeManager runtime;
    private WakeLockHolder wakeLock;
    private OpenUrlWatcher openUrlWatcher;
    private CoreEventWatcher coreEventWatcher;
    private volatile NativeAgentStateObserver nativeAgentObserver;
    private CoreProcessSupervisor supervisor;
    private com.agy.log.LogRingBuffer logBuffer;
    private com.agy.gateway.SystemGatewayServer gatewayServer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;
    private volatile int lastStartId = -1;
    private volatile boolean idleStopping = false;
    private CoreIdleController.Host idleHost;
    private volatile Thread daemonStarterThread;

    @Override
    public void onCreate() {
        super.onCreate();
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
        CoreRuntimeState.csrfToken = runtime.getCsrfToken();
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

        pruneStaleHubFilesAsync();

        supervisor = new CoreProcessSupervisor(this, runtime, openUrlWatcher, coreEventWatcher, logBuffer,
                this::onSupervisorTerminated);
        supervisor.start();

        Thread observerInit = new Thread(() -> {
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
        }, "NativeAgentObserverInit");
        observerInit.setDaemon(true);
        observerInit.start();

        startBackgroundDaemon();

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

    private void startBackgroundDaemon() {
        Thread t = new Thread(() -> {
            // Env install (phase 2) can take longer on first run; retry with backoff until the
            // native binary or python daemon appears or the service is destroyed.
            final int maxAttempts = 10;
            for (int attempt = 1; attempt <= maxAttempts && CoreRuntimeState.serviceActive && !destroyed; attempt++) {
                File nativeUsrAgy = new File(getFilesDir(), "usr/bin/agy");
                File nativeRtAgy = new File(getFilesDir(), "runtime/bin/agy");
                boolean hasNativeAgy = (!"1".equals(System.getenv("AGY_DISABLE_NATIVE")))
                        && ((nativeUsrAgy.isFile() && nativeUsrAgy.canExecute())
                        || (nativeRtAgy.isFile() && nativeRtAgy.canExecute()));
                long delayMs = attempt == 1 ? (hasNativeAgy ? 1500L : 3000L)
                        : (attempt <= 4 ? 3000L : (attempt <= 7 ? 6000L : 10000L));
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!hasNativeAgy) {
                    File daemonBin = new File(getFilesDir(), "usr/bin/agy-daemon");
                    if (!daemonBin.isFile()) {
                        continue;
                    }
                    if (!daemonBin.canExecute() && !daemonBin.setExecutable(true, false)) {
                        Log.w(TAG, "agy-daemon exists but is not executable");
                        continue;
                    }
                    File python3 = new File(getFilesDir(), "usr/bin/python3");
                    if (!python3.isFile()) {
                        continue;
                    }
                }
                try {
                    Log.i(TAG, "Starting autonomous background daemon (attempt " + attempt + ")...");
                    ProcessBuilder pb = new ProcessBuilder(buildDaemonCommand(getFilesDir(), "start"));
                    pb.directory(getFilesDir());
                    pb.redirectErrorStream(true);
                    configureDaemonProcess(pb, getFilesDir(), getPackageName(), resolveGatewayPort());
                    Process p = pb.start();
                    boolean finished = p.waitFor(5000, TimeUnit.MILLISECONDS);
                    if (!finished) {
                        Log.w(TAG, "agy-daemon start timed out after 5000ms (attempt " + attempt + ")");
                        p.destroyForcibly();
                        continue;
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
            }
            if (CoreRuntimeState.serviceActive && !destroyed) {
                Log.w(TAG, "agy-daemon not started: binary missing or failed after retries");
            }
        }, "AgyDaemonStarter");
        t.setDaemon(true);
        daemonStarterThread = t;
        t.start();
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
        Thread t = new Thread(() -> pruneStaleHubFiles(daemonDir), "AgyHubPruner");
        t.setDaemon(true);
        t.start();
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
        idleStopping = false;
        CoreRuntimeState.idleStopping = false;
        CoreIdleController.getShared().detachService(idleHost);
        CoreRuntimeState.serviceActive = false;
        Thread starter = daemonStarterThread;
        daemonStarterThread = null;
        if (starter != null) {
            starter.interrupt();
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
        final File filesDir = getFilesDir();
        final String pkgName = getPackageName();
        final int gwPort = resolveGatewayPort();
        CoreProcessSupervisor.clearCoreStateFile(filesDir);
        final CoreProcessSupervisor oldSupervisor = supervisor;
        Thread teardown = new Thread(() -> {
            if (!CoreRuntimeState.serviceActive) {
                stopBackgroundDaemon(filesDir, pkgName, gwPort);
            }
            if (oldSupervisor != null) {
                oldSupervisor.stop();
            }
            if (!CoreRuntimeState.serviceActive) {
                CloudProxySupervisor.stop();
            }
        }, "AgyServiceTeardown");
        teardown.setDaemon(true);
        teardown.start();
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        idleStopping = false;
        CoreRuntimeState.idleStopping = false;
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

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
