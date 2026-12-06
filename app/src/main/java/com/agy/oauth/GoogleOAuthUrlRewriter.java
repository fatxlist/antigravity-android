package com.agy.oauth;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Ensures Google OAuth sign-in URLs include {@code prompt=select_account} and drop
 * stale account hints ({@code login_hint}, {@code authuser}, {@code prompt=none})
 * so users managing multiple accounts in {@link AccountVaultStore} can pick or add
 * an account instead of silently reusing an existing browser session.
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
            List<String> kept = new ArrayList<>(parts.length + 1);
            boolean sawPrompt = false;
            boolean changed = false;
            for (String part : parts) {
                if (part.isEmpty()) {
                    kept.add(part);
                    continue;
                }
                int eq = part.indexOf('=');
                String key = eq >= 0 ? part.substring(0, eq) : part;
                String lowerKey = key.toLowerCase(Locale.US);
                if ("login_hint".equals(lowerKey) || "authuser".equals(lowerKey)) {
                    changed = true;
                    continue;
                }
                if ("prompt".equals(lowerKey)) {
                    sawPrompt = true;
                    String val = eq >= 0 ? part.substring(eq + 1) : "";
                    String normalized = ensureSelectAccountInPrompt(val);
                    if (!normalized.equals(val) || !"prompt".equals(key)) {
                        kept.add("prompt=" + normalized);
                        changed = true;
                    } else {
                        kept.add(part);
                    }
                } else {
                    kept.add(part);
                }
            }
            if (!sawPrompt) {
                kept.add("prompt=select_account");
                changed = true;
            }
            if (!changed) {
                return rawUrl;
            }
            StringBuilder qb = new StringBuilder(rawQuery.length() + 24);
            for (int i = 0; i < kept.size(); i++) {
                if (i > 0) {
                    qb.append('&');
                }
                qb.append(kept.get(i));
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

    private static String ensureSelectAccountInPrompt(String encodedPrompt) {
        if (encodedPrompt == null || encodedPrompt.isEmpty()) {
            return "select_account";
        }
        String normalized = encodedPrompt.replace("%20", " ").replace('+', ' ');
        String[] rawTokens = normalized.split("\\s+");
        List<String> tokens = new ArrayList<>(rawTokens.length + 1);
        boolean hasSelect = false;
        for (String tok : rawTokens) {
            if (tok.isEmpty() || "none".equalsIgnoreCase(tok)) {
                continue;
            }
            if ("select_account".equalsIgnoreCase(tok)) {
                if (!hasSelect) {
                    tokens.add("select_account");
                    hasSelect = true;
                }
            } else {
                tokens.add(tok);
            }
        }
        if (!hasSelect) {
            tokens.add("select_account");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) {
                sb.append("%20");
            }
            sb.append(tokens.get(i));
        }
        return sb.toString();
    }
}
