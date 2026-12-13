package com.agy.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebView;

import java.lang.reflect.Method;

/**
 * Dynamically scales the window/WebView frame-rate hint between 20 and 120 Hz
 * based on user touch/fling activity and device thermal status (Pixel 10 OLED).
 */
public final class AdaptiveFrameRateController {

    static final long TOUCH_DECAY_MS = 2500L;
    private static final long RESCHEDULE_THROTTLE_MS = 250L;
    private static final Method SET_REQUESTED_FRAME_RATE = resolveSetRequestedFrameRate();
    private static final float FRAME_RATE_CATEGORY_DEFAULT = resolveDefaultFrameRateCategory();
    private static final float FRAME_RATE_CATEGORY_HIGH = resolveHighFrameRateCategory();

    private final Activity activity;
    private WebView webView;
    private final Handler handler;
    private final Runnable decayRunnable;

    private boolean touchingOrFlinging = false;
    private boolean imeAnimating = false;
    private boolean agentStreaming = false;
    private int thermalStatus = 0;
    private float lastAppliedFps = -1f;
    private long lastTouchScheduleMs = 0L;
    private PowerManager powerManager;
    private PowerManager.OnThermalStatusChangedListener thermalListener;
    private Object perfHintSession;

    public AdaptiveFrameRateController(Activity activity, WebView webView, Handler handler) {
        this.activity = activity;
        this.webView = webView;
        this.handler = handler;
        this.decayRunnable = new Runnable() {
            @Override
            public void run() {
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
        if (touchingOrFlinging || imeAnimating) {
            return computeTargetFrameRate(true, thermalStatus);
        }
        if (agentStreaming) {
            return thermalStatus >= 3 ? 30f : 60f;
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

    private static float resolveDefaultFrameRateCategory() {
        if (Build.VERSION.SDK_INT < 35) {
            return 0f;
        }
        try {
            return View.class.getField("REQUESTED_FRAME_RATE_CATEGORY_DEFAULT").getFloat(null);
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    private static float resolveHighFrameRateCategory() {
        if (Build.VERSION.SDK_INT < 35) {
            return 0f;
        }
        try {
            return View.class.getField("REQUESTED_FRAME_RATE_CATEGORY_HIGH").getFloat(null);
        } catch (Throwable ignored) {
            return FRAME_RATE_CATEGORY_DEFAULT;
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
            perfHintSession = Api31PerfHintHelper.open(activity, 16_666_667L);
        }
        touchingOrFlinging = false;
        applyIfChanged();
    }

    public void stop() {
        imeAnimating = false;
        agentStreaming = false;
        handler.removeCallbacks(decayRunnable);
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
        }
    }

    public void setAgentStreaming(boolean active) {
        if (agentStreaming == active) {
            return;
        }
        agentStreaming = active;
        applyIfChanged();
    }

    public void setImeAnimating(boolean active) {
        if (imeAnimating == active) {
            return;
        }
        imeAnimating = active;
        if (active) {
            handler.removeCallbacks(decayRunnable);
            applyIfChanged();
            return;
        }
        touchingOrFlinging = true;
        applyIfChanged();
        lastTouchScheduleMs = SystemClock.uptimeMillis();
        handler.removeCallbacks(decayRunnable);
        handler.postDelayed(decayRunnable, TOUCH_DECAY_MS);
    }

    public void onScrollActivity() {
        onUserInteraction(false);
    }

    public void onUserInteraction(boolean isActionUpOrCancel) {
        if (!touchingOrFlinging) {
            touchingOrFlinging = true;
            applyIfChanged();
        }
        long now = SystemClock.uptimeMillis();
        if (isActionUpOrCancel || (now - lastTouchScheduleMs) >= RESCHEDULE_THROTTLE_MS) {
            lastTouchScheduleMs = now;
            handler.removeCallbacks(decayRunnable);
            handler.postDelayed(decayRunnable, TOUCH_DECAY_MS);
        }
    }

    private void applyFrameRateToView(View view, float target) {
        if (SET_REQUESTED_FRAME_RATE != null && view != null) {
            try {
                float viewHint = (target == 0f) ? FRAME_RATE_CATEGORY_HIGH : target;
                SET_REQUESTED_FRAME_RATE.invoke(view, viewHint);
            } catch (Throwable ignored) {
            }
        }
    }

    private void applyIfChanged() {
        float target = computeTargetFrameRate(touchingOrFlinging, imeAnimating, agentStreaming, thermalStatus);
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
        }
        if ((SET_REQUESTED_FRAME_RATE == null || thermalStatus >= 2)
                && activity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                Window window = activity.getWindow();
                if (window != null) {
                    WindowManager.LayoutParams lp = window.getAttributes();
                    if (lp != null && lp.preferredRefreshRate != target) {
                        lp.preferredRefreshRate = target;
                        window.setAttributes(lp);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class Api31PerfHintHelper {
        static Object open(Context ctx, long targetNanos) {
            try {
                android.os.PerformanceHintManager mgr =
                        (android.os.PerformanceHintManager) ctx.getSystemService("performance_hint");
                if (mgr == null) return null;
                return mgr.createHintSession(new int[]{android.os.Process.myTid()}, targetNanos);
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

        static void close(Object session) {
            try {
                ((android.os.PerformanceHintManager.Session) session).close();
            } catch (Throwable ignored) {
            }
        }
    }
}
