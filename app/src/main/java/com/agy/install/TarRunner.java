package com.agy.install;

import android.util.Log;

import com.agy.util.ProcessUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Extracts the bootstrap with toybox tar, then the plain system tar. */
public final class TarRunner {

    private static final String TAG = "TarRunner";

    private TarRunner() {
    }

    public static boolean runToyboxTar(File archive, File prefix, boolean gzip) {
        if (runTar(EnvPaths.TOYBOX, true, archive, prefix, gzip)) {
            return true;
        }
        return runTar(EnvPaths.TAR, false, archive, prefix, gzip);
    }

    public static boolean streamToyboxTar(java.io.InputStream raw, File prefix, boolean gzip) {
        if (streamTar(EnvPaths.TOYBOX, true, raw, prefix, gzip)) {
            return true;
        }
        return false;
    }

    private static boolean streamTar(String exe, boolean viaToybox, java.io.InputStream raw,
                                     File prefix, boolean gzip) {
        if (!new File(exe).isFile()) {
            return false;
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(exe);
        if (viaToybox) {
            cmd.add("tar");
        }
        cmd.add(gzip ? "-xzf" : "-xf");
        cmd.add("-");
        cmd.add("-C");
        cmd.add(prefix.getAbsolutePath());
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            final StringBuilder errOut = new StringBuilder();
            Thread drain = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] outBuf = new byte[8192];
                    try (java.io.InputStream is = p.getInputStream()) {
                        int r;
                        while ((r = is.read(outBuf)) != -1) {
                            if (errOut.length() < 4096) {
                                int take = Math.min(r, 4096 - errOut.length());
                                errOut.append(new String(outBuf, 0, take, java.nio.charset.StandardCharsets.UTF_8));
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "TarDrain");
            drain.setDaemon(true);
            drain.start();
            try (java.io.OutputStream procIn = p.getOutputStream()) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = raw.read(buf)) > 0) {
                    procIn.write(buf, 0, n);
                }
                procIn.flush();
            }
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                drain.join(2000);
                Log.w(TAG, "stream tar timed out: " + cmd);
                return false;
            }
            drain.join(2000);
            int rc = p.exitValue();
            if (rc != 0) {
                Log.w(TAG, "stream tar exit " + rc + ": " + cmd
                        + (errOut.length() > 0 ? " (" + errOut.toString().trim() + ")" : ""));
            }
            return rc == 0;
        } catch (Exception e) {
            Log.w(TAG, "stream tar failed " + cmd + ": " + e);
            return false;
        }
    }

    private static boolean runTar(String exe, boolean viaToybox, File archive, File prefix,
                                  boolean gzip) {
        if (!new File(exe).isFile()) {
            return false;
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(exe);
        if (viaToybox) {
            cmd.add("tar");
        }
        cmd.add(gzip ? "-xzf" : "-xf");
        cmd.add(archive.getAbsolutePath());
        cmd.add("-C");
        cmd.add(prefix.getAbsolutePath());
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            if (!ProcessUtils.drainAndWait(p, 120, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                Log.w(TAG, "tar timed out: " + cmd);
                return false;
            }
            int rc = p.exitValue();
            if (rc != 0) {
                Log.w(TAG, "tar exit " + rc + ": " + cmd);
            }
            return rc == 0;
        } catch (Exception e) {
            Log.w(TAG, "tar exec failed " + cmd + ": " + e);
            return false;
        }
    }
}
