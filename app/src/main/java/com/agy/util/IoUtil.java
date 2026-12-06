package com.agy.util;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.Arrays;

/** Generic stream/file plumbing shared across installers and runtime code. */
public final class IoUtil {

    private static final ThreadLocal<byte[]> PIPE_BUF = new ThreadLocal<byte[]>() {
        @Override
        protected byte[] initialValue() {
            return new byte[64 * 1024];
        }
    };

    private IoUtil() {
    }

    static byte[] pipeBuffer() {
        return PIPE_BUF.get();
    }

    public static void pipe(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = PIPE_BUF.get();
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
    }

    public static byte[] readFileBytes(File file) throws IOException {
        long len = file.length();
        try (FileInputStream in = new FileInputStream(file)) {
            if (len < 0 || len > Integer.MAX_VALUE) {
                return readAllBytes(in);
            }
            byte[] buf = new byte[(int) len];
            int read = readFully(in, buf);
            int next = in.read();
            if (next < 0) {
                return read == buf.length ? buf : Arrays.copyOf(buf, read);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(read + 8192);
            out.write(buf, 0, read);
            out.write(next);
            pipe(in, out);
            return out.toByteArray();
        }
    }

    public static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    public static String readAll(InputStream in, String charset) throws IOException {
        return new String(readAllBytes(in), Charset.forName(charset));
    }

    public static int readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int read = in.read(buf, off, buf.length - off);
            if (read < 0) {
                break;
            }
            off += read;
        }
        return off;
    }

    public static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    public static void deleteQuietly(File file) {
        if (file != null && file.exists() && !file.delete()) {
            // best-effort cleanup
        }
    }
}
