package com.agy.core;

import android.content.Context;
import android.system.Os;
import android.util.Log;

import com.agy.BuildConfig;
import com.agy.gateway.SystemGatewayServer;
import com.agy.runtime.RuntimeManager;
import com.agy.util.AtomicFileWriter;
import com.agy.util.CoreUrl;
import com.agy.util.ErrorText;
import com.agy.util.ProcessUtils;
import com.agy.util.SensitiveDataRedactor;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Supervises the core for its whole life. One pass = install, launch, wait for
 * ready, then block until exit. Intentional stops end the loop; an unexpected
 * exit is auto-restarted with exponential backoff up to MAX_RESTARTS, the
 * budget refilling after SUSTAINED_READY_MS of uptime.
 */
public final class CoreProcessSupervisor {

    private static final String TAG = "CoreProcessSupervisor";
    public static final String CORE_STATE_REL_PATH = "logs/core.state.json";
    private static final long RECLAIM_COOLDOWN_MS = 15_000L;
    private static final int MAX_RECLAIM_CHILDREN = 8;
    private static final AtomicLong LAST_RECLAIM_ELAPSED_MS = new AtomicLong(0L);
    private static final Object PRIORITY_CACHE_LOCK = new Object();
    private static String lastPriorityKey = null;
    private static volatile ScheduledFuture<?> coldReclaimFuture;
    private static volatile long lastNicePid = -1L;
    private static volatile int lastNiceVal = 0;
    private static volatile long lastNiceAtNs = 0L;
    private static final ScheduledExecutorService BG = Executors.newScheduledThreadPool(2, new ThreadFactory() {
        @Override
        public Thread newThread(final Runnable r) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    NativeProcessBridge.setTimerslack(10_000_000L);
                    r.run();
                }
            }, "CoreBgWorker");
            t.setDaemon(true);
            return t;
        }
    });

    private final Context appContext;
    private final RuntimeManager runtime;
    private final OpenUrlWatcher openUrlWatcher;
    private final CoreEventWatcher coreEventWatcher;
    private final com.agy.log.LogRingBuffer logBuffer;
    private final Runnable terminalListener;

    private volatile Process process;
    private volatile boolean stopping = false;
    private Thread worker;

    public CoreProcessSupervisor(Context context, RuntimeManager runtime,
                                 OpenUrlWatcher openUrlWatcher,
                                 com.agy.log.LogRingBuffer logBuffer,
                                 Runnable terminalListener) {
        this(context, runtime, openUrlWatcher, new CoreEventWatcher(context), logBuffer, terminalListener);
    }

    public CoreProcessSupervisor(Context context, RuntimeManager runtime,
                                 OpenUrlWatcher openUrlWatcher,
                                 CoreEventWatcher coreEventWatcher,
                                 com.agy.log.LogRingBuffer logBuffer,
                                 Runnable terminalListener) {
        this.appContext = context.getApplicationContext();
        this.runtime = runtime;
        this.openUrlWatcher = openUrlWatcher;
        this.coreEventWatcher = coreEventWatcher != null ? coreEventWatcher : new CoreEventWatcher(this.appContext);
        this.logBuffer = logBuffer;
        this.terminalListener = terminalListener;
    }

    public void start() {
        stopping = false;
        CoreReadyProbe.resetSessionCertDigest();
        worker = new Thread(this::runCore, "CoreServerThread");
        worker.start();
    }

    public void stop() {
        stopping = true;
        CoreReadyProbe.resetSessionCertDigest();
        CoreRuntimeState.corePid = -1;
        clearCoreStateFile(appContext.getFilesDir());
        destroy(process);
        if (worker != null) {
            worker.interrupt();
        }
    }

    private void runCore() {
        try {
            runCoreLoop();
        } finally {
            clearCoreStateFile(appContext.getFilesDir());
            if (!stopping && terminalListener != null) {
                try {
                    terminalListener.run();
                } catch (Exception e) {
                    Log.w(TAG, "terminal callback failed", e);
                }
            }
        }
    }

    private void runCoreLoop() {
        int attempt = 0;
        int consecutiveSigill = 0;
        while (!stopping) {
            clearCoreStateFile(appContext.getFilesDir());
            CoreLogWriter.RotatingWriter log = CoreLogWriter.open(appContext.getFilesDir());
            try {
                CoreRuntimeState.lastError = null;
                CoreRuntimeState.restarting = false;
                CoreReadyProbe.resetSessionCertDigest();
                CoreRuntimeState.notifyStateChanged();
                Process proc = CoreLauncher.launch(runtime, appContext.getFilesDir());
                process = proc;
                long launchedPid = extractPid(proc);
                CoreRuntimeState.corePid = launchedPid > 0L ? (int) launchedPid : -1;
                if (CoreRuntimeState.corePid > 1) {
                    setProcessThreadsNice(CoreRuntimeState.corePid, -2);
                }

                final CoreLogWriter.RotatingWriter streamWriter = log;
                java.util.concurrent.atomic.AtomicBoolean bound = new java.util.concurrent.atomic.AtomicBoolean();
                Thread streamer = new Thread(() -> streamLog(proc, streamWriter, bound), "CoreStreamThread");
                streamer.setDaemon(true);
                streamer.start();

                if (!waitForReady(proc, log, bound)) {
                    clearCoreStateFile(appContext.getFilesDir());
                    if (stopping) {
                        break;
                    }
                    // A pre-ready SIGILL means the detected CPU features are wrong; retry once
                    // on the baseline instruction set before declaring the launch fatal.
                    if (!ProcessUtils.isAlive(proc) && ProcessUtils.exitCode(proc) == 132
                            && !CoreEnvironment.isSafeArmGodebugFallbackEnabled()) {
                        CoreEnvironment.enableSafeArmGodebugFallback();
                        Log.w(TAG, "core died with SIGILL before ready; retrying with safe GODEBUG");
                        CoreLogWriter.writeLine(log,
                                "core died with SIGILL before ready; retrying with safe GODEBUG");
                        CoreRuntimeState.lastError = null;
                        destroy(proc);
                        continue;
                    }
                    // Ready timeout / launch death is fatal: no blind auto-restart.
                    if (CoreRuntimeState.lastError == null) {
                        CoreRuntimeState.lastError =
                                "core did not become ready within " + CoreReadyProbe.READY_TIMEOUT_MS + "ms";
                        CoreLogWriter.writeLine(log, CoreRuntimeState.lastError);
                        CoreRuntimeState.notifyStateChanged();
                    }
                    destroy(proc);
                    break;
                }

                long readyAt = System.currentTimeMillis();
                try {
                    proc.waitFor();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                CoreRuntimeState.corePid = -1;
                clearCoreStateFile(appContext.getFilesDir());
                if (stopping) {
                    break;
                }

                int code = ProcessUtils.exitCode(proc);
                boolean sustained = System.currentTimeMillis() - readyAt >= CoreRestartPolicy.SUSTAINED_READY_MS;
                if (sustained || code != 132) {
                    consecutiveSigill = 0;
                }
                if (code == 132) {
                    consecutiveSigill++;
                    if (consecutiveSigill >= 2 && !CoreEnvironment.isSafeArmGodebugFallbackEnabled()) {
                        CoreEnvironment.enableSafeArmGodebugFallback();
                        Log.w(TAG, "repeated SIGILL from the core; falling back to safe GODEBUG flags");
                    }
                }
                if (sustained) {
                    attempt = 0;
                }
                CoreRuntimeState.serverUrl = null;
                attempt++;
                String tail = getLastLinesFromLog(appContext.getFilesDir(), 15);
                if (attempt > CoreRestartPolicy.MAX_RESTARTS) {
                    CoreRuntimeState.restarting = false;
                    CoreRuntimeState.lastError = "core crashed " + CoreRestartPolicy.MAX_RESTARTS
                            + " times; giving up (last exit code " + code + ")"
                            + (tail.isEmpty() ? "" : "\n--- core.log tail ---\n" + tail);
                    CoreLogWriter.writeLine(log, CoreRuntimeState.lastError);
                    CoreRuntimeState.notifyStateChanged();
                    com.agy.log.CrashRecorder.recordCrash(appContext, code, System.currentTimeMillis() - readyAt, CoreRuntimeState.lastError, logBuffer);
                    break;
                }
                long delay = CoreRestartPolicy.delayFor(attempt);
                CoreRuntimeState.restarting = true;
                CoreRuntimeState.lastError = "core exited unexpectedly (code " + code
                        + "); restarting in " + (delay / 1000) + "s (attempt "
                        + attempt + "/" + CoreRestartPolicy.MAX_RESTARTS + ")"
                        + (tail.isEmpty() ? "" : "\n--- core.log tail ---\n" + tail);
                Log.w(TAG, CoreRuntimeState.lastError);
                CoreLogWriter.writeLine(log, CoreRuntimeState.lastError);
                CoreRuntimeState.notifyStateChanged();
                com.agy.log.CrashRecorder.recordCrash(appContext, code, System.currentTimeMillis() - readyAt, CoreRuntimeState.lastError, logBuffer);
                CoreLogWriter.closeQuietly(log);
                log = null;
                sleepInterruptible(delay);
            } catch (Exception e) {
                if (stopping) {
                    break;
                }
                Log.e(TAG, "core start failed", e);
                CoreRuntimeState.lastError = ErrorText.describe(e);
                CoreLogWriter.writeLine(log, "core start failed: " + CoreRuntimeState.lastError);
                CoreRuntimeState.notifyStateChanged();
                // install/launch failure: fail-closed, user retries from the splash.
                break;
            } finally {
                CoreLogWriter.closeQuietly(log);
            }
        }
    }

    private boolean waitForReady(Process proc, CoreLogWriter.RotatingWriter log,
                                 java.util.concurrent.atomic.AtomicBoolean bound) {
        long start = System.currentTimeMillis();
        String csrf = runtime.getCsrfToken();
        int port = CoreRuntimeState.httpsPort;
        long retrySleepMs = 25L;
        while (System.currentTimeMillis() - start < CoreReadyProbe.READY_TIMEOUT_MS) {
            if (stopping) {
                return false;
            }
            if (!ProcessUtils.isAlive(proc)) {
                int code = ProcessUtils.exitCode(proc);
                ProcessUtils.sleep(200);
                String lastLogs = getLastLinesFromLog(appContext.getFilesDir(), 10);
                CoreRuntimeState.lastError = "core process exited before it became ready (exit code " + code + ")"
                        + (lastLogs.isEmpty() ? "" : "\n--- core.log tail ---\n" + lastLogs);
                CoreLogWriter.writeLine(log, CoreRuntimeState.lastError);
                CoreRuntimeState.notifyStateChanged();
                return false;
            }
            // Only pin after this child confirms ownership of the fixed HTTPS port.
            if (bound.get() && CoreReadyProbe.probeOnce(appContext, port) && ProcessUtils.isAlive(proc)) {
                long readyAt = System.currentTimeMillis();
                long pid = extractPid(proc);
                CoreRuntimeState.corePid = pid > 0L ? (int) pid : -1;
                CoreRuntimeState.serverUrl = CoreUrl.startUrl(port, csrf);
                CoreRuntimeState.lastError = null;
                CoreRuntimeState.restarting = false;
                CoreRuntimeState.readyGeneration++;
                CoreRuntimeState.notifyStateChanged();
                writeCoreStateFile(appContext.getFilesDir(), port, csrf,
                        SystemGatewayServer.getActivePort(), pid, readyAt);
                String readyStatus = "core ready on 127.0.0.1:" + port;
                Log.i(TAG, readyStatus);
                CoreLogWriter.writeLine(log, readyStatus);
                WakeLockHolder.getShared().endBootLease(appContext);
                CoreIdleController.getShared().noteActivity("core_ready");
                if (pid > 1L) {
                    final int readyPid = (int) pid;
                    setProcessThreadsNice(readyPid, 0);
                    scheduleColdReclaim(appContext.getFilesDir(), readyPid);
                }
                return true;
            }
            ProcessUtils.sleep(retrySleepMs);
            retrySleepMs = Math.min(retrySleepMs * 2L, 250L);
        }
        return false;
    }

    public static boolean shouldFlushLogLineImmediately(String safeLine) {
        if (safeLine == null || safeLine.isEmpty()) {
            return false;
        }
        if (safeLine.contains("panic:")
                || safeLine.contains("fatal")
                || safeLine.contains("FATAL")
                || safeLine.contains("SIGILL")
                || safeLine.contains("SIGSEGV")
                || safeLine.contains("SIGABRT")
                || safeLine.contains("SIGBUS")) {
            return true;
        }
        String body = safeLine;
        final String glogPrefix = "ERROR: logging before google.Init:";
        int idx = body.indexOf(glogPrefix);
        if (idx >= 0) {
            body = body.substring(idx + glogPrefix.length()).trim();
            if (body.length() >= 2 && body.charAt(0) == 'E' && Character.isDigit(body.charAt(1))) {
                return true;
            }
        }
        return body.contains("ERROR");
    }

    private void streamLog(Process proc, CoreLogWriter.RotatingWriter log,
                           java.util.concurrent.atomic.AtomicBoolean bound) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!bound.get() && line.contains("listening on fixed port at "
                        + CoreRuntimeState.httpsPort + " for HTTPS")) {
                    bound.set(true);
                }
                String safeLine = SensitiveDataRedactor.redactLine(line);
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, safeLine);
                }
                if (logBuffer != null) {
                    logBuffer.appendLine(safeLine);
                }
                boolean flushNow = shouldFlushLogLineImmediately(safeLine);
                CoreLogWriter.writeRedactedLine(log, safeLine, flushNow);
                openUrlWatcher.handleStreamLine(line);
                if (coreEventWatcher != null) {
                    coreEventWatcher.handleRedactedStreamLine(safeLine);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "log stream ended", e);
        }
    }

    /** Atomically writes {@code files/logs/core.state.json} with strict 0600 permissions. */
    static void writeCoreStateFile(File filesDir, int httpsPort, String csrfToken,
                                   int gatewayPort, long pid, long readyAtMs) {
        if (filesDir == null) {
            return;
        }
        File target = new File(filesDir, CORE_STATE_REL_PATH);
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "cannot create logs dir for core.state.json");
            return;
        }
        JSONObject state = new JSONObject();
        try {
            state.put("ready", true);
            state.put(CoreIpc.EXTRA_TLS_CERT, CoreReadyProbe.sessionCertificate());
            state.put("https_port", httpsPort);
            state.put("csrf_token", csrfToken != null ? csrfToken : "");
            state.put("base_url", "https://127.0.0.1:" + httpsPort);
            state.put("gateway_port", gatewayPort);
            state.put("pid", pid);
            state.put("ready_at", readyAtMs);
        } catch (Exception e) {
            Log.w(TAG, "failed building core.state.json: " + e.getMessage());
            return;
        }

        String jsonText;
        try {
            jsonText = state.toString(2) + "\n";
        } catch (Exception e) {
            Log.w(TAG, "failed serializing core.state.json: " + e.getMessage());
            return;
        }
        if (!AtomicFileWriter.writePrivateText(target, jsonText)) {
            Log.w(TAG, "failed writing core.state.json");
        }
    }

    /** Removes {@code files/logs/core.state.json} when the core is stopped or crashed. */
    public static void clearCoreStateFile(File filesDir) {
        if (filesDir == null) {
            return;
        }
        File target = new File(filesDir, CORE_STATE_REL_PATH);
        if (target.exists() && !target.delete()) {
            Log.w(TAG, "failed to remove stale core.state.json");
        }
    }

    /** Adjusts Linux nice priority of the core process threads (0 foreground, +10 background). */
    public static void setCoreBackgroundPriority(final boolean background) {
        setCoreBackgroundPriority(background, false, null);
    }

    /**
     * Adjusts core CPU affinity and nice priority:
     * - background + !activeWork -> efficiency cores + nice +10
     * - background + activeWork  -> all cores + nice 0 (do not throttle active agents)
     * - foreground               -> all cores + nice 0
     */
    public static void setCoreBackgroundPriority(final boolean background, final boolean activeWork,
                                                 final File filesDir) {
        final int pid = CoreRuntimeState.corePid;
        if (pid <= 1) {
            return;
        }
        final boolean throttle = background && !activeWork;
        final String profile = throttle ? "efficiency" : "all";
        final String niceStr = throttle ? "10" : "0";
        final String priorityKey = pid + ":" + profile + ":" + niceStr + ":" + activeWork;
        synchronized (PRIORITY_CACHE_LOCK) {
            if (priorityKey.equals(lastPriorityKey)) {
                return;
            }
            lastPriorityKey = priorityKey;
        }
        BG.execute(new Runnable() {
            @Override
            public void run() {
                int targetNice = throttle ? 10 : 0;
                if (NativeProcessBridge.tryCpuTune(pid, profile, targetNice)) {
                    return;
                }
                File agyBin = resolveNativeAgy(filesDir);
                if (agyBin != null) {
                    if (runQuietNativeCommand(agyBin, "cpu-tune", String.valueOf(pid), profile, niceStr)) {
                        return;
                    }
                }
                setProcessThreadsNice(pid, targetNice);
            }
        });
    }

    /** Runs `agy mem-reclaim <pid> --mode pageout --anon-only` on core (and optionally child node MCPs) off-thread. */
    public static void reclaimCoreMemoryAsync(final File filesDir, final int corePid,
                                              final boolean includeChildren) {
        if (filesDir == null || corePid <= 1) {
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        long prev = LAST_RECLAIM_ELAPSED_MS.get();
        if (prev > 0L && (now - prev) < RECLAIM_COOLDOWN_MS) {
            return;
        }
        if (!LAST_RECLAIM_ELAPSED_MS.compareAndSet(prev, now)) {
            return;
        }
        final File agyBin = resolveNativeAgy(filesDir);
        if (agyBin == null && !NativeProcessBridge.isAvailable()) {
            return;
        }
        BG.execute(new Runnable() {
            @Override
            public void run() {
                if (!NativeProcessBridge.tryMemReclaim(corePid, "pageout", true, 0) && agyBin != null) {
                    runQuietNativeCommand(agyBin, "mem-reclaim", String.valueOf(corePid),
                            "--mode", "pageout", "--anon-only");
                }
                if (includeChildren) {
                    reclaimNodeChildren(agyBin, corePid);
                }
            }
        });
    }

    private static void scheduleColdReclaim(final File filesDir, final int corePid) {
        final File agyBin = resolveNativeAgy(filesDir);
        if ((agyBin == null && !NativeProcessBridge.isAvailable()) || corePid <= 1) {
            return;
        }
        ScheduledFuture<?> prev = coldReclaimFuture;
        if (prev != null) {
            prev.cancel(false);
        }
        coldReclaimFuture = BG.schedule(new Runnable() {
            @Override
            public void run() {
                if (CoreRuntimeState.corePid == corePid
                        && !CoreIdleController.getShared().isUiForeground()
                        && !NativeAgentStateObserver.hasActiveAgents()) {
                    if (!NativeProcessBridge.tryMemReclaim(corePid, "cold", true, 0) && agyBin != null) {
                        runQuietNativeCommand(agyBin, "mem-reclaim", String.valueOf(corePid),
                                "--mode", "cold", "--anon-only");
                    }
                }
            }
        }, 8_000L, TimeUnit.MILLISECONDS);
    }

    private static File resolveNativeAgy(File filesDir) {
        if (filesDir == null) {
            return null;
        }
        File rt = new File(filesDir, "runtime/bin/agy");
        if (rt.isFile() && rt.canExecute()) {
            return rt;
        }
        File usr = new File(filesDir, "usr/bin/agy");
        if (usr.isFile() && usr.canExecute()) {
            return usr;
        }
        return null;
    }

    private static boolean runQuietNativeCommand(File agyBin, String... args) {
        try {
            String[] cmd = new String[args.length + 1];
            cmd[0] = agyBin.getAbsolutePath();
            System.arraycopy(args, 0, cmd, 1, args.length);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (java.io.InputStream in = p.getInputStream()) {
                byte[] buf = new byte[256];
                while (in.read(buf) != -1) {
                }
            } catch (Throwable ignored) {
            }
            if (!p.waitFor(3000L, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setProcessThreadsNice(int pid, int targetNice) {
        long nowNs = System.nanoTime();
        if (pid == lastNicePid && targetNice == lastNiceVal && (nowNs - lastNiceAtNs) < 500_000_000L) {
            return;
        }
        lastNicePid = pid;
        lastNiceVal = targetNice;
        lastNiceAtNs = nowNs;
        File taskDir = new File("/proc/" + pid + "/task");
        String[] tids = taskDir.list();
        if (tids == null) {
            return;
        }
        int limit = Math.min(tids.length, 128);
        for (int i = 0; i < limit; i++) {
            try {
                int tid = Integer.parseInt(tids[i]);
                android.os.Process.setThreadPriority(tid, targetNice);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isAllDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static volatile long procScanBackoffUntilNs = 0L;
    private static final long PROC_SCAN_COOLDOWN_NS = 60_000_000_000L;

    private static void reclaimNodeChildren(File agyBin, int parentPid) {
        File taskDir = new File("/proc/" + parentPid + "/task");
        File[] tasks = taskDir.listFiles();
        boolean readAnyChildren = false;
        int processed = 0;
        if (tasks != null) {
            Set<Integer> seen = new HashSet<>();
            byte[] cbuf = new byte[512];
            for (File tDir : tasks) {
                if (processed >= MAX_RECLAIM_CHILDREN) {
                    break;
                }
                File childrenFile = new File(tDir, "children");
                try (FileInputStream in = new FileInputStream(childrenFile)) {
                    readAnyChildren = true;
                    int cn;
                    int val = 0;
                    boolean inNum = false;
                    while ((cn = in.read(cbuf)) > 0) {
                        for (int i = 0; i < cn; i++) {
                            byte b = cbuf[i];
                            if (b >= '0' && b <= '9') {
                                val = val * 10 + (b - '0');
                                inNum = true;
                            } else if (inNum) {
                                int childPid = val;
                                val = 0;
                                inNum = false;
                                if (childPid > 1 && seen.add(childPid)
                                        && isNodeProcess(new File("/proc/" + childPid))) {
                                    if (!NativeProcessBridge.tryMemReclaim(childPid, "pageout", true, 0) && agyBin != null) {
                                        runQuietNativeCommand(agyBin, "mem-reclaim", String.valueOf(childPid),
                                                "--mode", "pageout", "--anon-only");
                                    }
                                    processed++;
                                    if (processed >= MAX_RECLAIM_CHILDREN) {
                                        break;
                                    }
                                }
                            }
                        }
                        if (processed >= MAX_RECLAIM_CHILDREN) {
                            break;
                        }
                    }
                    if (inNum && val > 1 && processed < MAX_RECLAIM_CHILDREN
                            && seen.add(val) && isNodeProcess(new File("/proc/" + val))) {
                        if (!NativeProcessBridge.tryMemReclaim(val, "pageout", true, 0) && agyBin != null) {
                            runQuietNativeCommand(agyBin, "mem-reclaim", String.valueOf(val),
                                    "--mode", "pageout", "--anon-only");
                        }
                        processed++;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (readAnyChildren) {
            return;
        }
        // Avoid repeated full /proc scans when kernel/SELinux denies /task/*/children.
        long nowNs = System.nanoTime();
        if (nowNs < procScanBackoffUntilNs) {
            return;
        }
        procScanBackoffUntilNs = nowNs + PROC_SCAN_COOLDOWN_NS;
        File[] entries = new File("/proc").listFiles();
        if (entries == null) {
            return;
        }
        byte[] buf = new byte[256];
        for (File entry : entries) {
            if (processed >= MAX_RECLAIM_CHILDREN) {
                break;
            }
            String name = entry.getName();
            if (!isAllDigits(name)) {
                continue;
            }
            try (FileInputStream in = new FileInputStream(new File(entry, "stat"))) {
                int n = in.read(buf);
                if (n <= 0) continue;
                String stat = new String(buf, 0, n, StandardCharsets.US_ASCII);
                int rparen = stat.lastIndexOf(')');
                if (rparen <= 0 || rparen + 2 >= stat.length()) continue;
                String[] rest = stat.substring(rparen + 2).trim().split("\\s+");
                if (rest.length >= 2 && Long.parseLong(rest[1]) == parentPid) {
                    int childPid = Integer.parseInt(name);
                    if (childPid > 1 && isNodeProcess(entry)) {
                        if (!NativeProcessBridge.tryMemReclaim(childPid, "pageout", true, 0) && agyBin != null) {
                            runQuietNativeCommand(agyBin, "mem-reclaim", String.valueOf(childPid),
                                    "--mode", "pageout", "--anon-only");
                        }
                        processed++;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isNodeProcess(File procEntry) {
        try (FileInputStream in = new FileInputStream(new File(procEntry, "cmdline"))) {
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) return false;
            String cmd = new String(buf, 0, n, StandardCharsets.UTF_8);
            return cmd.contains("/node") || cmd.startsWith("node");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long extractPid(Process proc) {
        if (proc == null) {
            return -1L;
        }
        Class<?> cls = proc.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField("pid");
                f.setAccessible(true);
                Object v = f.get(proc);
                if (v instanceof Number) {
                    return ((Number) v).longValue();
                }
            } catch (Throwable ignored) {
            }
            cls = cls.getSuperclass();
        }
        return -1L;
    }

    private void sleepInterruptible(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!stopping) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) {
                return;
            }
            ProcessUtils.sleep(Math.min(left, 250));
        }
    }

    private static void destroy(Process proc) {
        boolean exited = false;
        if (proc != null) {
            long corePid = extractPid(proc);
            terminateDirectChildren(corePid, false);
            try {
                proc.destroy();
            } catch (Exception ignored) {
            }
            try {
                exited = proc.waitFor(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
            }
            if (!exited) {
                terminateDirectChildren(corePid, true);
                try {
                    proc.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }
        if (proc == null || !exited) {
            CoreLauncher.killOrphanCoreProcesses();
        }
    }

    private static void terminateDirectChildren(long parentPid, boolean force) {
        if (parentPid <= 1L || parentPid == android.os.Process.myPid()) {
            return;
        }
        File[] entries = new File("/proc").listFiles();
        if (entries == null) {
            return;
        }
        int sig = force ? 9 : 15;
        byte[] buf = new byte[256];
        for (File entry : entries) {
            String name = entry.getName();
            if (!isAllDigits(name)) {
                continue;
            }
            try (FileInputStream in = new FileInputStream(new File(entry, "stat"))) {
                int n = in.read(buf);
                if (n <= 0) continue;
                String stat = new String(buf, 0, n, StandardCharsets.US_ASCII);
                int rparen = stat.lastIndexOf(')');
                if (rparen <= 0 || rparen + 2 >= stat.length()) continue;
                String[] rest = stat.substring(rparen + 2).trim().split("\\s+");
                if (rest.length >= 2 && Long.parseLong(rest[1]) == parentPid) {
                    int childPid = Integer.parseInt(name);
                    if (childPid > 1 && childPid != android.os.Process.myPid()) {
                        Os.kill(childPid, sig);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static String getLastLinesFromLog(File filesDir, int maxLines) {
        return readTailLines(new File(filesDir, "logs/core.log"), maxLines, 64 * 1024);
    }

    /** Reads at most {@code maxTailBytes} from the end of {@code logFile} and redacts the last {@code maxLines}. */
    public static String readTailLines(File logFile, int maxLines, int maxTailBytes) {
        if (logFile == null || !logFile.isFile() || maxLines <= 0 || maxTailBytes <= 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            long len = raf.length();
            if (len <= 0L) {
                return "";
            }
            long start = Math.max(0L, len - maxTailBytes);
            int toRead = (int) (len - start);
            byte[] buf = new byte[toRead];
            raf.seek(start);
            raf.readFully(buf);
            String chunk = new String(buf, StandardCharsets.UTF_8);
            if (start > 0L) {
                int firstNl = chunk.indexOf('\n');
                if (firstNl < 0) {
                    return "";
                }
                chunk = chunk.substring(firstNl + 1);
            }
            String[] rawLines = chunk.split("\n", -1);
            int end = rawLines.length;
            if (end > 0 && rawLines[end - 1].isEmpty()) {
                end--;
            }
            int from = Math.max(0, end - maxLines);
            StringBuilder joined = new StringBuilder();
            for (int i = from; i < end; i++) {
                if (joined.length() > 0) {
                    joined.append('\n');
                }
                joined.append(SensitiveDataRedactor.redactLine(rawLines[i]));
            }
            return joined.toString();
        } catch (Exception ignored) {
            return "";
        }
    }
}
