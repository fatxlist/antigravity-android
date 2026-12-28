package com.agy.bridge;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.webkit.JavascriptInterface;

import com.agy.core.NativeAgentStateObserver;
import com.agy.core.VoiceForegroundService;
import com.agy.fs.ProjectFolderDeleter;
import com.agy.oauth.AccountVaultStore;
import com.agy.runtime.RuntimeManager;
import com.agy.shell.ShizukuBridge;
import com.agy.theme.ThemeManager;
import com.agy.ui.MainActivity;
import com.agy.ui.extra.ClipboardImageReader;
import com.agy.ui.extra.ExtraKeysBarView;
import com.agy.ui.extra.LocalPreviewDialog;
import com.agy.util.AppFileProvider;
import com.agy.util.BackupRestoreHelper;
import com.agy.util.UriDispatcher;

import org.json.JSONObject;

import java.io.File;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Minimal, low-privilege JavaScript bridge for the app UI. It is visible to
 * embedded frames, so shell, notification, and arbitrary URL capabilities must
 * not be exposed here. Native-only getters below are intentionally unannotated.
 */
public final class AndroidBridge {

    private static final String REMOTE_PORTAL_URL = "https://antigravity.google.com";

    private final Context appContext;
    private final UiBridge ui = new UiBridge();
    private final ThemeBridge themeBridge;
    private final EngineBridge engine;
    private final EngineConfigJson config;
    private final String blobBridgeToken = createBlobBridgeToken();
    private final byte[] blobBridgeTokenBytes = blobBridgeToken.getBytes(StandardCharsets.UTF_8);
    private final Object notifyLock = new Object();
    private long lastWebNotifyAtMs = 0L;
    private String lastWebNotifyKey = "";
    private final Object webMicFocusLock = new Object();
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private android.media.AudioFocusRequest webMicFocusRequest;
    private boolean hasWebMicAudioFocus = false;
    private final android.media.AudioManager.OnAudioFocusChangeListener webMicFocusListener =
            new android.media.AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                }
            };
    private volatile WeakReference<MainActivity> activityRef;
    private final ExecutorService authExecutor = createAuthExecutor();

    private static ExecutorService createAuthExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 2, 15L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(16),
                new ThreadFactory() {
                    private int idx;
                    @Override
                    public synchronized Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "AgyBridgeAuth-" + (++idx));
                        t.setDaemon(true);
                        return t;
                    }
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public AndroidBridge(Context context, RuntimeManager runtime,
                         ShizukuBridge shizuku, ThemeManager theme) {
        this.appContext = context.getApplicationContext();
        this.themeBridge = new ThemeBridge(theme);
        this.engine = new EngineBridge(runtime);
        this.config = new EngineConfigJson(this.appContext, runtime, engine, shizuku, themeBridge);
    }

    /** Host activity, used to dismiss the native splash once the UI has painted. */
    public void setActivity(MainActivity activity) {
        this.activityRef = activity != null ? new WeakReference<MainActivity>(activity) : null;
        ui.setActivity(activity);
    }

    @JavascriptInterface
    public void onUiReady(String token) {
        if (matchesNativeBridgeToken(token)) {
            ui.onUiReady();
            final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
            if (act != null) {
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        act.onWebUiReady();
                    }
                });
            }
        }
    }

    @JavascriptInterface
    public void openDirectoryPicker(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    act.launchDirectoryPicker();
                }
            });
        }
    }

    @JavascriptInterface
    public void onUiError(String token, final String errorMessage) {
        if (matchesNativeBridgeToken(token)) {
            ui.onUiError(errorMessage);
        }
    }

    @JavascriptInterface
    public boolean setTheme(String token, String mode) {
        return matchesNativeBridgeToken(token) && themeBridge.setTheme(mode);
    }

    @JavascriptInterface
    public boolean setThemeByUser(String token, final String mode) {
        return matchesNativeBridgeToken(token) && themeBridge.setThemeByUser(mode);
    }

    @JavascriptInterface
    public void onVisualThemeChanged(String token, String visual) {
        if (matchesNativeBridgeToken(token)) {
            themeBridge.onVisualThemeChanged(visual);
        }
    }

    @JavascriptInterface
    public String getTheme() {
        return themeBridge.getTheme();
    }

    /** Updates the native activity surface and bar polarity to match the live web surface color. */
    @JavascriptInterface
    public boolean setSurfaceColor(String token, final String hexColor) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final Integer parsed = com.agy.theme.ThemeColors.parseHexColor(hexColor);
        if (parsed == null) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.applySurfaceColor(parsed.intValue());
            }
        });
        return true;
    }

    @JavascriptInterface
    public boolean isDesktopMode() {
        return ui.isDesktopMode();
    }

    @JavascriptInterface
    public void setDesktopMode(String token, boolean enabled) {
        if (matchesNativeBridgeToken(token)) {
            ui.setDesktopMode(enabled);
        }
    }

    @JavascriptInterface
    public int getTextZoom() {
        return ui.getTextZoom();
    }

    @JavascriptInterface
    public void setTextZoom(String token, int zoom) {
        if (matchesNativeBridgeToken(token)) {
            ui.setTextZoom(zoom);
        }
    }

    /** Restarts CoreServerService and reloads the WebView once the engine is ready again. */
    @JavascriptInterface
    public void relaunchApp(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    act.relaunchCore();
                }
            });
        }
    }

    @JavascriptInterface
    public boolean isExtraKeysVisible() {
        return ExtraKeysBarView.isVisiblePref(appContext);
    }

    @JavascriptInterface
    public void setExtraKeysVisible(String token, final boolean visible) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        ExtraKeysBarView.setVisiblePref(appContext, visible);
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    act.setExtraKeysVisible(visible);
                }
            });
        }
    }

    /** Opens an isolated bridge-free native preview dialog for a loopback HTTP/HTTPS URL. */
    @JavascriptInterface
    public boolean openLocalPreview(String token, final String url) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        if (!LocalPreviewDialog.isAllowedLoopbackUrl(url)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.openLocalPreview(url);
            }
        });
        return true;
    }

    /**
     * Opens the official Antigravity Remote Control portal (https://antigravity.google.com)
     * in an in-app Chrome Custom Tab (with system browser fallback) so the user can drive
     * their PC desktop/CLI sessions and Remote Agents using their existing Google session
     * while keeping AndroidBridge strictly isolated to TrustedCoreOrigin.
     */
    @JavascriptInterface
    public boolean openRemotePortal(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    act.openRemotePortal(REMOTE_PORTAL_URL);
                }
            });
            return true;
        }
        return new com.agy.oauth.CustomTabLauncher().openInBrowser(appContext, REMOTE_PORTAL_URL);
    }

    @JavascriptInterface
    public boolean startVoiceDictation(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.startVoiceDictation();
            }
        });
        return true;
    }

    @JavascriptInterface
    public boolean stopVoiceDictation(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.stopVoiceDictation();
            }
        });
        return true;
    }

    @JavascriptInterface
    public boolean isVoiceDictating(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        return act != null && act.isVoiceDictating();
    }

    @JavascriptInterface
    public boolean startVoiceService(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        VoiceForegroundService.start(appContext);
        return true;
    }

    @JavascriptInterface
    public boolean stopVoiceService(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        VoiceForegroundService.stop(appContext);
        return true;
    }

    @JavascriptInterface
    public boolean setVoiceMuted(String token, boolean muted) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        VoiceForegroundService.setMuted(appContext, muted);
        return true;
    }

    @JavascriptInterface
    public boolean isVoiceServiceActive(String token) {
        return matchesNativeBridgeToken(token) && VoiceForegroundService.isActive();
    }

    @JavascriptInterface
    public boolean isVoiceMuted(String token) {
        return matchesNativeBridgeToken(token) && VoiceForegroundService.isMuted();
    }

    /** Reports host runtime RECORD_AUDIO permission state as "granted" or "prompt" for WebView pre-checks. */
    @JavascriptInterface
    public String getMicrophonePermissionState(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "prompt";
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED ? "granted" : "prompt";
        }
        return "granted";
    }

    /** Acquires exclusive transient AudioFocus for WebView microphone capture so background music stays paused. */
    @JavascriptInterface
    public boolean acquireWebMicAudioFocus(String token) {
        return matchesNativeBridgeToken(token) && acquireWebMicAudioFocusInternal();
    }

    /** Releases transient AudioFocus acquired for WebView microphone capture. */
    @JavascriptInterface
    public boolean releaseWebMicAudioFocus(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        releaseWebMicAudioFocusInternal();
        return true;
    }

    @SuppressWarnings("deprecation")
    public boolean acquireWebMicAudioFocusInternal() {
        synchronized (webMicFocusLock) {
            if (hasWebMicAudioFocus) {
                return true;
            }
            android.media.AudioManager am = (android.media.AudioManager)
                    appContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return false;
            }
            try {
                int res;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    android.media.AudioAttributes attrs = new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build();
                    android.media.AudioFocusRequest req = new android.media.AudioFocusRequest.Builder(
                            android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                            .setAudioAttributes(attrs)
                            .setAcceptsDelayedFocusGain(false)
                            .setWillPauseWhenDucked(true)
                            .setOnAudioFocusChangeListener(webMicFocusListener, mainHandler)
                            .build();
                    webMicFocusRequest = req;
                    res = am.requestAudioFocus(req);
                } else {
                    res = am.requestAudioFocus(
                            webMicFocusListener,
                            android.media.AudioManager.STREAM_MUSIC,
                            android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE);
                }
                hasWebMicAudioFocus = (res == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
                if (!hasWebMicAudioFocus) {
                    webMicFocusRequest = null;
                    android.util.Log.w("AndroidBridge", "web mic audio focus not granted: result=" + res);
                }
                return hasWebMicAudioFocus;
            } catch (Throwable t) {
                webMicFocusRequest = null;
                hasWebMicAudioFocus = false;
                android.util.Log.w("AndroidBridge", "acquireWebMicAudioFocus failed: " + t.getMessage());
                return false;
            }
        }
    }

    @SuppressWarnings("deprecation")
    public void releaseWebMicAudioFocusInternal() {
        synchronized (webMicFocusLock) {
            if (!hasWebMicAudioFocus) {
                webMicFocusRequest = null;
                return;
            }
            android.media.AudioManager am = (android.media.AudioManager)
                    appContext.getSystemService(Context.AUDIO_SERVICE);
            try {
                if (am != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && webMicFocusRequest != null) {
                        am.abandonAudioFocusRequest(webMicFocusRequest);
                    } else {
                        am.abandonAudioFocus(webMicFocusListener);
                    }
                }
            } catch (Throwable t) {
                android.util.Log.w("AndroidBridge", "releaseWebMicAudioFocus failed: " + t.getMessage());
            } finally {
                hasWebMicAudioFocus = false;
                webMicFocusRequest = null;
            }
        }
    }

    /** Clears stale VoIP communication routing and MODE_IN_COMMUNICATION when no Live Voice session is active. */
    public void resetStaleCommunicationAudioIfIdle() {
        if (VoiceForegroundService.isActive()) {
            return;
        }
        android.media.AudioManager am = (android.media.AudioManager)
                appContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice();
            }
            if (am.getMode() == android.media.AudioManager.MODE_IN_COMMUNICATION) {
                am.setMode(android.media.AudioManager.MODE_NORMAL);
            }
        } catch (Throwable t) {
            android.util.Log.w("AndroidBridge", "resetStaleCommunicationAudioIfIdle failed: " + t.getMessage());
        }
    }

    /** Posts an agent status/completion notification from the trusted top-level web UI. */
    @JavascriptInterface
    public boolean showAgentNotification(String token, String title, String body, String tag, boolean silent) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        if (AgentNotifications.isAppInForeground()) {
            return true;
        }
        String cleanTitle = title != null ? title.trim() : "";
        if (cleanTitle.isEmpty()) {
            cleanTitle = "Antigravity";
        } else if (cleanTitle.length() > 120) {
            cleanTitle = cleanTitle.substring(0, 120);
        }
        String cleanBody = body != null ? body.trim() : "";
        if (cleanBody.length() > 400) {
            cleanBody = cleanBody.substring(0, 400);
        }
        String safeTag = sanitizeWebNotifyTag(tag);
        String dedupeKey = cleanTitle + "\n" + cleanBody;
        long now = System.currentTimeMillis();
        synchronized (notifyLock) {
            if (dedupeKey.equals(lastWebNotifyKey) && (now - lastWebNotifyAtMs) < 15_000L) {
                return true;
            }
            lastWebNotifyKey = dedupeKey;
            lastWebNotifyAtMs = now;
        }
        com.agy.core.CoreIpc.sendWebNotification(appContext, cleanTitle, cleanBody, safeTag, silent);
        return true;
    }

    private static String sanitizeWebNotifyTag(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "agy_web_agent";
        }
        StringBuilder sb = new StringBuilder("agy_web_");
        String trimmed = raw.trim();
        for (int i = 0; i < trimmed.length() && sb.length() < 48; i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.length() > "agy_web_".length() ? sb.toString() : "agy_web_agent";
    }

    @JavascriptInterface
    public boolean hasClipboardImage(String token) {
        return matchesNativeBridgeToken(token) && ClipboardImageReader.hasClipboardImage(appContext);
    }

    /**
     * Reads the current Android clipboard image (content:// or safe file://, max 12 MiB)
     * as JSON: {"ok":true,"mime":"...","name":"...","base64":"..."} or {"ok":false,"error":"..."}.
     */
    @JavascriptInterface
    public String readClipboardImage(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"unauthorized\"}";
        }
        return ClipboardImageReader.readClipboardImageJson(appContext);
    }

    // Native-only helpers used while preparing the trusted app document.
    public int getEnginePort() {
        return engine.getPort();
    }

    public String getEngineBaseUrl() {
        return engine.getBaseUrl();
    }

    public String getCsrfToken() {
        return engine.getCsrfToken();
    }

    public String getConfig() {
        return config.get();
    }

    /** Native-only token inserted into the trusted top-level document. */
    public String getBlobBridgeToken() {
        return blobBridgeToken;
    }

    /** Saves a downloaded blob only for scripts holding the top-level document token. */
    @JavascriptInterface
    public void saveBlob(String token, String base64Data, String filename, String mimeType) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            com.agy.ui.download.FileDownloader.handleBlobData(
                    act, base64Data, filename, mimeType);
        }
    }

    /** Lists saved accounts with sanitized public metadata (no raw tokens exposed). */
    @JavascriptInterface
    public String listSavedAccounts(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "[]";
        }
        return AccountVaultStore.listAccountsJson(appContext);
    }

    /** Captures the active OAuth token and profile metadata into the owner-only vault. */
    @JavascriptInterface
    public String syncCurrentAccount(String token, String profileJson) {
        if (!matchesNativeBridgeToken(token)) {
            return "[]";
        }
        return AccountVaultStore.syncCurrentAccount(appContext, profileJson);
    }

    /** Switches the active standalone OAuth token file to a saved account ID. */
    @JavascriptInterface
    public String switchSavedAccount(String token, String accountId, String outgoingProfileJson) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"unauthorized\"}";
        }
        return AccountVaultStore.activateAccount(appContext, accountId, outgoingProfileJson);
    }

    /** Removes a saved account entry from the vault. */
    @JavascriptInterface
    public String removeSavedAccount(String token, String accountId) {
        if (!matchesNativeBridgeToken(token)) {
            return "[]";
        }
        return AccountVaultStore.removeAccount(appContext, accountId);
    }

    /** Marks the active or specified saved account as temporarily quota-limited. */
    @JavascriptInterface
    public String markAccountQuotaLimited(String token, String accountId, long cooldownMs, String errorCode) {
        return markAccountQuotaLimitedWithLabel(token, accountId, cooldownMs, errorCode, "");
    }

    /** Marks the active or specified saved account as temporarily quota-limited with an optional model label. */
    @JavascriptInterface
    public String markAccountQuotaLimitedWithLabel(String token, String accountId, long cooldownMs,
                                                   String errorCode, String label) {
        if (!matchesNativeBridgeToken(token)) {
            return "[]";
        }
        long clamped = Math.max(0L, Math.min(AccountVaultStore.MAX_COOLDOWN_MS, cooldownMs));
        return AccountVaultStore.markAccountQuotaStatus(
                appContext, accountId, System.currentTimeMillis() + clamped, errorCode, label);
    }

    @JavascriptInterface
    public boolean isQuotaResetNotifyEnabled(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return true;
        }
        return com.agy.oauth.QuotaResetNotifier.isEnabled(appContext);
    }

    @JavascriptInterface
    public boolean setQuotaResetNotifyEnabled(String token, boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.oauth.QuotaResetNotifier.setEnabled(appContext, enabled);
    }

    /** Returns JSON of the best healthy non-active saved account, or "{}". */
    @JavascriptInterface
    public String getRecommendedSwitchAccount(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{}";
        }
        return AccountVaultStore.findNextHealthyAccount(appContext);
    }

    /** Restarts the embedded core cleanly without deleting extracted runtime assets. */
    @JavascriptInterface
    public boolean restartCoreForAccountSwitch(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.restartCorePreservingRuntime();
            }
        });
        return true;
    }

    /** Opens a validated local file or its parent folder from clickable chat paths. */
    @JavascriptInterface
    public boolean openLocalPath(String token, String rawPath, boolean openFolder) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        File target = resolveSafeLocalFile(appContext, rawPath);
        if (target == null || !target.exists()) {
            return false;
        }
        return openFolder
                ? UriDispatcher.openParentDirectory(appContext, target)
                : (target.isDirectory()
                        ? UriDispatcher.openDirectory(appContext, target)
                        : UriDispatcher.openFile(appContext, target));
    }

    /** Launches Android's system package installer for a validated {@code .apk} path. */
    @JavascriptInterface
    public boolean installLocalApk(String token, String rawPath) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        File target = resolveSafeLocalFile(appContext, rawPath);
        if (target == null || !target.isFile()) {
            return false;
        }
        return UriDispatcher.installApk(appContext, target);
    }

    @JavascriptInterface
    public void importChatsFromFolder(String token) {
        if (matchesNativeBridgeToken(token)) {
            ui.importChatsFromFolder();
        }
    }

    @JavascriptInterface
    public void importChatsFromFile(String token) {
        if (matchesNativeBridgeToken(token)) {
            ui.importChatsFromFile();
        }
    }

    @JavascriptInterface
    public void exportChatsBackup(String token) {
        if (matchesNativeBridgeToken(token)) {
            ui.exportChatsBackup();
        }
    }

    @JavascriptInterface
    public void syncFromTermux(String token) {
        if (matchesNativeBridgeToken(token)) {
            ui.syncFromTermux();
        }
    }

    /** Reports WebView agent state transitions and seeds native ConnectRPC observation. */
    @JavascriptInterface
    public void onAgentState(String token, String conversationId, int status, boolean fullyIdle, String stage) {
        if (!matchesNativeBridgeToken(token) || conversationId == null) {
            return;
        }
        com.agy.core.CoreIpc.sendAgentState(appContext, conversationId, status, fullyIdle, stage);
    }

    /** Caches conversation summary titles for background completion notifications. */
    @JavascriptInterface
    public void onConversationSummary(String token, String conversationId, String summary) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.core.CoreIpc.sendConversationSummary(appContext, conversationId, summary);
    }

    /** Tracks the currently open conversation ID to suppress redundant heads-up alerts. */
    @JavascriptInterface
    public void setVisibleConversation(String token, String conversationId) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        AgentNotifications.setVisibleConversation(conversationId);
        com.agy.core.CoreIpc.sendVisibleConversation(appContext, conversationId);
    }

    /** Synchronous check for sidebar reconciliation after WebView resume/reload. */
    @JavascriptInterface
    public boolean wasAgentRecentlyFinished(String token, String conversationId) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return NativeAgentStateObserver.wasRecentlyFinished(appContext, conversationId);
    }

    /** Returns counts of skills, conversations, and project files for backup UI. */
    @JavascriptInterface
    public String getBackupInventory(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"unauthorized\"}";
        }
        return BackupRestoreHelper.getInventory(appContext).toString();
    }

    /** Opens Android SAF document-create picker to export a scoped backup ZIP. */
    @JavascriptInterface
    public boolean startBackupExport(String token, final String scopesCsv) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.launchBackupExport(scopesCsv);
            }
        });
        return true;
    }

    /** Opens Android SAF document picker to import a backup ZIP. */
    @JavascriptInterface
    public boolean startBackupImport(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return false;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.launchBackupImport();
            }
        });
        return true;
    }

    /** Returns sanitized GitHub Sync configuration status (never returns PAT). */
    @JavascriptInterface
    public String getGitHubSyncStatus(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"unauthorized\"}";
        }
        return BackupRestoreHelper.getGitHubSyncStatus(appContext).toString();
    }

    /** Saves GitHub Sync repo/branch/path/PAT in 0600 storage. */
    @JavascriptInterface
    public String configureGitHubSync(String token, String repo, String branch, String path, String pat) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"unauthorized\"}";
        }
        return BackupRestoreHelper.configureGitHubSync(appContext, repo, branch, path, pat).toString();
    }

    /** Pushes scoped backup archive to configured GitHub repository. */
    @JavascriptInterface
    public String runGitHubSyncPush(String token, String scopesCsv) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"unauthorized\"}";
        }
        return BackupRestoreHelper.pushGitHubSync(appContext, scopesCsv).toString();
    }

    /** Pulls and restores backup archive from configured GitHub repository. */
    @JavascriptInterface
    public String runGitHubSyncPull(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"unauthorized\"}";
        }
        return BackupRestoreHelper.pullGitHubSync(appContext).toString();
    }

    /** Starts GitHub OAuth 2.0 Device Flow (RFC 8628) asynchronously and invokes JS callback. */
    @JavascriptInterface
    public void startGitHubDeviceAuth(String token, final String reqId, final String scope) {
        if (!matchesNativeBridgeToken(token) || reqId == null || reqId.isEmpty()) {
            return;
        }
        authExecutor.execute(new Runnable() {
            @Override
            public void run() {
                JSONObject res = com.agy.oauth.GitHubDeviceAuth.startDeviceFlow(scope);
                deliverGitHubAuthCallback(reqId, res != null ? res.toString() : "{}");
            }
        });
    }

    /** Polls GitHub OAuth 2.0 Device Flow access_token endpoint once asynchronously. */
    @JavascriptInterface
    public void pollGitHubDeviceAuth(String token, final String reqId, final String deviceCode) {
        if (!matchesNativeBridgeToken(token) || reqId == null || reqId.isEmpty()) {
            return;
        }
        authExecutor.execute(new Runnable() {
            @Override
            public void run() {
                JSONObject res = com.agy.oauth.GitHubDeviceAuth.pollDeviceFlow(deviceCode);
                deliverGitHubAuthCallback(reqId, res != null ? res.toString() : "{}");
            }
        });
    }

    /** Opens GitHub device verification URL in external browser. */
    @JavascriptInterface
    public boolean openGitHubDevicePage(String token, String verificationUri) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.oauth.GitHubDeviceAuth.openVerificationUrl(appContext, verificationUri);
    }

    /** Copies short GitHub verification user code to Android clipboard. */
    @JavascriptInterface
    public boolean copyGitHubDeviceCode(String token, String userCode) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.oauth.GitHubDeviceAuth.copyUserCode(appContext, userCode);
    }

    private void deliverGitHubAuthCallback(final String reqId, final String jsonResult) {
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act == null) {
            return;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                act.evaluateBridgeScript(
                        "window.__agGitHubDeviceAuthCallback&&window.__agGitHubDeviceAuthCallback("
                                + JSONObject.quote(reqId) + ","
                                + JSONObject.quote(jsonResult != null ? jsonResult : "{}")
                                + ");");
            }
        });
    }

    private static File resolveSafeLocalFile(Context context, String rawPath) {
        if (context == null || rawPath == null) {
            return null;
        }
        String clean = rawPath.trim();
        if (clean.isEmpty()) {
            return null;
        }
        if (clean.startsWith("file://")) {
            try {
                String p = Uri.parse(clean).getPath();
                clean = p != null ? p : "";
            } catch (Exception ignored) {
                return null;
            }
        }
        File extStorage = Environment.getExternalStorageDirectory();
        if (extStorage != null) {
            String extRoot = extStorage.getAbsolutePath();
            if ("/sdcard".equals(clean)) {
                clean = extRoot;
            } else if (clean.startsWith("/sdcard/")) {
                clean = extRoot + clean.substring("/sdcard".length());
            }
        }
        if (!clean.startsWith("/")) {
            return null;
        }
        try {
            File file = new File(clean);
            String canonical = file.getCanonicalPath();
            File filesDir = context.getFilesDir();
            File cacheDir = context.getCacheDir();
            File extFiles = context.getExternalFilesDir(null);
            File extCache = context.getExternalCacheDir();
            File[] allowedDirs = new File[] { filesDir, cacheDir, extStorage, extFiles, extCache };
            String[] allowedRoots = new String[allowedDirs.length];
            for (int i = 0; i < allowedDirs.length; i++) {
                allowedRoots[i] = allowedDirs[i] != null ? allowedDirs[i].getCanonicalPath() : null;
            }
            String filesCanonical = filesDir != null ? filesDir.getCanonicalPath() : null;
            if (!AppFileProvider.isAllowedPath(canonical, filesCanonical, allowedRoots)) {
                return null;
            }
            return new File(canonical);
        } catch (Exception ignored) {
            return null;
        }
    }

    @JavascriptInterface
    public boolean saveAccountQuotaSnapshot(String token, String snapshotJson) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return AccountVaultStore.updateQuotaSnapshot(appContext, "", snapshotJson);
    }

    @JavascriptInterface
    public String deleteProjectFolder(String token, String rawPath) {
        if (!matchesNativeBridgeToken(token)) {
            return ProjectFolderDeleter.buildJson(false, "", "Unauthorized");
        }
        return ProjectFolderDeleter.deleteProjectFolder(appContext, rawPath);
    }

    @JavascriptInterface
    public String getExternalModelsConfig(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"error\":\"unauthorized\"}";
        }
        return com.agy.ai.ExternalModelStore.getMaskedConfigJson(
                appContext.getFilesDir(),
                com.agy.core.CloudProxySupervisor.isRunning(),
                com.agy.core.CloudProxySupervisor.getPort());
    }

    @JavascriptInterface
    public String saveExternalModelsConfig(String token, String configJson) {
        if (!matchesNativeBridgeToken(token)) {
            return "{\"ok\":false,\"error\":\"unauthorized\"}";
        }
        return com.agy.ai.ExternalModelStore.saveConfigJson(appContext.getFilesDir(), configJson);
    }

    @JavascriptInterface
    public void acquireWakeLease(String token, long durationMs) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        long dur = durationMs > 0 ? durationMs : com.agy.core.WakeLockHolder.ACTIVITY_LEASE_MS;
        com.agy.core.CoreIpc.sendWakeLease(appContext, dur);
    }

    @JavascriptInterface
    public void setAgentTurnActive(String token, boolean active) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.core.CoreIpc.sendJsAgentActive(appContext, active);
    }

    @JavascriptInterface
    public long getCoreIdleStopTimeoutMs(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return -1L;
        }
        return com.agy.core.CoreIdlePolicy.getIdleTimeoutMs(appContext);
    }

    @JavascriptInterface
    public long setCoreIdleStopTimeoutMs(String token, long timeoutMs) {
        if (!matchesNativeBridgeToken(token)) {
            return -1L;
        }
        long saved = com.agy.core.CoreIdlePolicy.setIdleTimeoutMs(appContext, timeoutMs);
        com.agy.core.CoreIpc.sendIdleTimeoutChanged(appContext, saved);
        return saved;
    }

    @JavascriptInterface
    public long getUiReclaimTimeoutMs(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return -1L;
        }
        return com.agy.ui.lifecycle.UiReclaimPolicy.getTimeoutMs(appContext);
    }

    @JavascriptInterface
    public long setUiReclaimTimeoutMs(String token, long timeoutMs) {
        if (!matchesNativeBridgeToken(token)) {
            return -1L;
        }
        return com.agy.ui.lifecycle.UiReclaimPolicy.setTimeoutMs(appContext, timeoutMs);
    }

    @JavascriptInterface
    public boolean isSidecarsEnabled(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.core.CoreEnvironment.isSidecarsEnabled(appContext);
    }

    @JavascriptInterface
    public boolean setSidecarsEnabled(String token, boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.core.CoreEnvironment.setSidecarsEnabled(appContext, enabled);
    }

    @JavascriptInterface
    public boolean isOledBlack(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return true;
        }
        return themeBridge == null || themeBridge.isOledBlack();
    }

    @JavascriptInterface
    public boolean setOledBlack(String token, boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return themeBridge != null ? themeBridge.setOledBlack(enabled) : enabled;
    }

    @JavascriptInterface
    public boolean isM3Expressive(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return themeBridge != null && themeBridge.isM3Expressive();
    }

    @JavascriptInterface
    public boolean setM3Expressive(String token, boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return themeBridge != null ? themeBridge.setM3Expressive(enabled) : enabled;
    }

    @JavascriptInterface
    public boolean isM3DynamicColor(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return true;
        }
        return themeBridge == null || themeBridge.isM3DynamicColor();
    }

    @JavascriptInterface
    public boolean setM3DynamicColor(String token, boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return themeBridge != null ? themeBridge.setM3DynamicColor(enabled) : enabled;
    }

    @JavascriptInterface
    public String getM3PaletteJson(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{}";
        }
        return themeBridge != null ? themeBridge.getM3PaletteJson() : "{}";
    }

    @JavascriptInterface
    public void onWebScrollState(String token, final boolean scrolling) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    act.onWebScrollState(scrolling);
                }
            });
        }
    }

    /** Atomically claims an exclusive MCP refresh slot shared with native McpHealthMonitor. */
    @JavascriptInterface
    public boolean tryClaimMcpRefresh(String token, String serverName) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.core.McpHealthMonitor.tryClaimRefresh(serverName);
    }

    /** Releases an in-flight MCP refresh claim while retaining its recorded backoff deadline. */
    @JavascriptInterface
    public void releaseMcpRefresh(String token, String serverName) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.core.McpHealthMonitor.releaseRefresh(serverName);
    }

    /** Clears backoff state for an MCP server once it reaches READY. */
    @JavascriptInterface
    public void markMcpServerReady(String token, String serverName) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.core.McpHealthMonitor.markServerReady(serverName);
    }

    /** Clears recorded MCP backoff deadlines in :core (e.g. on network recovery). */
    @JavascriptInterface
    public void resetMcpBackoff(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.core.CoreIpc.sendTriggerMcpRecovery(appContext, true);
    }

    @JavascriptInterface
    public String getVoiceDictationLang(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "";
        }
        return com.agy.ui.extra.VoiceDictationController.getPreferredLanguage(appContext);
    }

    @JavascriptInterface
    public void setVoiceDictationLang(String token, String langTag) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.ui.extra.VoiceDictationController.setPreferredLanguage(appContext, langTag);
    }

    @JavascriptInterface
    public boolean isVoiceDictationOffline(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return com.agy.ui.extra.VoiceDictationController.isPreferOffline(appContext);
    }

    @JavascriptInterface
    public void setVoiceDictationOffline(String token, boolean preferOffline) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        com.agy.ui.extra.VoiceDictationController.setPreferOffline(appContext, preferOffline);
    }

    @JavascriptInterface
    public boolean isKeepScreenOnEnabled(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return appContext.getSharedPreferences("agy_prefs", android.content.Context.MODE_PRIVATE)
                .getBoolean("keep_screen_on_active", false);
    }

    @JavascriptInterface
    public void setKeepScreenOnEnabled(String token, final boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        appContext.getSharedPreferences("agy_prefs", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("keep_screen_on_active", enabled).apply();
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(() -> act.syncKeepScreenOn());
        }
    }

    @JavascriptInterface
    public void setStreamWakeActive(String token, final boolean active) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(() -> act.setStreamWakeActive(active));
        }
    }

    @JavascriptInterface
    public boolean isFlagSecureEnabled(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return appContext.getSharedPreferences("agy_prefs", android.content.Context.MODE_PRIVATE)
                .getBoolean("flag_secure_enabled", false);
    }

    @JavascriptInterface
    public void setFlagSecureEnabled(String token, final boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        appContext.getSharedPreferences("agy_prefs", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("flag_secure_enabled", enabled).apply();
        final MainActivity act = activityRef != null ? activityRef.get() : MainActivity.activeActivity;
        if (act != null) {
            act.runOnUiThread(() -> act.applyFlagSecure(enabled));
        }
    }

    @JavascriptInterface
    public boolean isAppLockEnabled(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        return appContext.getSharedPreferences("agy_prefs", android.content.Context.MODE_PRIVATE)
                .getBoolean("app_lock_enabled", false);
    }

    @JavascriptInterface
    public void setAppLockEnabled(String token, boolean enabled) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        appContext.getSharedPreferences("agy_prefs", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("app_lock_enabled", enabled).apply();
    }

    private boolean matchesNativeBridgeToken(String candidate) {
        if (candidate == null) {
            return false;
        }
        try {
            byte[] actual = candidate.getBytes(StandardCharsets.UTF_8);
            return MessageDigest.isEqual(blobBridgeTokenBytes, actual);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String createBlobBridgeToken() {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        char[] hex = "0123456789abcdef".toCharArray();
        char[] encoded = new char[random.length * 2];
        for (int i = 0; i < random.length; i++) {
            int value = random[i] & 0xff;
            encoded[i * 2] = hex[value >>> 4];
            encoded[i * 2 + 1] = hex[value & 0x0f];
        }
        return new String(encoded);
    }
}
