package com.agy.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.view.FrameMetrics;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Dynamically scales the window/WebView frame-rate hint between 20 and 120 Hz
 * based on user touch/fling activity and device thermal status (Pixel 10 OLED).
 */
public final class AdaptiveFrameRateController {

    static final long TOUCH_DECAY_MS = 2500L;
    private static final long HEADROOM_SAMPLE_INTERVAL_MS = 12_000L;
    private static final Method SET_REQUESTED_FRAME_RATE = resolveSetRequestedFrameRate();
    private static final float FRAME_RATE_CATEGORY_DEFAULT = resolveFrameRateCategory("REQUESTED_FRAME_RATE_CATEGORY_DEFAULT", 0f);
    private static final float FRAME_RATE_CATEGORY_HIGH = resolveFrameRateCategory("REQUESTED_FRAME_RATE_CATEGORY_HIGH", FRAME_RATE_CATEGORY_DEFAULT);
    private static final float FRAME_RATE_CATEGORY_LOW = resolveFrameRateCategory("REQUESTED_FRAME_RATE_CATEGORY_LOW", 20f);

    private final Activity activity;
    private WebView webView;
    private final Handler handler;
    private final int uiTid;
    private final Runnable decayRunnable;

    private volatile boolean touchingOrFlinging = false;
    private volatile boolean imeAnimating = false;
    private volatile boolean webScrolling = false;
    private volatile boolean agentStreaming = false;
    private int thermalStatus = 0;
    private float thermalHeadroom = 0f;
    private long lastHeadroomSampleMs = 0L;
    private float lastAppliedFps = -1f;
    private boolean windowRefreshRateOverridden = false;
    private long lastTouchScheduleMs = 0L;
    private boolean decayScheduled = false;
    private boolean headroomPolling = false;
    private PowerManager powerManager;
    private PowerManager.OnThermalStatusChangedListener thermalListener;
    private Object perfHintSession;
    private boolean renderThreadAttached = false;
    private boolean lastPowerEfficient = false;
    private HandlerThread frameMetricsThread;
    private Handler frameMetricsHandler;
    private Window.OnFrameMetricsAvailableListener frameMetricsListener;
    private final Runnable headroomRunnable = new Runnable() {
        @Override
        public void run() {
            sampleThermalHeadroomIfDue(true);
            applyIfChanged();
            if (shouldPollHeadroom()) {
                handler.postDelayed(this, HEADROOM_SAMPLE_INTERVAL_MS);
            } else {
                headroomPolling = false;
            }
        }
    };

    public AdaptiveFrameRateController(Activity activity, WebView webView, Handler handler) {
        this.activity = activity;
        this.webView = webView;
        this.handler = handler;
        this.uiTid = (Looper.getMainLooper().getThread() == Thread.currentThread())
                ? Process.myTid()
                : Process.myPid();
        this.decayRunnable = new Runnable() {
            @Override
            public void run() {
                long remaining = (lastTouchScheduleMs + TOUCH_DECAY_MS) - SystemClock.uptimeMillis();
                if (remaining > 0L) {
                    handler.postDelayed(this, remaining);
                    return;
                }
                decayScheduled = false;
                touchingOrFlinging = false;
                applyIfChanged();
            }
        };
    }

    /** Pure-JVM testable frame-rate policy: 0f lets Android 16 LTPO scale up to 120Hz on touch; 20f when idle. */
    public static float computeTargetFrameRate(boolean touchingOrFlinging, int thermalStatus) {
        if (thermalStatus >= 3) {
            return touchingOrFlinging ? 30f : 20f;
        }
        if (thermalStatus == 2) {
            return touchingOrFlinging ? 60f : 20f;
        }
        return touchingOrFlinging ? 0f : 20f;
    }

    public static float computeTargetFrameRate(boolean touchingOrFlinging, boolean imeAnimating, int thermalStatus) {
        return computeTargetFrameRate(touchingOrFlinging || imeAnimating, thermalStatus);
    }

    public static float computeTargetFrameRate(boolean touchingOrFlinging, boolean imeAnimating,
                                               boolean agentStreaming, int thermalStatus) {
        return computeTargetFrameRate(touchingOrFlinging, imeAnimating, false, agentStreaming, thermalStatus, 0f);
    }

    /** Predictive LTPO + thermal-headroom frame-rate policy for Pixel 10 OLED. */
    public static float computeTargetFrameRate(boolean touchingOrFlinging, boolean imeAnimating,
                                               boolean webScrolling, boolean agentStreaming,
                                               int thermalStatus, float thermalHeadroom) {
        if (touchingOrFlinging || imeAnimating || webScrolling) {
            if (thermalStatus >= 3 || thermalHeadroom >= 0.95f) {
                return 30f;
            }
            if (thermalStatus == 2 || thermalHeadroom >= 0.85f) {
                return 60f;
            }
            return 0f;
        }
        if (agentStreaming) {
            if (thermalStatus >= 3 || thermalHeadroom >= 0.92f) {
                return 30f;
            }
            return 60f;
        }
        return 20f;
    }

    public void setWebView(WebView webView) {
        this.webView = webView;
        if (webView != null && lastAppliedFps >= 0f) {
            applyFrameRateToView(webView, lastAppliedFps);
        }
    }

    private static Method resolveSetRequestedFrameRate() {
        if (Build.VERSION.SDK_INT < 35) {
            return null;
        }
        try {
            return View.class.getMethod("setRequestedFrameRate", float.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static float resolveFrameRateCategory(String fieldName, float fallback) {
        if (Build.VERSION.SDK_INT < 35) {
            return fallback;
        }
        try {
            return View.class.getField(fieldName).getFloat(null);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public void start() {
        if (activity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                if (powerManager == null) {
                    powerManager = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
                }
                if (powerManager != null) {
                    thermalStatus = powerManager.getCurrentThermalStatus();
                    if (thermalListener == null) {
                        thermalListener = new PowerManager.OnThermalStatusChangedListener() {
                            @Override
                            public void onThermalStatusChanged(final int status) {
                                handler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        thermalStatus = status;
                                        if (status > 0) {
                                            ensureHeadroomPolling();
                                        }
                                        applyIfChanged();
                                    }
                                });
                            }
                        };
                        powerManager.addThermalStatusListener(thermalListener);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (activity != null && Build.VERSION.SDK_INT >= 31 && perfHintSession == null) {
            renderThreadAttached = false;
            renderThreadProbeAttempts = 0;
            renderThreadNextProbeNs = 0L;
            perfHintSession = Api31PerfHintHelper.open(activity, new int[]{uiTid}, 16_666_667L);
        }
        if (activity != null && Build.VERSION.SDK_INT >= 31 && perfHintSession != null) {
            installFrameMetricsListener();
            if (!renderThreadAttached && frameMetricsHandler != null) {
                frameMetricsHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        tryAttachRenderThread();
                    }
                });
            }
        }
        touchingOrFlinging = false;
        webScrolling = false;
        sampleThermalHeadroomIfDue(true);
        handler.removeCallbacks(headroomRunnable);
        headroomPolling = false;
        ensureHeadroomPolling();
        lastAppliedFps = -1f;
        applyIfChanged();
    }

    public void stop() {
        touchingOrFlinging = false;
        imeAnimating = false;
        webScrolling = false;
        agentStreaming = false;
        handler.removeCallbacks(decayRunnable);
        handler.removeCallbacks(headroomRunnable);
        decayScheduled = false;
        headroomPolling = false;
        applyIfChanged();
        uninstallFrameMetricsListener();
        if (powerManager != null && thermalListener != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                powerManager.removeThermalStatusListener(thermalListener);
            } catch (Throwable ignored) {
            }
            thermalListener = null;
        }
        if (perfHintSession != null && Build.VERSION.SDK_INT >= 31) {
            Api31PerfHintHelper.close(perfHintSession);
            perfHintSession = null;
            renderThreadAttached = false;
            lastPowerEfficient = false;
        }
    }

    public void release() {
        stop();
        if (frameMetricsThread != null) {
            try {
                frameMetricsThread.quitSafely();
            } catch (Throwable ignored) {
            }
            frameMetricsThread = null;
            frameMetricsHandler = null;
        }
    }

    public void setWebScrolling(boolean active) {
        if (webScrolling == active) {
            return;
        }
        webScrolling = active;
        if (active) {
            Api31PerfHintHelper.sendCpuLoadUp(perfHintSession);
            ensureHeadroomPolling();
            handler.removeCallbacks(decayRunnable);
            decayScheduled = false;
            applyIfChanged();
            return;
        }
        scheduleDecay();
    }

    public void setAgentStreaming(boolean active) {
        if (agentStreaming == active) {
            return;
        }
        agentStreaming = active;
        if (active) {
            ensureHeadroomPolling();
        }
        applyIfChanged();
    }

    public void setImeAnimating(boolean active) {
        if (imeAnimating == active) {
            return;
        }
        imeAnimating = active;
        if (active) {
            ensureHeadroomPolling();
            handler.removeCallbacks(decayRunnable);
            decayScheduled = false;
            applyIfChanged();
            return;
        }
        touchingOrFlinging = true;
        applyIfChanged();
        scheduleDecay();
    }

    public void onScrollActivity() {
        onUserInteraction(false);
    }

    public void onUserInteraction(boolean isActionUpOrCancel) {
        if (!touchingOrFlinging) {
            touchingOrFlinging = true;
            Api31PerfHintHelper.sendCpuLoadUp(perfHintSession);
            sampleThermalHeadroomIfDue(false);
            ensureHeadroomPolling();
            applyIfChanged();
        }
        scheduleDecay();
    }

    private boolean shouldPollHeadroom() {
        return touchingOrFlinging || imeAnimating || webScrolling || agentStreaming
                || thermalStatus > 0 || thermalHeadroom >= 0.70f;
    }

    private void ensureHeadroomPolling() {
        if (!headroomPolling && shouldPollHeadroom()) {
            headroomPolling = true;
            handler.removeCallbacks(headroomRunnable);
            handler.postDelayed(headroomRunnable, HEADROOM_SAMPLE_INTERVAL_MS);
        }
    }

    private void scheduleDecay() {
        lastTouchScheduleMs = SystemClock.uptimeMillis();
        if (!decayScheduled) {
            decayScheduled = true;
            handler.postDelayed(decayRunnable, TOUCH_DECAY_MS);
        }
    }

    private void applyFrameRateToView(View view, float target) {
        if (SET_REQUESTED_FRAME_RATE != null && view != null) {
            try {
                float viewHint;
                if (target == 0f) {
                    viewHint = FRAME_RATE_CATEGORY_HIGH;
                } else if (target <= 20f && FRAME_RATE_CATEGORY_LOW < 0f) {
                    viewHint = FRAME_RATE_CATEGORY_LOW;
                } else {
                    viewHint = target;
                }
                SET_REQUESTED_FRAME_RATE.invoke(view, viewHint);
            } catch (Throwable ignored) {
            }
        }
    }

    private void applyIfChanged() {
        float target = computeTargetFrameRate(
                touchingOrFlinging, imeAnimating, webScrolling, agentStreaming, thermalStatus, thermalHeadroom);
        if (target == lastAppliedFps) {
            return;
        }
        lastAppliedFps = target;
        applyFrameRateToView(webView, target);
        if (activity != null && activity.getWindow() != null) {
            applyFrameRateToView(activity.getWindow().getDecorView(), target);
        }
        if (perfHintSession != null && Build.VERSION.SDK_INT >= 31) {
            long targetNanos = (target == 0f) ? 8_333_333L : (target >= 55f ? 16_666_667L : 33_333_333L);
            Api31PerfHintHelper.updateTarget(perfHintSession, targetNanos);
            boolean powerEfficient = (target <= 20f) && !touchingOrFlinging && !imeAnimating && !webScrolling;
            if (powerEfficient != lastPowerEfficient) {
                lastPowerEfficient = powerEfficient;
                Api31PerfHintHelper.setPreferPowerEfficiency(perfHintSession, powerEfficient);
            }
        }
        if (activity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            boolean shouldOverrideWindow = (SET_REQUESTED_FRAME_RATE == null || thermalStatus >= 2);
            if (shouldOverrideWindow || windowRefreshRateOverridden) {
                try {
                    Window window = activity.getWindow();
                    if (window != null) {
                        WindowManager.LayoutParams lp = window.getAttributes();
                        float desired = shouldOverrideWindow ? target : 0f;
                        if (lp != null && lp.preferredRefreshRate != desired) {
                            lp.preferredRefreshRate = desired;
                            window.setAttributes(lp);
                        }
                        windowRefreshRateOverridden = (desired != 0f);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void sampleThermalHeadroomIfDue(boolean force) {
        if (powerManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (!force && (now - lastHeadroomSampleMs) < HEADROOM_SAMPLE_INTERVAL_MS) {
            return;
        }
        lastHeadroomSampleMs = now;
        try {
            float hr = powerManager.getThermalHeadroom(10);
            if (!Float.isNaN(hr) && hr >= 0f) {
                thermalHeadroom = hr;
            }
        } catch (Throwable ignored) {
        }
    }

    private void installFrameMetricsListener() {
        if (frameMetricsListener != null || activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        if (frameMetricsThread == null || !frameMetricsThread.isAlive()) {
            frameMetricsThread = new HandlerThread("AgyFrameMetrics", Process.THREAD_PRIORITY_DEFAULT);
            frameMetricsThread.start();
            frameMetricsHandler = new Handler(frameMetricsThread.getLooper());
        } else if (frameMetricsHandler == null) {
            frameMetricsHandler = new Handler(frameMetricsThread.getLooper());
        }
        frameMetricsListener = new Window.OnFrameMetricsAvailableListener() {
            @Override
            public void onFrameMetricsAvailable(Window win, FrameMetrics fm, int dropCountSinceLastInvocation) {
                if (fm == null || perfHintSession == null || Build.VERSION.SDK_INT < 31) {
                    return;
                }
                if (!renderThreadAttached) {
                    tryAttachRenderThread();
                }
                boolean active = touchingOrFlinging || imeAnimating || webScrolling || agentStreaming;
                if (!active) {
                    return;
                }
                long totalNs = fm.getMetric(FrameMetrics.TOTAL_DURATION);
                if (totalNs <= 0L) {
                    return;
                }
                long cpuNs = fm.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)
                        + fm.getMetric(FrameMetrics.ANIMATION_DURATION)
                        + fm.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
                        + fm.getMetric(FrameMetrics.DRAW_DURATION)
                        + fm.getMetric(FrameMetrics.SYNC_DURATION)
                        + fm.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION);
                if (cpuNs <= 0L) {
                    cpuNs = totalNs;
                }
                long gpuNs = fm.getMetric(FrameMetrics.GPU_DURATION);
                long startNs = fm.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP);
                Api31PerfHintHelper.reportWorkDuration(perfHintSession, cpuNs, gpuNs, totalNs, startNs);
            }
        };
        try {
            window.addOnFrameMetricsAvailableListener(frameMetricsListener, frameMetricsHandler);
        } catch (Throwable ignored) {
            uninstallFrameMetricsListener();
        }
    }

    private void uninstallFrameMetricsListener() {
        if (frameMetricsListener != null && activity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                Window window = activity.getWindow();
                if (window != null) {
                    window.removeOnFrameMetricsAvailableListener(frameMetricsListener);
                }
            } catch (Throwable ignored) {
            }
            frameMetricsListener = null;
        }
    }

    private volatile int renderThreadProbeAttempts = 0;
    private volatile long renderThreadNextProbeNs = 0L;

    private void tryAttachRenderThread() {
        if (renderThreadAttached || perfHintSession == null || renderThreadProbeAttempts >= 6) {
            return;
        }
        long nowNs = System.nanoTime();
        if (nowNs < renderThreadNextProbeNs) {
            return;
        }
        renderThreadProbeAttempts++;
        renderThreadNextProbeNs = nowNs + (500_000_000L * renderThreadProbeAttempts);
        int[] tids = discoverUiAndRenderTids(uiTid);
        if (tids.length > 1) {
            renderThreadAttached = true;
            Api31PerfHintHelper.setThreads(perfHintSession, tids);
        }
    }

    private static int[] discoverUiAndRenderTids(int mainTid) {
        List<Integer> tids = new ArrayList<>(2);
        tids.add(mainTid);
        File taskDir = new File("/proc/self/task");
        File[] entries = taskDir.listFiles();
        if (entries != null) {
            for (File entry : entries) {
                File comm = new File(entry, "comm");
                try (BufferedReader br = new BufferedReader(new FileReader(comm))) {
                    String name = br.readLine();
                    if (name != null && "RenderThread".equals(name.trim())) {
                        tids.add(Integer.parseInt(entry.getName()));
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        int[] out = new int[tids.size()];
        for (int i = 0; i < tids.size(); i++) {
            out[i] = tids.get(i);
        }
        return out;
    }

    private static final class Api31PerfHintHelper {
        private static final Class<?> WORK_DURATION_CLASS = resolveWorkDurationClass();
        private static final Constructor<?> WORK_DURATION_CTOR = resolveWorkDurationCtor();
        private static final ThreadLocal<Object> WORK_DURATION_TL = new ThreadLocal<>();
        private static volatile boolean wdPathBroken = false;
        private static final Method SET_WORK_START = resolveWdMethod("setWorkPeriodStartTimestampNanos");
        private static final Method SET_CPU_DUR = resolveWdMethod("setActualCpuDurationNanos");
        private static final Method SET_GPU_DUR = resolveWdMethod("setActualGpuDurationNanos");
        private static final Method SET_TOTAL_DUR = resolveWdMethod("setActualTotalDurationNanos");
        private static final Method REPORT_WD = resolveSessionMethod("reportActualWorkDuration", WORK_DURATION_CLASS);
        private static final Method SET_THREADS = resolveSessionMethod("setThreads", int[].class);
        private static final Method SET_POWER_EFF = resolveSessionMethod("setPreferPowerEfficiency", boolean.class);
        private static final Method SEND_HINT = resolveSessionMethod("sendHint", int.class);

        private static Class<?> resolveWorkDurationClass() {
            if (Build.VERSION.SDK_INT < 35) {
                return null;
            }
            try {
                return Class.forName("android.os.WorkDuration");
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Constructor<?> resolveWorkDurationCtor() {
            if (WORK_DURATION_CLASS == null) {
                return null;
            }
            try {
                return WORK_DURATION_CLASS.getDeclaredConstructor();
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Method resolveWdMethod(String name) {
            if (WORK_DURATION_CLASS == null) {
                return null;
            }
            try {
                return WORK_DURATION_CLASS.getMethod(name, long.class);
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Method resolveSessionMethod(String name, Class<?> paramType) {
            if (paramType == null || Build.VERSION.SDK_INT < 31) {
                return null;
            }
            try {
                return android.os.PerformanceHintManager.Session.class.getMethod(name, paramType);
            } catch (Throwable ignored) {
                return null;
            }
        }

        static Object open(Context ctx, int[] tids, long targetNanos) {
            try {
                android.os.PerformanceHintManager mgr =
                        (android.os.PerformanceHintManager) ctx.getSystemService("performance_hint");
                if (mgr == null) return null;
                return mgr.createHintSession(tids, targetNanos);
            } catch (Throwable ignored) {
                return null;
            }
        }

        static void updateTarget(Object session, long targetNanos) {
            try {
                ((android.os.PerformanceHintManager.Session) session).updateTargetWorkDuration(targetNanos);
            } catch (Throwable ignored) {
            }
        }

        static void setThreads(Object session, int[] tids) {
            if (session == null || SET_THREADS == null) return;
            try {
                SET_THREADS.invoke(session, (Object) tids);
            } catch (Throwable ignored) {
            }
        }

        static void setPreferPowerEfficiency(Object session, boolean enabled) {
            if (session == null || SET_POWER_EFF == null) return;
            try {
                SET_POWER_EFF.invoke(session, enabled);
            } catch (Throwable ignored) {
            }
        }

        static void sendCpuLoadUp(Object session) {
            if (session == null || SEND_HINT == null) return;
            try {
                SEND_HINT.invoke(session, 0);
            } catch (Throwable ignored) {
            }
        }

        static void reportWorkDuration(Object session, long cpuNs, long gpuNs, long totalNs, long startNs) {
            if (session == null) return;
            try {
                if (!wdPathBroken && WORK_DURATION_CTOR != null && REPORT_WD != null && SET_CPU_DUR != null && SET_TOTAL_DUR != null) {
                    Object wd;
                    if (startNs > 0L) {
                        wd = WORK_DURATION_TL.get();
                        if (wd == null) {
                            wd = WORK_DURATION_CTOR.newInstance();
                            WORK_DURATION_TL.set(wd);
                        }
                    } else {
                        wd = WORK_DURATION_CTOR.newInstance();
                    }
                    if (SET_WORK_START != null && startNs > 0L) {
                        SET_WORK_START.invoke(wd, startNs);
                    }
                    SET_CPU_DUR.invoke(wd, Math.max(1L, cpuNs));
                    if (SET_GPU_DUR != null && gpuNs >= 0L) {
                        SET_GPU_DUR.invoke(wd, gpuNs);
                    }
                    SET_TOTAL_DUR.invoke(wd, Math.max(1L, totalNs));
                    REPORT_WD.invoke(session, wd);
                    return;
                }
                ((android.os.PerformanceHintManager.Session) session).reportActualWorkDuration(Math.max(1L, totalNs));
            } catch (Throwable ignored) {
                WORK_DURATION_TL.remove();
                wdPathBroken = true;
                try {
                    ((android.os.PerformanceHintManager.Session) session).reportActualWorkDuration(Math.max(1L, totalNs));
                } catch (Throwable ignored2) {
                }
            }
        }

        static void close(Object session) {
            try {
                ((android.os.PerformanceHintManager.Session) session).close();
            } catch (Throwable ignored) {
            }
        }
    }
}
