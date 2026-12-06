package com.agy.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Size-bounded ConnectRPC streaming envelope parser with oversized-frame draining.
 * Each message is: 1 flag byte + 4-byte unsigned big-endian size + payload.
 */
public final class ConnectFrameReader {

    public static final int MAX_MESSAGE_BYTES = 4 * 1024 * 1024;

    public static final class FrameHeader {
        public final int flags;
        public final long size;

        FrameHeader(int flags, long size) {
            this.flags = flags;
            this.size = size;
        }

        public boolean isEndStream() {
            return (flags & 0x02) != 0;
        }
    }

    public static final class Frame {
        public final int flags;
        public final byte[] payload;
        public final boolean truncated;

        Frame(int flags, byte[] payload, boolean truncated) {
            this.flags = flags;
            this.payload = payload;
            this.truncated = truncated;
        }

        public boolean isEndStream() {
            return (flags & 0x02) != 0;
        }
    }

    private ConnectFrameReader() {
    }

    /** Writes a 5-byte Connect server-stream request envelope. */
    public static void writeRequest(OutputStream output, byte[] payload) throws IOException {
        if (payload == null || payload.length > MAX_MESSAGE_BYTES) {
            throw new IOException("Connect request exceeds size limit");
        }
        int size = payload.length;
        output.write(0);
        output.write((size >>> 24) & 255);
        output.write((size >>> 16) & 255);
        output.write((size >>> 8) & 255);
        output.write(size & 255);
        output.write(payload);
        output.flush();
    }

    /** Reads the 5-byte Connect frame header, or returns null at clean EOF. */
    public static FrameHeader readNextHeader(InputStream stream) throws IOException {
        int flags = stream.read();
        if (flags == -1) {
            return null;
        }
        if ((flags & ~0x03) != 0) {
            throw new IOException("Unsupported Connect frame flags: " + flags);
        }
        byte[] header = new byte[4];
        readFully(stream, header);
        long size = ((long) (header[0] & 255) << 24)
                | ((long) (header[1] & 255) << 16)
                | ((long) (header[2] & 255) << 8)
                | (long) (header[3] & 255);
        if (size > Integer.MAX_VALUE) {
            throw new IOException("Connect payload size overflow: " + size);
        }
        return new FrameHeader(flags, size);
    }

    /** Returns null ONLY when no bytes are available at a clean EOF. */
    public static Frame next(InputStream stream) throws IOException {
        FrameHeader hdr = readNextHeader(stream);
        if (hdr == null) {
            return null;
        }
        int flags = hdr.flags;
        long size = hdr.size;
        if (size <= MAX_MESSAGE_BYTES) {
            byte[] message = new byte[(int) size];
            readFully(stream, message);
            return new Frame(flags, message, false);
        }
        // Oversized initial snapshot frame (>4 MiB): retain head containing status/header
        // fields and drain remaining bytes so stream framing stays synchronized.
        byte[] head = new byte[MAX_MESSAGE_BYTES];
        readFully(stream, head);
        drainFully(stream, size - MAX_MESSAGE_BYTES);
        return new Frame(flags, head, true);
    }

    public static void drainFully(InputStream stream, long count) throws IOException {
        byte[] buf = new byte[8192];
        long remaining = count;
        while (remaining > 0) {
            int toRead = (int) Math.min((long) buf.length, remaining);
            int n = stream.read(buf, 0, toRead);
            if (n < 0) {
                throw new EOFException("Truncated Connect frame during drain");
            }
            if (n == 0) {
                throw new IOException("Connect stream stalled during drain");
            }
            remaining -= n;
        }
    }

    private static void readFully(InputStream stream, byte[] target) throws IOException {
        int off = 0;
        while (off < target.length) {
            int n = stream.read(target, off, target.length - off);
            if (n < 0) {
                throw new EOFException("Truncated Connect frame");
            }
            if (n == 0) {
                throw new IOException("Connect stream stalled");
            }
            off += n;
        }
    }
}
