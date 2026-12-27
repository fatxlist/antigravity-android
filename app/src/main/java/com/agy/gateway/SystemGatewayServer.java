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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight embedded non-blocking NIO HTTP Server listening strictly on 127.0.0.1 (default 45160).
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
    private static final int MAX_HEADER_LINE_BYTES = 8192;
    private static final int MAX_HEADER_COUNT = 64;
    private static final int MAX_TOTAL_HEADER_BYTES = 64 * 1024;
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final int INITIAL_IN_BUF_CAP = 16 * 1024;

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
    private final ConcurrentLinkedQueue<Runnable> pendingCallbacks = new ConcurrentLinkedQueue<>();

    private volatile boolean running = false;
    private volatile Selector selector;
    private ServerSocketChannel serverChannel;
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

        acceptThread = new Thread(this::runSelectorLoop, "AgyGatewayServer");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void runSelectorLoop() {
        Selector sel = null;
        final List<ConnectionState> connections = new ArrayList<>();
        try {
            sel = Selector.open();
            selector = sel;
            try {
                serverChannel = ServerSocketChannel.open();
                serverChannel.configureBlocking(false);
                serverChannel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
                serverChannel.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50);
            } catch (IOException e) {
                Log.w(TAG, "Port " + port + " in use, trying fallback " + (port + 2));
                if (serverChannel != null) {
                    try { serverChannel.close(); } catch (Exception ignored) {}
                }
                port = port + 2;
                serverChannel = ServerSocketChannel.open();
                serverChannel.configureBlocking(false);
                serverChannel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
                serverChannel.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50);
            }
            serverChannel.register(sel, SelectionKey.OP_ACCEPT);

            activePort = port;
            serverRunning = true;
            CoreRuntimeState.notifyStateChanged();
            Log.i(TAG, "System Gateway listening on http://127.0.0.1:" + port + "/gateway");
            try {
                File pFile = new File(logsDir(), "gateway.port");
                AtomicFileWriter.writeText(pFile, port + "\n");
            } catch (Throwable ignored) {}

            while (running && sel.isOpen() && serverChannel != null && serverChannel.isOpen()) {
                drainPendingCallbacks();
                if (pendingCallbacks.isEmpty()) {
                    long timeoutMs = computeSelectTimeoutMs(connections);
                    if (timeoutMs <= 0L) {
                        sel.select();
                    } else {
                        sel.select(timeoutMs);
                    }
                }
                if (!running) break;
                drainPendingCallbacks();

                Set<SelectionKey> selected = sel.selectedKeys();
                Iterator<SelectionKey> it = selected.iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    if (!key.isValid()) continue;
                    try {
                        if (key.isAcceptable()) {
                            handleAccept(sel, connections);
                        } else {
                            ConnectionState state = (ConnectionState) key.attachment();
                            if (state == null || state.closed) continue;
                            if (key.isReadable()) {
                                handleRead(state);
                            }
                            if (!state.closed && key.isValid() && key.isWritable()) {
                                handleWrite(state);
                            }
                        }
                    } catch (Throwable e) {
                        Object att = key.attachment();
                        if (att instanceof ConnectionState) {
                            closeConnection((ConnectionState) att);
                        }
                    }
                }

                evictTimedOutConnections(connections);
            }
        } catch (Exception e) {
            if (running) {
                Log.w(TAG, "Gateway selector loop failed on port " + port + ": " + e.getMessage());
            }
        } finally {
            for (ConnectionState st : new ArrayList<>(connections)) {
                closeConnection(st);
            }
            connections.clear();
            drainPendingCallbacks();
            if (serverChannel != null) {
                try { serverChannel.close(); } catch (Exception ignored) {}
            }
            if (sel != null) {
                try { sel.close(); } catch (Exception ignored) {}
            }
            selector = null;
        }
    }

    private void drainPendingCallbacks() {
        Runnable task;
        while ((task = pendingCallbacks.poll()) != null) {
            try {
                task.run();
            } catch (Throwable t) {
                Log.d(TAG, "callback error: " + t.getMessage());
            }
        }
    }

    private long computeSelectTimeoutMs(List<ConnectionState> connections) {
        if (connections.isEmpty()) {
            return 0L;
        }
        long now = System.currentTimeMillis();
        long minWait = 250L;
        boolean busy = isExecutorBusy();
        long kaTimeout = busy ? KEEPALIVE_BUSY_IDLE_TIMEOUT_MS : KEEPALIVE_IDLE_TIMEOUT_MS;
        for (int i = 0; i < connections.size(); i++) {
            ConnectionState st = connections.get(i);
            if (st.closed || st.processing) continue;
            long limit = (st.requestsServed > 0 && !st.headersParsed && st.inBuf.position() == 0 && st.outQueue.isEmpty() && st.outFile == null)
                    ? kaTimeout
                    : CLIENT_SOCKET_TIMEOUT_MS;
            long rem = limit - (now - st.lastActivityMs);
            if (rem < 5L) return 5L;
            if (rem < minWait) minWait = rem;
        }
        return minWait;
    }

    private void evictTimedOutConnections(List<ConnectionState> connections) {
        if (connections.isEmpty()) return;
        long now = System.currentTimeMillis();
        boolean busy = isExecutorBusy();
        long kaTimeout = busy ? KEEPALIVE_BUSY_IDLE_TIMEOUT_MS : KEEPALIVE_IDLE_TIMEOUT_MS;
        for (int i = connections.size() - 1; i >= 0; i--) {
            ConnectionState st = connections.get(i);
            if (st.closed) {
                connections.remove(i);
                continue;
            }
            if (st.processing) continue;
            boolean idleKeepAlive = st.requestsServed > 0
                    && !st.headersParsed
                    && st.inBuf.position() == 0
                    && st.outQueue.isEmpty()
                    && st.outFile == null;
            long limit = idleKeepAlive ? kaTimeout : CLIENT_SOCKET_TIMEOUT_MS;
            if (now - st.lastActivityMs >= limit) {
                closeConnection(st);
                connections.remove(i);
            }
        }
    }

    private boolean isExecutorBusy() {
        return !executorPool.getQueue().isEmpty() || executorPool.getActiveCount() >= 8;
    }

    private void handleAccept(Selector sel, List<ConnectionState> connections) throws IOException {
        for (int i = 0; i < 16; i++) {
            SocketChannel client = serverChannel.accept();
            if (client == null) break;
            try {
                client.configureBlocking(false);
                try {
                    client.setOption(StandardSocketOptions.TCP_NODELAY, true);
                } catch (Exception ignored) {}
                SelectionKey key = client.register(sel, SelectionKey.OP_READ);
                ConnectionState st = new ConnectionState(client, key, System.currentTimeMillis());
                key.attach(st);
                connections.add(st);
            } catch (IOException e) {
                try { client.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void handleRead(ConnectionState st) {
        try {
            if (st.inBuf.remaining() == 0) {
                growInBuffer(st, st.inBuf.capacity() * 2);
            }
            int read = st.ch.read(st.inBuf);
            if (read < 0) {
                closeConnection(st);
                return;
            }
            if (read > 0) {
                st.lastActivityMs = System.currentTimeMillis();
            }
            tryAdvanceRequest(st);
        } catch (IOException e) {
            closeConnection(st);
        }
    }

    private void tryAdvanceRequest(ConnectionState st) {
        if (st.closed || st.processing || !st.outQueue.isEmpty() || st.outFile != null) {
            return;
        }
        try {
            if (!st.headersParsed) {
                int pos = st.inBuf.position();
                if (pos == 0) return;
                int[] boundary = findHeaderBoundary(st.inBuf, pos);
                if (boundary == null) {
                    if (pos > MAX_TOTAL_HEADER_BYTES) {
                        sendImmediateErrorAndClose(st, 431, "Request Header Fields Too Large", "headers too large");
                    }
                    return;
                }
                int headerEnd = boundary[0];
                int delimLen = boundary[1];
                byte[] rawHdr = new byte[headerEnd];
                byte[] backing = st.inBuf.array();
                System.arraycopy(backing, 0, rawHdr, 0, headerEnd);

                // Compact remaining bytes (request body / pipelined data) to offset 0.
                int remStart = headerEnd + delimLen;
                int remLen = pos - remStart;
                if (remLen > 0) {
                    System.arraycopy(backing, remStart, backing, 0, remLen);
                }
                st.inBuf.position(remLen);

                String headerText = new String(rawHdr, StandardCharsets.UTF_8);
                String[] rawLines = headerText.split("\n", -1);
                if (rawLines.length == 0) {
                    closeConnection(st);
                    return;
                }
                String reqLineStr = stripTrailingCr(rawLines[0]);
                RequestLine rl = parseRequestLine(reqLineStr);
                if (rl == null) {
                    closeConnection(st);
                    return;
                }
                if (reqLineStr.getBytes(StandardCharsets.UTF_8).length > MAX_HEADER_LINE_BYTES) {
                    sendImmediateErrorAndClose(st, 400, "Bad Request", "request line too long");
                    return;
                }
                List<String> hdrLines = new ArrayList<>(Math.max(0, rawLines.length - 1));
                for (int i = 1; i < rawLines.length; i++) {
                    String line = stripTrailingCr(rawLines[i]);
                    if (line.isEmpty()) continue;
                    if (line.getBytes(StandardCharsets.UTF_8).length > MAX_HEADER_LINE_BYTES) {
                        sendImmediateErrorAndClose(st, 431, "Request Header Fields Too Large", "header line too long");
                        return;
                    }
                    hdrLines.add(line);
                }
                Map<String, String> parsedHeaders = parseHeaders(hdrLines);

                int contentLen = 0;
                String clVal = parsedHeaders.get("content-length");
                if (clVal != null) {
                    try {
                        contentLen = Integer.parseInt(clVal.trim());
                    } catch (NumberFormatException ignored) {
                        contentLen = -1;
                    }
                }
                if (contentLen < 0) {
                    sendImmediateErrorAndClose(st, 400, "Bad Request", "invalid content-length");
                    return;
                }
                if (contentLen > MAX_BODY_BYTES) {
                    sendImmediateErrorAndClose(st, 413, "Payload Too Large", "payload too large");
                    return;
                }
                st.reqLine = rl;
                st.headers = parsedHeaders;
                st.contentLength = contentLen;
                st.headersParsed = true;
                if (contentLen > st.inBuf.capacity()) {
                    growInBuffer(st, contentLen);
                }
            }

            if (st.headersParsed && st.inBuf.position() >= st.contentLength) {
                byte[] bodyBytes;
                if (st.contentLength > 0) {
                    bodyBytes = new byte[st.contentLength];
                    byte[] backing = st.inBuf.array();
                    System.arraycopy(backing, 0, bodyBytes, 0, st.contentLength);
                    int remLen = st.inBuf.position() - st.contentLength;
                    if (remLen > 0) {
                        System.arraycopy(backing, st.contentLength, backing, 0, remLen);
                    }
                    st.inBuf.position(remLen);
                } else {
                    bodyBytes = new byte[0];
                }

                RequestLine rl = st.reqLine;
                Map<String, String> headers = st.headers;
                boolean keepAlive = isKeepAlive(rl.version, headers)
                        && (st.requestsServed + 1 < MAX_KEEPALIVE_REQS)
                        && running;

                if (rl.path.startsWith("/gateway") && isAuthorized(gatewayToken, headers)) {
                    acquireGatewayRef(st);
                }
                st.processing = true;
                if (st.key.isValid()) {
                    st.key.interestOps(0);
                }
                try {
                    executor.submit(() -> {
                        ResponsePayload payload = buildResponsePayload(rl, headers, bodyBytes, keepAlive);
                        pendingCallbacks.add(() -> onResponseReady(st, payload));
                        Selector s = selector;
                        if (s != null) {
                            s.wakeup();
                        }
                    });
                } catch (RejectedExecutionException rej) {
                    st.processing = false;
                    releaseGatewayRef(st);
                    closeConnection(st);
                }
            }
        } catch (IOException e) {
            closeConnection(st);
        }
    }

    private void onResponseReady(ConnectionState st, ResponsePayload payload) {
        st.processing = false;
        if (st.closed || !running || !st.key.isValid()) {
            payload.closeQuietly();
            releaseGatewayRef(st);
            return;
        }
        st.keepAlive = payload.keepAlive;
        if (payload.headerBuf != null && payload.headerBuf.hasRemaining()) {
            st.outQueue.add(payload.headerBuf);
        }
        if (payload.bodyBuf != null && payload.bodyBuf.hasRemaining()) {
            st.outQueue.add(payload.bodyBuf);
        }
        if (payload.streamFileChannel != null) {
            st.outFileStream = payload.streamFis;
            st.outFile = payload.streamFileChannel;
            st.outFilePos = 0L;
            st.outFileRemaining = payload.streamLength;
        }
        st.lastActivityMs = System.currentTimeMillis();
        flushAndMaybeFinishWrite(st);
    }

    private void handleWrite(ConnectionState st) {
        st.lastActivityMs = System.currentTimeMillis();
        flushAndMaybeFinishWrite(st);
    }

    private void flushAndMaybeFinishWrite(ConnectionState st) {
        try {
            while (!st.outQueue.isEmpty()) {
                ByteBuffer buf = st.outQueue.peek();
                int written = st.ch.write(buf);
                if (!buf.hasRemaining()) {
                    st.outQueue.poll();
                } else if (written == 0) {
                    st.key.interestOps(SelectionKey.OP_WRITE);
                    return;
                }
            }
            if (st.outFile != null) {
                while (st.outFileRemaining > 0L) {
                    long sent = st.outFile.transferTo(st.outFilePos, st.outFileRemaining, st.ch);
                    if (sent > 0L) {
                        st.outFilePos += sent;
                        st.outFileRemaining -= sent;
                    } else {
                        if (st.outFilePos >= st.outFile.size()) {
                            st.outFileRemaining = 0L;
                            break;
                        }
                        st.key.interestOps(SelectionKey.OP_WRITE);
                        return;
                    }
                }
                closeOutFile(st);
            }
            finishResponse(st);
        } catch (IOException e) {
            closeConnection(st);
        }
    }

    private void finishResponse(ConnectionState st) {
        releaseGatewayRef(st);
        st.requestsServed++;
        st.headersParsed = false;
        st.reqLine = null;
        st.headers = null;
        st.contentLength = 0;

        if (!st.keepAlive || st.requestsServed >= MAX_KEEPALIVE_REQS || !running) {
            closeConnection(st);
            return;
        }
        if (st.inBuf.capacity() > 64 * 1024 && st.inBuf.position() <= INITIAL_IN_BUF_CAP) {
            ByteBuffer compact = ByteBuffer.allocate(INITIAL_IN_BUF_CAP);
            int rem = st.inBuf.position();
            if (rem > 0) {
                compact.put(st.inBuf.array(), 0, rem);
            }
            st.inBuf = compact;
        }
        st.lastActivityMs = System.currentTimeMillis();
        if (st.key.isValid()) {
            st.key.interestOps(SelectionKey.OP_READ);
        }
        if (st.inBuf.position() > 0) {
            tryAdvanceRequest(st);
        }
    }

    private void sendImmediateErrorAndClose(ConnectionState st, int statusCode, String statusText, String errMsg) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", false);
            obj.put("error", errMsg);
        } catch (Throwable ignored) {}
        byte[] body = obj.toString().getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + statusCode + " " + statusText + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        st.keepAlive = false;
        st.outQueue.clear();
        st.outQueue.add(ByteBuffer.wrap(hdr.getBytes(StandardCharsets.UTF_8)));
        st.outQueue.add(ByteBuffer.wrap(body));
        flushAndMaybeFinishWrite(st);
    }

    private ResponsePayload buildResponsePayload(RequestLine rl, Map<String, String> headers,
                                                 byte[] bodyBytes, boolean keepAlive) {
        if ("GET".equals(rl.method) && rl.path.startsWith("/assets/")) {
            return buildStaticAssetPayload(rl.path, headers, keepAlive);
        }

        JSONObject responseJson = new JSONObject();
        int statusCode = 200;
        String statusText = "OK";
        boolean respKeepAlive = keepAlive;

        try {
            if (rl.path.startsWith("/gateway")) {
                if (!isAuthorized(gatewayToken, headers)) {
                    statusCode = 401;
                    statusText = "Unauthorized";
                    responseJson.put("ok", false);
                    responseJson.put("error", "unauthorized");
                    respKeepAlive = false;
                } else if ("GET".equals(rl.method) && (rl.path.startsWith("/gateway/status") || rl.path.startsWith("/gateway/health"))) {
                    responseJson = buildStatusJson();
                } else if ("GET".equals(rl.method) && rl.path.startsWith("/gateway/logs")) {
                    responseJson.put("ok", true);
                    responseJson.put("logs", LogRingBuffer.toJsonArray(logBuffer.getRecent(50)));
                } else if ("GET".equals(rl.method) && rl.path.startsWith("/gateway/commands")) {
                    responseJson.put("ok", true);
                    responseJson.put("commands", com.agy.log.CommandHistory.toJsonArray(dispatcher.getCommandHistory().getRecent(20)));
                } else if ("GET".equals(rl.method) && rl.path.startsWith("/gateway/crash")) {
                    JSONObject crash = CrashRecorder.getLatestCrash();
                    responseJson.put("ok", true);
                    responseJson.put("crash", crash != null ? crash : JSONObject.NULL);
                } else if ("GET".equals(rl.method) && rl.path.startsWith("/gateway/approval")) {
                    String id = parseQueryParam(rl.path, "id");
                    long waitMs = parseLongQueryParam(rl.path, "wait_ms", 0L);
                    responseJson = ApprovalActionReceiver.poll(context, id, waitMs);
                } else if ("GET".equals(rl.method) && rl.path.startsWith("/gateway/voice/status")) {
                    responseJson = VoiceForegroundService.getStatusJson();
                } else if ("POST".equals(rl.method) && ("/gateway".equals(rl.path) || rl.path.startsWith("/gateway?")
                        || "/gateway/notify".equals(rl.path) || rl.path.startsWith("/gateway/notify?"))) {
                    String bodyStr = bodyBytes.length > 0 ? new String(bodyBytes, StandardCharsets.UTF_8) : "";
                    JSONObject req = !bodyStr.isEmpty() ? new JSONObject(bodyStr) : new JSONObject();
                    if (rl.path.startsWith("/gateway/notify")) {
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
        } catch (Throwable t) {
            statusCode = 500;
            statusText = "Internal Server Error";
            try {
                responseJson = new JSONObject();
                responseJson.put("ok", false);
                responseJson.put("error", t.getMessage() != null ? t.getMessage() : "internal error");
            } catch (Throwable ignored) {}
        }

        byte[] bytes = responseJson.toString().getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + statusCode + " " + statusText + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: " + (respKeepAlive ? "keep-alive" : "close") + "\r\n\r\n";
        return ResponsePayload.buffered(
                ByteBuffer.wrap(header.getBytes(StandardCharsets.UTF_8)),
                ByteBuffer.wrap(bytes),
                respKeepAlive);
    }

    private ResponsePayload buildStaticAssetPayload(String path, Map<String, String> headers, boolean keepAlive) {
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
                || (relPath.length() >= 14 && relPath.regionMatches(true, relPath.length() - 14, "/manifest.json", 0, 14));
        boolean hasVersion = com.agy.ui.webview.LocalAssetServer.hasVersionQueryParam(query);
        LocalAssetServer.ResolvedAsset asset = (relPath.isEmpty() || relPath.startsWith("/")
                || relPath.contains("..") || relPath.indexOf('\0') >= 0 || forbiddenManifest || canonicalWeb == null)
                ? null
                : staticAssetServer.resolveAsset(webDir, canonicalWeb, relPath, hasVersion);
        String cors = assetCorsHeaders(headers);
        if (asset == null) {
            byte[] nf = "Not Found".getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 404 Not Found\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + nf.length + "\r\n"
                    + cors
                    + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
            return ResponsePayload.buffered(
                    ByteBuffer.wrap(hdr.getBytes(StandardCharsets.UTF_8)),
                    ByteBuffer.wrap(nf),
                    keepAlive);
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
            return ResponsePayload.buffered(
                    ByteBuffer.wrap(hdr.getBytes(StandardCharsets.UTF_8)),
                    null,
                    keepAlive);
        }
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
        ByteBuffer hdrBuf = ByteBuffer.wrap(hdr.getBytes(StandardCharsets.UTF_8));
        if (asset.cachedBytes != null) {
            return ResponsePayload.buffered(hdrBuf, ByteBuffer.wrap(asset.cachedBytes), keepAlive);
        }
        if (asset.streamFile != null) {
            try {
                FileInputStream fis = new FileInputStream(asset.streamFile);
                FileChannel fc = fis.getChannel();
                return ResponsePayload.streamFile(hdrBuf, fis, fc, asset.length, keepAlive);
            } catch (IOException e) {
                byte[] err = "Read Error".getBytes(StandardCharsets.UTF_8);
                String errHdr = "HTTP/1.1 500 Internal Server Error\r\nContent-Length: " + err.length + "\r\nConnection: close\r\n\r\n";
                return ResponsePayload.buffered(
                        ByteBuffer.wrap(errHdr.getBytes(StandardCharsets.UTF_8)),
                        ByteBuffer.wrap(err),
                        false);
            }
        }
        int initialCapacity = asset.length > 0 ? (int) Math.min(asset.length, 64L * 1024L) : 4096;
        ByteArrayOutputStream baos = new ByteArrayOutputStream(initialCapacity);
        try (InputStream body = asset.openStream()) {
            if (body != null) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = body.read(buf)) != -1) {
                    baos.write(buf, 0, n);
                }
            }
        } catch (IOException ignored) {}
        return ResponsePayload.buffered(hdrBuf, ByteBuffer.wrap(baos.toByteArray()), keepAlive);
    }

    private void acquireGatewayRef(ConnectionState st) {
        if (!st.gatewayRefHeld) {
            st.gatewayRefHeld = true;
            com.agy.core.WakeLockHolder.getShared().acquireRef(context, "gateway");
            activeRequests.incrementAndGet();
            com.agy.core.CoreIdleController.getShared().onGatewayRequestStart();
        }
    }

    private void releaseGatewayRef(ConnectionState st) {
        if (st.gatewayRefHeld) {
            st.gatewayRefHeld = false;
            activeRequests.decrementAndGet();
            com.agy.core.CoreIdleController.getShared().onGatewayRequestEnd();
            com.agy.core.WakeLockHolder.getShared().releaseRef("gateway");
        }
    }

    private void closeConnection(ConnectionState st) {
        if (st.closed) return;
        st.closed = true;
        releaseGatewayRef(st);
        closeOutFile(st);
        st.outQueue.clear();
        try { st.key.cancel(); } catch (Throwable ignored) {}
        try { st.ch.close(); } catch (Throwable ignored) {}
    }

    private static void closeOutFile(ConnectionState st) {
        if (st.outFile != null) {
            try { st.outFile.close(); } catch (Throwable ignored) {}
            st.outFile = null;
        }
        if (st.outFileStream != null) {
            try { st.outFileStream.close(); } catch (Throwable ignored) {}
            st.outFileStream = null;
        }
        st.outFilePos = 0L;
        st.outFileRemaining = 0L;
    }

    private static void growInBuffer(ConnectionState st, int targetCap) throws IOException {
        int maxAllowed = MAX_BODY_BYTES + MAX_TOTAL_HEADER_BYTES;
        if (st.inBuf.capacity() >= maxAllowed) {
            throw new IOException("Input buffer limit exceeded");
        }
        int newCap = Math.min(maxAllowed, Math.max(targetCap, st.inBuf.capacity() * 2));
        ByteBuffer next = ByteBuffer.allocate(newCap);
        int pos = st.inBuf.position();
        if (pos > 0) {
            next.put(st.inBuf.array(), 0, pos);
        }
        st.inBuf = next;
    }

    private static int[] findHeaderBoundary(ByteBuffer buf, int len) {
        byte[] arr = buf.array();
        for (int i = 0; i < len; i++) {
            if (arr[i] == '\n') {
                if (i + 1 < len && arr[i + 1] == '\n') {
                    return new int[]{i + 1, 1};
                }
                if (i + 2 < len && arr[i + 1] == '\r' && arr[i + 2] == '\n') {
                    return new int[]{i + 1, 2};
                }
            }
        }
        return null;
    }

    private static String stripTrailingCr(String s) {
        int n = s.length();
        return (n > 0 && s.charAt(n - 1) == '\r') ? s.substring(0, n - 1) : s;
    }

    public synchronized void stop() {
        running = false;
        serverRunning = false;
        CoreRuntimeState.notifyStateChanged();
        Selector s = selector;
        if (s != null) {
            try { s.wakeup(); } catch (Exception ignored) {}
        }
        if (serverChannel != null) {
            try { serverChannel.close(); } catch (Exception ignored) {}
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

    public boolean hasActiveWork() {
        return activeRequests.get() > 0 || dispatcher.hasActiveWork();
    }

    public static final class RequestLine {
        public final String method;
        public final String path;
        public final String version;

        public RequestLine(String method, String path, String version) {
            this.method = method;
            this.path = path;
            this.version = version;
        }
    }

    public static RequestLine parseRequestLine(String reqLine) {
        if (reqLine == null || reqLine.isEmpty()) return null;
        int sp1 = reqLine.indexOf(' ');
        if (sp1 <= 0 || sp1 + 1 >= reqLine.length()) return null;
        String method = reqLine.substring(0, sp1).toUpperCase(Locale.US);
        int sp2 = reqLine.indexOf(' ', sp1 + 1);
        String path = sp2 > sp1 ? reqLine.substring(sp1 + 1, sp2) : reqLine.substring(sp1 + 1);
        if (path.isEmpty()) return null;
        String version = sp2 > sp1 ? reqLine.substring(sp2 + 1).trim() : "";
        return new RequestLine(method, path, version);
    }

    public static Map<String, String> parseHeaders(List<String> lines) throws IOException {
        Map<String, String> headers = new HashMap<>();
        if (lines == null) return headers;
        if (lines.size() > MAX_HEADER_COUNT) {
            throw new IOException("Too many HTTP headers");
        }
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line == null || line.isEmpty()) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String key = line.substring(0, colon).trim().toLowerCase(Locale.US);
            String value = line.substring(colon + 1).trim();
            headers.put(key, value);
        }
        return headers;
    }

    public static boolean isKeepAlive(String httpVersion, Map<String, String> headers) {
        String connHeader = headers != null ? getHeaderIgnoreCase(headers, "connection") : null;
        String connLower = connHeader != null ? connHeader.toLowerCase(Locale.US) : null;
        boolean closeRequested = connLower != null && connLower.contains("close");
        boolean isHttp11 = httpVersion != null && "HTTP/1.1".equalsIgnoreCase(httpVersion.trim());
        boolean keepAliveRequested = connLower != null && connLower.contains("keep-alive");
        return !closeRequested && (isHttp11 || keepAliveRequested);
    }

    private static final class ConnectionState {
        final SocketChannel ch;
        final SelectionKey key;
        ByteBuffer inBuf = ByteBuffer.allocate(INITIAL_IN_BUF_CAP);
        boolean headersParsed = false;
        RequestLine reqLine;
        Map<String, String> headers;
        int contentLength = 0;
        boolean processing = false;
        boolean gatewayRefHeld = false;
        final ArrayDeque<ByteBuffer> outQueue = new ArrayDeque<>();
        FileInputStream outFileStream;
        FileChannel outFile;
        long outFilePos = 0L;
        long outFileRemaining = 0L;
        boolean keepAlive = false;
        int requestsServed = 0;
        long lastActivityMs;
        boolean closed = false;

        ConnectionState(SocketChannel ch, SelectionKey key, long nowMs) {
            this.ch = ch;
            this.key = key;
            this.lastActivityMs = nowMs;
        }
    }

    private static final class ResponsePayload {
        final ByteBuffer headerBuf;
        final ByteBuffer bodyBuf;
        final FileInputStream streamFis;
        final FileChannel streamFileChannel;
        final long streamLength;
        final boolean keepAlive;

        private ResponsePayload(ByteBuffer headerBuf, ByteBuffer bodyBuf,
                                FileInputStream streamFis, FileChannel streamFileChannel,
                                long streamLength, boolean keepAlive) {
            this.headerBuf = headerBuf;
            this.bodyBuf = bodyBuf;
            this.streamFis = streamFis;
            this.streamFileChannel = streamFileChannel;
            this.streamLength = streamLength;
            this.keepAlive = keepAlive;
        }

        static ResponsePayload buffered(ByteBuffer hdr, ByteBuffer body, boolean keepAlive) {
            return new ResponsePayload(hdr, body, null, null, 0L, keepAlive);
        }

        static ResponsePayload streamFile(ByteBuffer hdr, FileInputStream fis, FileChannel fc,
                                          long length, boolean keepAlive) {
            return new ResponsePayload(hdr, null, fis, fc, length, keepAlive);
        }

        void closeQuietly() {
            if (streamFileChannel != null) {
                try { streamFileChannel.close(); } catch (Throwable ignored) {}
            }
            if (streamFis != null) {
                try { streamFis.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static final long ENV_STATUS_CACHE_TTL_MS = 1000L;
    private volatile JSONObject cachedEnvJson;
    private volatile long cachedEnvAtMs = 0L;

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

            long nowMs = System.currentTimeMillis();
            JSONObject env = cachedEnvJson;
            if (env == null || (nowMs - cachedEnvAtMs) >= ENV_STATUS_CACHE_TTL_MS) {
                File files = context.getFilesDir();
                JSONObject freshEnv = new JSONObject();
                freshEnv.put("files_dir", files.getAbsolutePath());
                freshEnv.put("usr_bash", new File(files, "usr/bin/bash").isFile());
                freshEnv.put("runtime_dir", new File(files, "runtime").isDirectory());
                freshEnv.put("web_dir", new File(files, "web").isDirectory());
                freshEnv.put("storage_free_mb", files.getUsableSpace() / (1024 * 1024));
                cachedEnvJson = freshEnv;
                cachedEnvAtMs = nowMs;
                env = freshEnv;
            }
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

    private static volatile long httpDateSec = -1L;
    private static volatile String httpDateStr = "";

    private static String formatHttpDate(long epochMs) {
        long sec = epochMs / 1000L;
        if (sec == httpDateSec) return httpDateStr;
        String s = HTTP_DATE_FMT.get().format(new Date(epochMs));
        httpDateSec = sec;
        httpDateStr = s;
        return s;
    }

    private static String parseQueryParam(String path, String key) {
        if (path == null || key == null) {
            return "";
        }
        int q = path.indexOf('?');
        if (q < 0 || q + 1 >= path.length()) {
            return "";
        }
        int len = path.length();
        int start = q + 1;
        while (start <= len) {
            int amp = path.indexOf('&', start);
            int end = amp < 0 ? len : amp;
            int eq = path.indexOf('=', start);
            int keyEnd = (eq >= start && eq < end) ? eq : end;
            String rawKey = path.substring(start, keyEnd);
            boolean matched;
            if (rawKey.indexOf('%') < 0 && rawKey.indexOf('+') < 0) {
                matched = key.equals(rawKey);
            } else {
                try {
                    matched = key.equals(URLDecoder.decode(rawKey, "UTF-8"));
                } catch (Exception ignored) {
                    matched = false;
                }
            }
            if (matched) {
                if (eq < start || eq >= end) {
                    return "";
                }
                String rawVal = path.substring(eq + 1, end);
                if (rawVal.indexOf('%') < 0 && rawVal.indexOf('+') < 0) {
                    return rawVal;
                }
                try {
                    return URLDecoder.decode(rawVal, "UTF-8");
                } catch (Exception ignored) {
                }
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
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
