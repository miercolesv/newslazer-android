package org.newslazer.mobile;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.DataFormatException;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;

/** Reads and writes the desktop catalog's length-prefixed XML messages. */
final class CatalogFrames {
    static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_LENGTH_DIGITS = 8;

    private CatalogFrames() {}

    static void write(OutputStream output, byte[] xml) throws IOException {
        write(output, xml, false);
    }

    static void write(OutputStream output, byte[] xml, boolean compressed) throws IOException {
        checkLength(xml.length);
        byte[] body = xml;
        if (compressed) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            for (int shift = 24; shift >= 0; shift -= 8) buffer.write(xml.length >>> shift);
            try (DeflaterOutputStream zlib = new DeflaterOutputStream(buffer)) {
                zlib.write(xml);
            }
            body = buffer.toByteArray();
            checkLength(body.length);
        }
        String header = (compressed ? "C" : "") + body.length + "\r\n";
        output.write(header.getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    static byte[] read(InputStream input) throws IOException {
        try (InputStream frame = open(input)) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = frame.read(buffer)) != -1) body.write(buffer, 0, count);
            return body.toByteArray();
        }
    }

    /** Opens a single frame without taking ownership of the underlying connection. */
    static InputStream open(InputStream input) throws IOException {
        int next = input.read();
        boolean compressed = next == 'C';
        if (compressed) next = input.read();
        int length = 0;
        int digits = 0;
        while (next >= '0' && next <= '9') {
            if (++digits > MAX_LENGTH_DIGITS) throw new IOException("Catalog frame length exceeds limit.");
            length = length * 10 + next - '0';
            next = input.read();
        }
        if (next == '\r') next = input.read();
        if (next < 0) throw new EOFException("Catalog connection ended inside a frame header.");
        if (next != '\n' || digits == 0) throw new IOException("Invalid catalog frame header.");
        checkLength(length);

        FrameBody body = new FrameBody(input, length);
        int first = body.read();
        // Legacy writers omit the compression marker. The first size byte is
        // then 0 or 1 for a frame within the limit.
        if (!compressed && (length < 4 || first > 1)) {
            body.prefix = first;
            return body;
        }
        if (length < 4) throw new IOException("Invalid compressed catalog frame.");
        int size = first;
        for (int i = 1; i < 4; i++) size = (size << 8) | body.read();
        if (size == 0 && length == 4) return body;
        checkLength(size);
        return new InflatedBody(body, length, size);
    }

    /** Limits reads to declared frame bytes, including any legacy padding. */
    private static final class FrameBody extends InputStream {
        private final InputStream source;
        private int remaining;
        private int prefix = -1;

        FrameBody(InputStream source, int length) {
            this.source = source;
            remaining = length;
        }

        @Override public int read() throws IOException {
            if (prefix != -1) {
                int value = prefix;
                prefix = -1;
                return value;
            }
            if (remaining == 0) return -1;
            int value = source.read();
            if (value == -1) throw truncated();
            remaining--;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int count) throws IOException {
            if (count == 0) return 0;
            if (prefix != -1) {
                buffer[offset] = (byte) read();
                return 1;
            }
            if (remaining == 0) return -1;
            int actual = source.read(buffer, offset, Math.min(remaining, count));
            if (actual == -1) throw truncated();
            if (actual == 0) throw new IOException("Catalog connection made no progress.");
            remaining -= actual;
            return actual;
        }

        private EOFException truncated() {
            return new EOFException("Catalog connection ended inside a frame.");
        }
    }

    private static final class InflatedBody extends InputStream {
        private final FrameBody body;
        private final Inflater zlib = new Inflater();
        private final byte[] compressed = new byte[8192];
        private final byte[] single = new byte[1];
        private final boolean allowPadding;
        private int remaining;
        private boolean verified;
        private boolean closed;

        InflatedBody(FrameBody body, int length, int size) {
            this.body = body;
            remaining = size;
            allowPadding = length == size + size / 100 + 17;
        }

        @Override public int read() throws IOException {
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xff;
        }

        @Override public int read(byte[] buffer, int offset, int count) throws IOException {
            if (closed) throw new IOException("Catalog frame is closed.");
            if (count == 0) return 0;
            if (verified) return -1;
            if (remaining == 0) {
                verifyEnd();
                return -1;
            }
            int actual = inflate(buffer, offset, Math.min(remaining, count));
            if (actual == 0) throw wrongSize();
            remaining -= actual;
            return actual;
        }

        private int inflate(byte[] buffer, int offset, int count) throws IOException {
            try {
                while (!zlib.finished()) {
                    int produced = zlib.inflate(buffer, offset, count);
                    if (produced > 0) return produced;
                    if (zlib.finished()) break;
                    if (zlib.needsDictionary() || !zlib.needsInput()) throw wrongSize();
                    int actual = body.read(compressed);
                    if (actual == -1) throw wrongSize();
                    zlib.setInput(compressed, 0, actual);
                }
                return 0;
            } catch (DataFormatException ex) {
                throw new IOException("Invalid zlib data in catalog frame.", ex);
            }
        }

        private void verifyEnd() throws IOException {
            // Validate the zlib trailer and reject additional expanded data.
            if (inflate(single, 0, 1) != 0) {
                throw new IOException("Compressed catalog frame exceeds its declared size.");
            }
            if (zlib.getRemaining() + body.remaining != 0) {
                // Older desktop writers leave the buffer at its original allocated
                // length. Drain only the padding inside that declared frame.
                if (!allowPadding) throw wrongSize();
                while (body.read(compressed) != -1) { }
            }
            verified = true;
        }

        private IOException wrongSize() {
            return new IOException("Compressed catalog frame does not match its declared size.");
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            zlib.end();
        }
    }

    private static void checkLength(int length) throws IOException {
        if (length <= 0 || length > MAX_BYTES) throw new IOException("Invalid catalog frame size.");
    }
}
