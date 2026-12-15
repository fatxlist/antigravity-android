package com.agy.util;

import android.net.Uri;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Redacts credentials and query strings before URLs enter logs or exported reports. */
public final class SensitiveDataRedactor {

    private static final Pattern URL = Pattern.compile("(?i)(?:https?|wss?)://[^\\s\\\"'<>]+");
    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)([\\\"]?(?:access[_-]?token|refresh[_-]?token|id[_-]?token|"
                    + "csrf[_-]?token|auth[_-]?token|oauth[_-]?token|client[_-]?secret|"
                    + "device[_-]?code|code[_-]?verifier|session[_-]?state|password|passwd|"
                    + "api[_-]?key|secret)[\\\"]?"
                    + "\\s*[:=]\\s*[\\\"]?)([^\\\"'\\s,;&}]+)");
    private static final Pattern SENSITIVE_HEADER = Pattern.compile(
            "(?i)([\\\"]?(?:authorization|cookie)[\\\"]?\\s*[:=]\\s*)[^,}\\r\\n]+");
    private static final Pattern BEARER = Pattern.compile(
            "(?i)(\\bBearer\\s+)[A-Za-z0-9._~+/-]+=*");

    private SensitiveDataRedactor() {
    }

    /** Returns only the scheme, host, and port; path, credentials, query and fragment are omitted. */
    public static String safeUrl(String value) {
        if (value == null || value.isEmpty()) {
            return "<url>";
        }
        try {
            Uri uri = Uri.parse(value);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) {
                return "<url>";
            }
            StringBuilder safe = new StringBuilder()
                    .append(scheme.toLowerCase(Locale.US)).append("://").append(host);
            int port = uri.getPort();
            if (port >= 0) {
                safe.append(':').append(port);
            }
            return safe.append("/<redacted>").toString();
        } catch (Exception ignored) {
            return "<url>";
        }
    }

    /** Redacts full URL paths and sensitive token fields embedded in arbitrary log text. */
    public static String redactLine(String line) {
        if (line == null || line.isEmpty()) {
            return line;
        }
        String current = line;
        if (current.contains("://")) {
            Matcher urls = URL.matcher(current);
            if (urls.find()) {
                StringBuffer output = new StringBuffer(current.length());
                do {
                    urls.appendReplacement(output, Matcher.quoteReplacement(safeUrl(urls.group())));
                } while (urls.find());
                urls.appendTail(output);
                current = output.toString();
            }
        }
        String redacted = current;
        if ((current.indexOf(':') >= 0 || current.indexOf('=') >= 0)
                && mightContainKeyValueSecret(current)) {
            redacted = SECRET_FIELD.matcher(redacted).replaceAll("$1<redacted>");
            redacted = SENSITIVE_HEADER.matcher(redacted).replaceAll("$1<redacted>");
        }
        if (redacted.length() >= 6 && containsAsciiIgnoreCase(redacted, "bearer")) {
            redacted = BEARER.matcher(redacted).replaceAll("$1<redacted>");
        }
        return redacted;
    }

    private static boolean containsAsciiIgnoreCase(String s, String needleLower) {
        int nLen = needleLower.length();
        int sLen = s.length();
        if (nLen == 0) {
            return true;
        }
        if (sLen < nLen) {
            return false;
        }
        int max = sLen - nLen;
        char first = needleLower.charAt(0);
        for (int i = 0; i <= max; i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + 32);
            }
            if (c != first) {
                continue;
            }
            boolean match = true;
            for (int j = 1; j < nLen; j++) {
                char sc = s.charAt(i + j);
                if (sc >= 'A' && sc <= 'Z') {
                    sc = (char) (sc + 32);
                }
                if (sc != needleLower.charAt(j)) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    private static boolean mightContainKeyValueSecret(String s) {
        return containsAsciiIgnoreCase(s, "token")
                || containsAsciiIgnoreCase(s, "secret")
                || containsAsciiIgnoreCase(s, "pass")
                || containsAsciiIgnoreCase(s, "key")
                || containsAsciiIgnoreCase(s, "device")
                || containsAsciiIgnoreCase(s, "verif")
                || containsAsciiIgnoreCase(s, "session")
                || containsAsciiIgnoreCase(s, "auth")
                || containsAsciiIgnoreCase(s, "cookie");
    }
}
