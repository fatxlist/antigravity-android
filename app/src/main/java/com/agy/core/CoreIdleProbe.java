package com.agy.core;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.HttpsURLConnection;

/**
 * Off-thread pinned-TLS ConnectRPC check against {@code GetAllCascadeTrajectories}
 * so background/daemon/subagent turns invisible to {@link NativeAgentStateObserver}
 * still block idle shutdown. Fails closed ({@code true}) on any error.
 */
public final class CoreIdleProbe {

    private static final String TAG = "CoreIdleProbe";
    private static final String METHOD =
            "/exa.language_server_pb.LanguageServerService/GetAllCascadeTrajectories";
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    private CoreIdleProbe() {
    }

    public static boolean hasActiveTrajectories(Context context) {
        if (context == null || CoreRuntimeState.serverUrl == null || CoreRuntimeState.restarting) {
            return true;
        }
        int port = CoreRuntimeState.httpsPort;
        String csrf = CoreRuntimeState.csrfToken;
        if (port < 1 || port > 65535 || csrf == null || csrf.isEmpty()) {
            return true;
        }

        HttpsURLConnection conn = null;
        try {
            URL url = new URL("https", "127.0.0.1", port, METHOD);
            conn = (HttpsURLConnection) url.openConnection();
            CoreReadyProbe.configurePinnedLoopbackTls(context, conn);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(3000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Connect-Protocol-Version", "1");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("x-codeium-csrf-token", csrf);
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write("{}".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }

            int http = conn.getResponseCode();
            if (http != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "GetAllCascadeTrajectories HTTP " + http + "; failing closed");
                return true;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            try (InputStream in = conn.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_RESPONSE_BYTES) {
                        Log.w(TAG, "GetAllCascadeTrajectories exceeded max size; failing closed");
                        return true;
                    }
                    baos.write(buf, 0, n);
                }
            }
            return CoreIdlePolicy.hasActiveTrajectoriesJson(
                    new String(baos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "GetAllCascadeTrajectories probe failed; failing closed: " + t.getMessage());
            return true;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
