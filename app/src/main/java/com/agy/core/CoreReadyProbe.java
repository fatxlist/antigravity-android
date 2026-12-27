package com.agy.core;

import android.content.Context;
import android.net.http.SslCertificate;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.Base64;

import com.agy.util.CoreUrl;
import com.agy.util.ProcessUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** One-shot HTTPS and certificate-pin probe of the embedded core origin. */
public final class CoreReadyProbe {

    private static final String TAG = "CoreReadyProbe";
    public static final long READY_TIMEOUT_MS = 60000;
    /** Re-probe gap while the core boots. */
    private static final long RETRY_SLEEP_MS = 25;
    private static volatile byte[] expectedCertDigest;
    private static volatile byte[] sessionCertDigest;
    private static X509Certificate sessionCert;
    private static String sessionDer;
    private static volatile SSLSocketFactory pinnedLoopbackSocketFactory;
    private static volatile SSLSocketFactory inspectSocketFactory;
    private static volatile X509Certificate cachedBundledCert;
    private static final Pattern CN_LOCALHOST_PATTERN =
            Pattern.compile("(?:^|,\\s*)cn=localhost(?:\\s*,|$)");
    private static volatile long currentRetrySleepMs = RETRY_SLEEP_MS;
    private static final long MAX_RETRY_SLEEP_MS = 200;

    private static SSLSocketFactory getInspectSocketFactory() throws Exception {
        SSLSocketFactory cached = inspectSocketFactory;
        if (cached != null) return cached;
        synchronized (CoreReadyProbe.class) {
            if (inspectSocketFactory == null) {
                TrustManager[] inspectTrust = new TrustManager[]{
                        new X509TrustManager() {
                            @Override
                            public void checkClientTrusted(X509Certificate[] chain, String authType) {
                            }

                            @Override
                            public void checkServerTrusted(X509Certificate[] chain, String authType) {
                            }

                            @Override
                            public X509Certificate[] getAcceptedIssuers() {
                                return new X509Certificate[0];
                            }
                        }
                };
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, inspectTrust, new SecureRandom());
                inspectSocketFactory = ctx.getSocketFactory();
            }
            return inspectSocketFactory;
        }
    }

    /** Clears the per-boot captured certificate pin (call on core start/stop). */
    public static synchronized void resetSessionCertDigest() {
        sessionCert = null;
        sessionDer = null;
        sessionCertDigest = null;
        pinnedLoopbackSocketFactory = null;
        currentRetrySleepMs = RETRY_SLEEP_MS;
    }

    // Only the supervisor captures a pin. UI processes receive the public leaf
    // through signature-protected IPC or the app-private live process snapshot.
    static synchronized String sessionCertificate() {
        return sessionDer;
    }

    private static synchronized boolean capture(X509Certificate leaf) throws Exception {
        byte[] der = leaf.getEncoded();
        byte[] digest = sha256(der);
        if (sessionCertDigest != null) {
            return MessageDigest.isEqual(sessionCertDigest, digest);
        }
        sessionDer = Base64.encodeToString(der, Base64.NO_WRAP);
        sessionCert = leaf;
        sessionCertDigest = digest;
        pinnedLoopbackSocketFactory = null;
        return true;
    }

    static synchronized boolean restoreSession(String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            resetSessionCertDigest();
            return true;
        }
        if (encoded.equals(sessionDer)) return true;
        resetSessionCertDigest();
        try {
            byte[] der = Base64.decode(encoded, Base64.NO_WRAP);
            X509Certificate leaf = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(der));
            leaf.checkValidity();
            return capture(leaf);
        } catch (Exception e) {
            Log.w(TAG, "Invalid core session certificate", e);
            return false;
        }
    }

    public static boolean hasSessionPin() {
        return sessionCertDigest != null;
    }

    private static final HostnameVerifier LOOPBACK_HOSTNAME_VERIFIER = new HostnameVerifier() {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            return "127.0.0.1".equals(hostname) || "localhost".equalsIgnoreCase(hostname);
        }
    };

    private CoreReadyProbe() {
    }

    /** Fast TCP loopback pre-check so polling skips TLS handshake setup while the core is still binding. */
    public static boolean isLoopbackPortOpen(int port, int timeoutMs) {
        if (port <= 0 || port > 65535) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), Math.max(10, timeoutMs));
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    public static boolean probeOnce(Context context, int port) {
        if (context == null) {
            return false;
        }
        if (!isLoopbackPortOpen(port, 50)) {
            return false;
        }
        HttpsURLConnection connection = null;
        boolean ready = false;
        int responseCode = -1;
        try {
            URL url = new URL(CoreUrl.startUrl(port));
            connection = (HttpsURLConnection) url.openConnection();
            configurePinnedLoopbackTls(context, connection);
            connection.setConnectTimeout(800);
            connection.setReadTimeout(800);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.connect();

            responseCode = connection.getResponseCode();
            if (responseCode >= 100 && responseCode <= 599) {
                Certificate[] chain = connection.getServerCertificates();
                if (chain.length > 0 && chain[0] instanceof X509Certificate) {
                    byte[] expected = sessionCertDigest;
                    if (expected == null) expected = expectedCertDigest(context);
                    byte[] actual = sha256(chain[0].getEncoded());
                    ready = expected != null && MessageDigest.isEqual(expected, actual);
                }
            }
        } catch (Exception ignored) {
            ready = false;
        } finally {
            if (connection != null) {
                try {
                    InputStream s = responseCode >= 400
                            ? connection.getErrorStream()
                            : (responseCode > 0 ? connection.getInputStream() : null);
                    if (s != null) {
                        s.close();
                    }
                } catch (Throwable ignored) {
                }
                connection.disconnect();
            }
        }
        if (!ready) {
            ready = probeAndCaptureSessionCert(port);
        }
        if (ready) {
            currentRetrySleepMs = RETRY_SLEEP_MS;
        } else {
            sleepWithBackoff();
        }
        return ready;
    }

    private static void sleepWithBackoff() {
        long ms = currentRetrySleepMs;
        currentRetrySleepMs = Math.min(MAX_RETRY_SLEEP_MS, ms * 2);
        ProcessUtils.sleep(ms);
    }

    /**
     * Core 2.42.0+ may generate an ephemeral self-signed CN=localhost cert per boot.
     * Verify CN=localhost and an HTTP/1.x or HTTP/2 response prefix before pinning for this boot.
     */
    static boolean probeAndCaptureSessionCert(int port) {
        try {
            SSLSocketFactory factory = getInspectSocketFactory();
            try (Socket raw = new Socket()) {
                raw.connect(new InetSocketAddress("127.0.0.1", port), 800);
                raw.setSoTimeout(800);
                try (SSLSocket ssl = (SSLSocket) factory
                        .createSocket(raw, "127.0.0.1", port, true)) {
                    ssl.startHandshake();
                    Certificate[] chain = ssl.getSession().getPeerCertificates();
                    if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate)) {
                        return false;
                    }
                    X509Certificate leaf = (X509Certificate) chain[0];
                    String subject = leaf.getSubjectX500Principal() != null
                            ? leaf.getSubjectX500Principal().getName().toLowerCase(Locale.US)
                            : "";
                    if (!CN_LOCALHOST_PATTERN.matcher(subject).find()) {
                        return false;
                    }
                    leaf.checkValidity();
                    leaf.verify(leaf.getPublicKey());
                    OutputStream out = ssl.getOutputStream();
                    out.write(("GET / HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    byte[] head = new byte[8];
                    int n = ssl.getInputStream().read(head);
                    if (n < 5) {
                        return false;
                    }
                    String prefix = new String(head, 0, n, StandardCharsets.US_ASCII);
                    if (!prefix.startsWith("HTTP/1.") && !prefix.startsWith("HTTP/2")) {
                        return false;
                    }
                    return capture(leaf);
                }
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Returns true iff the peer SslCertificate SHA-256 matches the per-boot or bundled core certificate. */
    public static boolean matchesCert(Context context, SslCertificate cert) {
        if (context == null || cert == null) {
            return false;
        }
        try {
            return matchesCert(context, extractX509(cert));
        } catch (Exception e) {
            Log.w(TAG, "certificate pin check failed: " + e.getMessage());
            return false;
        }
    }

    /** Returns true iff the peer X509Certificate SHA-256 matches the per-boot or bundled core certificate. */
    public static boolean matchesCert(Context context, X509Certificate x509) {
        if (context == null || x509 == null) {
            return false;
        }
        try {
            byte[] actual = sha256(x509.getEncoded());
            byte[] session = sessionCertDigest;
            if (session != null) {
                return MessageDigest.isEqual(session, actual);
            }
            byte[] expected = expectedCertDigest(context);
            if (expected == null || expected.length == 0) {
                return false;
            }
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) {
            Log.w(TAG, "certificate pin check failed: " + e.getMessage());
            return false;
        }
    }

    private static X509Certificate extractX509(SslCertificate cert) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            X509Certificate x509 = cert.getX509Certificate();
            if (x509 != null) {
                return x509;
            }
        }
        Bundle state = SslCertificate.saveState(cert);
        byte[] der = state != null ? state.getByteArray("x509-certificate") : null;
        if (der == null || der.length == 0) {
            return null;
        }
        Certificate parsed = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        return (parsed instanceof X509Certificate) ? (X509Certificate) parsed : null;
    }

    /**
     * Configures {@code conn} to pin loopback HTTPS against the active leaf (bundled PEM on older cores)
     * and accept only loopback hostnames ({@code 127.0.0.1} / {@code localhost}).
     */
    public static void configurePinnedLoopbackTls(Context context, HttpsURLConnection conn)
            throws Exception {
        if (context == null || conn == null) {
            throw new IllegalArgumentException("context and connection are required for loopback TLS pinning");
        }
        conn.setSSLSocketFactory(pinnedSocketFactory(context));
        conn.setHostnameVerifier(LOOPBACK_HOSTNAME_VERIFIER);
    }

    static SSLSocketFactory pinnedSocketFactory(Context context) throws Exception {
        SSLSocketFactory cached = pinnedLoopbackSocketFactory;
        if (cached != null) {
            return cached;
        }
        synchronized (CoreReadyProbe.class) {
            cached = pinnedLoopbackSocketFactory;
            if (cached != null) {
                return cached;
            }
            Certificate cert = sessionCert != null ? sessionCert : loadBundledCert(context);
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            ks.setCertificateEntry("agy_core_cert", cert);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, tmf.getTrustManagers(), new SecureRandom());
            cached = sslContext.getSocketFactory();
            pinnedLoopbackSocketFactory = cached;
            return cached;
        }
    }

    /** Pre-warms pinned SSLContext and cert digest off-thread while the core boots. */
    public static void prewarmAsync(final Context context) {
        if (context == null || (pinnedLoopbackSocketFactory != null && expectedCertDigest != null)) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    pinnedSocketFactory(appCtx);
                    expectedCertDigest(appCtx);
                } catch (Throwable ignored) {
                }
            }
        }, "AgyTlsPrewarm");
        t.setDaemon(true);
        t.start();
    }

    private static X509Certificate loadBundledCert(Context context) throws Exception {
        X509Certificate cached = cachedBundledCert;
        if (cached != null) {
            return cached;
        }
        int resourceId = context.getResources().getIdentifier(
                "agy_core_cert", "raw", context.getPackageName());
        if (resourceId == 0) {
            Log.e(TAG, "bundled core certificate resource is missing");
            throw new IOException("bundled core certificate resource is missing");
        }
        try (InputStream input = context.getResources().openRawResource(resourceId)) {
            Certificate certificate = CertificateFactory.getInstance("X.509")
                    .generateCertificate(input);
            if (!(certificate instanceof X509Certificate)) {
                throw new IOException("bundled core certificate is not X.509");
            }
            X509Certificate x509 = (X509Certificate) certificate;
            cachedBundledCert = x509;
            return x509;
        }
    }

    private static byte[] expectedCertDigest(Context context) throws Exception {
        byte[] cached = expectedCertDigest;
        if (cached != null) {
            return cached;
        }
        synchronized (CoreReadyProbe.class) {
            cached = expectedCertDigest;
            if (cached != null) {
                return cached;
            }
            try {
                X509Certificate certificate = loadBundledCert(context);
                cached = sha256(certificate.getEncoded());
                expectedCertDigest = cached;
                return cached;
            } catch (IOException missing) {
                return null;
            }
        }
    }

    private static byte[] sha256(byte[] input) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(input);
    }
}
