package com.agy.ui.webview;

import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import com.agy.BuildConfig;
import com.agy.gateway.SystemGatewayServer;
import com.agy.util.MimeTypes;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Loopback-only HTTP proxy for embedded plugin sidecars (e.g. Swarm UI on
 * http://localhost:<port>). Chromium WebView's schemeful cross-site cookie
 * rules withhold cookies set by http://localhost iframes embedded inside the
 * https://127.0.0.1 core UI, causing sidecar gateways to return 401 for CSS,
 * JS, and API subresources. This proxy captures Set-Cookie across 200 and 3xx
 * responses per loopback port, captures `?token=` parameters, and replays
 * cookies plus `X-Sidecar-Token` on subsequent GET/HEAD requests while
 * preserving streaming SSE (text/event-stream) responses.
 */
public final class LoopbackSidecarProxy {

    private static final String TAG = "LoopbackSidecarProxy";
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 15000;
    private static final int MAX_REDIRECT_HOPS = 5;
    private static final int MAX_TRACKED_PORTS = 64;
    private static final int MAX_COOKIES_PER_PORT = 32;

    private final Object storeLock = new Object();
    private final LinkedHashMap<Integer, LinkedHashMap<String, String>> cookiesByPort =
            new LinkedHashMap<Integer, LinkedHashMap<String, String>>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, LinkedHashMap<String, String>> eldest) {
                    return size() > MAX_TRACKED_PORTS;
                }
            };
    private final LinkedHashMap<Integer, String> portTokens =
            new LinkedHashMap<Integer, String>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, String> eldest) {
                    return size() > MAX_TRACKED_PORTS;
                }
            };

    public void reset() {
        synchronized (storeLock) {
            cookiesByPort.clear();
            portTokens.clear();
        }
    }

    public WebResourceResponse intercept(WebResourceRequest request, int coreEnginePort) {
        if (request == null || request.getUrl() == null) {
            return null;
        }
        return interceptUrl(request.getUrl().toString(), request.getMethod(),
                request.getRequestHeaders(), coreEnginePort);
    }

    public WebResourceResponse interceptUrl(String rawUrl, String method,
                                            Map<String, String> reqHeaders, int coreEnginePort) {
        ProxyOutcome outcome = fetchUpstream(rawUrl, method, reqHeaders, coreEnginePort);
        if (outcome == null) {
            return null;
        }
        return new WebResourceResponse(
                outcome.mimeType,
                outcome.encoding,
                outcome.status,
                outcome.reason,
                outcome.respHeaders,
                outcome.bodyStream);
    }

    public static final class ProxyOutcome {
        public final String mimeType;
        public final String encoding;
        public final int status;
        public final String reason;
        public final Map<String, String> respHeaders;
        public final InputStream bodyStream;

        public ProxyOutcome(String mimeType, String encoding, int status, String reason,
                            Map<String, String> respHeaders, InputStream bodyStream) {
            this.mimeType = mimeType;
            this.encoding = encoding;
            this.status = status;
            this.reason = reason;
            this.respHeaders = respHeaders;
            this.bodyStream = bodyStream;
        }
    }

    public ProxyOutcome fetchUpstream(String rawUrl, String method,
                                      Map<String, String> reqHeaders, int coreEnginePort) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return null;
        }
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (!isEligibleSidecarUri(uri, coreEnginePort)) {
            return null;
        }

        final int port = uri.getPort();
        final String originalHost = uri.getHost();
        final boolean requestExpectsSse = acceptsEventStream(reqHeaders);

        URI currentUri = uri;
        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            captureQueryToken(currentUri, port);
            HttpURLConnection conn = null;
            boolean handedOffStream = false;
            try {
                URL targetUrl = toLoopbackUrl(currentUri, originalHost, port);
                conn = (HttpURLConnection) targetUrl.openConnection();
                conn.setRequestMethod(method.toUpperCase(Locale.US));
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(requestExpectsSse ? 0 : DEFAULT_READ_TIMEOUT_MS);
                conn.setUseCaches(false);

                applyRequestHeaders(conn, reqHeaders, originalHost, port);

                int status = conn.getResponseCode();
                Map<String, List<String>> respFields = conn.getHeaderFields();
                captureSetCookies(respFields, port);

                if (isRedirectStatus(status)) {
                    String location = conn.getHeaderField("Location");
                    URI nextUri = resolveSamePortRedirect(currentUri, location, port);
                    if (nextUri != null && hop < MAX_REDIRECT_HOPS) {
                        drainAndDisconnect(conn);
                        currentUri = nextUri;
                        continue;
                    }
                }

                String rawContentType = conn.getContentType();
                String mimeType = extractMimeType(rawContentType, currentUri.getRawPath());
                String encoding = extractCharset(rawContentType, mimeType);
                boolean isSse = "text/event-stream".equalsIgnoreCase(mimeType);
                if (isSse) {
                    try {
                        conn.setReadTimeout(0);
                    } catch (Exception ignored) {
                    }
                }

                Map<String, String> respHeaders = extractResponseHeaders(respFields);
                String reason = safeReasonPhrase(conn.getResponseMessage(), status);

                InputStream bodyStream;
                if ("HEAD".equalsIgnoreCase(method) || status == 204 || status == 304) {
                    drainAndDisconnect(conn);
                    bodyStream = new ByteArrayInputStream(new byte[0]);
                } else {
                    InputStream rawStream = (status >= 400) ? conn.getErrorStream() : conn.getInputStream();
                    if (rawStream == null) {
                        drainAndDisconnect(conn);
                        bodyStream = new ByteArrayInputStream(new byte[0]);
                    } else {
                        bodyStream = new DisconnectingInputStream(rawStream, conn);
                        handedOffStream = true;
                    }
                }

                return new ProxyOutcome(mimeType, encoding, status, reason, respHeaders, bodyStream);
            } catch (IOException e) {
                if (conn != null && !handedOffStream) {
                    conn.disconnect();
                }
                Log.w(TAG, "loopback proxy failed for port=" + port + " path=" + currentUri.getRawPath()
                        + ": " + e.getMessage());
                return null;
            } catch (Throwable t) {
                if (conn != null && !handedOffStream) {
                    conn.disconnect();
                }
                Log.w(TAG, "unexpected loopback proxy error for port=" + port + ": " + t.getMessage());
                return null;
            }
        }
        return null;
    }

    static boolean isEligibleSidecarUri(URI uri, int coreEnginePort) {
        if (uri == null || uri.getRawUserInfo() != null) {
            return false;
        }
        if (!"http".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        String host = uri.getHost();
        if (!"localhost".equalsIgnoreCase(host) && !"127.0.0.1".equals(host)) {
            return false;
        }
        int port = uri.getPort();
        if (port <= 0 || port > 65535) {
            return false;
        }
        if (port == coreEnginePort) {
            return false;
        }
        if (isExcludedGatewayPort(port)) {
            return false;
        }
        return true;
    }

    private static boolean isExcludedGatewayPort(int port) {
        if (port >= 45160 && port <= 45163) {
            return true;
        }
        if (port == BuildConfig.GATEWAY_PORT) {
            return true;
        }
        int activeGw = SystemGatewayServer.getActivePort();
        return activeGw > 0 && port == activeGw;
    }

    private static URL toLoopbackUrl(URI uri, String host, int port) throws IOException {
        String safeHost = "127.0.0.1".equals(host) ? "127.0.0.1" : "localhost";
        String encodedPath = uri.getRawPath();
        if (encodedPath == null || encodedPath.isEmpty()) {
            encodedPath = "/";
        }
        String encodedQuery = uri.getRawQuery();
        StringBuilder sb = new StringBuilder();
        sb.append("http://").append(safeHost).append(':').append(port).append(encodedPath);
        if (encodedQuery != null) {
            sb.append('?').append(encodedQuery);
        }
        return new URL(sb.toString());
    }

    private void captureQueryToken(URI uri, int port) {
        String token = extractSidecarTokenFromQuery(uri != null ? uri.getRawQuery() : null);
        if (token != null && !token.isEmpty()) {
            synchronized (storeLock) {
                portTokens.put(port, token);
            }
        }
    }

    public static String extractSidecarTokenFromQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        int len = rawQuery.length();
        int start = 0;
        while (start < len) {
            int amp = rawQuery.indexOf('&', start);
            int end = amp < 0 ? len : amp;
            int eq = rawQuery.indexOf('=', start);
            if (eq > start && eq < end && (eq - start) == 5 && rawQuery.regionMatches(start, "token", 0, 5)) {
                String rawVal = rawQuery.substring(eq + 1, end);
                if (rawVal.isEmpty()) {
                    return null;
                }
                try {
                    String decoded = URLDecoder.decode(rawVal, "UTF-8").trim();
                    return decoded.isEmpty() ? null : decoded;
                } catch (Exception ignored) {
                    return null;
                }
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        return null;
    }

    String getCachedTokenForPort(int port) {
        synchronized (storeLock) {
            return portTokens.get(port);
        }
    }

    public int getTrackedPortCount() {
        synchronized (storeLock) {
            return portTokens.size();
        }
    }

    private void applyRequestHeaders(HttpURLConnection conn, Map<String, String> reqHeaders,
                                     String originalHost, int port) {
        if (originalHost != null && !originalHost.isEmpty()) {
            conn.setRequestProperty("Host", originalHost + ":" + port);
        }
        boolean hasSidecarHeader = false;
        Map<String, String> merged = null;
        if (reqHeaders != null && !reqHeaders.isEmpty()) {
            for (Map.Entry<String, String> entry : reqHeaders.entrySet()) {
                String key = entry.getKey();
                String val = entry.getValue();
                if (key == null || val == null) {
                    continue;
                }
                if ("Cookie".equalsIgnoreCase(key)) {
                    if (merged == null) {
                        merged = new HashMap<>();
                    }
                    parseCookieHeaderInto(val, merged);
                    continue;
                }
                if ("Host".equalsIgnoreCase(key)
                        || "Connection".equalsIgnoreCase(key)
                        || "Accept-Encoding".equalsIgnoreCase(key)
                        || "Content-Length".equalsIgnoreCase(key)) {
                    continue;
                }
                if ("X-Sidecar-Token".equalsIgnoreCase(key)) {
                    hasSidecarHeader = true;
                }
                conn.setRequestProperty(key, val);
            }
        }
        synchronized (storeLock) {
            LinkedHashMap<String, String> stored = cookiesByPort.get(port);
            if (stored != null && !stored.isEmpty()) {
                if (merged == null) {
                    merged = new HashMap<>();
                }
                merged.putAll(stored);
            }
        }
        if (merged != null && !merged.isEmpty()) {
            StringBuilder cookieHeader = new StringBuilder();
            for (Map.Entry<String, String> entry : merged.entrySet()) {
                if (cookieHeader.length() > 0) {
                    cookieHeader.append("; ");
                }
                cookieHeader.append(entry.getKey()).append('=').append(entry.getValue());
            }
            conn.setRequestProperty("Cookie", cookieHeader.toString());
        }
        if (!hasSidecarHeader) {
            String token;
            synchronized (storeLock) {
                token = portTokens.get(port);
            }
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("X-Sidecar-Token", token);
            }
        }
    }

    private void captureSetCookies(Map<String, List<String>> headerFields, int port) {
        if (headerFields == null || headerFields.isEmpty()) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : headerFields.entrySet()) {
            if (!"Set-Cookie".equalsIgnoreCase(entry.getKey()) || entry.getValue() == null) {
                continue;
            }
            for (String rawCookie : entry.getValue()) {
                storeSetCookie(port, rawCookie);
            }
        }
    }

    private void storeSetCookie(int port, String rawSetCookie) {
        if (rawSetCookie == null || rawSetCookie.trim().isEmpty()) {
            return;
        }
        int len = rawSetCookie.length();
        int semi = rawSetCookie.indexOf(';');
        String pair = (semi < 0 ? rawSetCookie : rawSetCookie.substring(0, semi)).trim();
        int eq = pair.indexOf('=');
        if (eq <= 0) {
            return;
        }
        String name = pair.substring(0, eq).trim();
        String value = pair.substring(eq + 1).trim();
        if (name.isEmpty()) {
            return;
        }

        boolean expired = false;
        int start = semi;
        while (start >= 0 && start + 1 < len) {
            int next = rawSetCookie.indexOf(';', start + 1);
            int end = next < 0 ? len : next;
            String attr = rawSetCookie.substring(start + 1, end).trim();
            if (attr.length() >= 8 && attr.regionMatches(true, 0, "max-age=", 0, 8)) {
                try {
                    long maxAge = Long.parseLong(attr.substring(8).trim());
                    if (maxAge <= 0L) {
                        expired = true;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            start = next;
        }

        synchronized (storeLock) {
            LinkedHashMap<String, String> jar = cookiesByPort.get(port);
            if (jar == null) {
                if (expired) {
                    return;
                }
                jar = new LinkedHashMap<String, String>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                        return size() > MAX_COOKIES_PER_PORT;
                    }
                };
                cookiesByPort.put(port, jar);
            }

            if (expired) {
                jar.remove(name);
                return;
            }
            jar.put(name, value);
        }
    }

    private static void parseCookieHeaderInto(String rawCookieHeader, Map<String, String> target) {
        int len = rawCookieHeader.length();
        int start = 0;
        while (start <= len) {
            int semi = rawCookieHeader.indexOf(';', start);
            int end = semi < 0 ? len : semi;
            String trimmed = rawCookieHeader.substring(start, end).trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0) {
                String k = trimmed.substring(0, eq).trim();
                String v = trimmed.substring(eq + 1).trim();
                if (!k.isEmpty()) {
                    target.put(k, v);
                }
            }
            if (semi < 0) {
                break;
            }
            start = semi + 1;
        }
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static URI resolveSamePortRedirect(URI currentUri, String location, int port) {
        if (location == null || location.trim().isEmpty()) {
            return null;
        }
        String loc = location.trim();
        try {
            if (loc.startsWith("/")) {
                String host = currentUri.getHost() != null ? currentUri.getHost() : "localhost";
                return URI.create("http://" + host + ":" + port + loc);
            }
            URI parsed = URI.create(loc);
            if ("http".equalsIgnoreCase(parsed.getScheme())
                    && parsed.getRawUserInfo() == null
                    && parsed.getPort() == port
                    && ("localhost".equalsIgnoreCase(parsed.getHost())
                        || "127.0.0.1".equals(parsed.getHost()))) {
                return parsed;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean acceptsEventStream(Map<String, String> reqHeaders) {
        if (reqHeaders == null) {
            return false;
        }
        for (Map.Entry<String, String> entry : reqHeaders.entrySet()) {
            if ("Accept".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null
                    && entry.getValue().toLowerCase(Locale.US).contains("text/event-stream")) {
                return true;
            }
        }
        return false;
    }

    private static String extractMimeType(String rawContentType, String path) {
        if (rawContentType != null && !rawContentType.trim().isEmpty()) {
            int semi = rawContentType.indexOf(';');
            String base = (semi >= 0 ? rawContentType.substring(0, semi) : rawContentType).trim();
            if (!base.isEmpty()) {
                return base;
            }
        }
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            return MimeTypes.getMimeType(path);
        }
        return "text/html";
    }

    private static String extractCharset(String rawContentType, String mimeType) {
        if (rawContentType != null) {
            int len = rawContentType.length();
            int start = rawContentType.indexOf(';');
            while (start >= 0 && start + 1 < len) {
                int next = rawContentType.indexOf(';', start + 1);
                int end = next < 0 ? len : next;
                String part = rawContentType.substring(start + 1, end).trim();
                if (part.length() > 8 && part.regionMatches(true, 0, "charset=", 0, 8)) {
                    String cs = part.substring(8).trim();
                    if (cs.startsWith("\"") && cs.endsWith("\"") && cs.length() >= 2) {
                        cs = cs.substring(1, cs.length() - 1);
                    }
                    if (!cs.isEmpty()) {
                        return cs;
                    }
                }
                start = next;
            }
        }
        return MimeTypes.isTextMime(mimeType) || "text/event-stream".equalsIgnoreCase(mimeType)
                ? "UTF-8" : null;
    }

    private static Map<String, String> extractResponseHeaders(Map<String, List<String>> fields) {
        if (fields == null) {
            return new HashMap<>();
        }
        Map<String, String> out = new HashMap<>(fields.size() * 2);
        for (Map.Entry<String, List<String>> entry : fields.entrySet()) {
            String key = entry.getKey();
            List<String> values = entry.getValue();
            if (key == null || values == null || values.isEmpty()) {
                continue;
            }
            if ("Transfer-Encoding".equalsIgnoreCase(key)
                    || "Content-Encoding".equalsIgnoreCase(key)
                    || "Connection".equalsIgnoreCase(key)
                    || "Keep-Alive".equalsIgnoreCase(key)) {
                continue;
            }
            if (values.size() == 1) {
                out.put(key, values.get(0));
            } else {
                StringBuilder joined = new StringBuilder();
                for (int i = 0; i < values.size(); i++) {
                    if (i > 0) {
                        joined.append(", ");
                    }
                    joined.append(values.get(i));
                }
                out.put(key, joined.toString());
            }
        }
        return out;
    }

    private static String safeReasonPhrase(String upstreamMessage, int status) {
        if (upstreamMessage != null && !upstreamMessage.trim().isEmpty()) {
            return upstreamMessage.trim();
        }
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 301: return "Moved Permanently";
            case 302: return "Found";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 500: return "Internal Server Error";
            default: return "HTTP " + status;
        }
    }

    private static void drainAndDisconnect(HttpURLConnection conn) {
        if (conn == null) {
            return;
        }
        try {
            InputStream in = conn.getInputStream();
            if (in != null) {
                in.close();
            }
        } catch (Exception ignored) {
            try {
                InputStream err = conn.getErrorStream();
                if (err != null) {
                    err.close();
                }
            } catch (Exception ignored2) {
            }
        } finally {
            conn.disconnect();
        }
    }

    static final class DisconnectingInputStream extends FilterInputStream {
        private final HttpURLConnection conn;
        private boolean closed = false;
        private boolean eofReached = false;

        DisconnectingInputStream(InputStream in, HttpURLConnection conn) {
            super(in);
            this.conn = conn;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b == -1) {
                eofReached = true;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n == -1) {
                eofReached = true;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                super.close();
            } finally {
                if (!eofReached) {
                    conn.disconnect();
                }
            }
        }
    }
}
