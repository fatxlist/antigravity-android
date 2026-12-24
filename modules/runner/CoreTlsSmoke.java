package com.agy.core;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;

/** Host integration test. Pass the loader and core command including --https_server_port 45159. */
public final class CoreTlsSmoke {
    private static final int PORT = 45159;

    private static void probe(CoreTlsPin pin) throws Exception {
        HttpsURLConnection conn = (HttpsURLConnection) new URL("https://127.0.0.1:" + PORT + "/").openConnection();
        conn.setSSLSocketFactory(pin.factory);
        conn.setHostnameVerifier((host, session) -> host.equals("127.0.0.1"));
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(10000);
        conn.setInstanceFollowRedirects(false);
        try {
            int status = conn.getResponseCode();
            if (status < 100 || status > 599) throw new AssertionError(status);
            System.out.println("Pinned HTTPS response " + status);
        } finally {
            conn.disconnect();
        }
    }

    private static CoreTlsPin awaitPin(Process child) throws Exception {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (true) {
            try {
                return CoreTlsPin.discover(child, PORT);
            } catch (java.io.IOException e) {
                if (!child.isAlive() || System.nanoTime() >= deadline) throw e;
                Thread.sleep(200);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        CoreTlsPin previous = null;
        for (int i = 0; i < 2; i++) {
            Process child = new ProcessBuilder(args).redirectErrorStream(true).start();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                String line;
                do {
                    line = in.readLine();
                    if (line == null) throw new AssertionError("Core exited before bind");
                    System.out.println(line);
                } while (!CoreTlsPin.announced(line, PORT));
                Thread drain = new Thread(() -> {
                    try { while (in.readLine() != null) {} } catch (java.io.IOException ignored) {}
                });
                drain.setDaemon(true);
                drain.start();
                try {
                    CoreTlsPin pin = awaitPin(child);
                    probe(pin);
                    if (previous != null) {
                        try {
                            probe(previous);
                            throw new AssertionError("Accepted stale TLS pin");
                        } catch (SSLHandshakeException expected) {
                            System.out.println("Rejected previous launch's certificate pin");
                        }
                    }
                    previous = pin;
                } finally {
                    child.destroyForcibly().waitFor();
                }
            } finally {
                child.destroyForcibly();
            }
        }
    }
}
