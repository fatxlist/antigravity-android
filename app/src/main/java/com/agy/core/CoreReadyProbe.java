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
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSession;

/** One-shot HTTPS and certificate-pin probe of the embedded core origin. */
public final class CoreReadyProbe {

    private static final String TAG = "CoreReadyProbe";
    public static final long READY_TIMEOUT_MS = 60000;
    /** Re-probe gap while the core boots. */
    private static final long RETRY_SLEEP_MS = 25;
    private static volatile CoreTlsPin activePin;
    private static volatile CoreTlsPin diskPin;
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
                    byte[] expected = pin(context).digest;
                    byte[] actual = CoreTlsPin.sha256(chain[0].getEncoded());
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

    /** Returns true iff the peer SslCertificate SHA-256 matches the current core certificate. */
    public static boolean matchesCert(Context context, SslCertificate cert) {
        if (context == null || cert == null) {
            return false;
        }
        try {
            byte[] expected = pin(context).digest;
            if (expected == null || expected.length == 0) {
                return false;
            }
            X509Certificate x509 = extractX509(cert);
            if (x509 == null) {
                return false;
            }
            byte[] actual = CoreTlsPin.sha256(x509.getEncoded());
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

    static void setActivePin(CoreTlsPin pin) {
        activePin = pin;
    }

    // WebView and the service can run in separate Android processes.
    private static CoreTlsPin pin(Context context) throws Exception {
        CoreTlsPin current = activePin;
        if (current != null) return current;
        java.io.File state = new java.io.File(context.getFilesDir(), CoreProcessSupervisor.CORE_STATE_REL_PATH);
        String raw = CoreIpc.readSmallFile(state, 32768);
        if (raw == null) throw new IOException("Core TLS pin unavailable");
        org.json.JSONObject json = new org.json.JSONObject(raw);
        if (!json.getBoolean("ready")) throw new IOException("Core not ready");
        byte[] digest = android.util.Base64.decode(json.getString("tls_sha256"), android.util.Base64.NO_WRAP);
        current = diskPin;
        if (current == null || !MessageDigest.isEqual(current.digest, digest)) {
            current = new CoreTlsPin(digest);
            diskPin = current;
        }
        return current;
    }

    public static void configurePinnedLoopbackTls(Context context, HttpsURLConnection conn)
            throws Exception {
        String host = conn.getURL().getHost();
        if (!LOOPBACK_HOSTNAME_VERIFIER.verify(host, null)) throw new IOException("Expected loopback core");
        conn.setSSLSocketFactory(pin(context).factory);
        conn.setHostnameVerifier(LOOPBACK_HOSTNAME_VERIFIER);
    }
}
