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
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * Read-only foreground-service ConnectRPC subscription to {@code StreamAgentStateUpdates}.
 * Uses {@link CoreReadyProbe#configurePinnedLoopbackTls(Context, HttpsURLConnection)} so
 * loopback TLS is always pinned against the current core process’s certificate.
 */
public final class NativeAgentStreamClient {

    private static final String METHOD =
            "/exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates";
    private static final int MAX_END_STREAM_BYTES = 64 * 1024;
    private static final int MAX_SMALL_STR = 256;
    private static final int MAX_SUMMARY_STR = 512;
    private static final int MAX_THINKING_SCAN_CHARS = 2400;
    private static final int MAX_RESPONSE_SCAN_CHARS = 4800;
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    /** Compact streaming representation of one step inside {@code mainTrajectoryUpdate.stepsUpdate}. */
    public static final class StepUpdate {
        public final int index;
        public final String type;
        public final String status;
        public final long createdAtMs;
        public final long startedAtMs;
        public final long completedAtMs;
        public final String toolAction;
        public final String toolSummary;
        public final String toolCallName;
        public final String focusTitle;
        public final String thinking;
        public final boolean thinkingTruncated;
        public final String rawThinking;
        public final boolean rawThinkingTruncated;
        public final String response;
        public final boolean responseTruncated;
        public final int toolCallCount;
        public final String firstPlannerToolName;
        public final boolean hasRequestedInteraction;

        public StepUpdate(int index, String type, String status,
                          long createdAtMs, long startedAtMs, long completedAtMs,
                          String toolAction, String toolSummary, String toolCallName,
                          String focusTitle, String thinking, boolean thinkingTruncated,
                          String rawThinking, boolean rawThinkingTruncated,
                          String response, boolean responseTruncated,
                          int toolCallCount, String firstPlannerToolName,
                          boolean hasRequestedInteraction) {
            this.index = index;
            this.type = nonNull(type);
            this.status = nonNull(status);
            this.createdAtMs = createdAtMs;
            this.startedAtMs = startedAtMs;
            this.completedAtMs = completedAtMs;
            this.toolAction = nonNull(toolAction);
            this.toolSummary = nonNull(toolSummary);
            this.toolCallName = nonNull(toolCallName);
            this.focusTitle = nonNull(focusTitle);
            this.thinking = nonNull(thinking);
            this.thinkingTruncated = thinkingTruncated;
            this.rawThinking = nonNull(rawThinking);
            this.rawThinkingTruncated = rawThinkingTruncated;
            this.response = nonNull(response);
            this.responseTruncated = responseTruncated;
            this.toolCallCount = Math.max(0, toolCallCount);
            this.firstPlannerToolName = nonNull(firstPlannerToolName);
            this.hasRequestedInteraction = hasRequestedInteraction;
        }
    }

    public static final class ParsedUpdate {
        public final String conversationId;
        public final int status;
        public final boolean fullyIdle;
        public final int totalStepsLength;
        public final int pageStartIndex;
        public final int pageEndIndexExclusive;
        public final List<StepUpdate> steps;
        public final boolean hasActiveHook;
        public final String activeHookName;
        public final String activeHookType;
        public final long activeHookStartedAtMs;
        public final boolean hasExecutionStatus;
        public final String executionStatusKind;
        public final String executionStatusMessage;
        public final int modelAttempt;
        public final int modelMaxAttempts;
        public final long modelRetryAtMs;
        public final boolean hasCompactionInfo;
        public final boolean hasWaitingSteps;

        ParsedUpdate(String conversationId, int status, boolean fullyIdle) {
            this(conversationId, status, fullyIdle, -1, -1, -1,
                    Collections.<StepUpdate>emptyList(),
                    false, "", "", 0L,
                    false, "", "", 0, 0, 0L,
                    false, false);
        }

        public ParsedUpdate(String conversationId, int status, boolean fullyIdle,
                            int totalStepsLength, int pageStartIndex, int pageEndIndexExclusive,
                            List<StepUpdate> steps,
                            boolean hasActiveHook, String activeHookName, String activeHookType,
                            long activeHookStartedAtMs,
                            boolean hasExecutionStatus, String executionStatusKind,
                            String executionStatusMessage, int modelAttempt,
                            int modelMaxAttempts, long modelRetryAtMs,
                            boolean hasCompactionInfo, boolean hasWaitingSteps) {
            this.conversationId = nonNull(conversationId);
            this.status = status;
            this.fullyIdle = fullyIdle;
            this.totalStepsLength = totalStepsLength;
            this.pageStartIndex = pageStartIndex;
            this.pageEndIndexExclusive = pageEndIndexExclusive;
            this.steps = (steps == null || steps.isEmpty())
                    ? Collections.<StepUpdate>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(steps));
            this.hasActiveHook = hasActiveHook;
            this.activeHookName = nonNull(activeHookName);
            this.activeHookType = nonNull(activeHookType);
            this.activeHookStartedAtMs = activeHookStartedAtMs;
            this.hasExecutionStatus = hasExecutionStatus;
            this.executionStatusKind = nonNull(executionStatusKind);
            this.executionStatusMessage = nonNull(executionStatusMessage);
            this.modelAttempt = modelAttempt;
            this.modelMaxAttempts = modelMaxAttempts;
            this.modelRetryAtMs = modelRetryAtMs;
            this.hasCompactionInfo = hasCompactionInfo;
            this.hasWaitingSteps = hasWaitingSteps;
        }
    }

    private static String nonNull(String s) {
        return s != null ? s : "";
    }

    private static final class StepBuilder {
        String type = "";
        String status = "";
        long createdAtMs = 0L;
        long startedAtMs = 0L;
        long completedAtMs = 0L;
        String toolAction = "";
        String toolSummary = "";
        String toolCallName = "";
        String focusTitle = "";
        String thinking = "";
        boolean thinkingTruncated = false;
        String rawThinking = "";
        boolean rawThinkingTruncated = false;
        String response = "";
        boolean responseTruncated = false;
        int toolCallCount = 0;
        String firstPlannerToolName = "";
        boolean hasRequestedInteraction = false;

        StepUpdate build(int index) {
            return new StepUpdate(
                    index, type, status,
                    createdAtMs, startedAtMs, completedAtMs,
                    toolAction, toolSummary, toolCallName, focusTitle,
                    thinking, thinkingTruncated,
                    rawThinking, rawThinkingTruncated,
                    response, responseTruncated,
                    toolCallCount, firstPlannerToolName,
                    hasRequestedInteraction);
        }
    }

    private static final class UpdateBuilder {
        String conversationId = "";
        int status = 0;
        boolean fullyIdle = false;
        int totalStepsLength = -1;
        int pageStartIndex = -1;
        int pageEndIndexExclusive = -1;
        List<StepUpdate> steps = Collections.emptyList();
        boolean hasActiveHook = false;
        String activeHookName = "";
        String activeHookType = "";
        long activeHookStartedAtMs = 0L;
        boolean hasExecutionStatus = false;
        String executionStatusKind = "";
        String executionStatusMessage = "";
        int modelAttempt = 0;
        int modelMaxAttempts = 0;
        long modelRetryAtMs = 0L;
        boolean hasCompactionInfo = false;
        boolean hasWaitingSteps = false;

        ParsedUpdate build() {
            return new ParsedUpdate(
                    conversationId, status, fullyIdle,
                    totalStepsLength, pageStartIndex, pageEndIndexExclusive,
                    steps,
                    hasActiveHook, activeHookName, activeHookType, activeHookStartedAtMs,
                    hasExecutionStatus, executionStatusKind, executionStatusMessage,
                    modelAttempt, modelMaxAttempts, modelRetryAtMs,
                    hasCompactionInfo, hasWaitingSteps);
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
        private boolean lastStringTruncated = false;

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
            lastStringTruncated = false;
            StringBuilder sb = maxKeep > 0 ? new StringBuilder() : null;
            int c;
            while ((c = nextChar()) != -1) {
                if (c == '"') {
                    return sb != null ? sb.toString() : "";
                }
                int out;
                if (c == '\\') {
                    int esc = nextChar();
                    if (esc == -1) break;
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
                } else {
                    out = c;
                }
                if (sb != null) {
                    if (sb.length() < maxKeep) {
                        sb.append((char) out);
                    } else {
                        lastStringTruncated = true;
                    }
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

        private String readScalarAsString(int valCh, int maxKeep) throws IOException {
            if (valCh == '"') {
                return readString(maxKeep);
            }
            if (valCh == '{' || valCh == '[') {
                skipValue(valCh);
                return "";
            }
            String raw = readPrimitive(valCh);
            return "null".equals(raw) ? "" : raw;
        }

        private int parseIntScalar(int valCh, int fallback) throws IOException {
            String raw = readScalarAsString(valCh, 32);
            if (raw.isEmpty()) return fallback;
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }

        private long parseLongScalar(int valCh, long fallback) throws IOException {
            String raw = readScalarAsString(valCh, 32);
            if (raw.isEmpty()) return fallback;
            try {
                return Long.parseLong(raw.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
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

        private long parseTimestampValue(int valCh) throws IOException {
            if (valCh == '"') {
                return parseTimestampMs(readString(64));
            }
            if (valCh == '{') {
                long seconds = 0L;
                int nanos = 0;
                while (true) {
                    int c = nextNonWs();
                    if (c == -1 || c == '}') break;
                    if (c == ',') continue;
                    if (c != '"') break;
                    String key = readString(32);
                    if (nextNonWs() != ':') break;
                    int v = nextNonWs();
                    if (v == -1) break;
                    if ("seconds".equals(key)) {
                        seconds = parseLongScalar(v, 0L);
                    } else if ("nanos".equals(key)) {
                        nanos = parseIntScalar(v, 0);
                    } else {
                        skipValue(v);
                    }
                }
                return seconds > 0L ? (seconds * 1000L + (nanos / 1_000_000L)) : 0L;
            }
            skipValue(valCh);
            return 0L;
        }

        ParsedUpdate parse() throws IOException {
            int first = nextNonWs();
            if (first != '{') return new ParsedUpdate("", 0, false);
            UpdateBuilder root = new UpdateBuilder();
            UpdateBuilder upd = new UpdateBuilder();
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
                    parseUpdateObject(upd);
                } else {
                    applyUpdateField(root, key, valCh);
                }
            }
            return hasUpdate ? upd.build() : root.build();
        }

        private void parseUpdateObject(UpdateBuilder out) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                applyUpdateField(out, key, valCh);
            }
        }

        private void applyUpdateField(UpdateBuilder out, String key, int valCh) throws IOException {
            if ("conversationId".equals(key) && valCh == '"') {
                out.conversationId = readString(128);
            } else if ("status".equals(key)) {
                out.status = parseStatus(valCh == '"' ? readString(64) : readPrimitive(valCh));
            } else if ("fullyIdle".equals(key)) {
                String raw = valCh == '"' ? readString(16) : readPrimitive(valCh);
                out.fullyIdle = "true".equalsIgnoreCase(raw);
            } else if ("activeHook".equals(key) && valCh == '{') {
                parseActiveHook(out);
            } else if ("executionStatus".equals(key) && valCh == '{') {
                parseExecutionStatus(out);
            } else if ("compactionInfo".equals(key) && valCh == '{') {
                parseCompactionInfo(out);
            } else if ("mainTrajectoryUpdate".equals(key) && valCh == '{') {
                parseMainTrajectoryUpdate(out);
            } else {
                skipValue(valCh);
            }
        }

        private void parseActiveHook(UpdateBuilder out) throws IOException {
            out.hasActiveHook = true;
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("hookName".equals(key)) {
                    out.activeHookName = readScalarAsString(valCh, 128);
                } else if ("hookType".equals(key)) {
                    out.activeHookType = readScalarAsString(valCh, 64);
                } else if ("startedAt".equals(key)) {
                    out.activeHookStartedAtMs = parseTimestampValue(valCh);
                } else {
                    skipValue(valCh);
                }
            }
        }

        private void parseExecutionStatus(UpdateBuilder out) throws IOException {
            out.hasExecutionStatus = true;
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("initialization".equals(key)) {
                    out.executionStatusKind = "initialization";
                    out.executionStatusMessage = readScalarAsString(valCh, MAX_SMALL_STR);
                } else if ("modelRequest".equals(key) && valCh == '{') {
                    out.executionStatusKind = "modelRequest";
                    parseModelRequest(out);
                } else if ("status".equals(key) && valCh == '{') {
                    parseNestedExecutionStatus(out);
                } else {
                    skipValue(valCh);
                }
            }
        }

        private void parseNestedExecutionStatus(UpdateBuilder out) throws IOException {
            String caseName = "";
            String initMsg = "";
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("case".equals(key)) {
                    caseName = readScalarAsString(valCh, 64);
                } else if ("value".equals(key)) {
                    if (valCh == '{') {
                        parseModelRequest(out);
                    } else {
                        initMsg = readScalarAsString(valCh, MAX_SMALL_STR);
                    }
                } else {
                    skipValue(valCh);
                }
            }
            if (!caseName.isEmpty()) {
                out.executionStatusKind = caseName;
                if ("initialization".equals(caseName) && !initMsg.isEmpty()) {
                    out.executionStatusMessage = initMsg;
                }
            }
        }

        private void parseModelRequest(UpdateBuilder out) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("attempt".equals(key)) {
                    out.modelAttempt = parseIntScalar(valCh, 0);
                } else if ("maxAttempts".equals(key)) {
                    out.modelMaxAttempts = parseIntScalar(valCh, 0);
                } else if ("retryAt".equals(key)) {
                    out.modelRetryAtMs = parseTimestampValue(valCh);
                } else {
                    skipValue(valCh);
                }
            }
        }

        private void parseCompactionInfo(UpdateBuilder out) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("compactedAtStepIndices".equals(key) && valCh == '[') {
                    if (arrayHasElementsAndSkip()) {
                        out.hasCompactionInfo = true;
                    }
                } else {
                    skipValue(valCh);
                }
            }
        }

        private boolean arrayHasElementsAndSkip() throws IOException {
            boolean hasAny = false;
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == ']') break;
                if (c == ',') continue;
                hasAny = true;
                skipValue(c);
            }
            return hasAny;
        }

        private void parseMainTrajectoryUpdate(UpdateBuilder out) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("stepsUpdate".equals(key) && valCh == '{') {
                    parseStepsUpdate(out);
                } else if ("waitingSteps".equals(key) && valCh == '[') {
                    if (arrayHasElementsAndSkip()) {
                        out.hasWaitingSteps = true;
                    }
                } else {
                    skipValue(valCh);
                }
            }
        }

        private void parseStepsUpdate(UpdateBuilder out) throws IOException {
            List<Integer> indices = null;
            List<StepBuilder> builders = null;
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("totalLength".equals(key)) {
                    out.totalStepsLength = parseIntScalar(valCh, -1);
                } else if ("pageBounds".equals(key) && valCh == '{') {
                    parsePageBounds(out);
                } else if ("indices".equals(key) && valCh == '[') {
                    indices = parseIntArray();
                } else if ("steps".equals(key) && valCh == '[') {
                    builders = parseStepsArray();
                } else {
                    skipValue(valCh);
                }
            }
            if (builders != null && !builders.isEmpty()) {
                List<StepUpdate> resolved = new ArrayList<>(builders.size());
                int idxSize = indices != null ? indices.size() : 0;
                for (int i = 0; i < builders.size(); i++) {
                    int idx = i < idxSize
                            ? indices.get(i).intValue()
                            : (out.pageStartIndex >= 0 ? out.pageStartIndex + i : -1);
                    resolved.add(builders.get(i).build(idx));
                }
                out.steps = resolved;
            }
        }

        private void parsePageBounds(UpdateBuilder out) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("startIndex".equals(key)) {
                    out.pageStartIndex = parseIntScalar(valCh, -1);
                } else if ("endIndexExclusive".equals(key)) {
                    out.pageEndIndexExclusive = parseIntScalar(valCh, -1);
                } else {
                    skipValue(valCh);
                }
            }
        }

        private List<Integer> parseIntArray() throws IOException {
            List<Integer> list = new ArrayList<>();
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == ']') break;
                if (c == ',') continue;
                int val = parseIntScalar(c, Integer.MIN_VALUE);
                if (val != Integer.MIN_VALUE) {
                    list.add(Integer.valueOf(val));
                }
            }
            return list;
        }

        private List<StepBuilder> parseStepsArray() throws IOException {
            List<StepBuilder> list = new ArrayList<>();
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == ']') break;
                if (c == ',') continue;
                if (c == '{') {
                    list.add(parseStepObject());
                } else {
                    skipValue(c);
                }
            }
            return list;
        }

        private StepBuilder parseStepObject() throws IOException {
            StepBuilder sb = new StepBuilder();
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("type".equals(key)) {
                    sb.type = readScalarAsString(valCh, 96);
                } else if ("status".equals(key)) {
                    sb.status = readScalarAsString(valCh, 96);
                } else if ("metadata".equals(key) && valCh == '{') {
                    parseStepMetadata(sb);
                } else if ("plannerResponse".equals(key) && valCh == '{') {
                    parsePlannerResponse(sb);
                } else if ("generic".equals(key) && valCh == '{') {
                    parseGenericStep(sb);
                } else if ("update_focus".equals(key) || "updateFocus".equals(key)) {
                    parseUpdateFocusField(sb, valCh);
                } else if ("requestedInteraction".equals(key) && valCh == '{') {
                    sb.hasRequestedInteraction = parseHasAnyField();
                } else {
                    skipValue(valCh);
                }
            }
            return sb;
        }

        private boolean parseHasAnyField() throws IOException {
            boolean hasAny = false;
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                readString(0);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if (valCh != 'n') {
                    hasAny = true;
                }
                skipValue(valCh);
            }
            return hasAny;
        }

        private void parseStepMetadata(StepBuilder sb) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("createdAt".equals(key)) {
                    sb.createdAtMs = parseTimestampValue(valCh);
                } else if ("startedAt".equals(key)) {
                    sb.startedAtMs = parseTimestampValue(valCh);
                } else if ("completedAt".equals(key)) {
                    sb.completedAtMs = parseTimestampValue(valCh);
                } else if ("toolAction".equals(key)) {
                    sb.toolAction = readScalarAsString(valCh, MAX_SMALL_STR);
                } else if ("toolSummary".equals(key)) {
                    sb.toolSummary = readScalarAsString(valCh, MAX_SUMMARY_STR);
                } else if ("toolCall".equals(key) && valCh == '{') {
                    String name = parseToolCallNameOnly();
                    if (!name.isEmpty()) {
                        sb.toolCallName = name;
                    }
                } else if ("modifiedToolCall".equals(key) && valCh == '{') {
                    String name = parseToolCallNameOnly();
                    if (sb.toolCallName.isEmpty() && !name.isEmpty()) {
                        sb.toolCallName = name;
                    }
                } else {
                    skipValue(valCh);
                }
            }
        }

        private String parseToolCallNameOnly() throws IOException {
            String name = "";
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("name".equals(key)) {
                    name = readScalarAsString(valCh, 128);
                } else {
                    skipValue(valCh);
                }
            }
            return name;
        }

        private void parsePlannerResponse(StepBuilder sb) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("thinking".equals(key) && valCh == '"') {
                    sb.thinking = readString(MAX_THINKING_SCAN_CHARS);
                    sb.thinkingTruncated = lastStringTruncated;
                } else if ("rawThinking".equals(key) && valCh == '"') {
                    sb.rawThinking = readString(MAX_THINKING_SCAN_CHARS);
                    sb.rawThinkingTruncated = lastStringTruncated;
                } else if ("response".equals(key) && valCh == '"') {
                    sb.response = readString(MAX_RESPONSE_SCAN_CHARS);
                    sb.responseTruncated = lastStringTruncated;
                } else if ("toolCalls".equals(key) && valCh == '[') {
                    parsePlannerToolCalls(sb);
                } else {
                    skipValue(valCh);
                }
            }
        }

        private void parsePlannerToolCalls(StepBuilder sb) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == ']') break;
                if (c == ',') continue;
                if (c == '{') {
                    sb.toolCallCount++;
                    String name = parseToolCallNameOnly();
                    if (sb.firstPlannerToolName.isEmpty() && !name.isEmpty()) {
                        sb.firstPlannerToolName = name;
                    }
                } else {
                    skipValue(c);
                }
            }
        }

        private void parseGenericStep(StepBuilder sb) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("result".equals(key) && valCh == '{') {
                    parseGenericResult(sb);
                } else if ("args".equals(key) && valCh == '{') {
                    parseFocusObject(sb);
                } else {
                    skipValue(valCh);
                }
            }
        }

        private void parseGenericResult(StepBuilder sb) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("stepRenderInfo".equals(key) && valCh == '{') {
                    parseStepRenderInfo(sb);
                } else {
                    skipValue(valCh);
                }
            }
        }

        private void parseStepRenderInfo(StepBuilder sb) throws IOException {
            String title = "";
            String prefix = "";
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("title".equals(key)) {
                    title = readScalarAsString(valCh, MAX_SMALL_STR);
                } else if ("titlePrefix".equals(key)) {
                    prefix = readScalarAsString(valCh, 128);
                } else {
                    skipValue(valCh);
                }
            }
            if (sb.focusTitle.isEmpty()) {
                if (!prefix.isEmpty() && !title.isEmpty()) {
                    sb.focusTitle = prefix + " " + title;
                } else if (!title.isEmpty()) {
                    sb.focusTitle = title;
                } else if (!prefix.isEmpty()) {
                    sb.focusTitle = prefix;
                }
            }
        }

        private void parseUpdateFocusField(StepBuilder sb, int valCh) throws IOException {
            if (valCh == '"') {
                String v = readString(MAX_SMALL_STR);
                if (!v.isEmpty()) {
                    sb.focusTitle = v;
                }
            } else if (valCh == '{') {
                parseFocusObject(sb);
            } else {
                skipValue(valCh);
            }
        }

        private void parseFocusObject(StepBuilder sb) throws IOException {
            while (true) {
                int c = nextNonWs();
                if (c == -1 || c == '}') break;
                if (c == ',') continue;
                if (c != '"') break;
                String key = readString(64);
                if (nextNonWs() != ':') break;
                int valCh = nextNonWs();
                if (valCh == -1) break;
                if ("title".equals(key) || "Title".equals(key)
                        || "focus".equals(key) || "Focus".equals(key)
                        || "summary".equals(key) || "label".equals(key)) {
                    String v = readScalarAsString(valCh, MAX_SMALL_STR);
                    if (!v.isEmpty() && sb.focusTitle.isEmpty()) {
                        sb.focusTitle = v;
                    }
                } else {
                    skipValue(valCh);
                }
            }
        }
    }

    /** Parses an RFC3339 timestamp string (or numeric epoch string) into UTC epoch millis, or 0L. */
    public static long parseTimestampMs(String raw) {
        if (raw == null) {
            return 0L;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return 0L;
        }
        // Pure numeric epoch seconds or millis
        boolean allDigits = true;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') {
                allDigits = false;
                break;
            }
        }
        if (allDigits) {
            try {
                long v = Long.parseLong(s);
                return v < 10_000_000_000L ? v * 1000L : v;
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        // Expected RFC3339: YYYY-MM-DDTHH:MM:SS(.fffffffff)?(Z|+HH:MM|-HH:MM)
        if (s.length() < 20 || s.charAt(4) != '-' || s.charAt(7) != '-'
                || (s.charAt(10) != 'T' && s.charAt(10) != 't')
                || s.charAt(13) != ':' || s.charAt(16) != ':') {
            return 0L;
        }
        try {
            int year = Integer.parseInt(s.substring(0, 4));
            int month = Integer.parseInt(s.substring(5, 7));
            int day = Integer.parseInt(s.substring(8, 10));
            int hour = Integer.parseInt(s.substring(11, 13));
            int minute = Integer.parseInt(s.substring(14, 16));
            int second = Integer.parseInt(s.substring(17, 19));

            int idx = 19;
            int millis = 0;
            if (idx < s.length() && s.charAt(idx) == '.') {
                idx++;
                int fracStart = idx;
                while (idx < s.length() && Character.isDigit(s.charAt(idx))) {
                    idx++;
                }
                int digits = idx - fracStart;
                if (digits > 0) {
                    String frac = s.substring(fracStart, Math.min(idx, fracStart + 3));
                    while (frac.length() < 3) {
                        frac += "0";
                    }
                    millis = Integer.parseInt(frac);
                }
            }

            long tzOffsetMs = 0L;
            if (idx < s.length()) {
                char tz = s.charAt(idx);
                if (tz == 'Z' || tz == 'z') {
                    tzOffsetMs = 0L;
                } else if ((tz == '+' || tz == '-') && idx + 5 <= s.length()) {
                    int sign = (tz == '-') ? -1 : 1;
                    int tzH = Integer.parseInt(s.substring(idx + 1, idx + 3));
                    int minIdx = (idx + 3 < s.length() && s.charAt(idx + 3) == ':') ? idx + 4 : idx + 3;
                    if (minIdx + 2 <= s.length()) {
                        int tzM = Integer.parseInt(s.substring(minIdx, minIdx + 2));
                        tzOffsetMs = sign * ((tzH * 60L) + tzM) * 60_000L;
                    }
                } else {
                    return 0L;
                }
            }

            GregorianCalendar cal = new GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US);
            cal.setLenient(false);
            cal.clear();
            cal.set(year, month - 1, day, hour, minute, second);
            cal.set(Calendar.MILLISECOND, millis);
            return cal.getTimeInMillis() - tzOffsetMs;
        } catch (Exception ignored) {
            return 0L;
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
        boolean onUpdate(ParsedUpdate update);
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
                    if (parsed.status == 0 && parsed.steps.isEmpty()
                            && !parsed.hasActiveHook && !parsed.hasExecutionStatus
                            && !parsed.hasWaitingSteps) {
                        continue;
                    }
                    if (listener != null && !listener.onUpdate(parsed)) {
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
