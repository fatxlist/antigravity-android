package com.agy.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.util.Log;

import com.agy.gateway.SystemGatewayServer;
import com.agy.runtime.RuntimeConfig;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Signature-protected, package-scoped broadcast IPC and disk state hydration
 * between {@code :core} and the UI process ({@code com.agy}).
 */
public final class CoreIpc {

    private static final String TAG = "CoreIpc";
    private static final String INTERNAL_PERM_SUFFIX = ".permission.INTERNAL_BROADCAST";
    private static final int RECEIVER_NOT_EXPORTED_FLAG = 0x4;

    public static final String ACTION_CORE_STATE_CHANGED = "com.agy.internal.CORE_STATE_CHANGED";
    public static final String ACTION_NATIVE_AGENT_STATE = "com.agy.internal.NATIVE_AGENT_STATE";
    public static final String ACTION_ACTIVE_AGENTS_CHANGED = "com.agy.internal.ACTIVE_AGENTS_CHANGED";
    public static final String ACTION_NETWORK_RECOVERED = "com.agy.internal.NETWORK_RECOVERED";
    public static final String ACTION_OPEN_EXTERNAL_URL = "com.agy.internal.OPEN_EXTERNAL_URL";
    public static final String ACTION_CORE_COMMAND = "com.agy.internal.CORE_COMMAND";

    static final String EXTRA_TLS_CERT = "core_tls_der";
    public static final String EXTRA_SERVER_URL = "server_url";
    public static final String EXTRA_HTTPS_PORT = "https_port";
    public static final String EXTRA_CSRF_TOKEN = "csrf_token";
    public static final String EXTRA_CORE_PID = "core_pid";
    public static final String EXTRA_LAST_ERROR = "last_error";
    public static final String EXTRA_RESTARTING = "restarting";
    public static final String EXTRA_READY_GENERATION = "ready_generation";
    public static final String EXTRA_SERVICE_ACTIVE = "service_active";
    public static final String EXTRA_IDLE_STOPPING = "idle_stopping";
    public static final String EXTRA_GATEWAY_PORT = "gateway_port";
    public static final String EXTRA_GATEWAY_RUNNING = "gateway_running";
    public static final String EXTRA_CLOUD_PROXY_RUNNING = "cloud_proxy_running";
    public static final String EXTRA_HAS_ACTIVE_AGENTS = "has_active_agents";
    public static final String EXTRA_VOICE_ACTIVE = "voice_active";
    public static final String EXTRA_VOICE_MUTED = "voice_muted";

    public static final String EXTRA_CONVERSATION_ID = "conversation_id";
    public static final String EXTRA_FINISHED = "finished";
    public static final String EXTRA_URL = "url";

    public static final String EXTRA_CMD = "cmd";
    public static final String CMD_REQUEST_STATE_SYNC = "request_state_sync";
    public static final String CMD_UI_FOREGROUND = "ui_foreground";
    public static final String CMD_AGENT_STATE = "agent_state";
    public static final String CMD_CONVERSATION_SUMMARY = "conversation_summary";
    public static final String CMD_VISIBLE_CONVERSATION = "visible_conversation";
    public static final String CMD_WEB_NOTIFICATION = "web_notification";
    public static final String CMD_WAKE_LEASE = "wake_lease";
    public static final String CMD_JS_AGENT_ACTIVE = "js_agent_active";
    public static final String CMD_IDLE_TIMEOUT_CHANGED = "idle_timeout_changed";
    public static final String CMD_CHECK_QUOTA_RESETS = "check_quota_resets";
    public static final String CMD_TRIGGER_MCP_RECOVERY = "trigger_mcp_recovery";

    public static final String EXTRA_FOREGROUND = "foreground";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_FULLY_IDLE = "fully_idle";
    public static final String EXTRA_STAGE = "stage";
    public static final String EXTRA_SUMMARY = "summary";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_BODY = "body";
    public static final String EXTRA_TAG = "tag";
    public static final String EXTRA_SILENT = "silent";
    public static final String EXTRA_DURATION_MS = "duration_ms";
    public static final String EXTRA_ACTIVE = "active";
    public static final String EXTRA_TIMEOUT_MS = "timeout_ms";

    public static final class DiskCoreState {
        public final boolean ready;
        public final int httpsPort;
        public final String csrfToken;
        public final String baseUrl;
        public final int gatewayPort;
        public final int pid;
        final String tlsCert;

        public DiskCoreState(boolean ready, int httpsPort, String csrfToken,
                             String baseUrl, int gatewayPort, int pid, String tlsCert) {
            this.tlsCert = tlsCert;
            this.ready = ready;
            this.httpsPort = httpsPort;
            this.csrfToken = csrfToken != null ? csrfToken : "";
            this.baseUrl = baseUrl != null ? baseUrl : "";
            this.gatewayPort = gatewayPort;
            this.pid = pid;
        }
    }

    public static final class CoreStateSnapshot {
        public final String serverUrl;
        public final int httpsPort;
        public final String csrfToken;
        public final int corePid;
        public final String lastError;
        public final boolean restarting;
        public final int readyGeneration;
        public final boolean serviceActive;
        public final boolean idleStopping;
        public final int gatewayPort;
        public final boolean gatewayRunning;
        public final boolean cloudProxyRunning;
        public final boolean hasActiveAgents;
        public final boolean voiceActive;
        public final boolean voiceMuted;

        public CoreStateSnapshot(String serverUrl, int httpsPort, String csrfToken, int corePid,
                                 String lastError, boolean restarting, int readyGeneration,
                                 boolean serviceActive, boolean idleStopping, int gatewayPort,
                                 boolean gatewayRunning, boolean cloudProxyRunning,
                                 boolean hasActiveAgents, boolean voiceActive, boolean voiceMuted) {
            this.serverUrl = serverUrl;
            this.httpsPort = httpsPort;
            this.csrfToken = csrfToken;
            this.corePid = corePid;
            this.lastError = lastError;
            this.restarting = restarting;
            this.readyGeneration = readyGeneration;
            this.serviceActive = serviceActive;
            this.idleStopping = idleStopping;
            this.gatewayPort = gatewayPort;
            this.gatewayRunning = gatewayRunning;
            this.cloudProxyRunning = cloudProxyRunning;
            this.hasActiveAgents = hasActiveAgents;
            this.voiceActive = voiceActive;
            this.voiceMuted = voiceMuted;
        }
    }

    private static volatile int cachedGatewayPort = 0;
    private static volatile boolean cachedGatewayRunning = false;
    private static volatile boolean cachedCloudProxyRunning = false;
    private static volatile boolean cachedHasActiveAgents = false;
    private static final Map<String, Long> UI_FINISHED_CACHE = new LinkedHashMap<>();

    private CoreIpc() {
    }

    public static int getCachedGatewayPort() {
        return cachedGatewayPort;
    }

    public static boolean isCachedGatewayRunning() {
        return cachedGatewayRunning;
    }

    public static boolean isCachedCloudProxyRunning() {
        return cachedCloudProxyRunning;
    }

    public static void setCachedHasActiveAgents(boolean active) {
        cachedHasActiveAgents = active;
    }

    public static void recordUiFinished(String id, boolean finished) {
        if (id == null || id.isEmpty()) {
            return;
        }
        synchronized (UI_FINISHED_CACHE) {
            if (finished) {
                UI_FINISHED_CACHE.remove(id);
                UI_FINISHED_CACHE.put(id, System.currentTimeMillis());
                while (UI_FINISHED_CACHE.size() > 64) {
                    UI_FINISHED_CACHE.remove(UI_FINISHED_CACHE.keySet().iterator().next());
                }
            } else {
                UI_FINISHED_CACHE.remove(id);
            }
        }
    }

    public static boolean wasUiRecentlyFinished(String id, long nowMs, long validMs) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        synchronized (UI_FINISHED_CACHE) {
            Long ts = UI_FINISHED_CACHE.get(id);
            if (ts == null) {
                return false;
            }
            if (ts > 0L && nowMs >= ts && (nowMs - ts) <= validMs) {
                return true;
            }
            UI_FINISHED_CACHE.remove(id);
            return false;
        }
    }

    public static void registerInternalReceiver(Context context, BroadcastReceiver receiver,
                                                IntentFilter filter) {
        if (context == null || receiver == null || filter == null) {
            return;
        }
        String perm = context.getPackageName() + INTERNAL_PERM_SUFFIX;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                Method m = Context.class.getMethod(
                        "registerReceiver",
                        BroadcastReceiver.class,
                        IntentFilter.class,
                        String.class,
                        Handler.class,
                        int.class);
                m.invoke(context, receiver, filter, perm, null, RECEIVER_NOT_EXPORTED_FLAG);
                return;
            } catch (Throwable ignored) {
            }
        }
        context.registerReceiver(receiver, filter, perm, null);
    }

    private static void sendInternal(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        try {
            String pkg = context.getPackageName();
            intent.setPackage(pkg);
            context.sendBroadcast(intent, pkg + INTERNAL_PERM_SUFFIX);
        } catch (Throwable t) {
            Log.d(TAG, "sendInternal failed: " + t.getMessage());
        }
    }

    public static void broadcastCoreState(Context context) {
        if (context == null) {
            return;
        }
        Intent i = new Intent(ACTION_CORE_STATE_CHANGED);
        i.putExtra(EXTRA_SERVER_URL, CoreRuntimeState.serverUrl);
        i.putExtra(EXTRA_TLS_CERT, CoreReadyProbe.sessionCertificate());
        i.putExtra(EXTRA_HTTPS_PORT, CoreRuntimeState.httpsPort);
        i.putExtra(EXTRA_CSRF_TOKEN, CoreRuntimeState.csrfToken);
        i.putExtra(EXTRA_CORE_PID, CoreRuntimeState.corePid);
        i.putExtra(EXTRA_LAST_ERROR, CoreRuntimeState.lastError);
        i.putExtra(EXTRA_RESTARTING, CoreRuntimeState.restarting);
        i.putExtra(EXTRA_READY_GENERATION, CoreRuntimeState.readyGeneration);
        i.putExtra(EXTRA_SERVICE_ACTIVE, CoreRuntimeState.serviceActive);
        i.putExtra(EXTRA_IDLE_STOPPING, CoreRuntimeState.idleStopping);
        i.putExtra(EXTRA_GATEWAY_PORT, SystemGatewayServer.getActivePort());
        i.putExtra(EXTRA_GATEWAY_RUNNING, SystemGatewayServer.isServerRunning());
        i.putExtra(EXTRA_CLOUD_PROXY_RUNNING, CloudProxySupervisor.getActiveEndpointUrl() != null);
        i.putExtra(EXTRA_HAS_ACTIVE_AGENTS, NativeAgentStateObserver.hasActiveAgents());
        i.putExtra(EXTRA_VOICE_ACTIVE, VoiceForegroundService.isActive());
        i.putExtra(EXTRA_VOICE_MUTED, VoiceForegroundService.isMuted());
        sendInternal(context, i);
    }

    public static CoreStateSnapshot applyStateIntent(Intent intent) {
        if (intent == null) {
            return null;
        }
        String serverUrl = intent.getStringExtra(EXTRA_SERVER_URL);
        int httpsPort = intent.getIntExtra(EXTRA_HTTPS_PORT, RuntimeConfig.DEFAULT_HTTPS_PORT);
        String csrfToken = intent.getStringExtra(EXTRA_CSRF_TOKEN);
        int corePid = intent.getIntExtra(EXTRA_CORE_PID, -1);
        String lastError = intent.getStringExtra(EXTRA_LAST_ERROR);
        boolean restarting = intent.getBooleanExtra(EXTRA_RESTARTING, false);
        int readyGeneration = intent.getIntExtra(EXTRA_READY_GENERATION, 0);
        boolean serviceActive = intent.getBooleanExtra(EXTRA_SERVICE_ACTIVE, false);
        boolean idleStopping = intent.getBooleanExtra(EXTRA_IDLE_STOPPING, false);
        int gatewayPort = intent.getIntExtra(EXTRA_GATEWAY_PORT, 0);
        boolean gatewayRunning = intent.getBooleanExtra(EXTRA_GATEWAY_RUNNING, false);
        boolean cloudProxyRunning = intent.getBooleanExtra(EXTRA_CLOUD_PROXY_RUNNING, false);
        boolean hasActiveAgents = intent.getBooleanExtra(EXTRA_HAS_ACTIVE_AGENTS, false);
        boolean voiceActive = intent.getBooleanExtra(EXTRA_VOICE_ACTIVE, false);
        boolean voiceMuted = intent.getBooleanExtra(EXTRA_VOICE_MUTED, false);

        if (gatewayPort > 0) {
            cachedGatewayPort = gatewayPort;
        }
        cachedGatewayRunning = gatewayRunning;
        cachedCloudProxyRunning = cloudProxyRunning;
        cachedHasActiveAgents = hasActiveAgents;

        if (!CoreReadyProbe.restoreSession(serverUrl == null ? null : intent.getStringExtra(EXTRA_TLS_CERT))) {
            return null;
        }
        CoreRuntimeState.applyIpcSnapshot(
                serverUrl, httpsPort, csrfToken, corePid, lastError,
                restarting, readyGeneration, serviceActive, idleStopping);
        VoiceForegroundService.syncClientState(voiceActive, voiceMuted);

        return new CoreStateSnapshot(
                serverUrl, httpsPort, csrfToken, corePid, lastError,
                restarting, readyGeneration, serviceActive, idleStopping,
                gatewayPort, gatewayRunning, cloudProxyRunning,
                hasActiveAgents, voiceActive, voiceMuted);
    }

    public static void broadcastNativeAgentState(Context context, String conversationId, boolean finished) {
        if (context == null || conversationId == null || conversationId.isEmpty()) {
            return;
        }
        Intent i = new Intent(ACTION_NATIVE_AGENT_STATE);
        i.putExtra(EXTRA_CONVERSATION_ID, conversationId);
        i.putExtra(EXTRA_FINISHED, finished);
        sendInternal(context, i);
    }

    public static void broadcastActiveAgentsChanged(Context context, boolean hasActive) {
        if (context == null) {
            return;
        }
        Intent i = new Intent(ACTION_ACTIVE_AGENTS_CHANGED);
        i.putExtra(EXTRA_HAS_ACTIVE_AGENTS, hasActive);
        sendInternal(context, i);
    }

    public static void broadcastNetworkRecovered(Context context) {
        sendInternal(context, new Intent(ACTION_NETWORK_RECOVERED));
    }

    public static void broadcastOpenExternalUrl(Context context, String url) {
        if (context == null || url == null || url.isEmpty()) {
            return;
        }
        Intent i = new Intent(ACTION_OPEN_EXTERNAL_URL);
        i.putExtra(EXTRA_URL, url);
        sendInternal(context, i);
    }

    private static Intent commandIntent(String cmd) {
        Intent i = new Intent(ACTION_CORE_COMMAND);
        i.putExtra(EXTRA_CMD, cmd);
        return i;
    }

    public static void requestStateSync(Context context) {
        sendInternal(context, commandIntent(CMD_REQUEST_STATE_SYNC));
    }

    public static void sendUiForeground(Context context, boolean foreground) {
        Intent i = commandIntent(CMD_UI_FOREGROUND);
        i.putExtra(EXTRA_FOREGROUND, foreground);
        sendInternal(context, i);
    }

    public static void sendAgentState(Context context, String conversationId, int status,
                                      boolean fullyIdle, String stage) {
        Intent i = commandIntent(CMD_AGENT_STATE);
        i.putExtra(EXTRA_CONVERSATION_ID, conversationId);
        i.putExtra(EXTRA_STATUS, status);
        i.putExtra(EXTRA_FULLY_IDLE, fullyIdle);
        i.putExtra(EXTRA_STAGE, stage != null ? stage : "");
        sendInternal(context, i);
    }

    public static void sendConversationSummary(Context context, String conversationId, String summary) {
        Intent i = commandIntent(CMD_CONVERSATION_SUMMARY);
        i.putExtra(EXTRA_CONVERSATION_ID, conversationId);
        i.putExtra(EXTRA_SUMMARY, summary != null ? summary : "");
        sendInternal(context, i);
    }

    public static void sendVisibleConversation(Context context, String conversationId) {
        Intent i = commandIntent(CMD_VISIBLE_CONVERSATION);
        i.putExtra(EXTRA_CONVERSATION_ID, conversationId != null ? conversationId : "");
        sendInternal(context, i);
    }

    public static void sendWebNotification(Context context, String title, String body,
                                           String tag, boolean silent) {
        Intent i = commandIntent(CMD_WEB_NOTIFICATION);
        i.putExtra(EXTRA_TITLE, title != null ? title : "");
        i.putExtra(EXTRA_BODY, body != null ? body : "");
        i.putExtra(EXTRA_TAG, tag != null ? tag : "");
        i.putExtra(EXTRA_SILENT, silent);
        sendInternal(context, i);
    }

    public static void sendWakeLease(Context context, long durationMs) {
        Intent i = commandIntent(CMD_WAKE_LEASE);
        i.putExtra(EXTRA_DURATION_MS, durationMs);
        sendInternal(context, i);
    }

    public static void sendJsAgentActive(Context context, boolean active) {
        Intent i = commandIntent(CMD_JS_AGENT_ACTIVE);
        i.putExtra(EXTRA_ACTIVE, active);
        sendInternal(context, i);
    }

    public static void sendIdleTimeoutChanged(Context context, long timeoutMs) {
        Intent i = commandIntent(CMD_IDLE_TIMEOUT_CHANGED);
        i.putExtra(EXTRA_TIMEOUT_MS, timeoutMs);
        sendInternal(context, i);
    }

    public static void sendCheckQuotaResets(Context context) {
        sendInternal(context, commandIntent(CMD_CHECK_QUOTA_RESETS));
    }

    public static void sendTriggerMcpRecovery(Context context, boolean resetBackoff) {
        Intent i = commandIntent(CMD_TRIGGER_MCP_RECOVERY);
        i.putExtra(EXTRA_ACTIVE, resetBackoff);
        sendInternal(context, i);
    }

    /** Pure-JVM parser for {@code files/logs/core.state.json}. */
    public static DiskCoreState parseCoreStateJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(json);
            boolean ready = obj.optBoolean("ready", false);
            int httpsPort = obj.optInt("https_port", -1);
            String csrfToken = obj.optString("csrf_token", "").trim();
            String baseUrl = obj.optString("base_url", "").trim();
            int gatewayPort = obj.optInt("gateway_port", 0);
            int pid = obj.optInt("pid", -1);
            return new DiskCoreState(ready, httpsPort, csrfToken, baseUrl, gatewayPort, pid,
                    obj.optString(EXTRA_TLS_CERT, ""));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Hydrates {@link CoreRuntimeState} and gateway port caches from {@code core.state.json}
     * if the recorded core PID is still alive. Returns true when a live core was hydrated.
     */
    public static boolean hydrateFromDisk(Context context) {
        if (context == null) {
            return false;
        }
        Context app = context.getApplicationContext();
        File filesDir = app != null ? app.getFilesDir() : context.getFilesDir();
        if (filesDir == null) {
            return false;
        }
        File stateFile = new File(filesDir, CoreProcessSupervisor.CORE_STATE_REL_PATH);
        String raw = readSmallFile(stateFile, 32 * 1024);
        DiskCoreState disk = parseCoreStateJson(raw);
        if (disk == null || !disk.ready || disk.httpsPort < 1 || disk.httpsPort > 65535
                || disk.csrfToken.isEmpty() || !isCorePidAlive(disk.pid)) {
            return false;
        }
        if (!CoreReadyProbe.restoreSession(disk.tlsCert)) return false;
        int gwPort = disk.gatewayPort;
        if (gwPort <= 0) {
            String portTxt = readSmallFile(new File(filesDir, "logs/gateway.port"), 64);
            if (portTxt != null) {
                try {
                    gwPort = Integer.parseInt(portTxt.trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (gwPort > 0) {
            cachedGatewayPort = gwPort;
            cachedGatewayRunning = true;
        }
        String serverUrl = com.agy.util.CoreUrl.startUrl(disk.httpsPort, disk.csrfToken);
        int gen = CoreRuntimeState.readyGeneration > 0 ? CoreRuntimeState.readyGeneration : 1;
        CoreRuntimeState.applyIpcSnapshot(
                serverUrl, disk.httpsPort, disk.csrfToken, disk.pid,
                null, false, gen, true, false);
        return true;
    }

    /**
     * Re-verifies {@code :core} liveness on UI resume after Android cgroup freeze/thaw,
     * resyncing {@link CoreRuntimeState} from disk or clearing stale active flags if dead.
     */
    public static boolean verifyCoreAliveOrResync(Context context) {
        if (context == null) {
            return false;
        }
        Context app = context.getApplicationContext();
        File filesDir = app != null ? app.getFilesDir() : context.getFilesDir();
        if (filesDir == null) {
            return false;
        }
        File stateFile = new File(filesDir, CoreProcessSupervisor.CORE_STATE_REL_PATH);
        DiskCoreState disk = parseCoreStateJson(readSmallFile(stateFile, 32 * 1024));
        if (disk != null && disk.ready && disk.httpsPort >= 1 && disk.httpsPort <= 65535
                && !disk.csrfToken.isEmpty() && isCorePidAlive(disk.pid)) {
            if (!CoreReadyProbe.restoreSession(disk.tlsCert)) return false;
            if (disk.gatewayPort > 0) {
                cachedGatewayPort = disk.gatewayPort;
                cachedGatewayRunning = true;
            }
            if (CoreRuntimeState.serverUrl == null
                    || !CoreRuntimeState.serviceActive
                    || CoreRuntimeState.corePid != disk.pid
                    || CoreRuntimeState.httpsPort != disk.httpsPort
                    || !disk.csrfToken.equals(CoreRuntimeState.csrfToken)) {
                int nextGen = (CoreRuntimeState.corePid > 0 && CoreRuntimeState.corePid != disk.pid)
                        ? Math.max(1, CoreRuntimeState.readyGeneration + 1)
                        : Math.max(1, CoreRuntimeState.readyGeneration);
                CoreRuntimeState.applyIpcSnapshot(
                        com.agy.util.CoreUrl.startUrl(disk.httpsPort, disk.csrfToken),
                        disk.httpsPort,
                        disk.csrfToken,
                        disk.pid,
                        null,
                        false,
                        nextGen,
                        true,
                        false);
            }
            return true;
        }
        if (CoreRuntimeState.serviceActive && CoreRuntimeState.corePid > 1
                && !isCorePidAlive(CoreRuntimeState.corePid)) {
            CoreReadyProbe.resetSessionCertDigest();
            CoreRuntimeState.applyIpcSnapshot(
                    null,
                    CoreRuntimeState.httpsPort,
                    CoreRuntimeState.csrfToken,
                    -1,
                    null,
                    false,
                    CoreRuntimeState.readyGeneration,
                    false,
                    false);
        }
        return false;
    }

    private static boolean isCorePidAlive(int pid) {
        if (pid <= 1) {
            return false;
        }
        String cmd = readSmallFile(new File("/proc/" + pid + "/cmdline"), 512);
        return cmd != null && (cmd.contains("language_server") || cmd.contains("libloader"));
    }

    private static String readSmallFile(File file, int maxBytes) {
        if (file == null || !file.isFile()) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[maxBytes];
            int off = 0;
            int n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) != -1) {
                off += n;
            }
            return off > 0 ? new String(buf, 0, off, StandardCharsets.UTF_8) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
