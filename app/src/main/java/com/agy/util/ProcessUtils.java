package com.agy.util;

import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/** Process helpers: interrupts, liveness and bounded wait/drain. */
public final class ProcessUtils {

    private ProcessUtils() {
    }

    public static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static boolean isAlive(Process proc) {
        try {
            proc.exitValue();
            return false;
        } catch (IllegalThreadStateException stillRunning) {
            return true;
        }
    }

    public static int exitCode(Process proc) {
        try {
            return proc.exitValue();
        } catch (IllegalThreadStateException stillRunning) {
            return -1;
        }
    }

    /** Drains stdout in a background thread while waiting up to {@code timeout}; true when it exited in time. */
    public static boolean drainAndWait(final Process p, long timeout, TimeUnit unit) {
        Thread drainThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try (InputStream in = p.getInputStream()) {
                    StreamDrain.drain(in);
                } catch (Exception ignored) {
                }
            }
        }, "ProcessDrain");
        drainThread.setDaemon(true);
        drainThread.start();
        try {
            boolean finished = p.waitFor(timeout, unit);
            if (!finished) {
                p.destroyForcibly();
                try { p.getInputStream().close(); } catch (Exception ignored) {}
                drainThread.interrupt();
                try { drainThread.join(250); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }
            try { drainThread.join(500); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            try { p.getInputStream().close(); } catch (Exception ignored) {}
            drainThread.interrupt();
            return false;
        }
    }
}
