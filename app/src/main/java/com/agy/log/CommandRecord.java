package com.agy.log;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Detailed telemetry record of an executed command and its full response.
 */
public final class CommandRecord {

    public static final int MAX_STORED_STREAM_CHARS = 16 * 1024;
    private static final String TRUNCATED_SUFFIX = "\n...[truncated]";

    public final String id;
    public final long timestamp;
    public final String cmd;
    public final int exitCode;
    public final long durationMs;
    public final String stdout;
    public final String stderr;
    public final String status;
    public final String source;

    public CommandRecord(String id, long timestamp, String cmd, int exitCode,
                         long durationMs, String stdout, String stderr, String status, String source) {
        this.id = id;
        this.timestamp = timestamp;
        this.cmd = cmd != null ? cmd : "";
        this.exitCode = exitCode;
        this.durationMs = durationMs;
        this.stdout = sanitizeStream(stdout);
        this.stderr = sanitizeStream(stderr);
        this.status = status != null ? status : "UNKNOWN";
        this.source = source != null ? source : "system";
    }

    private static String sanitizeStream(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String capped = raw.length() > MAX_STORED_STREAM_CHARS
                ? raw.substring(0, MAX_STORED_STREAM_CHARS) + TRUNCATED_SUFFIX
                : raw;
        return LogRedactor.redact(capped);
    }

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("id", id);
            obj.put("time", timestamp);
            obj.put("cmd", cmd);
            obj.put("exit_code", exitCode);
            obj.put("duration_ms", durationMs);
            obj.put("stdout", stdout);
            obj.put("stderr", stderr);
            obj.put("status", status);
            obj.put("source", source);
        } catch (JSONException ignored) {
        }
        return obj;
    }
}
