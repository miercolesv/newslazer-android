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
    private static final int MAX_BYTES = 16 * 1024 * 1024;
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

        byte[] body = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = input.read(body, offset, length - offset);
            if (count < 0) throw new EOFException("Catalog connection ended inside a frame.");
            if (count == 0) throw new IOException("Catalog connection made no progress.");
            offset += count;
        }

        // The desktop client accepts compressed response frames with no C marker.
        // A four-byte size below the limit starts with 0 or 1. UTF-8 XML cannot.
        if (compressed || (body.length >= 4 && (body[0] == 0 || body[0] == 1))) {
            return inflate(body);
        }
        return body;
    }

    private static byte[] inflate(byte[] body) throws IOException {
        if (body.length < 4) throw new IOException("Invalid compressed catalog frame.");
        int size = 0;
        for (int i = 0; i < 4; i++) size = (size << 8) | (body[i] & 0xff);
        if (size == 0 && body.length == 4) return new byte[0];
        checkLength(size);

        Inflater zlib = new Inflater();
        try {
            zlib.setInput(body, 4, body.length - 4);
            byte[] xml = new byte[size];
            int offset = 0;
            while (offset < xml.length && !zlib.finished()) {
                int count = zlib.inflate(xml, offset, xml.length - offset);
                if (count == 0) break;
                offset += count;
            }
            // Consume a possible end marker after the last output byte.
            if (offset == xml.length && !zlib.finished() && zlib.inflate(new byte[1]) != 0) {
                throw new IOException("Compressed catalog frame exceeds its declared size.");
            }
            // Desktop writers can leave the buffer at its original allocated
            // length instead of trimming it to the compressed payload.
            int legacyLength = size + size / 100 + 17;
            boolean validPadding = zlib.getRemaining() == 0 || body.length == legacyLength;
            if (offset != size || !zlib.finished() || !validPadding) {
                throw new IOException("Compressed catalog frame does not match its declared size.");
            }
            return xml;
        } catch (DataFormatException ex) {
            throw new IOException("Invalid zlib data in catalog frame.", ex);
        } finally {
            zlib.end();
        }
    }

    private static void checkLength(int length) throws IOException {
        if (length <= 0 || length > MAX_BYTES) throw new IOException("Invalid catalog frame size.");
    }
}
