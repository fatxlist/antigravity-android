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
 * Dynamically scales the window/WebView frame-rate hint between 120/60/30 Hz
 * based on user touch/fling activity and device thermal status (Pixel 10 OLED).
 */
public final class AdaptiveFrameRateController {

    static final long TOUCH_DECAY_MS = 1200L;
    private static final long RESCHEDULE_THROTTLE_MS = 250L;
    private static final Method SET_REQUESTED_FRAME_RATE = resolveSetRequestedFrameRate();

    private final Activity activity;
    private final WebView webView;
    private final Handler handler;
    private final Runnable decayRunnable;

    private boolean touchingOrFlinging = false;
    private int thermalStatus = 0;
    private float lastAppliedFps = -1f;
    private long lastTouchScheduleMs = 0L;
    private PowerManager powerManager;
    private PowerManager.OnThermalStatusChangedListener thermalListener;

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

    /** Pure-JVM testable frame-rate policy aligned with 120/60/40/30 Hz panel divisors. */
    public static float computeTargetFrameRate(boolean touchingOrFlinging, int thermalStatus) {
        if (thermalStatus >= 3) {
            return 30f;
        }
        if (thermalStatus == 2) {
            return touchingOrFlinging ? 60f : 30f;
        }
        return touchingOrFlinging ? 120f : 60f;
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
        touchingOrFlinging = false;
        applyIfChanged();
    }

    public void stop() {
        handler.removeCallbacks(decayRunnable);
        if (powerManager != null && thermalListener != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                powerManager.removeThermalStatusListener(thermalListener);
            } catch (Throwable ignored) {
            }
            thermalListener = null;
        }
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

    private void applyIfChanged() {
        float target = computeTargetFrameRate(touchingOrFlinging, thermalStatus);
        if (target == lastAppliedFps) {
            return;
        }
        lastAppliedFps = target;
        if (SET_REQUESTED_FRAME_RATE != null && webView != null) {
            try {
                SET_REQUESTED_FRAME_RATE.invoke(webView, target);
            } catch (Throwable ignored) {
            }
        }
        if (activity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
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
}
