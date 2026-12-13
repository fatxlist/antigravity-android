package com.agy.gateway;

import android.content.Context;
import android.system.Os;
import android.util.Log;

import com.agy.BuildConfig;
import com.agy.core.ApprovalActionReceiver;
import com.agy.core.CoreRuntimeState;
import com.agy.core.VoiceForegroundService;
import com.agy.log.CrashRecorder;
import com.agy.log.LogRingBuffer;
import com.agy.ui.webview.LocalAssetServer;
import com.agy.util.AtomicFileWriter;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.StandardSocketOptions;
import java.net.URLDecoder;
import java.nio.channels.FileChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight embedded HTTP Server listening strictly on 127.0.0.1 (default 45160, build-configurable).
 * Zero external dependencies; exposes the Android System Gateway to the Linux/agent layer.
 *
 * All /gateway* endpoints require a per-install shared secret token sent via
 * X-Agy-Gateway-Token or Authorization: Bearer <token> (stored in files/logs/gateway.token).
 */
public final class SystemGatewayServer {

    private static final String TAG = "SystemGateway";
    public static final int DEFAULT_PORT = 45160;
    public static final String TOKEN_HEADER = "x-agy-gateway-token";
    public static final String AUTH_HEADER = "authorization";
    private static final int CLIENT_SOCKET_TIMEOUT_MS = 30_000;
    private static final int KEEPALIVE_IDLE_TIMEOUT_MS = 1_500;
    private static final int KEEPALIVE_BUSY_IDLE_TIMEOUT_MS = 250;
    private static final int MAX_KEEPALIVE_REQS = 32;
    private static final ThreadLocal<byte[]> STREAM_COPY_BUF = new ThreadLocal<byte[]>() {
        @Override
        protected byte[] initialValue() {
            return new byte[32 * 1024];
        }
    };
    private static final ThreadLocal<SimpleDateFormat> HTTP_DATE_FMT = new ThreadLocal<SimpleDateFormat>() {
        @Override
        protected SimpleDateFormat initialValue() {
            SimpleDateFormat fmt = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("GMT"));
            return fmt;
        }
    };
    private static volatile int activePort = DEFAULT_PORT;
    private static volatile boolean serverRunning = false;

    private final Context context;
    private volatile int port;
    private final GatewayDispatcher dispatcher;
    private final LogRingBuffer logBuffer;
    private final LocalAssetServer staticAssetServer = new LocalAssetServer();
    private volatile File cachedWebDir;
    private volatile String cachedCanonicalWeb;
    private final ThreadPoolExecutor executorPool = createGatewayExecutor();
    private final ExecutorService executor = executorPool;
    private final String gatewayToken;
    private final AtomicInteger activeRequests = new AtomicInteger(0);

    private volatile boolean running = false;
    private ServerSocketChannel serverChannel;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public SystemGatewayServer(Context context, LogRingBuffer logBuffer) {
        this(context, logBuffer, DEFAULT_PORT);
    }

    public SystemGatewayServer(Context context, LogRingBuffer logBuffer, int port) {
        this.context = context.getApplicationContext();
        this.port = port;
        activePort = port;
        this.logBuffer = logBuffer;
        this.dispatcher = new GatewayDispatcher(this.context, logBuffer);
        this.gatewayToken = loadOrCreateToken();
    }

    public int getPort() {
        return port;
    }

    public static int getActivePort() {
        if (serverRunning) {
            return activePort;
        }
        int cached = com.agy.core.CoreIpc.getCachedGatewayPort();
        return cached > 0 ? cached : activePort;
    }

    public static boolean isServerRunning() {
        return serverRunning || com.agy.core.CoreIpc.isCachedGatewayRunning();
    }

    private File logsDir() {
        File dir = new File(context.getFilesDir(), "logs");
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "Failed to create logs dir: " + dir);
        }
        return dir;
    }

    private String loadOrCreateToken() {
        File tokenFile = new File(logsDir(), "gateway.token");
        try {
            if (tokenFile.isFile()) {
                byte[] buf = new byte[256];
                int n;
                try (FileInputStream in = new FileInputStream(tokenFile)) {
                    n = in.read(buf);
                }
                if (n > 0) {
                    String existing = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                    if (existing.length() >= 32) {
                        enforcePrivatePermissions(tokenFile);
                        return existing;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to read gateway token: " + e.getMessage());
        }

        byte[] rnd = new byte[32];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder(rnd.length * 2);
        for (byte b : rnd) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        String token = sb.toString();
        try {
            AtomicFileWriter.writePrivateText(tokenFile, token + "\n");
        } catch (Exception e) {
            Log.w(TAG, "Failed to persist gateway token: " + e.getMessage());
        }
        return token;
    }

    private static void enforcePrivatePermissions(File file) {
        try {
            Os.chmod(file.getAbsolutePath(), 0600);
        } catch (Throwable ignored) {
        }
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
    }

    public synchronized void start() {
        if (running) return;
        running = true;

        acceptThread = new Thread(() -> {
            try {
                try {
                    serverChannel = ServerSocketChannel.open();
                    serverChannel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
                    serverChannel.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50);
                    serverSocket = serverChannel.socket();
                } catch (IOException e) {
                    Log.w(TAG, "Port " + port + " in use, trying fallback " + (port + 2));
                    if (serverChannel != null) {
                        try { serverChannel.close(); } catch (Exception ignored) {}
                    }
                    port = port + 2;
                    serverChannel = ServerSocketChannel.open();
                    serverChannel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
                    serverChannel.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50);
                    serverSocket = serverChannel.socket();
                }
                activePort = port;
                serverRunning = true;
                CoreRuntimeState.notifyStateChanged();
                Log.i(TAG, "System Gateway listening on http://127.0.0.1:" + port + "/gateway");
                try {
                    File pFile = new File(logsDir(), "gateway.port");
                    AtomicFileWriter.writeText(pFile, port + "\n");
                } catch (Throwable ignored) {}

                while (running && serverChannel != null && serverChannel.isOpen()) {
                    try {
                        SocketChannel clientChannel = serverChannel.accept();
                        Socket client = clientChannel.socket();
                        client.setSoTimeout(CLIENT_SOCKET_TIMEOUT_MS);
                        try {
                            client.setTcpNoDelay(true);
                        } catch (Exception ignored) {}
                        try {
                            executor.submit(() -> handleClient(clientChannel, client));
                        } catch (RejectedExecutionException rej) {
                            closeQuietly(client);
                        }
                    } catch (Exception e) {
                        if (!running) break;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Gateway server bind failed on port " + port + ": " + e.getMessage());
            }
        }, "AgyGatewayServer");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        serverRunning = false;
        CoreRuntimeState.notifyStateChanged();
        if (serverChannel != null) {
            try {
                serverChannel.close();
            } catch (Exception ignored) {}
        }
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Exception ignored) {}
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
        dispatcher.releaseResources();
        executor.shutdownNow();
        Log.i(TAG, "System Gateway stopped.");
    }

    private static ThreadPoolExecutor createGatewayExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                6,
                16,
                10L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                new ThreadFactory() {
                    private final AtomicInteger seq = new AtomicInteger(1);

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "AgyGatewayWorker-" + seq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public void clearStaticAssetCache() {
        staticAssetServer.clearCache();
    }

    public void trimMemory(boolean critical) {
        staticAssetServer.clearCache();
        dispatcher.trimMemory(critical);
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void handleClient(SocketChannel clientChannel, Socket client) {
        byte[] lineBuf = new byte[MAX_HEADER_LINE_BYTES];
        try (Socket sock = client;
             InputStream in = new BufferedInputStream(sock.getInputStream(), 8192);
             OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 16 * 1024)) {

            for (int reqIdx = 0; reqIdx < MAX_KEEPALIVE_REQS && running; reqIdx++) {
                boolean gatewayRefHeld = false;
                try {
                    if (reqIdx > 0) {
                        boolean busy = !executorPool.getQueue().isEmpty()
                                || executorPool.getActiveCount() >= 8;
                        sock.setSoTimeout(busy ? KEEPALIVE_BUSY_IDLE_TIMEOUT_MS : KEEPALIVE_IDLE_TIMEOUT_MS);
                    }
                    String reqLine;
                    try {
                        reqLine = readHeaderLine(in, lineBuf);
                    } catch (SocketTimeoutException timeout) {
                        if (reqIdx > 0) {
                            return;
                        }
                        throw timeout;
                    }
                    if (reqIdx > 0) {
                        sock.setSoTimeout(CLIENT_SOCKET_TIMEOUT_MS);
                    }
                    if (reqLine == null) return;

                    String[] parts = reqLine.split(" ");
                    if (parts.length < 2) return;
                    String method = parts[0].toUpperCase(Locale.US);
                    String path = parts[1];

                    Map<String, String> headers = new HashMap<>();
                    int contentLength = 0;
                    int headerCount = 0;
                    String line;
                    while ((line = readHeaderLine(in, lineBuf)) != null && !line.isEmpty()) {
                        if (++headerCount > MAX_HEADER_COUNT) {
                            throw new IOException("Too many HTTP headers");
                        }
                        int colon = line.indexOf(':');
                        if (colon <= 0) continue;
                        String key = line.substring(0, colon).trim().toLowerCase(Locale.US);
                        String value = line.substring(colon + 1).trim();
                        headers.put(key, value);
                        if ("content-length".equals(key)) {
                            try {
                                contentLength = Integer.parseInt(value);
                            } catch (NumberFormatException ignored) {
                                contentLength = -1;
                            }
                        }
                    }

                    if (contentLength < 0) {
                        throw new IOException("Invalid Content-Length: " + contentLength);
                    }
                    if (contentLength > 4 * 1024 * 1024) {
                        throw new IOException("Payload too large: " + contentLength);
                    }

                    String connHeader = headers.get("connection");
                    boolean closeRequested = connHeader != null
                            && connHeader.toLowerCase(Locale.US).contains("close");
                    String httpVer = parts.length >= 3 ? parts[2] : "HTTP/1.0";
                    boolean isHttp11 = "HTTP/1.1".equalsIgnoreCase(httpVer);
                    boolean keepAliveRequested = connHeader != null
                            && connHeader.toLowerCase(Locale.US).contains("keep-alive");
                    boolean keepAlive = !closeRequested
                            && (isHttp11 || keepAliveRequested)
                            && (reqIdx + 1 < MAX_KEEPALIVE_REQS)
                            && running;

                    if ("GET".equals(method) && path.startsWith("/assets/")) {
                        serveStaticAsset(path, headers, out, clientChannel, keepAlive);
                        if (!keepAlive) {
                            return;
                        }
                        continue;
                    }

                    JSONObject responseJson = new JSONObject();
                    int statusCode = 200;
                    String statusText = "OK";

                    if (path.startsWith("/gateway")) {
                        gatewayRefHeld = isAuthorized(gatewayToken, headers);
                        if (gatewayRefHeld) {
                            com.agy.core.WakeLockHolder.getShared().acquireRef(context, "gateway");
                            activeRequests.incrementAndGet();
                            com.agy.core.CoreIdleController.getShared().onGatewayRequestStart();
                        }
                        if (!gatewayRefHeld) {
                            statusCode = 401;
                            statusText = "Unauthorized";
                            responseJson.put("ok", false);
                            responseJson.put("error", "unauthorized");
                            keepAlive = false;
                        } else if ("GET".equals(method) && (path.startsWith("/gateway/status") || path.startsWith("/gateway/health"))) {
                            responseJson = buildStatusJson();
                        } else if ("GET".equals(method) && path.startsWith("/gateway/logs")) {
                            responseJson.put("ok", true);
                            responseJson.put("logs", LogRingBuffer.toJsonArray(logBuffer.getRecent(50)));
                        } else if ("GET".equals(method) && path.startsWith("/gateway/commands")) {
                            responseJson.put("ok", true);
                            responseJson.put("commands", com.agy.log.CommandHistory.toJsonArray(dispatcher.getCommandHistory().getRecent(20)));
                        } else if ("GET".equals(method) && path.startsWith("/gateway/crash")) {
                            JSONObject crash = CrashRecorder.getLatestCrash();
                            responseJson.put("ok", true);
                            responseJson.put("crash", crash != null ? crash : JSONObject.NULL);
                        } else if ("GET".equals(method) && path.startsWith("/gateway/approval")) {
                            String id = parseQueryParam(path, "id");
                            long waitMs = parseLongQueryParam(path, "wait_ms", 0L);
                            responseJson = ApprovalActionReceiver.poll(context, id, waitMs);
                        } else if ("GET".equals(method) && path.startsWith("/gateway/voice/status")) {
                            responseJson = VoiceForegroundService.getStatusJson();
                        } else if ("POST".equals(method) && ("/gateway".equals(path) || path.startsWith("/gateway?")
                                || "/gateway/notify".equals(path) || path.startsWith("/gateway/notify?"))) {
                            String bodyStr = readBody(in, contentLength);
                            JSONObject req = !bodyStr.isEmpty() ? new JSONObject(bodyStr) : new JSONObject();
                            if (path.startsWith("/gateway/notify")) {
                                JSONObject payload = req.optJSONObject("payload");
                                responseJson = dispatcher.dispatch("notify", payload != null ? payload : req);
                            } else {
                                String cmd = req.optString("command", "");
                                JSONObject payload = req.optJSONObject("payload");
                                responseJson = dispatcher.dispatch(cmd, payload);
                            }
                        } else {
                            statusCode = 404;
                            statusText = "Not Found";
                            responseJson.put("ok", false);
                            responseJson.put("error", "not found");
                        }
                    } else {
                        statusCode = 404;
                        statusText = "Not Found";
                        responseJson.put("ok", false);
                        responseJson.put("error", "not found");
                    }

                    byte[] bytes = responseJson.toString().getBytes(StandardCharsets.UTF_8);
                    String header = "HTTP/1.1 " + statusCode + " " + statusText + "\r\n"
                            + "Content-Type: application/json; charset=utf-8\r\n"
                            + "Content-Length: " + bytes.length + "\r\n"
                            + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
                    out.write(header.getBytes(StandardCharsets.UTF_8));
                    out.write(bytes);
                    out.flush();
                    if (!keepAlive) {
                        return;
                    }
                } finally {
                    if (gatewayRefHeld) {
                        activeRequests.decrementAndGet();
                        com.agy.core.CoreIdleController.getShared().onGatewayRequestEnd();
                        com.agy.core.WakeLockHolder.getShared().releaseRef("gateway");
                    }
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "client error: " + e.getMessage());
        }
    }

    public boolean hasActiveWork() {
        return activeRequests.get() > 0 || dispatcher.hasActiveWork();
    }

    private JSONObject buildStatusJson() {
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", true);
            resp.put("status", "online");
            resp.put("gateway_port", port);
            resp.put("port", port);
            try { resp.put("app_version", BuildConfig.APP_VERSION_NAME); } catch (Throwable ignored) {}
            try { resp.put("core_version", BuildConfig.CORE_VERSION); } catch (Throwable ignored) {}
            try { resp.put("package", BuildConfig.APPLICATION_ID); } catch (Throwable ignored) {}

            JSONObject core = new JSONObject();
            boolean ready = CoreRuntimeState.serverUrl != null && !CoreRuntimeState.serverUrl.trim().isEmpty();
            core.put("ready", ready);
            core.put("restarting", CoreRuntimeState.restarting);
            core.put("service_active", CoreRuntimeState.serviceActive);
            core.put("https_port", CoreRuntimeState.httpsPort);
            core.put("ready_generation", CoreRuntimeState.readyGeneration);
            if (CoreRuntimeState.lastError != null) {
                core.put("last_error", CoreRuntimeState.lastError);
            }
            resp.put("core", core);

            File files = context.getFilesDir();
            JSONObject env = new JSONObject();
            env.put("files_dir", files.getAbsolutePath());
            env.put("usr_bash", new File(files, "usr/bin/bash").isFile());
            env.put("runtime_dir", new File(files, "runtime").isDirectory());
            env.put("web_dir", new File(files, "web").isDirectory());
            env.put("storage_free_mb", files.getUsableSpace() / (1024 * 1024));
            resp.put("env", env);

            Runtime rt = Runtime.getRuntime();
            JSONObject mem = new JSONObject();
            long max = rt.maxMemory();
            long total = rt.totalMemory();
            long free = rt.freeMemory();
            long used = total - free;
            mem.put("heap_used_mb", used / (1024 * 1024));
            mem.put("heap_max_mb", max / (1024 * 1024));
            resp.put("memory", mem);
        } catch (Exception e) {
            try { resp.put("ok", false); resp.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return resp;
    }

    /** Extracts X-Agy-Gateway-Token or Authorization: Bearer token from HTTP headers (case-insensitive keys). */
    public static String extractTokenFromHeaders(Map<String, String> headers) {
        if (headers == null) {
            return null;
        }
        String provided = getHeaderIgnoreCase(headers, TOKEN_HEADER);
        if (provided != null && !provided.trim().isEmpty()) {
            return provided.trim();
        }
        String auth = getHeaderIgnoreCase(headers, AUTH_HEADER);
        if (auth != null) {
            String prefix = "Bearer ";
            if (auth.regionMatches(true, 0, prefix, 0, prefix.length())) {
                String bearer = auth.substring(prefix.length()).trim();
                if (!bearer.isEmpty()) {
                    return bearer;
                }
            }
        }
        return null;
    }

    private static String getHeaderIgnoreCase(Map<String, String> headers, String lowerKey) {
        String direct = headers.get(lowerKey);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String k = entry.getKey();
            if (k != null && k.equalsIgnoreCase(lowerKey)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** Constant-time token validation against incoming lowercased request headers. */
    public static boolean isAuthorized(String expectedToken, Map<String, String> headers) {
        if (expectedToken == null || expectedToken.isEmpty()) {
            return false;
        }
        String provided = extractTokenFromHeaders(headers);
        if (provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expectedToken.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }

    private static String readBody(InputStream in, int contentLength) throws IOException {
        if (contentLength <= 0) return "";
        byte[] payloadBytes = new byte[contentLength];
        int read = 0;
        while (read < contentLength) {
            int r = in.read(payloadBytes, read, contentLength - read);
            if (r == -1) break;
            read += r;
        }
        if (read < contentLength) {
            throw new IOException("Unexpected EOF while reading body: expected " + contentLength + ", got " + read);
        }
        return new String(payloadBytes, StandardCharsets.UTF_8);
    }

    private static final int MAX_HEADER_LINE_BYTES = 8192;
    private static final int MAX_HEADER_COUNT = 64;

    private static String readHeaderLine(InputStream in, byte[] lineBuf) throws IOException {
        int pos = 0;
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') {
                continue;
            }
            if (b == '\n') {
                break;
            }
            if (pos >= lineBuf.length) {
                throw new IOException("HTTP header line exceeded limit of " + lineBuf.length + " bytes");
            }
            lineBuf[pos++] = (byte) b;
        }
        if (b == -1 && pos == 0) {
            return null;
        }
        return new String(lineBuf, 0, pos, StandardCharsets.UTF_8);
    }

    /** Returns the request Origin only when it matches the active loopback core HTTPS origin. */
    public static String resolveAllowedAssetOrigin(String originHeader, int coreHttpsPort) {
        if (originHeader == null || coreHttpsPort <= 0) {
            return null;
        }
        String trimmed = originHeader.trim();
        if (trimmed.equals("https://127.0.0.1:" + coreHttpsPort)
                || trimmed.equals("https://localhost:" + coreHttpsPort)) {
            return trimmed;
        }
        return null;
    }

    private static String assetCorsHeaders(Map<String, String> headers) {
        String allowed = resolveAllowedAssetOrigin(
                getHeaderIgnoreCase(headers, "origin"),
                CoreRuntimeState.httpsPort);
        if (allowed == null) {
            return "";
        }
        return "Access-Control-Allow-Origin: " + allowed + "\r\nVary: Origin\r\n";
    }

    private void serveStaticAsset(String path, Map<String, String> headers,
                                  OutputStream out, SocketChannel clientChannel,
                                  boolean keepAlive) throws IOException {
        int q = path.indexOf('?');
        String rawPath = q >= 0 ? path.substring(0, q) : path;
        String query = q >= 0 ? path.substring(q + 1) : "";
        String relPath = rawPath.substring("/assets/".length());
        File webDir = cachedWebDir;
        String canonicalWeb = cachedCanonicalWeb;
        if (webDir == null || canonicalWeb == null) {
            webDir = new File(context.getFilesDir(), "web");
            try {
                canonicalWeb = webDir.getCanonicalPath();
                if (webDir.isDirectory()) {
                    cachedWebDir = webDir;
                    cachedCanonicalWeb = canonicalWeb;
                }
            } catch (Exception ignored) {
                canonicalWeb = null;
            }
        }
        boolean forbiddenManifest = "manifest.json".equalsIgnoreCase(relPath)
                || relPath.toLowerCase(Locale.US).endsWith("/manifest.json");
        LocalAssetServer.ResolvedAsset asset = (relPath.isEmpty() || relPath.startsWith("/")
                || relPath.contains("..") || relPath.indexOf('\0') >= 0 || forbiddenManifest || canonicalWeb == null)
                ? null
                : staticAssetServer.resolveAsset(webDir, canonicalWeb, relPath);
        String cors = assetCorsHeaders(headers);
        if (asset == null) {
            byte[] nf = "Not Found".getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 404 Not Found\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + nf.length + "\r\n"
                    + cors
                    + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.UTF_8));
            out.write(nf);
            out.flush();
            return;
        }
        String etag = "\"" + asset.length + "-" + asset.lastModified + "\"";
        String inm = headers.get("if-none-match");
        String dateHdr = formatHttpDate(System.currentTimeMillis());
        if (inm != null && inm.contains(etag)) {
            String hdr = "HTTP/1.1 304 Not Modified\r\n"
                    + "ETag: " + etag + "\r\n"
                    + "Date: " + dateHdr + "\r\n"
                    + cors
                    + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return;
        }
        boolean hasVersion = query.contains("v=");
        String cacheControl = hasVersion ? "public, max-age=31536000, immutable" : "no-cache";
        String ctype = asset.encoding != null ? (asset.mime + "; charset=" + asset.encoding) : asset.mime;
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + ctype + "\r\n"
                + "Content-Length: " + asset.length + "\r\n"
                + "Cache-Control: " + cacheControl + "\r\n"
                + "ETag: " + etag + "\r\n"
                + "Last-Modified: " + formatHttpDate(asset.lastModified > 0L ? asset.lastModified : System.currentTimeMillis()) + "\r\n"
                + "Date: " + dateHdr + "\r\n"
                + cors
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        if (asset.cachedBytes != null) {
            out.write(asset.cachedBytes);
            out.flush();
        } else if (asset.streamFile != null && clientChannel != null && clientChannel.isOpen()) {
            out.flush();
            try (FileInputStream fis = new FileInputStream(asset.streamFile);
                 FileChannel fc = fis.getChannel()) {
                long pos = 0L;
                long size = fc.size();
                while (pos < size) {
                    long sent = fc.transferTo(pos, size - pos, clientChannel);
                    if (sent <= 0L) {
                        break;
                    }
                    pos += sent;
                }
            }
        } else if (asset.streamFile != null) {
            try (InputStream body = new FileInputStream(asset.streamFile)) {
                byte[] buf = STREAM_COPY_BUF.get();
                int n;
                while ((n = body.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            out.flush();
        } else {
            try (InputStream body = asset.openStream()) {
                if (body != null) {
                    byte[] buf = STREAM_COPY_BUF.get();
                    int n;
                    while ((n = body.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                }
            }
            out.flush();
        }
    }

    private static String formatHttpDate(long epochMs) {
        return HTTP_DATE_FMT.get().format(new Date(epochMs));
    }

    private static String parseQueryParam(String path, String key) {
        if (path == null || key == null) {
            return "";
        }
        int q = path.indexOf('?');
        if (q < 0 || q + 1 >= path.length()) {
            return "";
        }
        String query = path.substring(q + 1);
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                k = URLDecoder.decode(k, "UTF-8");
                if (key.equals(k)) {
                    return URLDecoder.decode(v, "UTF-8");
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    private static long parseLongQueryParam(String path, String key, long fallback) {
        String raw = parseQueryParam(path, key);
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
