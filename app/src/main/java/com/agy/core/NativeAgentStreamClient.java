package com.agy.core;

import android.content.Context;

import com.agy.bridge.AgentTaskTracker;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * Read-only foreground-service ConnectRPC subscription to {@code StreamAgentStateUpdates}.
 * Uses {@link CoreReadyProbe#configurePinnedLoopbackTls(Context, HttpsURLConnection)} so
 * loopback TLS is always pinned against {@code res/raw/agy_core_cert}.
 */
public final class NativeAgentStreamClient {

    private static final String METHOD =
            "/exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates";
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern CONV_PATTERN =
            Pattern.compile("\"conversationId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern STATUS_PATTERN =
            Pattern.compile("\"status\"\\s*:\\s*(?:\"([^\"]+)\"|(\\d+))");
    private static final Pattern FULLY_IDLE_PATTERN =
            Pattern.compile("\"fullyIdle\"\\s*:\\s*(true|false)");

    public interface Listener {
        /** Return false to stop the subscription. */
        boolean onState(int status, boolean fullyIdle);
    }

    private final Context context;
    private volatile HttpsURLConnection connection;

    public NativeAgentStreamClient(Context context) {
        this.context = context.getApplicationContext();
    }

    public void cancel() {
        HttpsURLConnection active = connection;
        if (active != null) {
            try {
                active.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    public static int parseStatus(Object raw) {
        if (raw == null) {
            return 0;
        }
        if (raw instanceof Number) {
            int v = ((Number) raw).intValue();
            return (v == AgentTaskTracker.IDLE || v == AgentTaskTracker.RUNNING || v == AgentTaskTracker.BUSY) ? v : 0;
        }
        String s = String.valueOf(raw).trim();
        if ("1".equals(s) || s.endsWith("IDLE")) {
            return AgentTaskTracker.IDLE;
        }
        if ("2".equals(s) || s.endsWith("RUNNING")) {
            return AgentTaskTracker.RUNNING;
        }
        if ("4".equals(s) || s.endsWith("BUSY")) {
            return AgentTaskTracker.BUSY;
        }
        return 0;
    }

    public void subscribe(String conversationId, Listener listener) throws Exception {
        if (conversationId == null || !UUID_PATTERN.matcher(conversationId).matches()) {
            throw new IllegalArgumentException("Invalid conversation UUID");
        }
        if (CoreRuntimeState.serverUrl == null) {
            throw new IOException("Core not ready");
        }
        int port = CoreRuntimeState.httpsPort;
        String token = CoreRuntimeState.csrfToken;
        if (port < 1 || port > 65535 || token == null || token.isEmpty()) {
            throw new IOException("Core port or CSRF token unavailable");
        }

        URL url = new URL("https", "127.0.0.1", port, METHOD);
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        CoreReadyProbe.configurePinnedLoopbackTls(context, conn);
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(180000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/connect+json");
        conn.setRequestProperty("Accept", "application/connect+json");
        conn.setRequestProperty("Connect-Protocol-Version", "1");
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("x-codeium-csrf-token", token);
        conn.setDoOutput(true);
        connection = conn;

        try {
            JSONObject request = new JSONObject();
            request.put("conversationId", conversationId);
            request.put("subscriberId", UUID.randomUUID().toString());
            request.put("disableRehydration", false);
            byte[] data = request.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) {
                ConnectFrameReader.writeRequest(out, data);
            }

            int http = conn.getResponseCode();
            if (http != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP_" + http);
            }
            String contentType = conn.getContentType();
            if (contentType == null || !contentType.startsWith("application/connect+json")) {
                throw new IOException("MIME_MISMATCH");
            }

            try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
                ConnectFrameReader.Frame frame;
                while ((frame = ConnectFrameReader.next(in)) != null) {
                    String jsonText = new String(frame.payload, StandardCharsets.UTF_8);
                    if (frame.isEndStream()) {
                        JSONObject end = new JSONObject(jsonText);
                        JSONObject err = end.optJSONObject("error");
                        if (err != null) {
                            String code = err.optString("code", "unknown");
                            throw new IOException("CONNECT_" + code);
                        }
                        break;
                    }

                    String targetConv = "";
                    int status = 0;
                    boolean fullyIdle = false;
                    JSONObject update = null;
                    if (!frame.truncated) {
                        try {
                            JSONObject root = new JSONObject(jsonText);
                            update = root.has("update") ? root.optJSONObject("update") : root;
                        } catch (Exception ignored) {
                        }
                    }
                    if (update != null) {
                        targetConv = update.optString("conversationId", "");
                        status = parseStatus(update.opt("status"));
                        fullyIdle = update.optBoolean("fullyIdle", false);
                    } else {
                        Matcher mc = CONV_PATTERN.matcher(jsonText);
                        if (mc.find()) {
                            targetConv = mc.group(1);
                        }
                        Matcher ms = STATUS_PATTERN.matcher(jsonText);
                        if (ms.find()) {
                            String raw = ms.group(1) != null ? ms.group(1) : ms.group(2);
                            status = parseStatus(raw);
                        }
                        Matcher mi = FULLY_IDLE_PATTERN.matcher(jsonText);
                        if (mi.find()) {
                            fullyIdle = "true".equalsIgnoreCase(mi.group(1));
                        }
                    }

                    if (!conversationId.equals(targetConv)) {
                        continue;
                    }
                    if (status == 0) {
                        continue;
                    }
                    if (listener != null && !listener.onState(status, fullyIdle)) {
                        return;
                    }
                }
            }
        } finally {
            connection = null;
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }
}
