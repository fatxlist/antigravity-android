package com.agy.ui;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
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
import android.content.ClipData;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import com.agy.bridge.AgentNotifications;
import com.agy.bridge.AndroidBridge;
import com.agy.core.CoreIpc;
import com.agy.core.CoreRuntimeState;
import com.agy.core.CoreServiceLauncher;
import com.agy.core.VoiceForegroundService;
import com.agy.oauth.OAuthManager;
import com.agy.runtime.CoreInstaller;
import com.agy.runtime.RuntimeManager;
import com.agy.shell.ShizukuBridge;
import com.agy.theme.EdgeToEdge;
import com.agy.theme.ImeInsetsAnimator;
import com.agy.theme.ThemeColors;
import com.agy.theme.ThemeManager;
import com.agy.ui.extra.ExtraKeysBarView;
import com.agy.ui.extra.LocalPreviewDialog;
import com.agy.ui.extra.VoiceDictationController;
import com.agy.ui.lifecycle.AppLifecycle;
import com.agy.ui.lifecycle.BackNavigator;
import com.agy.ui.lifecycle.PredictiveBackHelper;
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
    private static final int REQUEST_FILE_CHOOSER = 1002;
    private static final int REQUEST_RECORD_AUDIO = 1003;
    public static final int REQUEST_POST_NOTIFICATIONS = 1005;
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

    private ValueCallback<Uri[]> filePathCallback;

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
    private EdgeToEdge.InsetsRect lastInsets;
    private Object backInvokedHandle;
    private LocalPreviewDialog localPreviewDialog;
    private VoiceDictationController voiceDictation;
    private VoiceForegroundService.StateListener voiceServiceStateListener;
    private AdaptiveFrameRateController frameRateController;

    private Integer liveSurfaceColor;
    private int appliedImeBottomPadding = 0;
    private String lastPushedSafeAreaKey;
    private boolean appLoaded = false;
    private boolean pageFinished = false;
    private boolean uiReady = false;
    private boolean activityResumed = false;
    private boolean webViewPaused = false;
    private boolean awaitingStorageSettingsReturn = false;
    private boolean destroying = false;
    private boolean pendingManualRestart = false;
    private boolean reclaimingForBackground = false;
    private boolean lastNotifiedVoiceActive = false;
    private boolean lastNotifiedVoiceMuted = false;
    private BroadcastReceiver coreIpcReceiver;
    private int loadedGeneration = -1;
    private long splashDeadline;
    private long startupBeginMs = 0L;
    private String pendingCascadeId;
    private final List<String> pendingSharedPayloads = new ArrayList<>();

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
            webViewHost.freeMemory();
            logStartup("backgroundTrim freed WebView caches");
        }
    };

    private final Runnable backgroundUiReclaimTask = new Runnable() {
        @Override
        public void run() {
            long timeoutMs = UiReclaimPolicy.getTimeoutMs(MainActivity.this);
            if (!UiReclaimPolicy.shouldReclaimUi(
                    activityResumed, destroying, shouldKeepWebViewAlive(),
                    isChangingConfigurations(), timeoutMs)) {
                return;
            }
            reclaimingForBackground = true;
            Log.i(TAG, "Reclaiming idle background UI activity/process after " + timeoutMs + "ms");
            finish();
        }
    };

    public static boolean shouldKeepWebViewAliveForState(boolean voiceServiceActive,
                                                         boolean pendingAudioPermission) {
        return voiceServiceActive || pendingAudioPermission;
    }

    private boolean shouldKeepWebViewAlive() {
        return shouldKeepWebViewAliveForState(
                VoiceForegroundService.isActive(),
                webViewHost != null && webViewHost.hasPendingAudioPermissionRequest());
    }

    private final Runnable coreStateListener = new Runnable() {
        @Override
        public void run() {
            handler.post(coreWatchTask);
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
                if (appLoaded && loadedGeneration == 0) {
                    loadedGeneration = generation;
                    logStartup("core_ready_attached_preload gen=" + generation);
                } else if (!appLoaded || (loadedGeneration > 0 && generation != loadedGeneration)) {
                    appLoaded = true;
                    pageFinished = false;
                    uiReady = false;
                    loadedGeneration = generation;
                    splash.clearFatal();
                    if (generation > 1) {
                        splash.showLoading();
                    }
                    boolean extraVisible = extraKeysBar != null && extraKeysBar.getVisibility() == View.VISIBLE;
                    webViewHost.loadApp(lastInsets, extraVisible);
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
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);

        themeManager = new ThemeManager(this);
        themeManager.applyToActivity(this);
        themeManager.setThemeChangeListener(new com.agy.theme.ThemeController.ThemeChangeListener() {
            @Override
            public void onThemeApplied(boolean dark) {
                liveSurfaceColor = null;
                if (rootLayout != null) {
                    rootLayout.setBackgroundColor(dark
                            ? themeManager.getDarkBackgroundColor()
                            : com.agy.theme.ThemeColors.COLOR_LIGHT);
                }
                if (webViewHost != null) {
                    themeManager.applyToWebView(webViewHost.getWebView());
                }
                if (extraKeysBar != null) {
                    extraKeysBar.applyTheme(dark);
                }
            }
        });

        CoreIpc.hydrateFromDisk(this);
        final String earlyCoreStartError = startCoreServiceReturningError();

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

        installRootInsetsListener();

        voiceDictation = new VoiceDictationController(this, new VoiceDictationController.Listener() {
            @Override
            public void onVoiceText(String text, boolean isFinal) {
                deliverVoiceTextToJs(text, isFinal);
            }

            @Override
            public void onDictationStateChanged(boolean listening, String error) {
                notifyVoiceDictationStateChanged(listening, error);
            }
        });

        voiceServiceStateListener = new VoiceForegroundService.StateListener() {
            @Override
            public void onStateChanged(boolean active, boolean muted) {
                notifyVoiceServiceStateChanged(active, muted);
            }
        };
        VoiceForegroundService.setStateListener(voiceServiceStateListener);
        registerCoreIpcReceiver();
        com.agy.runtime.NetworkMonitorHolder.addNetworkChangeListener(networkChangeListener);

        handleSharedIntent(getIntent());
        handleNotificationIntent(getIntent());

        splashDeadline = System.currentTimeMillis() + SPLASH_TIMEOUT_MS;
        backInvokedHandle = PredictiveBackHelper.register(this, new Runnable() {
            @Override
            public void run() {
                handleBackNavigation();
            }
        });
        rootLayout.requestApplyInsets();
        requestStoragePermissions();

        ensureWebViewInitialized();
        if (earlyCoreStartError == null
                && !appLoaded
                && CoreRuntimeState.serverUrl == null
                && webViewHost != null
                && CoreInstaller.isWebExtracted(runtimeManager)) {
            CoreRuntimeState.getOrCreateCsrfToken();
            appLoaded = true;
            pageFinished = false;
            uiReady = false;
            loadedGeneration = 0;
            boolean extraVisible = extraKeysBar != null && extraKeysBar.getVisibility() == View.VISIBLE;
            webViewHost.loadApp(lastInsets, extraVisible);
            logStartup("webview_preload_start");
            handler.removeCallbacks(splashWatchdog);
            handler.postDelayed(splashWatchdog, 10000);
        }

        if (earlyCoreStartError != null) {
            showFatalError(earlyCoreStartError);
        }
    }

    private void installRootInsetsListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ImeInsetsAnimator.install(rootLayout, new ImeInsetsAnimator.Listener() {
                @Override
                public WindowInsets onApplyInsets(WindowInsets rawInsets,
                                                  EdgeToEdge.InsetsRect r,
                                                  boolean deferringIme) {
                    lastInsets = r;
                    boolean extraVisible = extraKeysBar != null
                            && extraKeysBar.getVisibility() == View.VISIBLE;
                    if (extraKeysBar != null) {
                        extraKeysBar.setBottomInset(extraVisible ? r.navBottom : 0);
                    }
                    if (!deferringIme) {
                        applyImeBottomPadding(r.imeBottom, r.navBottom);
                    }
                    pushSafeAreaInsetsToJs(r, false);
                    return EdgeToEdge.passSafeAreasConsumeIme(rawInsets, extraVisible);
                }

                @Override
                public void onImeAnimationStart() {
                    setWebImeAnimating(true);
                }

                @Override
                public void onImeAnimationProgress(int imeBottomPx, int navBottomPx) {
                    if (extraKeysBar != null && extraKeysBar.getVisibility() == View.VISIBLE) {
                        int targetPad = EdgeToEdge.computeImeBottomPadding(imeBottomPx, navBottomPx);
                        extraKeysBar.setTranslationY(-Math.max(0, targetPad - appliedImeBottomPadding));
                    }
                }

                @Override
                public void onImeAnimationEnd(EdgeToEdge.InsetsRect finalInsets) {
                    if (extraKeysBar != null) {
                        extraKeysBar.setTranslationY(0f);
                    }
                    if (finalInsets != null) {
                        lastInsets = finalInsets;
                        applyImeBottomPadding(finalInsets.imeBottom, finalInsets.navBottom);
                    }
                    setWebImeAnimating(false);
                }
            });
        } else {
            final int imeThresholdPx = Math.round(100f * getResources().getDisplayMetrics().density);
            rootLayout.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    EdgeToEdge.InsetsRect r = EdgeToEdge.resolveInsets(insets, imeThresholdPx);
                    lastInsets = r;
                    boolean extraVisible = extraKeysBar != null
                            && extraKeysBar.getVisibility() == View.VISIBLE;
                    if (extraKeysBar != null) {
                        extraKeysBar.setBottomInset(extraVisible ? r.navBottom : 0);
                    }
                    applyImeBottomPadding(r.imeBottom, r.navBottom);
                    pushSafeAreaInsetsToJs(r, false);
                    return EdgeToEdge.passSafeAreasConsumeIme(insets, extraVisible);
                }
            });
        }
    }

    private void ensureWebViewInitialized() {
        if (webViewHost != null) {
            return;
        }
        webViewHost = new WebViewHost(this, themeManager, oauthManager, androidBridge, this, this);
        webViewHost.setListener(this);
        if (frameRateController != null) {
            frameRateController.setWebView(webViewHost.getWebView());
        }
        logStartup("webViewCreated");

        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        contentColumn.setFitsSystemWindows(false);
        WebView mainWebView = webViewHost.getWebView();
        mainWebView.setFitsSystemWindows(false);
        contentColumn.addView(mainWebView,
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        extraKeysBar = new ExtraKeysBarView(this);
        extraKeysBar.applyTheme(themeManager.isDark());
        extraKeysBar.setVisibility(ExtraKeysBarView.isVisiblePref(this) ? View.VISIBLE : View.GONE);
        extraKeysBar.setListener(new ExtraKeysBarView.Listener() {
            @Override
            public void onKeyPressed(String key, boolean ctrlActive) {
                dispatchExtraKeyToJs(key, ctrlActive);
            }

            @Override
            public void onHideRequested() {
                ExtraKeysBarView.setVisiblePref(MainActivity.this, false);
                setExtraKeysVisible(false);
                notifyExtraKeysVisibilityChanged(false);
            }
        });
        contentColumn.addView(extraKeysBar,
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootLayout.addView(contentColumn, 0, ViewParams.full());
        if (lastInsets != null) {
            boolean extraVisible = extraKeysBar.getVisibility() == View.VISIBLE;
            extraKeysBar.setBottomInset(extraVisible ? lastInsets.navBottom : 0);
            applyImeBottomPadding(lastInsets.imeBottom, lastInsets.navBottom);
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

    private void registerCoreIpcReceiver() {
        if (coreIpcReceiver != null) {
            return;
        }
        coreIpcReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || destroying) {
                    return;
                }
                String action = intent.getAction();
                if (CoreIpc.ACTION_CORE_STATE_CHANGED.equals(action)) {
                    CoreIpc.CoreStateSnapshot snap = CoreIpc.applyStateIntent(intent);
                    if (snap != null && (snap.voiceActive != lastNotifiedVoiceActive
                            || snap.voiceMuted != lastNotifiedVoiceMuted)) {
                        lastNotifiedVoiceActive = snap.voiceActive;
                        lastNotifiedVoiceMuted = snap.voiceMuted;
                        notifyVoiceServiceStateChanged(snap.voiceActive, snap.voiceMuted);
                    }
                    handler.post(coreWatchTask);
                } else if (CoreIpc.ACTION_NATIVE_AGENT_STATE.equals(action)) {
                    String convId = intent.getStringExtra(CoreIpc.EXTRA_CONVERSATION_ID);
                    boolean finished = intent.getBooleanExtra(CoreIpc.EXTRA_FINISHED, false);
                    CoreIpc.recordUiFinished(convId, finished);
                    dispatchNativeAgentState(convId, finished);
                } else if (CoreIpc.ACTION_ACTIVE_AGENTS_CHANGED.equals(action)) {
                    final boolean hasActive = intent.getBooleanExtra(CoreIpc.EXTRA_HAS_ACTIVE_AGENTS, false);
                    CoreIpc.setCachedHasActiveAgents(hasActive);
                } else if (CoreIpc.ACTION_NETWORK_RECOVERED.equals(action)) {
                    networkChangeListener.run();
                } else if (CoreIpc.ACTION_OPEN_EXTERNAL_URL.equals(action)) {
                    final String url = intent.getStringExtra(CoreIpc.EXTRA_URL);
                    if (activityResumed && !destroying && url != null && !url.isEmpty() && oauthManager != null) {
                        handler.post(() -> oauthManager.openInBrowser(MainActivity.this, url));
                    }
                } else if (VoiceForegroundService.ACTION_VOICE_STATE_CHANGED.equals(action)) {
                    boolean active = intent.getBooleanExtra(VoiceForegroundService.EXTRA_ACTIVE, false);
                    boolean muted = intent.getBooleanExtra(VoiceForegroundService.EXTRA_MUTED, false);
                    VoiceForegroundService.syncClientState(active, muted);
                    lastNotifiedVoiceActive = active;
                    lastNotifiedVoiceMuted = muted;
                    notifyVoiceServiceStateChanged(active, muted);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(CoreIpc.ACTION_CORE_STATE_CHANGED);
        filter.addAction(CoreIpc.ACTION_NATIVE_AGENT_STATE);
        filter.addAction(CoreIpc.ACTION_ACTIVE_AGENTS_CHANGED);
        filter.addAction(CoreIpc.ACTION_NETWORK_RECOVERED);
        filter.addAction(CoreIpc.ACTION_OPEN_EXTERNAL_URL);
        filter.addAction(VoiceForegroundService.ACTION_VOICE_STATE_CHANGED);
        CoreIpc.registerInternalReceiver(this, coreIpcReceiver, filter);
    }

    private void unregisterCoreIpcReceiver() {
        BroadcastReceiver receiver = coreIpcReceiver;
        coreIpcReceiver = null;
        if (receiver != null) {
            try {
                unregisterReceiver(receiver);
            } catch (Throwable ignored) {
            }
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
        try {
            java.io.File marker = new java.io.File(runtimeManager.getRuntimeDir(), com.agy.runtime.RuntimePaths.RUNTIME_MARKER);
            if (marker.exists()) {
                marker.delete();
            }
        } catch (Exception ignored) {
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pendingManualRestart = false;
                startCoreService();
                watchCore();
            }
        }, 400);
    }

    /** Restarts the core process cleanly (without deleting runtime marker) after switching saved accounts. */
    public void restartCorePreservingRuntime() {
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
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pendingManualRestart = false;
                startCoreService();
                watchCore();
            }
        }, 300);
    }

    /**
     * Page load finished, but the Web UI has NOT necessarily painted yet (the
     * app bundle is large), so the splash is NOT dismissed here. Dismissal is
     * driven by web/patches/startup_ready.js -> AndroidBridge.onUiReady().
     */
    @Override
    public void onPageFinished(String url) {
        String safe = SensitiveDataRedactor.safeUrl(url);
        Log.i(TAG, "onPageFinished " + safe);
        logStartup("pageFinished " + safe);
        pageFinished = true;
        if (lastInsets != null) {
            pushSafeAreaInsetsToJs(lastInsets, true);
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
                lastPushedSafeAreaKey = null;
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
        if (!pendingSharedPayloads.isEmpty()) {
            flushPendingSharedPayloads();
        }
        flushPendingCascadeId();
    }

    /** Called on the main thread when startup_ready.js signals AndroidBridge.onUiReady(). */
    public void onWebUiReady() {
        logStartup("uiReady");
        uiReady = true;
        flushPendingSharedPayloads();
        flushPendingCascadeId();
        if (lastInsets != null) {
            pushSafeAreaInsetsToJs(lastInsets, true);
        }
        if (VoiceForegroundService.isActive()) {
            notifyVoiceServiceStateChanged(true, VoiceForegroundService.isMuted());
        }
        UpdateChecker.checkSilentlyIfDue(this);
    }

    public void setExtraKeysVisible(boolean visible) {
        if (extraKeysBar != null) {
            extraKeysBar.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (!visible) {
                extraKeysBar.resetStickyModifiers();
                extraKeysBar.setBottomInset(0);
            } else if (lastInsets != null) {
                extraKeysBar.setBottomInset(lastInsets.navBottom);
            }
        }
        if (lastInsets != null) {
            applyImeBottomPadding(lastInsets.imeBottom, lastInsets.navBottom);
            pushSafeAreaInsetsToJs(lastInsets, true);
        }
        if (contentColumn != null) {
            contentColumn.requestApplyInsets();
        }
    }

    private void applyImeBottomPadding(int imeBottomPx, int navBottomPx) {
        if (contentColumn == null) {
            return;
        }
        int pad = EdgeToEdge.computeImeBottomPadding(imeBottomPx, navBottomPx);
        if (pad != appliedImeBottomPadding) {
            appliedImeBottomPadding = pad;
            contentColumn.setPadding(0, 0, 0, pad);
        }
    }

    private void setWebImeAnimating(boolean active) {
        if (!uiReady || webViewHost == null) {
            return;
        }
        WebView wv = webViewHost.getWebView();
        if (wv == null) {
            return;
        }
        wv.evaluateJavascript("window.__agSetImeAnimating&&window.__agSetImeAnimating("
                + (active ? "true" : "false") + ");", null);
    }

    private void pushSafeAreaInsetsToJs(EdgeToEdge.InsetsRect r, boolean force) {
        if ((!uiReady && !pageFinished) || r == null || webViewHost == null) {
            return;
        }
        WebView wv = webViewHost.getWebView();
        if (wv == null) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        if (density <= 0f) {
            density = 1f;
        }
        boolean extraVisible = extraKeysBar != null && extraKeysBar.getVisibility() == View.VISIBLE;
        int topDp = (int) Math.ceil(r.top / density);
        int bottomDp = extraVisible ? 0 : (int) Math.ceil(r.navBottom / density);
        int leftDp = (int) Math.ceil(r.left / density);
        int rightDp = (int) Math.ceil(r.right / density);
        String key = topDp + ":" + bottomDp + ":" + leftDp + ":" + rightDp + ":" + extraVisible;
        if (!force && key.equals(lastPushedSafeAreaKey)) {
            return;
        }
        lastPushedSafeAreaKey = key;
        String js = "(function(d){if(!d)return;var s=d.style;"
                + "s.setProperty('--agy-inset-top','" + topDp + "px');"
                + "s.setProperty('--agy-inset-bottom','" + bottomDp + "px');"
                + "s.setProperty('--agy-inset-left','" + leftDp + "px');"
                + "s.setProperty('--agy-inset-right','" + rightDp + "px');"
                + "d.classList.toggle('agy-extra-keys'," + (extraVisible ? "true" : "false") + ");"
                + "})(document.documentElement);";
        wv.evaluateJavascript(js, null);
    }

    public void openLocalPreview(String url) {
        if (!LocalPreviewDialog.isAllowedLoopbackUrl(url)) {
            Log.w(TAG, "refusing non-loopback local preview URL");
            return;
        }
        dismissLocalPreview();
        try {
            boolean dark = themeManager == null || themeManager.isDark();
            localPreviewDialog = new LocalPreviewDialog(this, url, dark);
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
        if (intent == null) {
            return;
        }
        String raw = intent.getStringExtra(com.agy.util.HostActivityResolver.EXTRA_CASCADE_ID);
        if (raw == null || raw.isEmpty()) {
            return;
        }
        intent.removeExtra(com.agy.util.HostActivityResolver.EXTRA_CASCADE_ID);
        String cleanId = com.agy.util.HostActivityResolver.sanitizeCascadeId(raw);
        if (cleanId == null) {
            return;
        }
        pendingCascadeId = cleanId;
        if (uiReady) {
            flushPendingCascadeId();
        }
    }

    private void flushPendingCascadeId() {
        if (pendingCascadeId == null || pendingCascadeId.isEmpty()) {
            return;
        }
        WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null) {
            return;
        }
        String target = pendingCascadeId;
        pendingCascadeId = null;
        deliverOpenConversationToJs(wv, target);
    }

    private void deliverOpenConversationToJs(WebView webView, String cascadeId) {
        String quoted = JSONObject.quote(cascadeId)
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
        String js = "(function(id){if(typeof window.__agOpenConversation==='function'){"
                + "window.__agOpenConversation(id);"
                + "}else{window.__AG_PENDING_CASCADE_ID__=id;}})(" + quoted + ");";
        webView.evaluateJavascript(js, null);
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
                if (wv == null) {
                    return;
                }
                int status = finished ? 1 : 2;
                String js = "window.__AGY_VERIFIED_AGENT_OBSERVE__&&window.__AGY_VERIFIED_AGENT_OBSERVE__({"
                        + "conversationId:" + JSONObject.quote(conversationId)
                        + ",status:" + status
                        + ",fullyIdle:" + (finished ? "true" : "false")
                        + "});";
                wv.evaluateJavascript(js, null);
            }
        });
    }

    private void handleSharedIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String payloadJson = intent.getStringExtra(EXTRA_SHARED_PAYLOAD_JSON);
        if (payloadJson == null || payloadJson.isEmpty()) {
            return;
        }
        intent.removeExtra(EXTRA_SHARED_PAYLOAD_JSON);
        pendingSharedPayloads.add(payloadJson);
        if (uiReady) {
            flushPendingSharedPayloads();
        }
    }

    private void flushPendingSharedPayloads() {
        if (pendingSharedPayloads.isEmpty()) {
            return;
        }
        WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null) {
            return;
        }
        List<String> batch = new ArrayList<>(pendingSharedPayloads);
        pendingSharedPayloads.clear();
        for (String payloadJson : batch) {
            deliverSharedPayloadToJs(wv, payloadJson);
        }
    }

    private void deliverSharedPayloadToJs(WebView webView, String payloadJson) {
        String quoted = JSONObject.quote(payloadJson)
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
        String js = "(function(raw){try{var p=JSON.parse(raw);"
                + "if(typeof window.__agDeliverSharedPayload==='function'){"
                + "window.__agDeliverSharedPayload(p);"
                + "}else{window.__AG_PENDING_SHARED_PAYLOAD__=p;}"
                + "}catch(e){console.error('share payload delivery failed',e);}})("
                + quoted + ");";
        webView.evaluateJavascript(js, null);
    }

    private void dispatchExtraKeyToJs(String key, boolean ctrlActive) {
        WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null) {
            return;
        }
        String js = "window.__agExtraKey && window.__agExtraKey("
                + JSONObject.quote(key) + ", " + (ctrlActive ? "true" : "false") + ");";
        wv.evaluateJavascript(js, null);
    }

    /** Evaluates JavaScript in the host WebView on the main thread when available. */
    public void evaluateBridgeScript(String js) {
        if (destroying || js == null || js.isEmpty() || webViewHost == null) {
            return;
        }
        WebView wv = webViewHost.getWebView();
        if (wv != null) {
            wv.evaluateJavascript(js, null);
        }
    }

    private void notifyExtraKeysVisibilityChanged(boolean visible) {
        WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null) {
            return;
        }
        wv.evaluateJavascript(
                "window.__agExtraKeysVisibilityChanged && window.__agExtraKeysVisibilityChanged("
                        + (visible ? "true" : "false") + ");", null);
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

    private void deliverVoiceTextToJs(String text, boolean isFinal) {
        WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null || text == null) {
            return;
        }
        String quoted = JSONObject.quote(text)
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
        String js = "window.__agDeliverVoiceText && window.__agDeliverVoiceText("
                + quoted + ", " + (isFinal ? "true" : "false") + ");";
        wv.evaluateJavascript(js, null);
    }

    private void notifyVoiceDictationStateChanged(boolean listening, String error) {
        WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null) {
            return;
        }
        String errArg = error != null ? JSONObject.quote(error) : "null";
        String js = "window.__agVoiceDictationStateChanged && window.__agVoiceDictationStateChanged({listening:"
                + (listening ? "true" : "false") + ",error:" + errArg + "});";
        wv.evaluateJavascript(js, null);
    }

    public void notifyVoiceServiceStateChanged(final boolean active, final boolean muted) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
                if (wv == null) {
                    return;
                }
                String js = "window.__agVoiceServiceStateChanged && window.__agVoiceServiceStateChanged({active:"
                        + (active ? "true" : "false") + ",muted:" + (muted ? "true" : "false") + "});";
                wv.evaluateJavascript(js, null);
            }
        });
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
        unregisterCoreIpcReceiver();
        com.agy.runtime.NetworkMonitorHolder.removeNetworkChangeListener(networkChangeListener);
        handler.removeCallbacks(coreWatchTask);
        handler.removeCallbacks(backgroundTrimTask);
        handler.removeCallbacks(backgroundUiReclaimTask);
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
            frameRateController.stop();
        }
        AppLifecycle.destroy(handler);
        if (themeManager != null) {
            themeManager.setThemeChangeListener(null);
        }
        if (filePathCallback != null) {
            try {
                filePathCallback.onReceiveValue(null);
            } catch (Throwable ignored) {
            }
            filePathCallback = null;
        }
        if (androidBridge != null) {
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
        AppLifecycle.trimMemory(level, handler, webViewHost);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleSharedIntent(intent);
        handleNotificationIntent(intent);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshTheme();
        if (contentColumn != null) {
            contentColumn.requestApplyInsets();
        }
        syncFoldableViewport();
    }

    private void syncFoldableViewport() {
        if (rootLayout != null) {
            rootLayout.requestLayout();
        }
        final WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
        if (wv == null) {
            return;
        }
        wv.requestLayout();
        final String js = "(function(){try{"
                + "if(window.scrollX||window.scrollY)window.scrollTo(0,0);"
                + "var vv=window.visualViewport,de=document.documentElement;"
                + "if(de){"
                + "var h=(vv&&vv.height)?vv.height:window.innerHeight;"
                + "var w=(vv&&vv.width)?vv.width:window.innerWidth;"
                + "if(h>0)de.style.setProperty('--agy-vvh',Math.round(h)+'px');"
                + "if(w>0)de.style.setProperty('--agy-vvw',Math.round(w)+'px');"
                + "}"
                + "window.dispatchEvent(new Event('resize'));"
                + "window.dispatchEvent(new CustomEvent('agy:fold-layout'));"
                + "}catch(e){}})();";
        wv.evaluateJavascript(js, null);
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (activityResumed && webViewHost != null && webViewHost.getWebView() == wv) {
                    wv.requestLayout();
                    wv.evaluateJavascript(js, null);
                }
            }
        }, 140L);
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
        com.agy.runtime.NetworkMonitorHolder.removeNetworkChangeListener(networkChangeListener);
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
            AppLifecycle.setRendererPriority(wv, shouldKeepWebViewAlive());
        }
        logStartup("onPause paused=" + webViewPaused);
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        AgentNotifications.setForegroundState(false);
        com.agy.theme.LauncherIconSwitcher.onAppBackgrounded(this);
        if (!activityResumed && webViewHost != null && !shouldKeepWebViewAlive()) {
            WebView wv = webViewHost.getWebView();
            AppLifecycle.setRendererPriority(wv, false);
            AppLifecycle.pause(wv);
            webViewPaused = true;
            webViewHost.clearAssetCache();
            webViewHost.freeMemory();
        }
        if (!activityResumed && !destroying && !isChangingConfigurations() && !shouldKeepWebViewAlive()) {
            handler.removeCallbacks(backgroundTrimTask);
            handler.postDelayed(backgroundTrimTask, UiReclaimPolicy.BG_TRIM_DELAY_MS);
            long reclaimMs = UiReclaimPolicy.getTimeoutMs(this);
            if (reclaimMs > 0L) {
                handler.removeCallbacks(backgroundUiReclaimTask);
                handler.postDelayed(backgroundUiReclaimTask, reclaimMs);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        cancelPendingUiProcessExit();
        reclaimingForBackground = false;
        activityResumed = true;
        activeActivity = this;
        CoreIpc.sendUiForeground(this, true);
        CoreIpc.requestStateSync(this);
        if (frameRateController != null) {
            frameRateController.start();
        }
        AgentNotifications.setForegroundState(true);
        boolean wasPaused = webViewPaused;
        handler.removeCallbacks(backgroundTrimTask);
        handler.removeCallbacks(backgroundUiReclaimTask);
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
        logStartup("onResume wasPaused=" + wasPaused);
        refreshTheme();
        requestNotificationPermissionIfNeeded();
        CoreIpc.sendCheckQuotaResets(this);
        ensureCoreServiceRunningIfNeeded();
        CoreRuntimeState.addStateListener(coreStateListener);
        com.agy.runtime.NetworkMonitorHolder.addNetworkChangeListener(networkChangeListener);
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
        } else {
            EdgeToEdge.enable(getWindow(), isCurrentSurfaceDark());
        }
        if (extraKeysBar != null && themeManager != null) {
            extraKeysBar.applyTheme(isCurrentSurfaceDark());
        }
        if (themeManager != null) {
            com.agy.theme.LauncherIconSwitcher.scheduleSwitch(themeManager.isDark());
        }
        if (webViewHost != null && webViewHost.getWebView() != null) {
            String resolved = themeManager != null ? themeManager.getTheme() : "light";
            webViewHost.getWebView().evaluateJavascript(
                    "window.__AG_RESOLVED_THEME__='" + resolved + "'; window.__agOnSystemThemeChanged && window.__agOnSystemThemeChanged();", null);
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
            extraKeysBar.applyTheme(ThemeColors.isDarkColor(color));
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
        if (acceptTypes == null || acceptTypes.length == 0) {
            return new String[0];
        }
        java.util.LinkedHashSet<String> mimes = new java.util.LinkedHashSet<>();
        boolean hasAny = false;
        boolean hasWildcard = false;
        for (String raw : acceptTypes) {
            if (raw == null) {
                continue;
            }
            for (String part : raw.split(",")) {
                String type = part.trim();
                if (type.isEmpty()) {
                    continue;
                }
                hasAny = true;
                if ("*/*".equals(type)) {
                    hasWildcard = true;
                }
                if (type.contains("/")) {
                    mimes.add(type);
                } else if (type.startsWith(".")) {
                    String lower = type.toLowerCase(java.util.Locale.US);
                    if (".json".equals(lower)) {
                        mimes.add("application/json");
                    } else if (".md".equals(lower) || ".markdown".equals(lower)
                            || ".txt".equals(lower) || ".yaml".equals(lower)
                            || ".yml".equals(lower)) {
                        mimes.add("text/*");
                    }
                }
            }
        }
        if (!hasAny) {
            return new String[0];
        }
        if (!hasWildcard) {
            mimes.add("text/*");
            mimes.add("application/json");
            mimes.add("application/octet-stream");
        }
        return mimes.toArray(new String[0]);
    }

    @Override
    public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback,
                                      WebChromeClient.FileChooserParams fileChooserParams) {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        this.filePathCallback = callback;

        Intent chooserIntent = null;
        String[] expandedMimes = fileChooserParams != null
                ? expandFileChooserMimeTypes(fileChooserParams.getAcceptTypes())
                : new String[0];

        // 1. Try standard intent built by Chromium WebChromeClient
        if (fileChooserParams != null) {
            try {
                Intent defaultIntent = fileChooserParams.createIntent();
                if (defaultIntent != null) {
                    if (expandedMimes.length > 0) {
                        defaultIntent.setType("*/*");
                        defaultIntent.putExtra(Intent.EXTRA_MIME_TYPES, expandedMimes);
                    }
                    chooserIntent = Intent.createChooser(defaultIntent, "Select Media / Files");
                }
            } catch (Throwable t) {
                Log.w(TAG, "fileChooserParams.createIntent failed: " + t.getMessage());
            }
        }

        // 2. Fallback to universal ACTION_GET_CONTENT chooser (supports Gallery, Photos, Files)
        if (chooserIntent == null) {
            Intent contentIntent = new Intent(Intent.ACTION_GET_CONTENT);
            contentIntent.addCategory(Intent.CATEGORY_OPENABLE);
            contentIntent.setType("*/*");
            if (expandedMimes.length > 0) {
                contentIntent.putExtra(Intent.EXTRA_MIME_TYPES, expandedMimes);
            }
            if (fileChooserParams != null
                    && fileChooserParams.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                contentIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            chooserIntent = Intent.createChooser(contentIntent, "Select Media / Files");
        }

        try {
            startActivityForResult(chooserIntent, REQUEST_FILE_CHOOSER);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Chooser failed, fallback to plain GET_CONTENT: " + e.getMessage());
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                fallback.setType("*/*");
                if (fileChooserParams != null
                        && fileChooserParams.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                    fallback.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                startActivityForResult(fallback, REQUEST_FILE_CHOOSER);
                return true;
            } catch (Throwable ex) {
                Log.e(TAG, "Cannot launch file chooser: " + ex.getMessage());
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                return false;
            }
        }
    }

    public static final int REQUEST_DIR_CHOOSER = 2002;
    public static final int REQUEST_BACKUP_EXPORT = 2003;
    public static final int REQUEST_BACKUP_IMPORT = 2004;
    private volatile String pendingBackupScopes = "skills,conversations,configs";

    public void launchBackupExport(String scopesCsv) {
        pendingBackupScopes = (scopesCsv != null && !scopesCsv.trim().isEmpty())
                ? scopesCsv.trim() : "skills,conversations,configs";
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_TITLE, "antigravity-backup-"
                    + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                            .format(new java.util.Date()) + ".zip");
            startActivityForResult(intent, REQUEST_BACKUP_EXPORT);
        } catch (Throwable t) {
            deliverBackupResult("{\"ok\":false,\"error\":\"cannot_open_save_dialog\"}");
        }
    }

    public void launchBackupImport() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/octet-stream"});
            startActivityForResult(intent, REQUEST_BACKUP_IMPORT);
        } catch (Throwable t) {
            deliverBackupResult("{\"ok\":false,\"error\":\"cannot_open_file_picker\"}");
        }
    }

    private void deliverBackupResult(final String jsonResult) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView wv = webViewHost != null ? webViewHost.getWebView() : null;
                if (wv == null) {
                    return;
                }
                String js = "window.__onBackupResult&&window.__onBackupResult("
                        + JSONObject.quote(jsonResult != null ? jsonResult : "{}") + ");";
                wv.evaluateJavascript(js, null);
            }
        });
    }

    public void launchDirectoryPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQUEST_DIR_CHOOSER);
        } catch (Throwable t) {
            Log.w(TAG, "Cannot launch directory picker: " + t.getMessage());
            if (webViewHost != null && webViewHost.getWebView() != null) {
                webViewHost.getWebView().evaluateJavascript("window.__onDirectoryPicked && window.__onDirectoryPicked(null);", null);
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (voiceDictation != null && voiceDictation.handleActivityResult(requestCode, resultCode, data)) {
            return;
        }
        if (requestCode == REQUEST_BACKUP_EXPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final Uri destUri = data.getData();
                final String scopes = pendingBackupScopes;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        JSONObject res = com.agy.util.BackupRestoreHelper.exportBackup(
                                MainActivity.this, destUri, scopes);
                        deliverBackupResult(res.toString());
                    }
                }, "AgyBackupExport").start();
            } else {
                deliverBackupResult("{\"ok\":false,\"cancelled\":true}");
            }
            return;
        }
        if (requestCode == REQUEST_BACKUP_IMPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final Uri srcUri = data.getData();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        JSONObject res = com.agy.util.BackupRestoreHelper.importBackup(
                                MainActivity.this, srcUri);
                        deliverBackupResult(res.toString());
                    }
                }, "AgyBackupImport").start();
            } else {
                deliverBackupResult("{\"ok\":false,\"cancelled\":true}");
            }
            return;
        }
        if (requestCode == REQUEST_DIR_CHOOSER) {
            String realPath = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri treeUri = data.getData();
                try {
                    grantUriPermission(getPackageName(), treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
                try {
                    getContentResolver().takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
                realPath = com.agy.util.DocumentsContractHelper.resolveTreeUriToPath(this, treeUri);
            }
            if (webViewHost != null && webViewHost.getWebView() != null) {
                final String path = realPath;
                webViewHost.getWebView().post(new Runnable() {
                    @Override
                    public void run() {
                        String jsArg = path != null ? org.json.JSONObject.quote(path) : "null";
                        webViewHost.getWebView().evaluateJavascript(
                                "window.__onDirectoryPicked && window.__onDirectoryPicked(" + jsArg + ");", null);
                    }
                });
            }
            return;
        }
        if (requestCode == REQUEST_FILE_CHOOSER) {
            if (filePathCallback != null) {
                Uri[] results = null;
                try {
                    results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                } catch (Throwable t) {
                    Log.w(TAG, "parseResult error: " + t.getMessage());
                }
                if (results == null && resultCode == RESULT_OK && data != null) {
                    ClipData clipData = data.getClipData();
                    if (clipData != null && clipData.getItemCount() > 0) {
                        results = new Uri[clipData.getItemCount()];
                        for (int i = 0; i < clipData.getItemCount(); i++) {
                            results[i] = clipData.getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    } else if (data.getDataString() != null) {
                        results = new Uri[]{Uri.parse(data.getDataString())};
                    }
                }
                if (results != null) {
                    for (Uri uri : results) {
                        if (uri != null) {
                            try {
                                grantUriPermission(getPackageName(), uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Throwable ignored) {}
                            try {
                                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Throwable ignored) {}
                        }
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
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
