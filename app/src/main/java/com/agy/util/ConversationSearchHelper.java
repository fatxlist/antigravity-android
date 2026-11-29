package com.agy.util;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Locale;

/**
 * Fast bounded search across conversation transcripts stored under
 * {@code files/.gemini/antigravity-app/brain/<conversationId>/}.
 */
public final class ConversationSearchHelper {

    private static final int DEFAULT_MAX_RESULTS = 30;
    private static final int MAX_LINE_CHARS = 65_536;
    private static final int SNIPPET_RADIUS = 72;

    private ConversationSearchHelper() {
    }

    public static JSONArray search(Context context, String query, int maxResults) {
        if (context == null) {
            return new JSONArray();
        }
        return searchInFilesDir(context.getFilesDir(), query, maxResults);
    }

    /** Pure-JVM testable conversation transcript search. */
    public static JSONArray searchInFilesDir(File filesDir, String query, int maxResults) {
        JSONArray results = new JSONArray();
        if (filesDir == null || query == null) {
            return results;
        }
        String needle = query.trim();
        if (needle.length() < 2) {
            return results;
        }
        String needleLower = needle.toLowerCase(Locale.US);
        int limit = maxResults > 0 ? Math.min(maxResults, 60) : DEFAULT_MAX_RESULTS;

        File brainDir = new File(filesDir, ".gemini/antigravity-app/brain");
        if (!brainDir.isDirectory()) {
            return results;
        }
        File[] convDirs = brainDir.listFiles();
        if (convDirs == null || convDirs.length == 0) {
            return results;
        }
        Arrays.sort(convDirs, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });

        for (File convDir : convDirs) {
            if (results.length() >= limit) {
                break;
            }
            if (!convDir.isDirectory() || convDir.getName().startsWith(".")) {
                continue;
            }
            String convId = convDir.getName();
            File transcript = new File(convDir, ".system_generated/logs/transcript.jsonl");
            if (!transcript.isFile()) {
                transcript = new File(convDir, "transcript.jsonl");
            }
            if (!transcript.isFile()) {
                continue;
            }
            scanTranscript(transcript, convId, needleLower, limit, results);
        }
        return results;
    }

    private static void scanTranscript(File transcript, String convId, String needleLower,
                                       int limit, JSONArray out) {
        String titleFallback = convId;
        int hitsInConv = 0;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(transcript), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null && out.length() < limit && hitsInConv < 3) {
                if (line.isEmpty() || line.length() > MAX_LINE_CHARS) {
                    continue;
                }
                String lower = line.toLowerCase(Locale.US);
                int rawPos = lower.indexOf(needleLower);
                if (rawPos < 0) {
                    continue;
                }
                String text = extractReadableText(line);
                String textLower = text.toLowerCase(Locale.US);
                int pos = textLower.indexOf(needleLower);
                if (pos < 0) {
                    continue;
                }
                if (hitsInConv == 0 && text.length() > 0) {
                    titleFallback = text.substring(0, Math.min(48, text.length())).replace('\n', ' ');
                }
                int start = Math.max(0, pos - SNIPPET_RADIUS);
                int end = Math.min(text.length(), pos + needleLower.length() + SNIPPET_RADIUS);
                String snippet = (start > 0 ? "…" : "")
                        + text.substring(start, end).replaceAll("\\s+", " ").trim()
                        + (end < text.length() ? "…" : "");
                int matchEnd = Math.min(text.length(), pos + needleLower.length() + 24);
                int matchStart = Math.max(0, pos - 16);
                String matchText = text.substring(matchStart, matchEnd).replaceAll("\\s+", " ").trim();

                JSONObject hit = new JSONObject();
                hit.put("conversationId", convId);
                hit.put("title", titleFallback);
                hit.put("snippet", snippet);
                hit.put("matchText", matchText);
                hit.put("timestamp", transcript.lastModified());
                out.put(hit);
                hitsInConv++;
            }
        } catch (Exception ignored) {
        }
    }

    private static String extractReadableText(String jsonLine) {
        try {
            JSONObject obj = new JSONObject(jsonLine);
            StringBuilder sb = new StringBuilder();
            collectStrings(obj, sb, 0);
            if (sb.length() > 0) {
                return sb.toString();
            }
        } catch (Exception ignored) {
        }
        return jsonLine;
    }

    private static void collectStrings(Object node, StringBuilder sb, int depth) {
        if (node == null || depth > 5 || sb.length() > 4096) {
            return;
        }
        if (node instanceof String) {
            String s = (String) node;
            if (!s.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(s);
            }
        } else if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            Iterator<?> it = o.keys();
            while (it != null && it.hasNext()) {
                Object keyObj = it.next();
                String k = keyObj != null ? String.valueOf(keyObj) : "";
                if ("type".equals(k) || "role".equals(k) || "id".equals(k)) {
                    continue;
                }
                collectStrings(o.opt(k), sb, depth + 1);
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                collectStrings(a.opt(i), sb, depth + 1);
            }
        }
    }
}
