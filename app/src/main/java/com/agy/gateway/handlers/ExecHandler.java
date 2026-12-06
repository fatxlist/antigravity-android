package com.agy.gateway.handlers;

import android.content.Context;
import android.system.Os;
import android.util.Log;

import com.agy.BuildConfig;
import com.agy.log.CommandHistory;
import com.agy.log.CommandRecord;
import com.agy.log.LogRingBuffer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Handles command execution with optional async mode, incremental polling, and cancellation.
 *
 * Commands (via GatewayDispatcher): exec (sync default; async when payload.async=true),
 * exec_start, exec_status, exec_cancel, exec_list.
 */
public final class ExecHandler {

    private static final String TAG = "ExecHandler";
    public static final long MIN_TIMEOUT_MS = 1_000L;
    public static final long DEFAULT_TIMEOUT_MS = 30_000L;
    public static final long MAX_TIMEOUT_MS = 300_000L;
    private static final int MAX_OUTPUT_CHARS = 256 * 1024; // 256 KB per stream
    private static final long TASK_RETENTION_MS = 10 * 60 * 1000L;
    private static final int MAX_RETAINED_TASKS = 32;
    private static final int MAX_RETAINED_OUTPUT_CHARS = 2 * 1024 * 1024;

    private final Context context;
    private final CommandHistory history;
    private final LogRingBuffer logBuffer;
    private final ConcurrentHashMap<String, ExecTask> tasks = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor taskExecutor = new ThreadPoolExecutor(
            4, 4, 15L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16),
            daemonFactory("ExecTask-"));
    private final ThreadPoolExecutor drainExecutor = new ThreadPoolExecutor(
            16, 16, 15L, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(),
            daemonFactory("ExecDrain-"));

    public ExecHandler(Context context, CommandHistory history, LogRingBuffer logBuffer) {
        this.context = context.getApplicationContext();
        this.history = history;
        this.logBuffer = logBuffer;
        this.taskExecutor.allowCoreThreadTimeOut(true);
        this.drainExecutor.allowCoreThreadTimeOut(true);
    }

    public static long clampTimeoutMs(long requestedMs) {
        if (requestedMs <= 0L) {
            return DEFAULT_TIMEOUT_MS;
        }
        return Math.max(MIN_TIMEOUT_MS, Math.min(requestedMs, MAX_TIMEOUT_MS));
    }

    private static ThreadFactory daemonFactory(final String prefix) {
        return new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        };
    }

    public boolean hasRunningTasks() {
        for (ExecTask t : tasks.values()) {
            if (!t.isTerminal()) {
                return true;
            }
        }
        return false;
    }

    public void shutdown() {
        final List<ExecTask> running = new ArrayList<>();
        for (ExecTask t : tasks.values()) {
            if (!t.isTerminal()) {
                running.add(t);
            }
        }
        taskExecutor.shutdownNow();
        drainExecutor.shutdownNow();
        if (!running.isEmpty()) {
            Thread stopper = new Thread(() -> {
                for (ExecTask t : running) {
                    t.cancel();
                }
            }, "ExecShutdown");
            stopper.setDaemon(true);
            stopper.start();
        }
    }

    /** Synchronous exec for backward compatibility; supports payload.async=true. */
    public JSONObject handle(JSONObject payload) {
        if (payload != null && payload.optBoolean("async", false)) {
            return start(payload);
        }
        ExecSpec spec = ExecSpec.from(payload, context);
        JSONObject err = spec.validate();
        if (err != null) return err;
        ExecTask task = new ExecTask(spec, history, logBuffer);
        task.runBlocking();
        JSONObject res = task.toResultJson(0, 0, true);
        try {
            res.put("ok", "SUCCESS".equals(task.getStatus()));
        } catch (Exception ignored) {}
        return res;
    }

    public JSONObject start(JSONObject payload) {
        cleanupTasks();
        ExecSpec spec = ExecSpec.from(payload, context);
        JSONObject err = spec.validate();
        if (err != null) return err;
        ExecTask task = new ExecTask(spec, history, logBuffer);
        tasks.put(task.id, task);
        try {
            taskExecutor.submit(task::runBlocking);
        } catch (RejectedExecutionException rej) {
            tasks.remove(task.id, task);
            JSONObject busy = new JSONObject();
            try {
                busy.put("ok", false);
                busy.put("error", "too many concurrent exec tasks");
            } catch (Exception ignored) {}
            return busy;
        }
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", true);
            resp.put("id", task.id);
            resp.put("status", "RUNNING");
            resp.put("async", true);
        } catch (Exception ignored) {}
        return resp;
    }

    public JSONObject status(JSONObject payload) {
        cleanupTasks();
        String id = payload != null ? payload.optString("id", "").trim() : "";
        int outOff = payload != null ? Math.max(0, payload.optInt("stdout_offset", 0)) : 0;
        int errOff = payload != null ? Math.max(0, payload.optInt("stderr_offset", 0)) : 0;
        boolean includeOutput = payload == null || payload.optBoolean("include_output", true);
        ExecTask task = tasks.get(id);
        if (task == null) {
            if (history != null) {
                CommandRecord rec = history.getById(id);
                if (rec != null) {
                    JSONObject resp = rec.toJson();
                    try {
                        resp.put("ok", true);
                        resp.put("found", true);
                        resp.put("running", false);
                    } catch (Exception ignored) {}
                    return resp;
                }
            }
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "unknown id");
                err.put("id", id);
            } catch (Exception ignored) {}
            return err;
        }
        return task.toResultJson(outOff, errOff, includeOutput);
    }

    public JSONObject cancel(JSONObject payload) {
        String id = payload != null ? payload.optString("id", "").trim() : "";
        ExecTask task = tasks.get(id);
        if (task == null) {
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "unknown id");
                err.put("id", id);
            } catch (Exception ignored) {}
            return err;
        }
        task.cancel();
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", true);
            resp.put("id", id);
            resp.put("status", task.getStatus());
        } catch (Exception ignored) {}
        return resp;
    }

    public JSONObject list(JSONObject payload) {
        cleanupTasks();
        boolean activeOnly = payload != null && payload.optBoolean("active_only", false);
        int limit = payload != null ? Math.max(1, Math.min(payload.optInt("limit", 20), 100)) : 20;
        JSONArray arr = new JSONArray();
        try {
            int n = 0;
            for (ExecTask t : tasks.values()) {
                if (n >= limit) break;
                if (activeOnly && t.isTerminal()) continue;
                JSONObject o = new JSONObject();
                o.put("id", t.id);
                o.put("status", t.getStatus());
                o.put("running", !t.isTerminal());
                o.put("cmd", t.cmdText());
                o.put("duration_ms", t.durationMs());
                arr.put(o);
                n++;
            }
        } catch (Exception ignored) {}
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", true);
            resp.put("tasks", arr);
        } catch (Exception ignored) {}
        return resp;
    }

    private void cleanupTasks() {
        long now = System.currentTimeMillis();
        List<Map.Entry<String, ExecTask>> terminal = new ArrayList<>();
        int totalChars = 0;
        Iterator<Map.Entry<String, ExecTask>> it = tasks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ExecTask> entry = it.next();
            ExecTask t = entry.getValue();
            if (!t.isTerminal()) {
                continue;
            }
            if (t.finishedAt > 0 && (now - t.finishedAt) > TASK_RETENTION_MS) {
                it.remove();
            } else {
                totalChars += t.retainedChars();
                terminal.add(entry);
            }
        }
        if (terminal.size() > MAX_RETAINED_TASKS || totalChars > MAX_RETAINED_OUTPUT_CHARS) {
            Collections.sort(terminal, new Comparator<Map.Entry<String, ExecTask>>() {
                @Override
                public int compare(Map.Entry<String, ExecTask> a, Map.Entry<String, ExecTask> b) {
                    return Long.compare(a.getValue().finishedAt, b.getValue().finishedAt);
                }
            });
            int remainingCount = terminal.size();
            for (Map.Entry<String, ExecTask> entry : terminal) {
                if (remainingCount <= MAX_RETAINED_TASKS && totalChars <= MAX_RETAINED_OUTPUT_CHARS) {
                    break;
                }
                if (tasks.remove(entry.getKey(), entry.getValue())) {
                    remainingCount--;
                    totalChars -= entry.getValue().retainedChars();
                }
            }
        }
    }

    private static final class ExecSpec {
        final String cmd;
        final String source;
        final long timeoutMs;
        final boolean useRish;
        final String cwdPath;

        private ExecSpec(String cmd, String source, long timeoutMs, boolean useRish, String cwdPath) {
            this.cmd = cmd;
            this.source = source;
            this.timeoutMs = timeoutMs;
            this.useRish = useRish;
            this.cwdPath = cwdPath;
        }

        static ExecSpec from(JSONObject payload, Context context) {
            if (payload == null) payload = new JSONObject();
            return new ExecSpec(
                    payload.optString("cmd", "").trim(),
                    payload.optString("source", "agent"),
                    clampTimeoutMs(payload.optLong("timeout_ms", DEFAULT_TIMEOUT_MS)),
                    payload.optBoolean("rish", false),
                    payload.optString("cwd", context.getFilesDir().getAbsolutePath()));
        }

        JSONObject validate() {
            if (cmd.isEmpty()) {
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("error", "empty command");
                } catch (Exception ignored) {}
                return err;
            }
            return null;
        }
    }

    private final class ExecTask {
        final String id = "cmd_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 4);
        private final ExecSpec spec;
        private final CommandHistory taskHistory;
        private final LogRingBuffer taskLogBuffer;
        private final long startTime = System.currentTimeMillis();
        private final Object lock = new Object();
        private final StringBuilder stdoutBuf = new StringBuilder();
        private final StringBuilder stderrBuf = new StringBuilder();
        private volatile Process process;
        private volatile String status = "RUNNING";
        private volatile int exitCode = -1;
        private volatile long finishedAt = 0;
        private volatile boolean cancelled = false;

        ExecTask(ExecSpec spec, CommandHistory history, LogRingBuffer logBuffer) {
            this.spec = spec;
            this.taskHistory = history;
            this.taskLogBuffer = logBuffer;
        }

        String getStatus() { return status; }
        boolean isTerminal() { return !"RUNNING".equals(status) && !"CANCELLING".equals(status); }
        String cmdText() { return spec.cmd; }
        long durationMs() { return Math.max(0, (finishedAt > 0 ? finishedAt : System.currentTimeMillis()) - startTime); }
        int retainedChars() {
            synchronized (lock) {
                return stdoutBuf.length() + stderrBuf.length();
            }
        }

        void runBlocking() {
            if (BuildConfig.DEBUG) {
                String startMsg = String.format("[EXEC] START [%s] (source=%s): %s", id, spec.source, spec.cmd);
                Log.d(TAG, startMsg);
                if (taskLogBuffer != null) taskLogBuffer.append("exec", "DEBUG", startMsg);
            }
            Future<?> outFuture = null;
            Future<?> errFuture = null;
            try {
                ProcessBuilder pb;
                if (spec.useRish) {
                    pb = new ProcessBuilder(resolveRishPath(), "-c", spec.cmd);
                } else {
                    pb = new ProcessBuilder("/system/bin/sh", "-c", spec.cmd);
                }
                File cwd = new File(spec.cwdPath);
                if (cwd.isDirectory()) pb.directory(cwd);
                String home = context.getFilesDir().getAbsolutePath();
                String sysPath = System.getenv("PATH");
                pb.environment().put("HOME", home);
                pb.environment().put("PATH", home + "/usr/bin:" + home + "/runtime/bin:/system/bin"
                        + (sysPath != null && !sysPath.isEmpty() ? ":" + sysPath : ""));
                pb.environment().put("RISH_APPLICATION_ID", context.getPackageName());
                pb.environment().remove("LD_LIBRARY_PATH");

                process = pb.start();
                try { process.getOutputStream().close(); } catch (Exception ignored) {}
                outFuture = submitDrain(() -> drainStream(process.getInputStream(), stdoutBuf), "StdoutDrain-" + id);
                errFuture = submitDrain(() -> drainStream(process.getErrorStream(), stderrBuf), "StderrDrain-" + id);

                boolean finished = process.waitFor(spec.timeoutMs, TimeUnit.MILLISECONDS);
                if (cancelled) {
                    finish("CANCELLED", -1, outFuture, errFuture);
                } else if (finished) {
                    exitCode = process.exitValue();
                    awaitQuietly(outFuture, 800);
                    awaitQuietly(errFuture, 800);
                    status = (exitCode == 0) ? "SUCCESS" : "FAILED";
                } else {
                    terminateProcess(process);
                    cancelFuture(outFuture);
                    cancelFuture(errFuture);
                    awaitQuietly(outFuture, 300);
                    awaitQuietly(errFuture, 300);
                    appendCapped(stderrBuf, "\n[Process timed out after " + spec.timeoutMs + "ms]");
                    status = "TIMEOUT";
                }
            } catch (Exception e) {
                if (cancelled) {
                    status = "CANCELLED";
                } else {
                    status = "ERROR";
                    appendCapped(stderrBuf, "\nExecution exception: " + e.getMessage());
                    Log.w(TAG, "exec error: " + e.getMessage());
                }
                cancelFuture(outFuture);
                cancelFuture(errFuture);
            } finally {
                finishedAt = System.currentTimeMillis();
                recordResult();
            }
        }

        private Future<?> submitDrain(Runnable r, String name) {
            try {
                return drainExecutor.submit(r);
            } catch (RejectedExecutionException rej) {
                java.util.concurrent.FutureTask<Void> ft = new java.util.concurrent.FutureTask<>(r, null);
                Thread t = new Thread(ft, name);
                t.setDaemon(true);
                t.start();
                return ft;
            }
        }

        private void finish(String st, int code, Future<?> outFuture, Future<?> errFuture) {
            terminateProcess(process);
            cancelFuture(outFuture);
            cancelFuture(errFuture);
            awaitQuietly(outFuture, 300);
            awaitQuietly(errFuture, 300);
            status = st;
            exitCode = code;
        }

        void cancel() {
            if (isTerminal()) return;
            cancelled = true;
            status = "CANCELLING";
            terminateProcess(process);
        }

        private void recordResult() {
            long durationMs = Math.max(0, finishedAt - startTime);
            String stdoutStr;
            String stderrStr;
            synchronized (lock) {
                stdoutStr = stdoutBuf.toString().trim();
                stderrStr = stderrBuf.toString().trim();
            }
            CommandRecord record = new CommandRecord(id, startTime, spec.cmd, exitCode, durationMs, stdoutStr, stderrStr, status, spec.source);
            if (taskHistory != null) taskHistory.record(record);
            if (BuildConfig.DEBUG) {
                String endMsg = String.format("[EXEC] DONE [%s] (exit=%d, %dms, status=%s)", id, exitCode, durationMs, status);
                Log.d(TAG, endMsg);
                if (taskLogBuffer != null) {
                    taskLogBuffer.append("exec", (exitCode == 0 ? "INFO" : "WARN"), endMsg);
                    if (!stderrStr.isEmpty()) taskLogBuffer.append("exec", "WARN", "[stderr] " + stderrStr);
                }
            }
        }

        JSONObject toResultJson(int stdoutOffset, int stderrOffset, boolean includeOutput) {
            JSONObject resp = new JSONObject();
            long now = System.currentTimeMillis();
            long durationMs = Math.max(0, (finishedAt > 0 ? finishedAt : now) - startTime);
            try {
                resp.put("ok", true);
                resp.put("id", id);
                resp.put("status", status);
                resp.put("running", !isTerminal());
                resp.put("exit_code", exitCode);
                resp.put("duration_ms", durationMs);
                resp.put("cmd", spec.cmd);
                resp.put("source", spec.source);
                if (includeOutput) {
                    synchronized (lock) {
                        String out = stdoutBuf.toString();
                        String err = stderrBuf.toString();
                        resp.put("stdout", slice(out, stdoutOffset));
                        resp.put("stderr", slice(err, stderrOffset));
                        resp.put("stdout_total", out.length());
                        resp.put("stderr_total", err.length());
                        resp.put("stdout_offset", Math.min(stdoutOffset, out.length()));
                        resp.put("stderr_offset", Math.min(stderrOffset, err.length()));
                    }
                }
            } catch (Exception ignored) {}
            return resp;
        }

        private void drainStream(InputStream in, StringBuilder out) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                int n;
                boolean truncated = false;
                while ((n = reader.read(buf)) != -1) {
                    synchronized (lock) {
                        if (out.length() >= MAX_OUTPUT_CHARS) {
                            truncated = true;
                        } else {
                            int remaining = MAX_OUTPUT_CHARS - out.length();
                            out.append(buf, 0, Math.min(n, remaining));
                            if (n > remaining) truncated = true;
                        }
                    }
                }
                if (truncated) appendCapped(out, "\n[output truncated]");
            } catch (Exception ignored) {}
        }

        private void appendCapped(StringBuilder out, String text) {
            if (text == null) return;
            synchronized (lock) {
                int remaining = MAX_OUTPUT_CHARS - out.length();
                if (remaining <= 0) return;
                if (text.length() <= remaining) out.append(text);
                else {
                    out.append(text, 0, remaining);
                    out.append("\n[output truncated]");
                }
            }
        }
    }

    private static String slice(String s, int offset) {
        if (s == null) return "";
        if (offset <= 0) return s;
        if (offset >= s.length()) return "";
        return s.substring(offset);
    }

    private static void terminateProcess(Process proc) {
        if (proc == null) return;
        int pid = extractPid(proc);
        signalDirectChildren(pid, 15);
        try { proc.destroy(); } catch (Exception ignored) {}
        try {
            if (!proc.waitFor(500, TimeUnit.MILLISECONDS)) {
                signalDirectChildren(pid, 9);
                proc.destroyForcibly();
                proc.waitFor(500, TimeUnit.MILLISECONDS);
            }
        } catch (Exception ignored) {
            signalDirectChildren(pid, 9);
            try { proc.destroyForcibly(); } catch (Exception ignored2) {}
        }
        try { if (proc.getInputStream() != null) proc.getInputStream().close(); } catch (Exception ignored) {}
        try { if (proc.getErrorStream() != null) proc.getErrorStream().close(); } catch (Exception ignored) {}
        try { if (proc.getOutputStream() != null) proc.getOutputStream().close(); } catch (Exception ignored) {}
    }

    private static int extractPid(Process proc) {
        Class<?> cls = proc.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField("pid");
                f.setAccessible(true);
                Object v = f.get(proc);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            } catch (Throwable ignored) {
            }
            cls = cls.getSuperclass();
        }
        return -1;
    }

    private static void signalDirectChildren(int parentPid, int signal) {
        if (parentPid <= 1 || parentPid == android.os.Process.myPid()) {
            return;
        }
        File procDir = new File("/proc");
        File[] entries = procDir.listFiles();
        if (entries == null) {
            return;
        }
        List<Integer> children = new ArrayList<>();
        byte[] buf = new byte[256];
        for (File entry : entries) {
            String name = entry.getName();
            if (!name.matches("\\d+")) {
                continue;
            }
            File statFile = new File(entry, "stat");
            try (FileInputStream in = new FileInputStream(statFile)) {
                int n = in.read(buf);
                if (n <= 0) continue;
                String stat = new String(buf, 0, n, StandardCharsets.US_ASCII);
                int rparen = stat.lastIndexOf(')');
                if (rparen <= 0 || rparen + 2 >= stat.length()) continue;
                String[] rest = stat.substring(rparen + 2).trim().split("\\s+");
                if (rest.length >= 2) {
                    int ppid = Integer.parseInt(rest[1]);
                    if (ppid == parentPid) {
                        children.add(Integer.parseInt(name));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        for (int childPid : children) {
            if (childPid > 1 && childPid != android.os.Process.myPid()) {
                try {
                    Os.kill(childPid, signal);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void awaitQuietly(Future<?> f, long ms) {
        if (f == null) return;
        try {
            f.get(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        }
    }

    private static void cancelFuture(Future<?> f) {
        if (f == null) return;
        try { f.cancel(true); } catch (Exception ignored) {}
    }

    private String resolveRishPath() {
        File files = context.getFilesDir();
        File[] candidates = new File[]{
                new File(files, "usr/bin/rish"),
                new File(files, "runtime/bin/rish"),
                new File(files, "bin/rish")
        };
        for (File candidate : candidates) {
            if (candidate.exists() && candidate.canExecute()) {
                return candidate.getAbsolutePath();
            }
        }
        for (File candidate : candidates) {
            if (candidate.exists()) {
                return candidate.getAbsolutePath();
            }
        }
        return new File(files, "usr/bin/rish").getAbsolutePath();
    }
}
