package com.agy;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.webkit.WebView;

import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Application entry point for process detection and multi-process WebView
 * data-directory isolation when secondary processes (such as {@code :core})
 * initialize a headless WebView.
 */
public final class AgyApplication extends Application {

    private static final String TAG = "AgyApplication";
    private static volatile String cachedProcessName;

    @Override
    public void onCreate() {
        super.onCreate();
        String procName = resolveProcessName(this);
        if (procName != null && procName.contains(":") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            String rawSuffix = procName.substring(procName.indexOf(':') + 1);
            String safeSuffix = sanitizeSuffix("core".equals(rawSuffix) ? "core_headless" : rawSuffix);
            try {
                WebView.setDataDirectorySuffix(safeSuffix);
            } catch (Throwable t) {
                Log.w(TAG, "setDataDirectorySuffix skipped: " + t.getMessage());
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isCoreProcess(this)) {
            Thread prewarm = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        WebView.getCurrentWebViewPackage();
                    } catch (Throwable ignored) {
                    }
                    ClassLoader cl = AgyApplication.class.getClassLoader();
                    try {
                        Class.forName("android.webkit.CookieManager", false, cl);
                    } catch (Throwable ignored) {
                    }
                }
            }, "AgyWebViewPrewarm");
            prewarm.setDaemon(true);
            prewarm.start();
        }
    }

    /** Returns true iff the current process is the dedicated {@code :core} service process. */
    public static boolean isCoreProcess(Context context) {
        String proc = resolveProcessName(context);
        return proc != null && proc.endsWith(":core");
    }

    /** Resolves the current process name without crashing in pure-JVM tests. */
    public static String resolveProcessName(Context context) {
        String cached = cachedProcessName;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        String name = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                name = Application.getProcessName();
            }
        } catch (Throwable ignored) {
        }
        if (name == null || name.isEmpty()) {
            name = readProcSelfCmdline();
        }
        if ((name == null || name.isEmpty()) && context != null) {
            try {
                int myPid = android.os.Process.myPid();
                android.app.ActivityManager am = (android.app.ActivityManager)
                        context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    java.util.List<android.app.ActivityManager.RunningAppProcessInfo> procs =
                            am.getRunningAppProcesses();
                    if (procs != null) {
                        for (android.app.ActivityManager.RunningAppProcessInfo info : procs) {
                            if (info != null && info.pid == myPid && info.processName != null) {
                                name = info.processName;
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (name != null && !name.isEmpty()) {
            cachedProcessName = name;
        }
        return name;
    }

    private static String readProcSelfCmdline() {
        try (FileInputStream in = new FileInputStream("/proc/self/cmdline")) {
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) {
                return null;
            }
            int end = 0;
            while (end < n && buf[end] != 0) {
                end++;
            }
            return end > 0 ? new String(buf, 0, end, StandardCharsets.UTF_8).trim() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String sanitizeSuffix(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "secondary";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.length() > 0 ? sb.toString() : "secondary";
    }
}
