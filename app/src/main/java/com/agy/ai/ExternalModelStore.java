package com.agy.ai;

import com.agy.util.AtomicFileWriter;
import com.agy.util.IoUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Persists external OpenAI-compatible (DeepSeek, etc.) model configurations in
 * {@code files/.agy_external_models.json} with strict 0600 permissions and
 * masked key previews for WebView UI consumption.
 */
public final class ExternalModelStore {

    public static final String CONFIG_FILE_NAME = ".agy_external_models.json";
    public static final String SLOTS_FILE_NAME = ".agy_external_slots.json";

    private static final int DEFAULT_CONTEXT_TOKENS = 128000;
    private static final int MIN_CONTEXT_TOKENS = 8000;
    private static final int MAX_CONTEXT_TOKENS = 10000000;
    private static final int DEFAULT_MAX_OUTPUT_TOKENS = 8192;

    private ExternalModelStore() {
    }

    public static File configFile(File filesDir) {
        return new File(filesDir, CONFIG_FILE_NAME);
    }

    public static File slotsFile(File filesDir) {
        return new File(filesDir, SLOTS_FILE_NAME);
    }

    public static synchronized JSONObject readRawConfig(File filesDir) {
        JSONObject fallback = defaultConfig();
        if (filesDir == null) {
            return fallback;
        }
        File f = configFile(filesDir);
        if (!f.isFile()) {
            return fallback;
        }
        try (FileInputStream in = new FileInputStream(f)) {
            String raw = new String(IoUtil.readAllBytes(in), StandardCharsets.UTF_8);
            JSONObject obj = new JSONObject(raw);
            if (!obj.has("version")) {
                obj.put("version", 1);
            }
            if (!obj.has("enabled")) {
                obj.put("enabled", false);
            }
            if (!obj.has("connections") || !(obj.opt("connections") instanceof JSONArray)) {
                obj.put("connections", new JSONArray());
            }
            return obj;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    public static synchronized String getMaskedConfigJson(File filesDir, boolean proxyRunning, int proxyPort) {
        JSONObject raw = readRawConfig(filesDir);
        JSONObject out = new JSONObject();
        try {
            out.put("version", raw.optInt("version", 1));
            out.put("enabled", raw.optBoolean("enabled", false));
            out.put("proxyRunning", proxyRunning);
            out.put("proxyPort", proxyPort);
            JSONArray maskedConns = new JSONArray();
            JSONArray conns = raw.optJSONArray("connections");
            if (conns != null) {
                for (int i = 0; i < conns.length(); i++) {
                    JSONObject c = conns.optJSONObject(i);
                    if (c == null) {
                        continue;
                    }
                    JSONObject m = new JSONObject();
                    java.util.Iterator<String> keys = c.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        if (!"apiKey".equals(k)) {
                            m.put(k, c.opt(k));
                        }
                    }
                    String key = c.optString("apiKey", "").trim();
                    m.put("hasApiKey", !key.isEmpty());
                    m.put("apiKeyPreview", maskKey(key));
                    maskedConns.put(m);
                }
            }
            out.put("connections", maskedConns);
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    public static synchronized String saveConfigJson(File filesDir, String incomingJson) {
        if (filesDir == null) {
            return errorJson("filesDir unavailable");
        }
        if (incomingJson == null || incomingJson.trim().isEmpty()) {
            return errorJson("empty payload");
        }
        try {
            JSONObject existing = readRawConfig(filesDir);
            Map<String, String> existingKeys = new HashMap<>();
            JSONArray prevConns = existing.optJSONArray("connections");
            if (prevConns != null) {
                for (int i = 0; i < prevConns.length(); i++) {
                    JSONObject c = prevConns.optJSONObject(i);
                    if (c == null) {
                        continue;
                    }
                    String cid = c.optString("id", "").trim();
                    String ckey = c.optString("apiKey", "").trim();
                    if (!cid.isEmpty() && !ckey.isEmpty()) {
                        existingKeys.put(cid, ckey);
                    }
                }
            }

            JSONObject incoming = new JSONObject(incomingJson);
            JSONObject normalized = new JSONObject();
            normalized.put("version", 1);
            normalized.put("enabled", incoming.optBoolean("enabled", false));

            JSONArray outConns = new JSONArray();
            JSONArray inConns = incoming.optJSONArray("connections");
            if (inConns != null) {
                for (int i = 0; i < inConns.length(); i++) {
                    JSONObject c = inConns.optJSONObject(i);
                    if (c == null) {
                        continue;
                    }
                    String id = sanitizeId(c.optString("id", ""));
                    if (id.isEmpty()) {
                        id = "conn-" + (i + 1);
                    }
                    boolean cEnabled = c.optBoolean("enabled", true);
                    String baseUrl = c.optString("baseUrl", "").trim();
                    String model = c.optString("model", "").trim();
                    String displayModel = c.optString("displayModel", "").trim();
                    String label = c.optString("label", "").trim();
                    String apiKey = c.optString("apiKey", "").trim();
                    if (apiKey.isEmpty() && existingKeys.containsKey(id)) {
                        apiKey = existingKeys.get(id);
                    }

                    if (cEnabled) {
                        String urlErr = validateBaseUrl(baseUrl);
                        if (urlErr != null) {
                            return errorJson(urlErr);
                        }
                        if (model.isEmpty()) {
                            return errorJson("Model ID is required for enabled connections");
                        }
                    } else if (!baseUrl.isEmpty()) {
                        String urlErr = validateBaseUrl(baseUrl);
                        if (urlErr != null) {
                            return errorJson(urlErr);
                        }
                    }

                    int ctx = c.optInt("contextTokens", DEFAULT_CONTEXT_TOKENS);
                    ctx = Math.max(MIN_CONTEXT_TOKENS, Math.min(MAX_CONTEXT_TOKENS, ctx));
                    int maxOut = c.optInt("maxOutputTokens", DEFAULT_MAX_OUTPUT_TOKENS);
                    maxOut = Math.max(256, Math.min(ctx / 2, maxOut));

                    JSONArray roles = new JSONArray();
                    JSONArray inRoles = c.optJSONArray("roles");
                    if (inRoles != null) {
                        for (int r = 0; r < inRoles.length(); r++) {
                            String role = inRoles.optString(r, "").trim().toLowerCase(Locale.US);
                            if ("executor".equals(role) || "orchestrator".equals(role)) {
                                roles.put(role);
                            }
                        }
                    }
                    if (roles.length() == 0) {
                        roles.put("executor");
                    }

                    JSONObject norm = new JSONObject();
                    norm.put("id", id);
                    norm.put("enabled", cEnabled);
                    norm.put("label", label);
                    norm.put("baseUrl", baseUrl);
                    norm.put("apiKey", apiKey);
                    norm.put("model", model);
                    norm.put("displayModel", displayModel);
                    norm.put("contextTokens", ctx);
                    norm.put("maxOutputTokens", maxOut);
                    norm.put("roles", roles);
                    norm.put("thinking", c.optBoolean("thinking", false));
                    String protocol = c.optString("protocol", "openai").trim().toLowerCase(Locale.US);
                    norm.put("protocol", "anthropic".equals(protocol) ? "anthropic" : "openai");
                    norm.put("supportsImages", c.optBoolean("supportsImages", false));
                    norm.put("promptCaching", c.optBoolean("promptCaching", false));
                    int compactThresh = c.optInt("compactThresholdTokens", 0);
                    compactThresh = compactThresh > 0 ? Math.max(4000, Math.min(MAX_CONTEXT_TOKENS, compactThresh)) : 0;
                    norm.put("compactThresholdTokens", compactThresh);
                    norm.put("keepRecentMessages", Math.max(2, Math.min(64, c.optInt("keepRecentMessages", 8))));
                    outConns.put(norm);
                }
            }
            normalized.put("connections", outConns);

            File target = configFile(filesDir);
            AtomicFileWriter.writeText(target, normalized.toString(2));
            applyPrivatePermissions(target);

            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            return ok.toString();
        } catch (Exception e) {
            return errorJson(e.getMessage() != null ? e.getMessage() : "invalid config");
        }
    }

    public static synchronized boolean hasActiveExternalModels(File filesDir) {
        JSONObject cfg = readRawConfig(filesDir);
        if (!cfg.optBoolean("enabled", false)) {
            return false;
        }
        JSONArray conns = cfg.optJSONArray("connections");
        if (conns == null || conns.length() == 0) {
            return false;
        }
        for (int i = 0; i < conns.length(); i++) {
            JSONObject c = conns.optJSONObject(i);
            if (c == null || !c.optBoolean("enabled", false)) {
                continue;
            }
            String baseUrl = c.optString("baseUrl", "").trim();
            String model = c.optString("model", "").trim();
            String apiKey = c.optString("apiKey", "").trim();
            if (!baseUrl.isEmpty() && !model.isEmpty() && !apiKey.isEmpty()
                    && validateBaseUrl(baseUrl) == null) {
                return true;
            }
        }
        return false;
    }

    public static String validateBaseUrl(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "Base URL is required";
        }
        try {
            URI uri = new URI(raw.trim());
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.US) : "";
            if (!"https".equals(scheme) && !"http".equals(scheme)) {
                return "Base URL must use https:// or http://";
            }
            if (uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return "Base URL must not contain credentials, query, or fragment";
            }
            String host = uri.getHost();
            if (host == null || host.trim().isEmpty()) {
                return "Base URL host is invalid";
            }
            if ("http".equals(scheme) && !isPrivateOrLoopbackHost(host)) {
                return "Plain HTTP is allowed only for loopback/private hosts";
            }
            return null;
        } catch (Exception e) {
            return "Malformed Base URL";
        }
    }

    private static boolean isPrivateOrLoopbackHost(String host) {
        String lower = host.toLowerCase(Locale.US);
        if ("localhost".equals(lower) || "::1".equals(lower) || "[::1]".equals(lower)
                || lower.endsWith(".local") || lower.endsWith(".internal") || !lower.contains(".")) {
            return true;
        }
        try {
            InetAddress addr = InetAddress.getByName(lower);
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String sanitizeId(String raw) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 32; i++) {
            char ch = raw.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                sb.append(Character.toLowerCase(ch));
            } else if (ch == '-' || ch == '_') {
                sb.append('-');
            }
        }
        return sb.toString();
    }

    private static String maskKey(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        if (key.length() <= 8) {
            return "****";
        }
        return key.substring(0, 3) + "..." + key.substring(key.length() - 4);
    }

    private static void applyPrivatePermissions(File file) {
        try {
            file.setReadable(false, false);
            file.setReadable(true, true);
            file.setWritable(false, false);
            file.setWritable(true, true);
            file.setExecutable(false, false);
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject defaultConfig() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("version", 1);
            obj.put("enabled", false);
            obj.put("connections", new JSONArray());
        } catch (Exception ignored) {
        }
        return obj;
    }

    private static String errorJson(String message) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", false);
            obj.put("error", message);
        } catch (Exception ignored) {
        }
        return obj.toString();
    }
}
