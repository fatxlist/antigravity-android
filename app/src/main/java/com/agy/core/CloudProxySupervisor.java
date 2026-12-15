package com.agy.core;

import android.content.Context;
import android.util.Log;

import com.agy.BuildConfig;
import com.agy.ai.ExternalModelStore;
import com.agy.runtime.RuntimeManager;
import com.agy.util.SensitiveDataRedactor;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;

/**
 * Manages the native {@code agy cloud-proxy} loopback process for external
 * OpenAI-compatible models (DeepSeek, etc.). Fail-safe: if disabled or startup
 * fails, {@link #getActiveEndpointUrl()} returns {@code null} and the core
 * talks directly to Google CloudCode.
 */
public final class CloudProxySupervisor {

    private static final String TAG = "CloudProxySupervisor";
    private static final int STARTUP_TIMEOUT_MS = 2000;

    private static volatile Process proxyProcess;
    private static volatile boolean running;
    private static volatile String activeAuthToken;
    private static final int PORT = BuildConfig.CLOUD_PROXY_PORT;

    private CloudProxySupervisor() {
    }

    public static int getPort() {
        return PORT;
    }

    public static boolean isRunning() {
        if (running && isAlive(proxyProcess) && probeHealthz(PORT, 150)) {
            return true;
        }
        return CoreIpc.isCachedCloudProxyRunning() && probeHealthz(PORT, 150);
    }

    public static String getActiveEndpointUrl() {
        String tok = activeAuthToken;
        return running && isAlive(proxyProcess) && tok != null
                ? ("http://127.0.0.1:" + PORT + "/p/" + tok)
                : null;
    }

    private static String generateAuthToken() {
        byte[] rnd = new byte[32];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder(rnd.length * 2);
        for (byte b : rnd) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    public static synchronized boolean ensureStartedIfNeeded(RuntimeManager rm) {
        if (rm == null) {
            stop();
            return false;
        }
        Context ctx = rm.appContext();
        File filesDir = ctx.getFilesDir();
        if (!ExternalModelStore.hasActiveExternalModels(filesDir)) {
            stop();
            return false;
        }

        if (isAlive(proxyProcess) && probeHealthz(PORT, 150)) {
            running = true;
            return true;
        }

        stop();

        File agyBin = new File(rm.getBinDir(), "agy");
        if (!agyBin.isFile() || !agyBin.canExecute()) {
            File usrBinAgy = new File(filesDir, "usr/bin/agy");
            if (usrBinAgy.isFile() && usrBinAgy.canExecute()) {
                agyBin = usrBinAgy;
            }
        }
        if (!agyBin.isFile() || !agyBin.canExecute()) {
            Log.w(TAG, "agy binary missing or not executable; skipping cloud-proxy");
            return false;
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(
                    agyBin.getAbsolutePath(),
                    "cloud-proxy",
                    "--port", String.valueOf(PORT),
                    "--config", ExternalModelStore.configFile(filesDir).getAbsolutePath(),
                    "--slots", ExternalModelStore.slotsFile(filesDir).getAbsolutePath()
            );
            pb.directory(filesDir);
            pb.redirectErrorStream(true);
            String authToken = generateAuthToken();
            activeAuthToken = authToken;
            Map<String, String> env = pb.environment();
            env.put("HOME", filesDir.getAbsolutePath());
            env.put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
            env.put("SSL_CERT_FILE", rm.getCertFile().getAbsolutePath());
            env.put("AGY_PROXY_TOKEN", authToken);
            env.put("RUST_BACKTRACE", "0");
            env.remove("LD_PRELOAD");
            env.remove("LD_LIBRARY_PATH");

            final Process proc = pb.start();
            proxyProcess = proc;
            startLogDrain(proc);

            long deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS;
            while (System.currentTimeMillis() < deadline) {
                if (!isAlive(proc)) {
                    break;
                }
                if (probeHealthz(PORT, 150)) {
                    running = true;
                    CoreRuntimeState.notifyStateChanged();
                    Log.i(TAG, "cloud-proxy ready on 127.0.0.1:" + PORT);
                    return true;
                }
                Thread.sleep(10);
            }
            Log.w(TAG, "cloud-proxy failed readiness check; falling back to direct CloudCode");
            stop();
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "cloud-proxy launch failed: " + t.getMessage());
            stop();
            return false;
        }
    }

    public static synchronized void stop() {
        boolean wasRunning = running;
        running = false;
        activeAuthToken = null;
        Process proc = proxyProcess;
        proxyProcess = null;
        if (proc != null) {
            try {
                proc.destroy();
                if (isAlive(proc)) {
                    proc.destroyForcibly();
                }
            } catch (Throwable ignored) {
            }
        }
        if (wasRunning) {
            CoreRuntimeState.notifyStateChanged();
        }
    }

    private static boolean isAlive(Process proc) {
        if (proc == null) {
            return false;
        }
        try {
            proc.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static boolean probeHealthz(int port, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port + "/healthz");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            return conn.getResponseCode() == 200;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static void startLogDrain(final Process proc) {
        Thread t = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    Log.d(TAG, SensitiveDataRedactor.redactLine(line));
                }
            } catch (Throwable ignored) {
            }
        }, "CloudProxyLog");
        t.setDaemon(true);
        t.start();
    }
}
