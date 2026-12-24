package com.agy.core;

import com.agy.util.ProcessUtils;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** One certificate per core process. Never send application data on the discovery socket. */
final class CoreTlsPin {
    final byte[] digest;
    final SSLSocketFactory factory;

    CoreTlsPin(byte[] digest) throws Exception {
        if (digest.length != 32) throw new CertificateException("Invalid core pin");
        this.digest = digest.clone();
        factory = factoryFor(this.digest);
    }

    static boolean announced(String line, int port) {
        return line.endsWith("] Language server listening on fixed port at " + port + " for HTTPS (gRPC)");
    }

    // Only the supervisor can bootstrap, after the child reports a successful
    // exclusive bind through its private pipe. Check liveness on both sides
    // of the handshake so a replacement listener cannot inherit its trust.
    static CoreTlsPin discover(Process child, int port) throws Exception {
        if (!ProcessUtils.isAlive(child)) throw new IOException("Core exited");
        try (SSLSocket socket = (SSLSocket) factoryFor(null).createSocket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 800);
            socket.setSoTimeout(800);
            socket.startHandshake();
            byte[] der = socket.getSession().getPeerCertificates()[0].getEncoded();
            if (!ProcessUtils.isAlive(child)) throw new IOException("Core exited during TLS setup");
            return new CoreTlsPin(sha256(der));
        }
    }

    static byte[] sha256(byte[] der) throws CertificateException {
        try {
            return MessageDigest.getInstance("SHA-256").digest(der);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new CertificateException(e);
        }
    }

    private static SSLSocketFactory factoryFor(byte[] expected) throws Exception {
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[] {new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client certificates unsupported");
            }
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length != 1) throw new CertificateException("Expected one core certificate");
                X509Certificate leaf = chain[0];
                if (expected == null) {
                    try {
                        leaf.verify(leaf.getPublicKey());
                    } catch (java.security.GeneralSecurityException e) {
                        throw new CertificateException("Expected self-signed core certificate", e);
                    }
                } else if (!MessageDigest.isEqual(expected, sha256(leaf.getEncoded()))) {
                    throw new CertificateException("Core certificate changed");
                }
            }
        }}, null);
        return tls.getSocketFactory();
    }
}
