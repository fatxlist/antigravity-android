package com.agy.ui.webview;

import android.content.Context;
import android.net.Uri;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import android.webkit.WebResourceResponse;

import com.agy.util.MimeTypes;
import com.agy.util.TrustedCoreOrigin;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Serves our extracted web assets from filesDir/web for loopback requests,
 * bypassing the core for static files. RPC/streaming endpoints are left alone.
 *
 * <p>Small assets are cached in memory (bounded LRU, invalidated by length +
 * mtime) so a warm start does not re-read them from disk on every request.
 */
public final class LocalAssetServer {

    private static final String TAG = "WebViewHost";
    private static final int MIN_BUF_BYTES = 4 * 1024;
    private static final int MAX_BUF_BYTES = 128 * 1024;

    public static final int MAX_CACHED_ENTRIES = 48;
    public static final int MAX_CACHED_FILE_BYTES = 256 * 1024;
    public static final long MAX_CACHE_TOTAL_BYTES = 3L * 1024L * 1024L;
    private static final int MAX_PATH_CACHE_ENTRIES = 256;

    /** Result of resolving a request path against the web root. */
    public static final class ResolvedAsset {
        public final String mime;
        public final String encoding;
        public final long length;
        public final long lastModified;
        public final byte[] cachedBytes;
        public final File streamFile;
        public final boolean fromCache;
        private final Map<String, String> immutableHeaders;
        private final Map<String, String> noCacheHeaders;

        ResolvedAsset(String mime, String encoding, long length, long lastModified, byte[] cachedBytes,
                      File streamFile, boolean fromCache) {
            this(mime, encoding, length, lastModified, cachedBytes, streamFile, fromCache, null, null);
        }

        ResolvedAsset(String mime, String encoding, long length, long lastModified, byte[] cachedBytes,
                      File streamFile, boolean fromCache,
                      Map<String, String> immutableHeaders, Map<String, String> noCacheHeaders) {
            this.mime = mime;
            this.encoding = encoding;
            this.length = length;
            this.lastModified = lastModified;
            this.cachedBytes = cachedBytes;
            this.streamFile = streamFile;
            this.fromCache = fromCache;
            this.immutableHeaders = immutableHeaders;
            this.noCacheHeaders = noCacheHeaders;
        }

        Map<String, String> responseHeaders(boolean versioned) {
            Map<String, String> pre = versioned ? immutableHeaders : noCacheHeaders;
            return pre != null ? pre : buildResponseHeaders(length, versioned);
        }

        public InputStream openStream() {
            if (cachedBytes != null) {
                return new ByteArrayInputStream(cachedBytes);
            }
            int bufSize = (int) Math.min(MAX_BUF_BYTES, Math.max(MIN_BUF_BYTES, length));
            try {
                return new BufferedInputStream(new FileInputStream(streamFile), bufSize);
            } catch (Exception e) {
                return null;
            }
        }
    }

    private static final class CachedAsset {
        final byte[] bytes;
        final long length;
        final long lastModified;
        final String mime;
        final String encoding;
        final Map<String, String> immutableHeaders;
        final Map<String, String> noCacheHeaders;

        CachedAsset(byte[] bytes, long length, long lastModified, String mime, String encoding) {
            this.bytes = bytes;
            this.length = length;
            this.lastModified = lastModified;
            this.mime = mime;
            this.encoding = encoding;
            this.immutableHeaders = buildResponseHeaders(length, true);
            this.noCacheHeaders = buildResponseHeaders(length, false);
        }
    }

    private static Map<String, String> buildResponseHeaders(long length, boolean versioned) {
        Map<String, String> headers = new HashMap<>(4);
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", versioned
                ? "public, max-age=31536000, immutable"
                : "no-cache");
        headers.put("Content-Length", String.valueOf(length));
        return Collections.unmodifiableMap(headers);
    }

    private static boolean hasVersionQueryParam(String encodedQuery) {
        if (encodedQuery == null || encodedQuery.isEmpty()) {
            return false;
        }
        int len = encodedQuery.length();
        int start = 0;
        while (start < len) {
            int amp = encodedQuery.indexOf('&', start);
            int end = amp < 0 ? len : amp;
            if (end - start > 2 && encodedQuery.charAt(start) == 'v' && encodedQuery.charAt(start + 1) == '=') {
                return true;
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        return false;
    }

    private static final class WebRoot {
        final File filesDir;
        final File webDir;
        final String canonicalWeb;

        WebRoot(File filesDir, File webDir, String canonicalWeb) {
            this.filesDir = filesDir;
            this.webDir = webDir;
            this.canonicalWeb = canonicalWeb;
        }
    }

    private final Object cacheLock = new Object();
    private final LinkedHashMap<String, CachedAsset> cache =
            new LinkedHashMap<>(32, 0.75f, true);
    private final LinkedHashMap<String, String> pathCache =
            new LinkedHashMap<>(64, 0.75f, true);
    private long cacheTotalBytes;

    private volatile WebRoot cachedWebRoot;
    private volatile File cachedWebDir;
    private volatile String cachedCanonicalWeb;

    private WebRoot resolveWebRoot(Context context) {
        File filesDir = context.getFilesDir();
        WebRoot root = cachedWebRoot;
        if (root != null && filesDir.equals(root.filesDir)) {
            return root;
        }
        try {
            File webDir = new File(filesDir, "web");
            String canonicalWeb = webDir.getCanonicalPath();
            WebRoot resolved = new WebRoot(filesDir, webDir, canonicalWeb);
            if (webDir.isDirectory()) {
                cachedWebRoot = resolved;
            }
            return resolved;
        } catch (Exception e) {
            return null;
        }
    }

    public WebResourceResponse intercept(Context context, Uri uri, String method, int enginePort) {
        if (context == null || uri == null || !"GET".equalsIgnoreCase(method)) {
            return null;
        }
        if (!TrustedCoreOrigin.matches(uri, enginePort)) {
            return null;
        }
        String path = uri.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return null;
        }
        // This document must reach the HTTPS listener to prime Chromium TLS.
        if (WebViewHost.TLS_PATH.equals(path)) return null;
        // Do not intercept RPC or streaming API endpoints
        if (path.startsWith("/exa.") || path.startsWith("/jetski.") || path.contains("Service")
                || path.contains("connect-websocket")) {
            return null;
        }
        if (path.contains("..") || path.indexOf('\0') >= 0) {
            return null;
        }
        WebRoot root = resolveWebRoot(context);
        if (root == null) {
            return null;
        }
        // Versioned asset URLs (?v=...) allow Chromium/V8 to persist compiled bytecode cache across restarts.
        boolean hasVersion = hasVersionQueryParam(uri.getEncodedQuery());
        String relPath = path.startsWith("/") ? path.substring(1) : path;
        ResolvedAsset asset;
        try {
            asset = resolveAsset(root.webDir, root.canonicalWeb, relPath, hasVersion);
        } catch (Exception e) {
            Log.w(TAG, "intercept failed for " + path, e);
            return null;
        }
        if (asset == null) {
            return null;
        }
        InputStream body = asset.openStream();
        if (body == null) {
            return null;
        }
        return new WebResourceResponse(asset.mime, asset.encoding, 200, "OK",
                asset.responseHeaders(hasVersion), body);
    }

    /**
     * Resolves {@code relPath} under {@code webDir}, enforcing canonical containment and
     * serving small files from the in-memory LRU cache. Returns {@code null} for paths
     * outside the web root or for unreadable files.
     */
    public ResolvedAsset resolveAsset(File webDir, String relPath) {
        if (webDir == null) {
            return null;
        }
        String canonicalWeb = webDir.equals(cachedWebDir) ? cachedCanonicalWeb : null;
        if (canonicalWeb == null) {
            try {
                canonicalWeb = webDir.getCanonicalPath();
                cachedWebDir = webDir;
                cachedCanonicalWeb = canonicalWeb;
            } catch (Exception e) {
                return null;
            }
        }
        return resolveAsset(webDir, canonicalWeb, relPath, false);
    }

    public ResolvedAsset resolveAsset(File webDir, String canonicalWeb, String relPath) {
        return resolveAsset(webDir, canonicalWeb, relPath, false);
    }

    public ResolvedAsset resolveAsset(File webDir, String canonicalWeb, String relPath, boolean immutable) {
        if (webDir == null || canonicalWeb == null || relPath == null || relPath.isEmpty()
                || relPath.contains("..") || relPath.indexOf('\0') >= 0) {
            return null;
        }
        String pathKey = canonicalWeb + "\0" + relPath;
        String canonicalTarget;
        synchronized (cacheLock) {
            canonicalTarget = pathCache.get(pathKey);
        }
        if (canonicalTarget == null) {
            try {
                canonicalTarget = new File(webDir, relPath).getCanonicalPath();
            } catch (Exception e) {
                return null;
            }
            if (!canonicalTarget.startsWith(canonicalWeb + File.separator)
                    && !canonicalTarget.equals(canonicalWeb)) {
                return null;
            }
            synchronized (cacheLock) {
                if (pathCache.size() >= MAX_PATH_CACHE_ENTRIES) {
                    Iterator<String> it = pathCache.keySet().iterator();
                    if (it.hasNext()) {
                        it.next();
                        it.remove();
                    }
                }
                pathCache.put(pathKey, canonicalTarget);
            }
        }
        if (immutable) {
            synchronized (cacheLock) {
                CachedAsset hit = cache.get(canonicalTarget);
                if (hit != null) {
                    return new ResolvedAsset(hit.mime, hit.encoding, hit.length, hit.lastModified,
                            hit.bytes, null, true, hit.immutableHeaders, hit.noCacheHeaders);
                }
            }
        }
        File target = new File(canonicalTarget);
        long[] meta = statRegularFile(target);
        if (meta == null) {
            synchronized (cacheLock) {
                pathCache.remove(pathKey);
            }
            return null;
        }
        long len = meta[0];
        long mtime = meta[1];
        synchronized (cacheLock) {
            CachedAsset hit = cache.get(canonicalTarget);
            if (hit != null && hit.length == len && hit.lastModified == mtime) {
                return new ResolvedAsset(hit.mime, hit.encoding, len, mtime, hit.bytes, null, true,
                        hit.immutableHeaders, hit.noCacheHeaders);
            }
            if (hit != null) {
                cache.remove(canonicalTarget);
                cacheTotalBytes -= hit.bytes.length;
            }
        }
        String mime = MimeTypes.getMimeType(target.getName());
        String encoding = MimeTypes.isTextMime(mime) ? "UTF-8" : null;

        if (len > MAX_CACHED_FILE_BYTES) {
            return new ResolvedAsset(mime, encoding, len, mtime, null, target, false);
        }
        byte[] bytes = new byte[(int) len];
        try (InputStream in = new FileInputStream(target)) {
            int off = 0;
            while (off < bytes.length) {
                int read = in.read(bytes, off, bytes.length - off);
                if (read <= 0) {
                    break;
                }
                off += read;
            }
            if (off != bytes.length) {
                return new ResolvedAsset(mime, encoding, len, mtime, null, target, false);
            }
        } catch (Exception e) {
            return new ResolvedAsset(mime, encoding, len, mtime, null, target, false);
        }

        CachedAsset entry = new CachedAsset(bytes, len, mtime, mime, encoding);
        synchronized (cacheLock) {
            evictLocked(bytes.length);
            cache.put(canonicalTarget, entry);
            cacheTotalBytes += bytes.length;
        }
        return new ResolvedAsset(mime, encoding, len, mtime, bytes, null, false,
                entry.immutableHeaders, entry.noCacheHeaders);
    }

    private static long[] statRegularFile(File target) {
        try {
            StructStat st = Os.stat(target.getPath());
            if (st != null && OsConstants.S_ISREG(st.st_mode)) {
                return new long[]{st.st_size, st.st_mtime * 1000L};
            }
            return null;
        } catch (Throwable ignored) {
            // Pure-JVM unit tests lack android.system.Os.
            if (!target.isFile() || !target.canRead()) {
                return null;
            }
            return new long[]{target.length(), target.lastModified()};
        }
    }

    public int cachedEntryCount() {
        synchronized (cacheLock) {
            return cache.size();
        }
    }

    public long cachedTotalBytes() {
        synchronized (cacheLock) {
            return cacheTotalBytes;
        }
    }

    public void clearCache() {
        synchronized (cacheLock) {
            cache.clear();
            cacheTotalBytes = 0L;
        }
    }

    private void evictLocked(int incomingBytes) {
        while (!cache.isEmpty()
                && (cache.size() >= MAX_CACHED_ENTRIES
                || cacheTotalBytes + incomingBytes > MAX_CACHE_TOTAL_BYTES)) {
            Iterator<Map.Entry<String, CachedAsset>> it = cache.entrySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            CachedAsset eldest = it.next().getValue();
            it.remove();
            cacheTotalBytes -= eldest.bytes.length;
        }
    }
}
