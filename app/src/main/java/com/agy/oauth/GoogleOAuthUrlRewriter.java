package com.agy.oauth;

import java.net.URI;

/**
 * Ensures Google OAuth sign-in URLs include {@code prompt=select_account} so users
 * managing multiple accounts in {@link AccountVaultStore} can pick or add an account
 * instead of silently reusing an existing browser session.
 */
public final class GoogleOAuthUrlRewriter {

    private GoogleOAuthUrlRewriter() {
    }

    /** Returns {@code rawUrl} with {@code select_account} ensured in {@code prompt} when targeting Google OAuth. */
    public static String ensureAccountChooser(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) {
            return rawUrl;
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            return rawUrl;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        String path = uri.getRawPath();
        if (!"https".equalsIgnoreCase(scheme) || !"accounts.google.com".equalsIgnoreCase(host)) {
            return rawUrl;
        }
        if (path == null || (!path.startsWith("/o/oauth2/") && !path.startsWith("/signin/oauth"))) {
            return rawUrl;
        }

        String rawQuery = uri.getRawQuery();
        String updatedQuery;
        if (rawQuery == null || rawQuery.isEmpty()) {
            updatedQuery = "prompt=select_account";
        } else {
            String[] parts = rawQuery.split("&", -1);
            StringBuilder qb = new StringBuilder(rawQuery.length() + 24);
            boolean sawPrompt = false;
            boolean changed = false;
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (i > 0) {
                    qb.append('&');
                }
                int eq = part.indexOf('=');
                String key = eq >= 0 ? part.substring(0, eq) : part;
                if ("prompt".equals(key)) {
                    sawPrompt = true;
                    String val = eq >= 0 ? part.substring(eq + 1) : "";
                    if (hasSelectAccountToken(val)) {
                        qb.append(part);
                    } else if (val.isEmpty()) {
                        qb.append("prompt=select_account");
                        changed = true;
                    } else {
                        String sep = (val.contains("%20") || val.contains("+")) ? "%20" : "%20";
                        qb.append("prompt=").append(val).append(sep).append("select_account");
                        changed = true;
                    }
                } else {
                    qb.append(part);
                }
            }
            if (!sawPrompt) {
                qb.append("&prompt=select_account");
                changed = true;
            }
            if (!changed) {
                return rawUrl;
            }
            updatedQuery = qb.toString();
        }

        int schemeEnd = trimmed.indexOf("://");
        int queryIdx = trimmed.indexOf('?', schemeEnd >= 0 ? schemeEnd + 3 : 0);
        int fragIdx = trimmed.indexOf('#', schemeEnd >= 0 ? schemeEnd + 3 : 0);
        String prefix = queryIdx >= 0
                ? trimmed.substring(0, queryIdx)
                : (fragIdx >= 0 ? trimmed.substring(0, fragIdx) : trimmed);
        String fragment = fragIdx >= 0 ? trimmed.substring(fragIdx) : "";
        return prefix + "?" + updatedQuery + fragment;
    }

    private static boolean hasSelectAccountToken(String encodedPrompt) {
        if (encodedPrompt == null || encodedPrompt.isEmpty()) {
            return false;
        }
        String normalized = encodedPrompt.replace("%20", " ").replace('+', ' ');
        String[] tokens = normalized.split("\\s+");
        for (String tok : tokens) {
            if ("select_account".equalsIgnoreCase(tok)) {
                return true;
            }
        }
        return false;
    }
}
