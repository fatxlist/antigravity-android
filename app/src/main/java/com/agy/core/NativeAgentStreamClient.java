package com.agy.core;

import android.content.Context;

import com.agy.bridge.AgentTaskTracker;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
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
    private static final int MAX_END_STREAM_BYTES = 64 * 1024;
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    public static final class ParsedUpdate {
        public final String conversationId;
        public final int status;
        public final boolean fullyIdle;

        ParsedUpdate(String conversationId, int status, boolean fullyIdle) {
            this.conversationId = conversationId;
            this.status = status;
            this.fullyIdle = fullyIdle;
        }
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream delegate;
        private long remaining;

        BoundedInputStream(InputStream delegate, long limit) {
            this.delegate = delegate;
            this.remaining = limit;
        }

        long remaining() {
            return remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = delegate.read();
            if (b == -1) throw new EOFException("Truncated Connect frame");
            remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n == -1) throw new EOFException("Truncated Connect frame");
            remaining -= n;
            return n;
        }
    }

    private static final class JsonStreamScanner {
        private final Reader reader;
        private final char[] buf = new char[4096];
        private int pos = 0;
        private int len = 0;
        private boolean hasPushback = false;
        private int pushback = -1;

        JsonStreamScanner(InputStream in) {
            this.reader = new InputStreamReader(in, StandardCharsets.UTF_8);
        }

        private int nextChar() throws IOException {
            if (hasPushback) {
                hasPushback = false;
                return pushback;
            }
            if (pos >= len) {
                pos = 0;
                len = reader.read(buf, 0, buf.length);
                if (len <= 0) return -1;
            }
            return buf[pos++];
        }

        private void unread(int c) {
            pushback = c;
            hasPushback = true;
        }

        private int nextNonWs() throws IOException {
            int c;
            while ((c = nextChar()) != -1) {
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t') return c;
            }
            return -1;
        }

        private String readString(int maxKeep) throws IOException {
            StringBuilder sb = maxKeep > 0 ? new StringBuilder() : null;
            int c;
            while ((c = nextChar()) != -1) {
                if (c == '"') {
                    return sb != null ? sb.toString() : "";
                }
                if (c == '\\') {
                    int esc = nextChar();
                    if (esc == -1) break;
                    int out;
                    switch (esc) {
                        case '"': case '\\': case '/': out = esc; break;
                        case 'b': out = '\b'; break;
                        case 'f': out = '\f'; break;
                        case 'n': out = '\n'; break;
                        case 'r': out = '\r'; break;
                        case 't': out = '\t'; break;
                        case 'u':
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                int h = nextChar();
                                if (h == -1) break;
                                int d = Character.digit(h, 16);
                                code = (code << 4) | (d >= 0 ? d : 0);
                            }
                            out = code;
                            break;
                        default: out = esc; break;
                    }
                    if (sb != null && sb.length() < maxKeep) sb.append((char) out);
                } else if (sb != null && sb.length() < maxKeep) {
                    sb.append((char) c);
                }
            }
            return sb != null ? sb.toString() : "";
        }

        private String readPrimitive(int first) throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append((char) first);
            int c;
            while ((c = nextChar()) != -1) {
                if (c == ',' || c == '}' || c == ']' || c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                    unread(c);
                    break;
                }
                if (sb.length() < 64) sb.append((char) c);
            }
            return sb.toString();
        }

        private void skipValue(int first) throws IOException {
            if (first == '"') {
                readString(0);
                return;
            }
            if (first != '{' && first != '[') {
                readPrimitive(first);
                return;
            }
            int depth = 1;
            boolean inStr = false;
            int c;
            while (depth > 0 && (c = nextChar()) != -1) {
                if (inStr) {
                    if (c == '\\') {
                        nextChar();
                    } else if (c == '"') {
                        inStr = false;
                    }
                } else if (c == '"') {
                    inStr = true;
                } else if (c == '{' || c == '[') {
                    depth++;
                } else if (c == '}' || c == ']') {
                    depth--;
                }
            }
        }

        ParsedUpdate parse() throws IOException {
            int first = nextNonWs();
            if (first != '{') return new ParsedUpdate("", 0, false);
            String rootConv = "", updConv = "";
            int rootStatus = 0, updStatus = 0;
            boolean rootIdle = false, updIdle = false;
            boolean hasUpdate = false;

            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("update".equals(key) && valCh == '{') {
                    hasUpdate = true;
                    while (true) {
                        int uc = nextNonWs();
                        if (uc == -1 || uc == '}') break;
                        if (uc == ',') continue;
                        if (uc != '"') break;
                        String ukey = readString(64);
                        if (nextNonWs() != ':') break;
                        int uval = nextNonWs();
                        if (uval == -1) break;
                        if ("conversationId".equals(ukey) && uval == '"') {
                            updConv = readString(128);
                        } else if ("status".equals(ukey)) {
                            updStatus = parseStatus(uval == '"' ? readString(64) : readPrimitive(uval));
                        } else if ("fullyIdle".equals(ukey)) {
                            String raw = uval == '"' ? readString(16) : readPrimitive(uval);
                            updIdle = "true".equalsIgnoreCase(raw);
                        } else {
                            skipValue(uval);
                        }
                    }
                } else if ("conversationId".equals(key) && valCh == '"') {
                    rootConv = readString(128);
                } else if ("status".equals(key)) {
                    rootStatus = parseStatus(valCh == '"' ? readString(64) : readPrimitive(valCh));
                } else if ("fullyIdle".equals(key)) {
                    String raw = valCh == '"' ? readString(16) : readPrimitive(valCh);
                    rootIdle = "true".equalsIgnoreCase(raw);
                } else {
                    skipValue(valCh);
                }
            }
            return hasUpdate
                    ? new ParsedUpdate(updConv, updStatus, updIdle)
                    : new ParsedUpdate(rootConv, rootStatus, rootIdle);
        }
    }

    /** Streams a Connect update payload without allocating a full-frame byte[]/String/JSONObject. */
    public static ParsedUpdate parseUpdateStream(InputStream stream, long frameSize) throws IOException {
        BoundedInputStream bounded = new BoundedInputStream(stream, frameSize);
        try {
            return new JsonStreamScanner(bounded).parse();
        } finally {
            if (bounded.remaining() > 0) {
                ConnectFrameReader.drainFully(stream, bounded.remaining());
            }
        }
    }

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
                ConnectFrameReader.FrameHeader hdr;
                while ((hdr = ConnectFrameReader.readNextHeader(in)) != null) {
                    if (hdr.isEndStream()) {
                        int keep = (int) Math.min(hdr.size, MAX_END_STREAM_BYTES);
                        byte[] endBuf = new byte[keep];
                        int off = 0;
                        while (off < keep) {
                            int n = in.read(endBuf, off, keep - off);
                            if (n <= 0) break;
                            off += n;
                        }
                        if (hdr.size > off) {
                            ConnectFrameReader.drainFully(in, hdr.size - off);
                        }
                        String jsonText = new String(endBuf, 0, off, StandardCharsets.UTF_8);
                        JSONObject end = new JSONObject(jsonText);
                        JSONObject err = end.optJSONObject("error");
                        if (err != null) {
                            String code = err.optString("code", "unknown");
                            throw new IOException("CONNECT_" + code);
                        }
                        break;
                    }

                    ParsedUpdate parsed = parseUpdateStream(in, hdr.size);
                    if (!conversationId.equals(parsed.conversationId)) {
                        continue;
                    }
                    if (parsed.status == 0) {
                        continue;
                    }
                    if (listener != null && !listener.onState(parsed.status, parsed.fullyIdle)) {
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
