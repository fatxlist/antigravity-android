package com.agy.ui;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.agy.bridge.AgentNotifications;
import com.agy.bridge.AndroidBridge;
import com.agy.core.CoreIpc;
import com.agy.core.CoreRuntimeState;
import com.agy.core.CoreServiceLauncher;
import com.agy.core.VoiceForegroundService;
import com.agy.oauth.OAuthManager;
import com.agy.runtime.RuntimeManager;
import com.agy.shell.ShizukuBridge;
import com.agy.theme.EdgeToEdge;
import com.agy.theme.ThemeColors;
import com.agy.theme.ThemeManager;
import com.agy.ui.extra.ActivityResultCoordinator;
import com.agy.ui.extra.ExtraKeysBarView;
import com.agy.ui.extra.LocalPreviewDialog;
import com.agy.ui.extra.VoiceDictationController;
import com.agy.ui.extra.WebBridgeDispatcher;
import com.agy.ui.lifecycle.AppLifecycle;
import com.agy.ui.lifecycle.BackNavigator;
import com.agy.ui.lifecycle.CoreIpcCoordinator;
import com.agy.ui.lifecycle.PredictiveBackHelper;
import com.agy.ui.lifecycle.SafeAreaInsetsCoordinator;
import com.agy.ui.lifecycle.ThemeRefresher;
import com.agy.ui.lifecycle.UiReclaimPolicy;
import com.agy.ui.splash.SplashController;
import com.agy.ui.webview.AgyWebChromeClient;
import com.agy.ui.webview.DesktopModePrefs;
import com.agy.ui.webview.TextZoomPrefs;
import com.agy.ui.webview.WebViewHost;
import com.agy.util.SensitiveDataRedactor;
import com.agy.util.ViewParams;

/**
 * Activity host: builds the WebView, starts CoreServerService, shows the
 * three-dot splash until the core UI has rendered, and wires theming/OAuth.
 * All logic lives in the helper classes; this only wires them and polls.
 */
public class MainActivity extends Activity
        implements WebViewHost.Listener,
        AgyWebChromeClient.FileChooserCallback,
        AgyWebChromeClient.AudioPermissionCallback {

    private static final String TAG = "MainActivity";
    public static final String EXTRA_SHARED_PAYLOAD_JSON = "com.agy.EXTRA_SHARED_PAYLOAD_JSON";
    private static final int REQUEST_STORAGE = 100;
    private static final int REQUEST_RECORD_AUDIO = 1003;
    public static final int REQUEST_POST_NOTIFICATIONS = 1005;
    public static final int REQUEST_DIR_CHOOSER = ActivityResultCoordinator.REQUEST_DIR_CHOOSER;
    public static final int REQUEST_BACKUP_EXPORT = ActivityResultCoordinator.REQUEST_BACKUP_EXPORT;
    public static final int REQUEST_BACKUP_IMPORT = ActivityResultCoordinator.REQUEST_BACKUP_IMPORT;
    private static final int REQUEST_CHAT_IMPORT_FOLDER = 2201;
    private static final int REQUEST_CHAT_IMPORT_FILE = 2202;
    private static final String PREF_ASKED_NOTIFICATIONS = "asked_post_notifications";
    private static final long SPLASH_TIMEOUT_MS = 60000;
    private static final long UI_PROCESS_EXIT_DELAY_MS = 400L;

    public static volatile MainActivity activeActivity;
    private static volatile Handler uiExitHandler;
    private static final java.util.concurrent.atomic.AtomicBoolean UI_EXIT_ARMED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final Runnable UI_PROCESS_EXIT_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            if (!UI_EXIT_ARMED.get() || activeActivity != null || ShareReceiverActivity.isActive()) {
                return;
            }
            Log.i(TAG, "Exiting backgrounded UI process after reclaim; :core stays alive");
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    };

    private static Handler getUiExitHandler() {
        Handler h = uiExitHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            uiExitHandler = h;
        }
        return h;
    }

    public static void cancelPendingUiProcessExit() {
        UI_EXIT_ARMED.set(false);
        Handler h = uiExitHandler;
        if (h != null) {
            h.removeCallbacks(UI_PROCESS_EXIT_RUNNABLE);
        }
    }

    public static void scheduleUiProcessExitIfIdle(Context context) {
        if (context == null || com.agy.AgyApplication.isCoreProcess(context)) {
            return;
        }
        if (activeActivity != null || ShareReceiverActivity.isActive()) {
            return;
        }
        UI_EXIT_ARMED.set(true);
        Handler h = getUiExitHandler();
        h.removeCallbacks(UI_PROCESS_EXIT_RUNNABLE);
        h.postDelayed(UI_PROCESS_EXIT_RUNNABLE, UI_PROCESS_EXIT_DELAY_MS);
    }

    private ThemeManager themeManager;
    private OAuthManager oauthManager;
    private RuntimeManager runtimeManager;
    private ShizukuBridge shizukuBridge;
    private AndroidBridge androidBridge;
    private WebViewHost webViewHost;
    private SplashController splash;
    private FrameLayout rootLayout;
    private LinearLayout contentColumn;
    private ExtraKeysBarView extraKeysBar;
    private Object backInvokedHandle;
    private LocalPreviewDialog localPreviewDialog;
    private VoiceDictationController voiceDictation;
    private VoiceForegroundService.StateListener voiceServiceStateListener;
    private AdaptiveFrameRateController frameRateController;
    private ActivityResultCoordinator activityResults;
    private WebBridgeDispatcher bridgeDispatcher;
    private CoreIpcCoordinator coreIpcCoordinator;
    private SafeAreaInsetsCoordinator insetsCoordinator;

    private Integer liveSurfaceColor;
    private boolean appLoaded = false;
    private boolean pageFinished = false;
    private boolean uiReady = false;
    private boolean activityStarted = false;
    private boolean activityResumed = false;
    private boolean webViewPaused = false;
    private boolean awaitingStorageSettingsReturn = false;
    private boolean destroying = false;
    private boolean pendingManualRestart = false;
    private boolean reclaimingForBackground = false;
    private int loadedCorePid = -1;
    private int loadedGeneration = -1;
    private long splashDeadline;
    private long startupBeginMs = 0L;
    private long lastQuotaCheckElapsedMs = 0L;
    private Boolean lastScheduledLauncherDark = null;
    private String lastPushedThemeKey = null;
    private boolean streamWakeActive = false;
    private boolean appLockPending = false;
    private boolean appLockRequiredOnResume = false;
    private static final int REQUEST_APP_LOCK = 2006;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable splashWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!destroying && appLoaded && splash != null && !splash.isFatalShown()) {
                Log.w(TAG, "watchdog: auto-dismissing splash after timeout");
                dismissSplash();
            }
        }
    };

    private final Runnable coreWatchTask = new Runnable() {
        @Override
        public void run() {
            if (activityResumed) {
                watchCore();
            }
        }
    };

    private final Runnable backgroundTrimTask = new Runnable() {
        @Override
        public void run() {
            if (destroying || activityResumed || webViewHost == null || shouldKeepWebViewAlive()) {
                return;
            }
            webViewHost.clearAssetCache();
            logStartup("backgroundTrim cleared asset cache");
        }
    };

    private static boolean isProcessBackgroundCached() {
        try {
            android.app.ActivityManager.RunningAppProcessInfo info =
                    new android.app.ActivityManager.RunningAppProcessInfo();
            android.app.ActivityManager.getMyMemoryState(info);
            return UiReclaimPolicy.isProcessCachedForReclaim(info.importance);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean canReclaimBackgroundUi(long timeoutMs) {
        return UiReclaimPolicy.shouldReclaimUi(
                activityResumed, activityStarted, destroying, shouldKeepWebViewAlive(),
                isChangingConfigurations(), timeoutMs, isProcessBackgroundCached());
    }

    private final Runnable backgroundUiReclaimConfirmTask = new Runnable() {
        @Override
        public void run() {
            long timeoutMs = UiReclaimPolicy.getTimeoutMs(MainActivity.this);
            if (!canReclaimBackgroundUi(timeoutMs)) {
                return;
            }
            reclaimingForBackground = true;
            Log.i(TAG, "Reclaiming idle background UI activity/process after " + timeoutMs + "ms");
            finish();
        }
    };

    private final Runnable backgroundUiReclaimTask = new Runnable() {
        @Override
        public void run() {
            long timeoutMs = UiReclaimPolicy.getTimeoutMs(MainActivity.this);
            if (!canReclaimBackgroundUi(timeoutMs)) {
                return;
            }
            // Yield once to the Looper before finishing so an incoming thaw/onStart/onNewIntent
            // transaction queued on unfreeze wins over an overdue background timer.
            handler.removeCallbacks(backgroundUiReclaimConfirmTask);
            handler.postDelayed(backgroundUiReclaimConfirmTask, UiReclaimPolicy.RECLAIM_CONFIRM_DELAY_MS);
        }
    };

    private void cancelBackgroundReclaimTasks() {
        cancelPendingUiProcessExit();
        reclaimingForBackground = false;
        handler.removeCallbacks(backgroundTrimTask);
        handler.removeCallbacks(backgroundUiReclaimTask);
        handler.removeCallbacks(backgroundUiReclaimConfirmTask);
    }

    public static boolean shouldKeepWebViewAliveForState(boolean voiceServiceActive,
                                                         boolean pendingAudioPermission) {
        return voiceServiceActive || pendingAudioPermission;
    }

    private boolean shouldKeepWebViewAlive() {
        return shouldKeepWebViewAliveForState(
                VoiceForegroundService.isActive(),
                webViewHost != null && webViewHost.hasPendingAudioPermissionRequest());
    }

    private void scheduleCoreWatch() {
        handler.removeCallbacks(coreWatchTask);
        handler.post(coreWatchTask);
    }

    private final Runnable coreStateListener = new Runnable() {
        @Override
        public void run() {
            scheduleCoreWatch();
        }
    };

    private final Runnable splashDeadlineTask = new Runnable() {
        @Override
        public void run() {
            if (activityResumed) {
                watchCore();
            }
        }
    };

    private final Runnable networkChangeListener = new Runnable() {
        @Override
        public void run() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroying || !uiReady || webViewHost == null) {
                        return;
                    }
                    WebView wv = webViewHost.getWebView();
                    if (wv != null && !webViewPaused) {
                        wv.evaluateJavascript(
                                "window.dispatchEvent(new CustomEvent('agy:host-resume',{detail:{reason:'network'}}));",
                                null);
                    }
                }
            });
        }
    };

    private void logStartup(String milestone) {
        if (startupBeginMs <= 0L) {
            return;
        }
        Log.i("AgyStartup", milestone + " +" + (SystemClock.elapsedRealtime() - startupBeginMs) + "ms");
    }

    private void watchCore() {
        String error = CoreRuntimeState.lastError;
        if (error != null) {
            handler.removeCallbacks(splashDeadlineTask);
            if (CoreRuntimeState.restarting) {
                splash.showTransient(error);
            } else {
                splash.showFatalError(error);
            }
            return;
        }
        if (activityResumed && !destroying && !pendingManualRestart
                && (!CoreRuntimeState.serviceActive || CoreRuntimeState.idleStopping)
                && CoreRuntimeState.lastError == null) {
            ensureCoreServiceRunningIfNeeded();
            return;
        }
        if (CoreRuntimeState.serverUrl != null) {
            handler.removeCallbacks(splashDeadlineTask);
            if (webViewHost != null) {
                int generation = CoreRuntimeState.readyGeneration;
                if (!appLoaded || generation != loadedGeneration || loadedCorePid != CoreRuntimeState.corePid) {
                    loadedCorePid = CoreRuntimeState.corePid;
                    appLoaded = true;
                    pageFinished = false;
                    uiReady = false;
                    loadedGeneration = generation;
                    splash.clearFatal();
                    if (generation > 1) {
                        splash.showLoading();
                    }
                    boolean extraVisible = extraKeysBar != null && extraKeysBar.getVisibility() == View.VISIBLE;
                    webViewHost.loadApp(insetsCoordinator != null ? insetsCoordinator.getLastInsets() : null, extraVisible);
                    logStartup("loadApp gen=" + generation);
                    handler.removeCallbacks(splashWatchdog);
                    handler.postDelayed(splashWatchdog, 10000);
                }
            }
            return;
        }
        if (!appLoaded && CoreRuntimeState.serverUrl == null && !splash.isFatalShown()) {
            long remaining = splashDeadline - System.currentTimeMillis();
            if (remaining <= 0) {
                splash.showFatalError("core did not start within " + (SPLASH_TIMEOUT_MS / 1000) + "s");
            } else {
                handler.removeCallbacks(splashDeadlineTask);
                handler.postDelayed(splashDeadlineTask, remaining);
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        startupBeginMs = SystemClock.elapsedRealtime();
        super.onCreate(savedInstanceState);
        cancelPendingUiProcessExit();
        activeActivity = this;
        logStartup("onCreate");
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        getWindow().setFormat(PixelFormat.OPAQUE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getWindow().setColorMode(ActivityInfo.COLOR_MODE_DEFAULT);
        }

        themeManager = new ThemeManager(this);
        themeManager.applyToActivity(this);
        themeManager.setThemeChangeListener(new com.agy.theme.ThemeController.ThemeChangeListener() {
            @Override
            public void onThemeApplied(boolean dark) {
                liveSurfaceColor = null;
                if (rootLayout != null) {
                    rootLayout.setBackgroundColor(themeManager.getBackgroundColor(dark));
                }
                if (webViewHost != null) {
                    themeManager.applyToWebView(webViewHost.getWebView());
                }
                if (extraKeysBar != null) {
                    extraKeysBar.applyTheme(dark, themeManager.getM3Scheme(dark));
                }
            }
        });

        final Context appCtx = getApplicationContext();
        Thread hydrateThread = new Thread(new Runnable() {
            @Override
            public void run() {
                CoreIpc.hydrateFromDisk(appCtx);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        final String err = startCoreServiceReturningError();
                        if (destroying || isFinishing()) {
                            return;
                        }
                        if (err != null) {
                            showFatalError(err);
                        } else if (rootLayout != null) {
                            rootLayout.post(webViewPreloadTask);
                        }
                        coreStateListener.run();
                    }
                });
            }
        }, "CoreIpcHydrate");
        hydrateThread.setDaemon(true);
        hydrateThread.start();

        rootLayout = new FrameLayout(this);
        rootLayout.setFitsSystemWindows(false);
        rootLayout.setBackgroundColor(themeManager.getBackgroundColor());
        setContentView(rootLayout);
        EdgeToEdge.enable(getWindow(), isCurrentSurfaceDark());

        splash = new SplashController(this, themeManager, rootLayout);
        splash.setRetryListener(this::retryCore);
        rootLayout.addView(splash.view(), ViewParams.full());
        splash.loadInitial();
        splash.installExitAnimation(this);

        oauthManager = new OAuthManager();
        runtimeManager = new RuntimeManager(this);
        shizukuBridge = new ShizukuBridge(this);
        androidBridge = new AndroidBridge(this, runtimeManager, shizukuBridge, themeManager);
        androidBridge.setActivity(this);
        frameRateController = new AdaptiveFrameRateController(this, null, handler);

        final ActivityResultCoordinator.WebViewProvider wvProvider = new ActivityResultCoordinator.WebViewProvider() {
            @Override
            public WebView getWebView() {
                return webViewHost != null ? webViewHost.getWebView() : null;
            }
        };
        activityResults = new ActivityResultCoordinator(wvProvider);
        bridgeDispatcher = new WebBridgeDispatcher(new WebBridgeDispatcher.WebViewProvider() {
            @Override
            public WebView getWebView() {
                return webViewHost != null ? webViewHost.getWebView() : null;
            }
        });
        insetsCoordinator = new SafeAreaInsetsCoordinator(new SafeAreaInsetsCoordinator.Host() {
            @Override
            public LinearLayout getContentColumn() {
                return contentColumn;
            }

            @Override
            public ExtraKeysBarView getExtraKeysBar() {
                return extraKeysBar;
            }

            @Override
            public WebView getWebView() {
                return webViewHost != null ? webViewHost.getWebView() : null;
            }

            @Override
            public boolean isReadyForJs() {
                return uiReady || pageFinished;
            }

            @Override
            public void onImeAnimatingChanged(boolean active) {
                if (frameRateController != null) {
                    frameRateController.setImeAnimating(active);
                }
                if (bridgeDispatcher != null) {
                    bridgeDispatcher.setImeAnimating(active, uiReady || pageFinished);
                }
            }
        });
        coreIpcCoordinator = new CoreIpcCoordinator(new CoreIpcCoordinator.Listener() {
            @Override
            public boolean isDestroying() {
                return destroying;
            }

            @Override
            public boolean isResumed() {
                return activityResumed;
            }

            @Override
            public void onCoreStateChanged() {
                scheduleCoreWatch();
            }

            @Override
            public void onVoiceStateChanged(boolean active, boolean muted) {
                notifyVoiceServiceStateChanged(active, muted);
            }

            @Override
            public void onNativeAgentState(String conversationId, boolean finished) {
                dispatchNativeAgentState(conversationId, finished);
                if (frameRateController != null) {
                    frameRateController.setAgentStreaming(!finished);
                }
            }

            @Override
            public void onNetworkRecovered() {
                networkChangeListener.run();
            }

            @Override
            public void onOpenExternalUrl(final String url) {
                if (oauthManager != null) {
                    handler.post(() -> oauthManager.openInBrowser(MainActivity.this, url));
                }
            }
        });

        insetsCoordinator.install(this, rootLayout);

        voiceDictation = new VoiceDictationController(this, new VoiceDictationController.Listener() {
            @Override
            public void onVoiceText(String text, boolean isFinal) {
                bridgeDispatcher.deliverVoiceText(text, isFinal);
            }

            @Override
            public void onDictationStateChanged(boolean listening, String error) {
                bridgeDispatcher.notifyVoiceDictationStateChanged(listening, error);
            }
        });

        voiceServiceStateListener = new VoiceForegroundService.StateListener() {
            @Override
            public void onStateChanged(boolean active, boolean muted) {
                notifyVoiceServiceStateChanged(active, muted);
            }
        };
        VoiceForegroundService.setStateListener(voiceServiceStateListener);
        coreIpcCoordinator.register(this);

        handleSharedIntent(getIntent());
        handleNotificationIntent(getIntent());
        handleLaunchActionIntent(getIntent());

        splashDeadline = System.currentTimeMillis() + SPLASH_TIMEOUT_MS;
        backInvokedHandle = PredictiveBackHelper.register(this, new Runnable() {
            @Override
            public void run() {
                handleBackNavigation();
            }
        });
        rootLayout.requestApplyInsets();
        applyFlagSecure(getSharedPreferences("agy_prefs", MODE_PRIVATE).getBoolean("flag_secure_enabled", false));
        syncKeepScreenOn();
        installDragAndDrop(rootLayout);
        registerStaticShortcutsIfNeeded();
        requestStoragePermissions();

        rootLayout.post(webViewPreloadTask);
    }

    private final Runnable webViewPreloadTask = new Runnable() {
        @Override
        public void run() {
            if (destroying || isFinishing()) {
                return;
            }
            ensureWebViewInitialized();
            // Warm up the renderer only. RPCs must wait for the service's TLS pin.
        }
    };

    private void ensureWebViewInitialized() {
        if (webViewHost != null) {
            return;
        }
        webViewHost = new WebViewHost(this, themeManager, oauthManager, androidBridge, this, this);
        webViewHost.setListener(this);
        if (activityResumed || shouldKeepWebViewAlive()) {
            AppLifecycle.setRendererPriority(webViewHost.getWebView(), true);
        }
        if (frameRateController != null) {
            frameRateController.setWebView(webViewHost.getWebView());
        }
        if (webViewHost.getWebView() instanceof com.agy.ui.webview.AgyWebView) {
            ((com.agy.ui.webview.AgyWebView) webViewHost.getWebView()).setScrollActivityListener(
                    new com.agy.ui.webview.AgyWebView.ScrollActivityListener() {
                        @Override
                        public void onWebViewScroll() {
                            if (frameRateController != null) {
                                frameRateController.onScrollActivity();
                            }
                        }
                    });
        }
        logStartup("webViewCreated");

        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        contentColumn.setFitsSystemWindows(false);
        contentColumn.setBackground(null);
        WebView mainWebView = webViewHost.getWebView();
        mainWebView.setFitsSystemWindows(false);
        contentColumn.addView(mainWebView,
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        extraKeysBar = new ExtraKeysBarView(this);
        boolean initialDark = themeManager.isDark();
        extraKeysBar.applyTheme(initialDark, themeManager.getM3Scheme(initialDark));
        extraKeysBar.setVisibility(ExtraKeysBarView.isVisiblePref(this) ? View.VISIBLE : View.GONE);
        extraKeysBar.setListener(new ExtraKeysBarView.Listener() {
            @Override
            public void onKeyPressed(String key, boolean ctrlActive) {
                bridgeDispatcher.dispatchExtraKey(key, ctrlActive);
            }

            @Override
            public void onHideRequested() {
                ExtraKeysBarView.setVisiblePref(MainActivity.this, false);
                setExtraKeysVisible(false);
                bridgeDispatcher.notifyExtraKeysVisibilityChanged(false);
            }
        });
        contentColumn.addView(extraKeysBar,
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootLayout.addView(contentColumn, 0, ViewParams.full());
        if (insetsCoordinator != null) {
            insetsCoordinator.syncViewsWithLastInsets();
        }
    }

    private void startCoreService() {
        String err = startCoreServiceReturningError();
        if (err != null) {
            showFatalError(err);
        }
    }

    private String startCoreServiceReturningError() {
        try {
            if (CoreRuntimeState.serverUrl != null) {
                CoreServiceLauncher.start(this);
                CoreIpc.requestStateSync(this);
            } else {
                String seed = CoreRuntimeState.getOrCreateCsrfToken();
                CoreServiceLauncher.startWithSeedCsrf(this, seed);
            }
            return null;
        } catch (Exception e) {
            return "cannot start core service: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    /** Keep the splash visible and replace it with a readable failure message. */
    public void showFatalError(String message) {
        splash.showFatalError(message);
    }

    private void ensureCoreServiceRunningIfNeeded() {
        if (destroying || !activityResumed || pendingManualRestart) {
            return;
        }
        if (!CoreRuntimeState.serviceActive || CoreRuntimeState.idleStopping) {
            handler.removeCallbacks(splashWatchdog);
            handler.removeCallbacks(splashDeadlineTask);
            appLoaded = false;
            pageFinished = false;
            uiReady = false;
            loadedGeneration = -1;
            splashDeadline = System.currentTimeMillis() + SPLASH_TIMEOUT_MS;
            if (splash != null) {
                splash.clearFatal();
                splash.showLoading();
            }
            startCoreService();
        }
    }

    /** Retry re-runs install + start: stop the service, then start it again. */
    private void retryCore() {
        scheduleCoreRestart(true, 400L);
    }

    /** Restarts the core process cleanly (without deleting runtime marker) after switching saved accounts. */
    public void restartCorePreservingRuntime() {
        scheduleCoreRestart(false, 300L);
    }

    /** Restarts CoreServerService in place without clearing runtime extraction marker. */
    public void relaunchCore() {
        scheduleCoreRestart(false, 400L);
    }

    private void scheduleCoreRestart(boolean deleteRuntimeMarker, long delayMs) {
        handler.removeCallbacks(splashWatchdog);
        handler.removeCallbacks(splashDeadlineTask);
        splash.clearFatal();
        appLoaded = false;
        pageFinished = false;
        uiReady = false;
        loadedGeneration = -1;
        splashDeadline = System.currentTimeMillis() + SPLASH_TIMEOUT_MS;
        splash.showLoading();
        pendingManualRestart = true;
        CoreRuntimeState.resetForRestart();
        CoreServiceLauncher.stop(this);
        if (deleteRuntimeMarker) {
            try {
                java.io.File marker = new java.io.File(runtimeManager.getRuntimeDir(), com.agy.runtime.RuntimePaths.RUNTIME_MARKER);
                if (marker.exists()) {
                    marker.delete();
                }
            } catch (Exception ignored) {
            }
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pendingManualRestart = false;
                startCoreService();
                watchCore();
            }
        }, delayMs);
    }

    /**
     * Page load finished, but the Web UI has NOT necessarily painted yet (the
     * app bundle is large), so the splash is NOT dismissed here. Dismissal is
     * driven by web/patches/startup_ready.js -> AndroidBridge.onUiReady().
     */
    public void onWebScrollState(boolean scrolling) {
        if (frameRateController != null) {
            frameRateController.setWebScrolling(scrolling);
        }
    }

    @Override
    public void onTlsPageError(String url) {
        handler.removeCallbacks(splashWatchdog);
        showFatalError("WebView could not establish HTTPS with the local core. Retry to restart the core.");
    }

    @Override
    public void onPageFinished(String url) {
        String safe = SensitiveDataRedactor.safeUrl(url);
        Log.i(TAG, "onPageFinished " + safe);
        logStartup("pageFinished " + safe);
        pageFinished = true;
        if (webViewHost != null && url != null) {
            try {
                int port = runtimeManager != null ? runtimeManager.getHttpsPort() : com.agy.BuildConfig.PORT;
                if (com.agy.util.TrustedCoreOrigin.matches(Uri.parse(url), port)) {
                    webViewHost.attachNativeHttpMessageChannel();
                }
            } catch (Throwable ignored) {
            }
        }
        if (insetsCoordinator != null) {
            insetsCoordinator.pushToJs(this, true);
        }
    }

    @Override
    public void onRenderProcessGone(boolean didCrash) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (destroying || isFinishing()) {
                    return;
                }
                Log.w(TAG, "Recreating WebView after renderer termination (didCrash=" + didCrash + ")");
                if (VoiceForegroundService.isActive()) {
                    VoiceForegroundService.stop(MainActivity.this);
                }
                handler.removeCallbacks(splashWatchdog);
                handler.removeCallbacks(splashDeadlineTask);
                if (webViewHost != null) {
                    webViewHost.cancelPendingPermissions();
                    webViewHost.destroy();
                    WebView old = webViewHost.getWebView();
                    if (old != null) {
                        if (contentColumn != null) {
                            contentColumn.removeView(old);
                        }
                        destroyWebViewInstance(old);
                    }
                }
                webViewHost = new WebViewHost(MainActivity.this, themeManager, oauthManager,
                        androidBridge, MainActivity.this, MainActivity.this);
                webViewHost.setListener(MainActivity.this);
                WebView newWebView = webViewHost.getWebView();
                newWebView.setFitsSystemWindows(false);
                if (frameRateController != null) {
                    frameRateController.setWebView(newWebView);
                }
                if (newWebView instanceof com.agy.ui.webview.AgyWebView) {
                    ((com.agy.ui.webview.AgyWebView) newWebView).setScrollActivityListener(
                            new com.agy.ui.webview.AgyWebView.ScrollActivityListener() {
                                @Override
                                public void onWebViewScroll() {
                                    if (frameRateController != null) {
                                        frameRateController.onScrollActivity();
                                    }
                                }
                            });
                }
                if (contentColumn != null) {
                    contentColumn.addView(newWebView, 0,
                            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
                    contentColumn.requestApplyInsets();
                }
                appLoaded = false;
                pageFinished = false;
                uiReady = false;
                webViewPaused = false;
                loadedGeneration = -1;
                AppLifecycle.ensureResumed(newWebView);
                AppLifecycle.setRendererPriority(newWebView, activityResumed || shouldKeepWebViewAlive());
                if (insetsCoordinator != null) {
                    insetsCoordinator.resetPushedKey();
                }
                splashDeadline = System.currentTimeMillis() + SPLASH_TIMEOUT_MS;
                if (splash != null) {
                    splash.showLoading();
                }
                watchCore();
            }
        });
    }

    private static void destroyWebViewInstance(WebView wv) {
        if (wv == null) {
            return;
        }
        try {
            wv.stopLoading();
            wv.setWebChromeClient(null);
            wv.setWebViewClient(null);
            wv.setDownloadListener(null);
            wv.destroy();
        } catch (Exception e) {
            Log.w(TAG, "error destroying webView", e);
        }
    }

    /** Idempotent; called by AndroidBridge.onUiReady() on the main thread. */
    public void dismissSplash() {
        handler.removeCallbacks(splashWatchdog);
        Log.i(TAG, "dismissSplash: fading out splashView (120ms)");
        logStartup("dismissSplash");
        splash.dismiss();
        if (bridgeDispatcher != null) {
            bridgeDispatcher.flushPendingOnSplashDismiss();
        }
    }

    /** Called on the main thread when startup_ready.js signals AndroidBridge.onUiReady(). */
    public void onWebUiReady() {
        logStartup("uiReady");
        uiReady = true;
        if (bridgeDispatcher != null) {
            bridgeDispatcher.flushPendingSharedPayloads();
            bridgeDispatcher.flushPendingCascadeId();
            bridgeDispatcher.flushPendingLaunchAction();
        }
        if (insetsCoordinator != null) {
            insetsCoordinator.pushToJs(this, true);
        }
        if (VoiceForegroundService.isActive()) {
            notifyVoiceServiceStateChanged(true, VoiceForegroundService.isMuted());
        }
        syncKeepScreenOn();
        com.agy.core.BatteryOptimizationHelper.maybePromptOnce(this);
        UpdateChecker.checkSilentlyIfDue(this);
    }

    public void applyFlagSecure(boolean enabled) {
        try {
            if (enabled) {
                getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
            } else {
                getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
            }
        } catch (Throwable ignored) {
        }
    }

    public void setStreamWakeActive(boolean active) {
        streamWakeActive = active;
        syncKeepScreenOn();
    }

    public void syncKeepScreenOn() {
        try {
            boolean pref = getSharedPreferences("agy_prefs", MODE_PRIVATE)
                    .getBoolean("keep_screen_on_active", false);
            boolean hold = pref && (streamWakeActive || VoiceForegroundService.isActive()
                    || (voiceDictation != null && voiceDictation.isListening()));
            if (hold) {
                getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void maybeRequestAppLock() {
        if (appLockPending || !appLockRequiredOnResume) {
            return;
        }
        boolean enabled = getSharedPreferences("agy_prefs", MODE_PRIVATE)
                .getBoolean("app_lock_enabled", false);
        if (!enabled) {
            appLockRequiredOnResume = false;
            return;
        }
        try {
            android.app.KeyguardManager km =
                    (android.app.KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km == null || !km.isDeviceSecure()) {
                appLockRequiredOnResume = false;
                return;
            }
            Intent confirm = km.createConfirmDeviceCredentialIntent("Unlock Antigravity", null);
            if (confirm != null) {
                appLockPending = true;
                startActivityForResult(confirm, REQUEST_APP_LOCK);
            }
        } catch (Throwable ignored) {
        }
    }

    private void installDragAndDrop(View target) {
        if (target == null) {
            return;
        }
        target.setOnDragListener(new View.OnDragListener() {
            @Override
            public boolean onDrag(View v, android.view.DragEvent event) {
                if (event == null) {
                    return false;
                }
                int action = event.getAction();
                if (action == android.view.DragEvent.ACTION_DRAG_STARTED) {
                    return true;
                }
                if (action != android.view.DragEvent.ACTION_DROP) {
                    return true;
                }
                android.content.ClipData clip = event.getClipData();
                if (clip == null || clip.getItemCount() == 0) {
                    return false;
                }
                android.view.DragAndDropPermissions perms = null;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    try {
                        perms = requestDragAndDropPermissions(event);
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    java.util.ArrayList<Uri> uris = new java.util.ArrayList<>();
                    StringBuilder text = new StringBuilder();
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        android.content.ClipData.Item item = clip.getItemAt(i);
                        if (item.getUri() != null) {
                            uris.add(item.getUri());
                        } else if (item.getText() != null) {
                            if (text.length() > 0) text.append('\n');
                            text.append(item.getText());
                        }
                    }
                    Intent synth = new Intent(uris.size() > 1 ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
                    if (!uris.isEmpty()) {
                        if (uris.size() == 1) {
                            synth.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                        } else {
                            synth.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                        }
                    }
                    if (text.length() > 0) {
                        synth.putExtra(Intent.EXTRA_TEXT, text.toString());
                    }
                    handleSharedIntent(synth);
                    return true;
                } finally {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && perms != null) {
                        try { perms.release(); } catch (Throwable ignored) {}
                    }
                }
            }
        });
    }

    private void registerStaticShortcutsIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) {
            return;
        }
        try {
            android.content.pm.ShortcutManager sm = getSystemService(android.content.pm.ShortcutManager.class);
            if (sm == null) {
                return;
            }
            java.util.List<android.content.pm.ShortcutInfo> list = new java.util.ArrayList<>(2);
            Intent newIntent = com.agy.util.HostActivityResolver.createLaunchActionIntent(this, com.agy.util.HostActivityResolver.ACTION_NEW_RUN);
            list.add(new android.content.pm.ShortcutInfo.Builder(this, "new_run")
                    .setShortLabel("New Chat")
                    .setLongLabel("Start New Chat")
                    .setIcon(android.graphics.drawable.Icon.createWithResource(this, com.agy.R.drawable.ic_qs_new_run))
                    .setIntent(newIntent)
                    .build());
            Intent voiceIntent = com.agy.util.HostActivityResolver.createLaunchActionIntent(this, com.agy.util.HostActivityResolver.ACTION_VOICE_RUN);
            list.add(new android.content.pm.ShortcutInfo.Builder(this, "voice_run")
                    .setShortLabel("Voice")
                    .setLongLabel("Start Voice Dictation")
                    .setIcon(android.graphics.drawable.Icon.createWithResource(this, com.agy.R.drawable.ic_qs_voice_run))
                    .setIntent(voiceIntent)
                    .build());
            sm.setDynamicShortcuts(list);
        } catch (Throwable ignored) {
        }
    }

    public void setExtraKeysVisible(boolean visible) {
        if (insetsCoordinator != null) {
            insetsCoordinator.onExtraKeysVisibilityChanged(this, visible);
        }
    }

    public void openLocalPreview(String url) {
        if (!LocalPreviewDialog.isAllowedLoopbackUrl(url)) {
            Log.w(TAG, "refusing non-loopback local preview URL");
            return;
        }
        dismissLocalPreview();
        try {
            boolean dark = themeManager == null || themeManager.isDark();
            localPreviewDialog = new LocalPreviewDialog(
                    this, url, dark, themeManager != null ? themeManager.getM3Scheme(dark) : null);
            localPreviewDialog.show();
        } catch (Exception e) {
            Log.w(TAG, "failed opening LocalPreviewDialog", e);
        }
    }

    private void dismissLocalPreview() {
        if (localPreviewDialog != null) {
            try {
                if (localPreviewDialog.isShowing()) {
                    localPreviewDialog.dismiss();
                }
            } catch (Exception ignored) {
            }
            localPreviewDialog = null;
        }
    }

    public void openRemotePortal(String url) {
        if (url == null || !url.startsWith("https://antigravity.google.com")) {
            return;
        }
        Uri uri = Uri.parse(url);
        String defaultPkg = com.agy.oauth.CustomTabLauncher.resolveDefaultBrowserPackage(this);
        if (defaultPkg != null) {
            Intent customTab = new Intent(Intent.ACTION_VIEW, uri);
            customTab.addCategory(Intent.CATEGORY_BROWSABLE);
            customTab.setPackage(defaultPkg);
            Bundle extras = new Bundle();
            extras.putBinder("android.support.customtabs.extra.SESSION", null);
            customTab.putExtras(extras);
            customTab.putExtra("android.support.customtabs.extra.TOOLBAR_COLOR",
                    themeManager != null ? themeManager.getBackgroundColor() : 0xFF101010);
            customTab.putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1);
            customTab.putExtra("android.support.customtabs.extra.ENABLE_URLBAR_HIDING", true);
            try {
                startActivity(customTab);
                Log.i(TAG, "opened remote portal in Custom Tab pkg=" + defaultPkg);
                return;
            } catch (Exception e) {
                Log.w(TAG, "Custom Tab launch failed, falling back to browser: " + e.getMessage());
            }
        }
        if (oauthManager != null) {
            oauthManager.openInBrowser(this, url);
        } else {
            new com.agy.oauth.CustomTabLauncher().openInBrowser(this, url);
        }
    }

    private void handleNotificationIntent(Intent intent) {
        if (bridgeDispatcher != null) {
            bridgeDispatcher.handleNotificationIntent(intent, uiReady && !webViewPaused);
        }
    }

    private void handleLaunchActionIntent(Intent intent) {
        if (bridgeDispatcher != null) {
            bridgeDispatcher.handleLaunchActionIntent(intent, uiReady && !webViewPaused);
        }
    }

    /** Forwards native ConnectRPC agent completion events into the active WebView. */
    public static void dispatchNativeAgentState(final String conversationId, final boolean finished) {
        final MainActivity act = activeActivity;
        if (act == null || conversationId == null || conversationId.isEmpty()) {
            return;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (act.destroying || !act.activityResumed || act.webViewPaused) {
                    return;
                }
                WebView wv = act.webViewHost != null ? act.webViewHost.getWebView() : null;
                WebBridgeDispatcher.dispatchNativeAgentState(wv, conversationId, finished);
            }
        });
    }

    private void handleSharedIntent(Intent intent) {
        if (bridgeDispatcher != null) {
            bridgeDispatcher.handleSharedIntent(intent, EXTRA_SHARED_PAYLOAD_JSON, uiReady && !webViewPaused);
        }
    }

    /** Evaluates JavaScript in the host WebView on the main thread when available. */
    public void evaluateBridgeScript(String js) {
        if (!destroying && bridgeDispatcher != null) {
            bridgeDispatcher.evaluateScript(js);
        }
    }

    public boolean startVoiceDictation() {
        return voiceDictation != null && voiceDictation.start();
    }

    public boolean stopVoiceDictation() {
        return voiceDictation != null && voiceDictation.stop();
    }

    public boolean isVoiceDictating() {
        return voiceDictation != null && voiceDictation.isListening();
    }

    public void notifyVoiceServiceStateChanged(final boolean active, final boolean muted) {
        if (bridgeDispatcher != null) {
            bridgeDispatcher.notifyVoiceServiceStateChanged(this, active, muted);
        }
    }

    @Override
    public void requestRecordAudioPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                if (webViewHost != null) {
                    webViewHost.onRecordAudioPermissionResult(true);
                }
                return;
            }
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
        } else if (webViewHost != null) {
            webViewHost.onRecordAudioPermissionResult(true);
        }
    }

    public boolean isDesktopMode() {
        return webViewHost != null ? webViewHost.isDesktopMode() : DesktopModePrefs.isDesktopMode(this);
    }

    public void setDesktopMode(boolean enabled) {
        if (webViewHost != null) {
            webViewHost.setDesktopMode(enabled);
        } else {
            DesktopModePrefs.setDesktopMode(this, enabled);
        }
    }

    public int getTextZoom() {
        return webViewHost != null ? webViewHost.getTextZoom() : TextZoomPrefs.getTextZoom(this);
    }

    public void setTextZoom(int zoom) {
        if (webViewHost != null) {
            webViewHost.setTextZoom(zoom);
        } else {
            TextZoomPrefs.setTextZoom(this, zoom);
        }
    }

    @Override
    protected void onDestroy() {
        destroying = true;
        activityResumed = false;
        uiReady = false;
        CoreRuntimeState.removeStateListener(coreStateListener);
        if (coreIpcCoordinator != null) {
            coreIpcCoordinator.unregister(this);
        }
        handler.removeCallbacks(coreWatchTask);
        handler.removeCallbacks(backgroundTrimTask);
        handler.removeCallbacks(backgroundUiReclaimTask);
        handler.removeCallbacks(backgroundUiReclaimConfirmTask);
        handler.removeCallbacks(splashDeadlineTask);
        handler.removeCallbacks(splashWatchdog);
        dismissLocalPreview();
        if (voiceDictation != null) {
            voiceDictation.destroy();
            voiceDictation = null;
        }
        if (activeActivity == this) {
            CoreIpc.sendUiForeground(this, false);
            VoiceForegroundService.setStateListener(null);
            activeActivity = null;
            com.agy.ui.download.FileDownloader.clearPendingTask();
        }
        if (isFinishing() && VoiceForegroundService.isActive()) {
            VoiceForegroundService.stop(this);
        }
        voiceServiceStateListener = null;
        PredictiveBackHelper.unregister(this, backInvokedHandle);
        backInvokedHandle = null;
        if (frameRateController != null) {
            frameRateController.release();
            frameRateController = null;
        }
        AppLifecycle.destroy(handler);
        if (themeManager != null) {
            themeManager.setThemeChangeListener(null);
        }
        if (activityResults != null) {
            activityResults.cancelPendingFileChooser();
        }
        if (androidBridge != null) {
            androidBridge.releaseWebMicAudioFocusInternal();
            androidBridge.resetStaleCommunicationAudioIfIdle();
            androidBridge.setActivity(null);
        }
        if (splash != null) {
            splash.destroy();
        }
        if (rootLayout != null) {
            rootLayout.removeAllViews();
        }
        if (webViewHost != null) {
            webViewHost.cancelPendingPermissions();
            webViewHost.destroy();
            AppLifecycle.ensureResumed(webViewHost.getWebView());
            destroyWebViewInstance(webViewHost.getWebView());
        }
        super.onDestroy();
        if (reclaimingForBackground && !isChangingConfigurations()) {
            scheduleUiProcessExitIfIdle(getApplicationContext());
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        AppLifecycle.trimMemory(level, handler, webViewHost, webViewPaused);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        activityStarted = true;
        cancelBackgroundReclaimTasks();
        setIntent(intent);
        handleSharedIntent(intent);
        handleNotificationIntent(intent);
        handleLaunchActionIntent(intent);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshTheme();
        if (insetsCoordinator != null) {
            insetsCoordinator.resetPushedKey();
        }
        if (rootLayout != null) {
            rootLayout.requestApplyInsets();
        }
        if (contentColumn != null) {
            contentColumn.requestApplyInsets();
        }
        syncFoldableViewport();
    }

    private void syncFoldableViewport() {
        if (bridgeDispatcher != null) {
            bridgeDispatcher.syncFoldableViewport(rootLayout, handler, new WebBridgeDispatcher.ActiveCheck() {
                @Override
                public boolean isActive() {
                    return activityResumed;
                }
            });
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (frameRateController != null && ev != null) {
            int action = ev.getActionMasked();
            frameRateController.onUserInteraction(
                    action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL);
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        if (frameRateController != null) {
            frameRateController.stop();
        }
        CoreIpc.sendUiForeground(this, false);
        AgentNotifications.setForegroundState(false);
        if (awaitingStorageSettingsReturn) {
            awaitingStorageSettingsReturn = false;
        }
        CoreRuntimeState.removeStateListener(coreStateListener);
        handler.removeCallbacks(coreWatchTask);
        handler.removeCallbacks(splashDeadlineTask);
        if (webViewHost != null) {
            WebView wv = webViewHost.getWebView();
            if (wv != null && !webViewPaused) {
                try {
                    wv.evaluateJavascript(
                            "window.dispatchEvent(new CustomEvent('agy:memory-trim',{detail:{reason:'bg'}}));",
                            null);
                } catch (Throwable ignored) {
                }
            }
        }
        logStartup("onPause paused=" + webViewPaused);
        super.onPause();
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        cancelBackgroundReclaimTasks();
    }

    @Override
    protected void onStop() {
        super.onStop();
        activityStarted = false;
        AgentNotifications.setForegroundState(false);
        com.agy.theme.LauncherIconSwitcher.onAppBackgrounded(this);
        if (!activityResumed && !shouldKeepWebViewAlive()) {
            if (webViewHost != null) {
                WebView wv = webViewHost.getWebView();
                if (wv != null && !webViewPaused) {
                    try {
                        wv.evaluateJavascript("window.__agCleanupIdleWebAudio&&window.__agCleanupIdleWebAudio();", null);
                    } catch (Throwable ignored) {
                    }
                }
                AppLifecycle.setRendererPriority(wv, false);
                AppLifecycle.pause(wv);
                webViewPaused = true;
            }
            if (androidBridge != null) {
                androidBridge.releaseWebMicAudioFocusInternal();
                androidBridge.resetStaleCommunicationAudioIfIdle();
            }
        }
        if (!activityResumed && !destroying && !isChangingConfigurations()) {
            appLockRequiredOnResume = true;
        }
        if (!activityResumed && !destroying && !isChangingConfigurations() && !shouldKeepWebViewAlive()) {
            handler.removeCallbacks(backgroundTrimTask);
            handler.postDelayed(backgroundTrimTask, UiReclaimPolicy.BG_TRIM_DELAY_MS);
            long reclaimMs = UiReclaimPolicy.getTimeoutMs(this);
            if (reclaimMs > 0L) {
                handler.removeCallbacks(backgroundUiReclaimTask);
                handler.removeCallbacks(backgroundUiReclaimConfirmTask);
                handler.postDelayed(backgroundUiReclaimTask, reclaimMs);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        cancelBackgroundReclaimTasks();
        activityStarted = true;
        activityResumed = true;
        activeActivity = this;
        CoreIpc.sendUiForeground(this, true);
        CoreIpc.requestStateSync(this);
        if (frameRateController != null) {
            frameRateController.start();
        }
        AgentNotifications.setForegroundState(true);
        boolean wasPaused = webViewPaused;
        if (webViewHost != null) {
            WebView wv = webViewHost.getWebView();
            AppLifecycle.setRendererPriority(wv, true);
            if (webViewPaused) {
                AppLifecycle.resume(wv);
                webViewPaused = false;
            } else {
                AppLifecycle.ensureResumed(wv);
            }
        }
        if (uiReady && bridgeDispatcher != null) {
            bridgeDispatcher.flushPendingSharedPayloads();
            bridgeDispatcher.flushPendingCascadeId();
            bridgeDispatcher.flushPendingLaunchAction();
        }
        logStartup("onResume wasPaused=" + wasPaused);
        refreshTheme();
        requestNotificationPermissionIfNeeded();
        long nowElapsed = SystemClock.elapsedRealtime();
        if (lastQuotaCheckElapsedMs == 0L || (nowElapsed - lastQuotaCheckElapsedMs) >= 60_000L) {
            lastQuotaCheckElapsedMs = nowElapsed;
            CoreIpc.sendCheckQuotaResets(this);
        }
        if (!CoreRuntimeState.serviceActive || CoreRuntimeState.serverUrl == null) {
            CoreIpc.verifyCoreAliveOrResync(this);
        } else {
            CoreIpc.sendTriggerMcpRecovery(getApplicationContext(), false);
        }
        syncKeepScreenOn();
        maybeRequestAppLock();
        ensureCoreServiceRunningIfNeeded();
        CoreRuntimeState.addStateListener(coreStateListener);
        handler.removeCallbacks(coreWatchTask);
        watchCore();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        if (awaitingStorageSettingsReturn) {
            return;
        }
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        android.content.SharedPreferences prefs = getSharedPreferences("agy_prefs", MODE_PRIVATE);
        if (prefs.getBoolean(PREF_ASKED_NOTIFICATIONS, false)) {
            return;
        }
        prefs.edit().putBoolean(PREF_ASKED_NOTIFICATIONS, true).apply();
        requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},
                REQUEST_POST_NOTIFICATIONS);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            EdgeToEdge.enable(getWindow(), isCurrentSurfaceDark());
        }
    }

    private boolean isCurrentSurfaceDark() {
        if (liveSurfaceColor != null) {
            return ThemeColors.isDarkColor(liveSurfaceColor.intValue());
        }
        return themeManager == null || themeManager.isDark();
    }

    private void refreshTheme() {
        if (themeManager != null && liveSurfaceColor != null) {
            boolean liveDark = ThemeColors.isDarkColor(liveSurfaceColor.intValue());
            if (liveDark != themeManager.isDark()) {
                liveSurfaceColor = null;
            }
        }
        ThemeRefresher.refresh(this, themeManager, rootLayout, splash, webViewHost);
        if (liveSurfaceColor != null) {
            applySurfaceColor(liveSurfaceColor.intValue());
        }
        if (extraKeysBar != null && themeManager != null) {
            boolean surfDark = isCurrentSurfaceDark();
            extraKeysBar.applyTheme(surfDark, themeManager.getM3Scheme(surfDark));
        }
        if (themeManager != null) {
            boolean dark = themeManager.isDark();
            if (lastScheduledLauncherDark == null || lastScheduledLauncherDark.booleanValue() != dark) {
                lastScheduledLauncherDark = Boolean.valueOf(dark);
                com.agy.theme.LauncherIconSwitcher.scheduleSwitch(dark);
            }
        }
        if (webViewHost != null && webViewHost.getWebView() != null) {
            String resolved = themeManager != null ? themeManager.getTheme() : "light";
            boolean m3On = themeManager != null && themeManager.isM3Expressive();
            boolean dynOn = themeManager != null && themeManager.isM3DynamicColor();
            String paletteJson = m3On ? themeManager.getM3PaletteJson() : "";
            String themeKey = resolved + "|" + m3On + "|" + dynOn + "|" + paletteJson;
            if (!themeKey.equals(lastPushedThemeKey)) {
                lastPushedThemeKey = themeKey;
                String paletteUpdate = m3On
                        ? "if(window.__agApplyM3Palette){window.__agApplyM3Palette(" + paletteJson + "," + dynOn + ");}"
                        : "";
                webViewHost.getWebView().evaluateJavascript(
                        "window.__AG_RESOLVED_THEME__='" + resolved + "';"
                                + paletteUpdate
                                + "window.__agOnSystemThemeChanged && window.__agOnSystemThemeChanged();",
                        null);
            }
        }
    }

    /** Applies a live surface color reported by the web UI across root view, bars, and extra keys. */
    public void applySurfaceColor(int color) {
        liveSurfaceColor = color;
        com.agy.theme.ActivityPainter.applySurfaceColor(this, color);
        if (rootLayout != null) {
            rootLayout.setBackgroundColor(color);
        }
        if (webViewHost != null && webViewHost.getWebView() != null) {
            webViewHost.getWebView().setBackgroundColor(color);
        }
        if (extraKeysBar != null) {
            boolean surfDark = ThemeColors.isDarkColor(color);
            extraKeysBar.applyTheme(surfDark, themeManager != null ? themeManager.getM3Scheme(surfDark) : null);
        }
    }

    private void handleBackNavigation() {
        BackNavigator.handleAsync(
                this,
                webViewHost != null ? webViewHost.getWebView() : null,
                new Runnable() {
                    @Override
                    public void run() {
                        finish();
                    }
                });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBackNavigation();
    }

    private void requestStoragePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (!android.os.Environment.isExternalStorageManager()) {
                    Intent intent = new Intent(
                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    awaitingStorageSettingsReturn = true;
                    startActivity(intent);
                }
            } catch (Exception e) {
                try {
                    awaitingStorageSettingsReturn = true;
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception ignored) {
                    awaitingStorageSettingsReturn = false;
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, REQUEST_STORAGE);
            }
        }
    }

    /**
     * Normalizes WebView acceptTypes and expands restrictive filters so users can
     * always attach markdown, JSON, YAML, and skill/documentation files.
     */
    public static String[] expandFileChooserMimeTypes(String[] acceptTypes) {
        return ActivityResultCoordinator.expandFileChooserMimeTypes(acceptTypes);
    }

    @Override
    public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback,
                                     WebChromeClient.FileChooserParams fileChooserParams) {
        return activityResults != null && activityResults.onShowFileChooser(this, callback, fileChooserParams);
    }

    public void launchBackupExport(String scopesCsv) {
        if (activityResults != null) {
            activityResults.launchBackupExport(this, scopesCsv);
        }
    }

    public void launchBackupImport() {
        if (activityResults != null) {
            activityResults.launchBackupImport(this);
        }
    }

    public void launchDirectoryPicker() {
        if (activityResults != null) {
            activityResults.launchDirectoryPicker(this);
        }
    }

    public void importChatsFromFolder() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQUEST_CHAT_IMPORT_FOLDER);
        } catch (Throwable t) {
            deliverChatTransferResult("{\"ok\":false,\"error\":\"Unable to open folder picker.\"}");
        }
    }

    public void importChatsFromFile() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQUEST_CHAT_IMPORT_FILE);
        } catch (Throwable t) {
            deliverChatTransferResult("{\"ok\":false,\"error\":\"Unable to open file picker.\"}");
        }
    }

    public void exportChatsBackup() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String json = com.agy.util.ChatTransferManager.exportToZip(MainActivity.this);
                deliverChatTransferResult(json);
            }
        }, "ChatExport").start();
    }

    public void syncFromTermuxShared() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String json = com.agy.util.ChatTransferManager.autoSyncFromTermuxBridge(MainActivity.this);
                deliverChatTransferResult(json);
            }
        }, "ChatSync").start();
    }

    private void deliverChatTransferResult(final String json) {
        final String safeJson = (json == null || json.isEmpty()) ? "{\"ok\":false,\"error\":\"Empty result\"}" : json;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
                if (wv != null) {
                    wv.evaluateJavascript(
                            "window.__onChatTransferDone && window.__onChatTransferDone(" + safeJson + ");",
                            null);
                }
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_APP_LOCK) {
            appLockPending = false;
            if (resultCode == RESULT_OK) {
                appLockRequiredOnResume = false;
            } else {
                moveTaskToBack(true);
            }
            return;
        }
        if (requestCode == REQUEST_CHAT_IMPORT_FOLDER) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final android.net.Uri treeUri = data.getData();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String folderPath = com.agy.util.DocumentsContractHelper.resolveTreeUriToPath(MainActivity.this, treeUri);
                        String json = (folderPath != null && !folderPath.isEmpty())
                                ? com.agy.util.ChatTransferManager.importFromFolder(MainActivity.this, new java.io.File(folderPath))
                                : "{\"ok\":false,\"error\":\"Unable to resolve selected folder path.\"}";
                        deliverChatTransferResult(json);
                    }
                }, "ChatImportFolder").start();
            }
            return;
        }
        if (requestCode == REQUEST_CHAT_IMPORT_FILE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final android.net.Uri fileUri = data.getData();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String json = com.agy.util.ChatTransferManager.importFromUri(MainActivity.this, fileUri);
                        deliverChatTransferResult(json);
                    }
                }, "ChatImportFile").start();
            }
            return;
        }
        if (voiceDictation != null && voiceDictation.handleActivityResult(requestCode, resultCode, data)) {
            return;
        }
        if (activityResults != null) {
            activityResults.handleActivityResult(this, requestCode, resultCode, data);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_RECORD_AUDIO) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (webViewHost != null) {
                webViewHost.onRecordAudioPermissionResult(granted);
            }
            return;
        }
        if (requestCode == VoiceDictationController.REQUEST_RECORD_AUDIO_DICTATION) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (voiceDictation != null) {
                voiceDictation.onRecordAudioPermissionResult(granted);
            }
            return;
        }
        if (requestCode == com.agy.ui.download.FileDownloader.REQUEST_STORAGE_DOWNLOAD) {
            WebView wv = (webViewHost != null) ? webViewHost.getWebView() : null;
            com.agy.ui.download.FileDownloader.onPermissionResult(this, wv, requestCode, grantResults);
        }
    }
}
