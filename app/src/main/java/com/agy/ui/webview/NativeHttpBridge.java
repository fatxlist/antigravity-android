package com.agy.ui.webview;

import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native HTTP transport for the app UI, independent of WebView fetch/CORS.
 * Callers must use unique request IDs and decode chunk Base64 as bytes, feeding
 * a streaming TextDecoder when consuming SSE. TLS validation is never bypassed.
 * JavascriptInterface is frame-visible, so every call requires the capability
 * token injected only into the trusted top-level app document.
 */
public final class NativeHttpBridge {

    private static final int DEFAULT_TIMEOUT_MS = 60000;
    private final WebView webView;
    private final byte[] nativeBridgeToken;
    private final ExecutorService executor = newBoundedPool();

    private static ExecutorService newBoundedPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 20L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "agy-native-http");
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private final ConcurrentHashMap<String, ActiveRequest> requests = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private static final class ActiveRequest {
        final String id;
        final AtomicBoolean aborted = new AtomicBoolean(false);
        volatile HttpURLConnection connection;

        ActiveRequest(String id) {
            this.id = id;
        }

        void abort() {
            aborted.set(true);
            HttpURLConnection current = connection;
            if (current != null) {
                current.disconnect();
            }
        }
    }

    public NativeHttpBridge(WebView webView, String nativeBridgeToken) {
        this.webView = webView;
        this.nativeBridgeToken = nativeBridgeToken != null
                ? nativeBridgeToken.getBytes(StandardCharsets.UTF_8) : new byte[0];
    }

    private boolean matchesNativeBridgeToken(String token) {
        return token != null && nativeBridgeToken.length > 0
                && MessageDigest.isEqual(nativeBridgeToken, token.getBytes(StandardCharsets.UTF_8));
    }

    @JavascriptInterface
    public void startRequest(String token, String requestId, final String payloadJson) {
        if (!matchesNativeBridgeToken(token) || requestId == null || requestId.isEmpty() || closed.get()) {
            return;
        }
        final ActiveRequest request = new ActiveRequest(requestId);
        // Do not allow a duplicate ID to cross-wire two live event streams.
        if (requests.putIfAbsent(requestId, request) != null) {
            return;
        }
        // Covers shutdown racing with the insertion above.
        if (closed.get()) {
            request.abort();
            requests.remove(requestId, request);
            return;
        }
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    performRequest(request, payloadJson);
                }
            });
        } catch (RejectedExecutionException error) {
            emit(request, "error", JSONObject.quote("HTTP transport is shut down"), true);
        }
    }

    @JavascriptInterface
    public void abortRequest(String token, String requestId) {
        if (!matchesNativeBridgeToken(token) || requestId == null) {
            return;
        }
        ActiveRequest request = requests.remove(requestId);
        if (request != null) {
            request.abort();
        }
    }

    /** Native lifecycle only: cancel I/O and suppress callbacks before destroy. */
    public void shutdown() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (ActiveRequest request : requests.values()) {
            request.abort();
        }
        requests.clear();
        executor.shutdownNow();
    }

    private void performRequest(ActiveRequest request, String payloadJson) {
        HttpURLConnection connection = null;
        try {
            if (request.aborted.get() || closed.get()) {
                return;
            }
            JSONObject payload = new JSONObject(payloadJson);
            URL url = new URL(payload.getString("url"));
            String scheme = url.getProtocol();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                throw new IllegalArgumentException("Only http and https URLs are supported");
            }
            int timeoutMs = payload.optInt("timeoutMs", DEFAULT_TIMEOUT_MS);
            if (timeoutMs <= 0) {
                timeoutMs = DEFAULT_TIMEOUT_MS;
            }
            connection = (HttpURLConnection) url.openConnection();
            request.connection = connection;
            // An abort before connection publication must still prevent all I/O.
            if (request.aborted.get() || closed.get()) {
                return;
            }
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setDoInput(true);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod(payload.optString("method", "GET").toUpperCase(Locale.US));
            boolean hasUserAgent = false;
            if (payload.has("headers") && !payload.isNull("headers")) {
                JSONObject headers = payload.getJSONObject("headers");
                Iterator<String> names = headers.keys();
                while (names.hasNext()) {
                    String name = names.next();
                    connection.setRequestProperty(name, headers.getString(name));
                    if ("User-Agent".equalsIgnoreCase(name)) {
                        hasUserAgent = true;
                    }
                }
            }
            if (!hasUserAgent) {
                connection.setRequestProperty("User-Agent", "opencode/1.0.0");
            }
            if (payload.has("body") && !payload.isNull("body")) {
                byte[] body = payload.getString("body").getBytes("UTF-8");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = connection.getOutputStream()) {
                    if (request.aborted.get() || closed.get()) {
                        return;
                    }
                    output.write(body);
                }
            }
            if (request.aborted.get() || closed.get()) {
                return;
            }
            int status = connection.getResponseCode();
            String statusText = connection.getResponseMessage();
            JSONObject responseHeaders = new JSONObject();
            for (Map.Entry<String, List<String>> header : connection.getHeaderFields().entrySet()) {
                if (header.getKey() == null || header.getValue() == null) {
                    continue; // The null key is the HTTP status line, not a header.
                }
                StringBuilder value = new StringBuilder();
                for (String part : header.getValue()) {
                    if (part != null) {
                        if (value.length() > 0) value.append(", ");
                        value.append(part);
                    }
                }
                responseHeaders.put(header.getKey().toLowerCase(Locale.US), value.toString());
            }
            JSONObject opened = new JSONObject();
            opened.put("status", status);
            opened.put("statusText", statusText != null ? statusText : "");
            opened.put("headers", responseHeaders);
            emit(request, "open", opened.toString(), false);

            try (InputStream input = status >= 400
                    ? connection.getErrorStream() : connection.getInputStream()) {
                if (input != null) {
                    byte[] buffer = new byte[16384];
                    while (!request.aborted.get() && !closed.get()) {
                        int count = input.read(buffer);
                        if (count == -1) break;
                        if (count == 0) continue;
                        String chunk = Base64.encodeToString(buffer, 0, count, Base64.NO_WRAP);
                        emit(request, "chunk", JSONObject.quote(chunk), false);
                    }
                }
            }
            emit(request, "end", "null", true);
        } catch (Exception error) {
            String message = error.getMessage();
            emit(request, "error", JSONObject.quote(
                    message != null ? message : error.getClass().getSimpleName()), true);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
            request.connection = null;
            if (request.aborted.get() || closed.get()) {
                requests.remove(request.id, request);
            }
        }
    }

    private void emit(final ActiveRequest request, String type, String jsonData,
                      final boolean terminal) {
        if (request.aborted.get() || closed.get()) {
            if (terminal) requests.remove(request.id, request);
            return;
        }
        // JSON escaping also covers quotes/backslashes in IDs, headers and errors.
        // Escape JS line separators for older WebView JavaScript parsers as well.
        final String script = ("window.__agyNativeHttpEvent && window.__agyNativeHttpEvent("
                + JSONObject.quote(request.id) + "," + JSONObject.quote(type) + ","
                + jsonData + ");").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        boolean posted = webView.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!closed.get() && !request.aborted.get()) {
                        webView.evaluateJavascript(script, null);
                    }
                } finally {
                    // Keep the request abortable until its queued terminal event runs.
                    if (terminal) requests.remove(request.id, request);
                }
            }
        });
        if (!posted) {
            request.abort();
            requests.remove(request.id, request);
        }
    }
}
