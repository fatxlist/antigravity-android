package com.agy.core;

import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocketFactory;

/** Integration test against two local core instances with different ephemeral leaves. */
public final class SessionTlsTest {
    private SessionTlsTest() {}

    public static void main(String[] args) throws Exception {
        int first = Integer.parseInt(args[0]);
        int second = Integer.parseInt(args[1]);
        try {
            if (!CoreReadyProbe.probeAndCaptureSessionCert(first)) throw new AssertionError("capture");
            String encoded = CoreReadyProbe.sessionCertificate();
            if (CoreReadyProbe.probeAndCaptureSessionCert(second)) throw new AssertionError("repinned");
            CoreReadyProbe.resetSessionCertDigest();
            if (!CoreReadyProbe.restoreSession(encoded)) throw new AssertionError("restore");
            SSLSocketFactory old = CoreReadyProbe.pinnedSocketFactory(null);
            checkPage(first, old);
            try {
                checkPage(second, old);
                throw new AssertionError("accepted different leaf");
            } catch (SSLHandshakeException expected) {
                // A second core with the same hostname must not be trusted.
            }
            CoreReadyProbe.resetSessionCertDigest();
            if (!CoreReadyProbe.probeAndCaptureSessionCert(second)) throw new AssertionError("rotation");
            checkPage(second, CoreReadyProbe.pinnedSocketFactory(null));
            if (CoreReadyProbe.restoreSession("invalid") || CoreReadyProbe.hasSessionPin()) {
                throw new AssertionError("invalid state");
            }
            System.out.println("Session TLS capture, restore, rejection and rotation passed");
        } finally {
            CoreReadyProbe.resetSessionCertDigest();
        }
    }

    private static void checkPage(int port, SSLSocketFactory factory) throws Exception {
        URL url = new URL("https://127.0.0.1:" + port + "/agy-tls.html");
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        try {
            conn.setSSLSocketFactory(factory);
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            conn.setInstanceFollowRedirects(false);
            if (conn.getResponseCode() != 200) throw new AssertionError("TLS page unavailable");
        } finally {
            conn.disconnect();
        }
    }
}
