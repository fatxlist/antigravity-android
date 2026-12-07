package com.agy.core;

import android.content.Context;
import android.net.http.SslCertificate;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import com.agy.util.CoreUrl;
import com.agy.util.ProcessUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/** One-shot HTTPS and certificate-pin probe of the embedded core origin. */
public final class CoreReadyProbe {

    private static final String TAG = "CoreReadyProbe";
    public static final long READY_TIMEOUT_MS = 60000;
    /** Re-probe gap while the core boots. */
    private static final long RETRY_SLEEP_MS = 25;
    private static volatile byte[] expectedCertDigest;
    private static volatile SSLSocketFactory pinnedLoopbackSocketFactory;
    private static volatile X509Certificate cachedBundledCert;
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
            ProcessUtils.sleep(RETRY_SLEEP_MS);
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
                    byte[] expected = expectedCertDigest(context);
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
            ProcessUtils.sleep(RETRY_SLEEP_MS);
        }
        return ready;
    }

    /** Returns true iff the peer SslCertificate SHA-256 matches the bundled core certificate. */
    public static boolean matchesCert(Context context, SslCertificate cert) {
        if (context == null || cert == null) {
            return false;
        }
        try {
            byte[] expected = expectedCertDigest(context);
            if (expected == null || expected.length == 0) {
                return false;
            }
            X509Certificate x509 = extractX509(cert);
            if (x509 == null) {
                return false;
            }
            byte[] actual = sha256(x509.getEncoded());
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
     * Configures {@code conn} to pin loopback HTTPS against {@code res/raw/agy_core_cert}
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

    private static SSLSocketFactory pinnedSocketFactory(Context context) throws Exception {
        SSLSocketFactory cached = pinnedLoopbackSocketFactory;
        if (cached != null) {
            return cached;
        }
        synchronized (CoreReadyProbe.class) {
            cached = pinnedLoopbackSocketFactory;
            if (cached != null) {
                return cached;
            }
            Certificate cert = loadBundledCert(context);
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
