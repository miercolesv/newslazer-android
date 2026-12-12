package org.newslazer.mobile;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.zip.CRC32;

/** Decodes one yEnc block from an NNTP body after NNTP dot unstuffing. */
public final class Yenc extends OutputStream {
    private enum State { PREAMBLE, PART_HEADER, DATA, END }

    private static final String BEGIN = "=ybegin ";
    private static final String PART = "=ypart ";
    private static final String END = "=yend ";

    private final OutputStream destination;
    private final CRC32 crc = new CRC32();
    private final byte[] line = new byte[64 * 1024];
    private State state = State.PREAMBLE;
    private int lineLength;
    private long fileSize;
    private long firstByte;
    private long lastByte;
    private long partNumber;
    private long decodedBytes;
    private long fileChecksum = -1;
    private String name;
    private boolean finished;
    private IOException failure;

    public Yenc(OutputStream destination) {
        this.destination = Objects.requireNonNull(destination, "destination");
    }

    @Override public void write(int value) throws IOException {
        ensureWritable();
        try {
            append(value & 255);
        } catch (IOException error) {
            failure = error;
            throw error;
        }
    }

    @Override public void write(byte[] buffer, int offset, int length) throws IOException {
        Objects.requireNonNull(buffer, "buffer");
        if (offset < 0 || length < 0 || offset > buffer.length - length) {
            throw new IndexOutOfBoundsException();
        }
        ensureWritable();
        try {
            for (int i = offset; i < offset + length; i++) {
                append(buffer[i] & 255);
            }
        } catch (IOException error) {
            failure = error;
            throw error;
        }
    }

    /** Checks that the full block was decoded, leaving the destination open. */
    public void finish() throws IOException {
        if (finished) return;
        ensureWritable();
        try {
            if (lineLength != 0) completeLine();
            if (state != State.END) {
                throw invalid(state == State.PREAMBLE ? "missing header" : "missing trailer");
            }
            finished = true;
        } catch (IOException error) {
            failure = error;
            throw error;
        }
    }

    @Override public void close() throws IOException {
        finish();
    }

    /** First decoded byte offset, counting from 1. Available after finish. */
    public long begin() {
        requireFinished();
        return firstByte;
    }

    /** Last decoded byte offset, or 0 for an empty file. Available after finish. */
    public long end() {
        requireFinished();
        return lastByte;
    }

    public long totalSize() {
        requireFinished();
        return fileSize;
    }

    /** Full file CRC from this block, or -1 when omitted. Available after finish. */
    public long fileCrc32() {
        requireFinished();
        return fileChecksum;
    }

    /** Untrusted filename from the article body. Available after finish. */
    public String filename() {
        requireFinished();
        return name;
    }

    private void append(int value) throws IOException {
        if (value == '\n') {
            completeLine();
            return;
        }
        if (lineLength == line.length) throw invalid("line exceeds 64 KiB");
        line[lineLength++] = (byte) value;
    }

    private void completeLine() throws IOException {
        int length = lineLength;
        lineLength = 0;
        if (length != 0 && line[length - 1] == '\r') length--;

        switch (state) {
            case PREAMBLE:
                if (startsWith(BEGIN, length)) parseHeader(length);
                break;
            case PART_HEADER:
                if (!startsWith(PART, length)) throw invalid("missing part header");
                parsePartHeader(length);
                break;
            case DATA:
                if (startsWith(END, length)) {
                    validateTrailer(length);
                    state = State.END;
                } else if (startsWith(BEGIN, length) || startsWith(PART, length)) {
                    throw invalid("unexpected header in encoded data");
                } else {
                    decodeLine(length);
                }
                break;
            case END:
                if (startsWith(BEGIN, length)) throw invalid("multiple blocks in one article");
                break;
        }
    }

    private void parseHeader(int length) throws IOException {
        String header = new String(line, BEGIN.length(), length - BEGIN.length(),
                StandardCharsets.ISO_8859_1);
        int nameStart = header.indexOf(" name=");
        if (nameStart < 0 || nameStart + 6 == header.length()) {
            throw invalid("missing filename");
        }
        name = header.substring(nameStart + 6);
        String fields = header.substring(0, nameStart);
        fileSize = number(field(fields, "size"), "size", 0);
        String part = field(fields, "part");
        firstByte = 1;
        lastByte = fileSize;
        if (part != null) {
            partNumber = number(part, "part", 1);
            state = State.PART_HEADER;
        } else {
            state = State.DATA;
        }
    }

    private void parsePartHeader(int length) throws IOException {
        String fields = new String(line, PART.length(), length - PART.length(),
                StandardCharsets.US_ASCII);
        firstByte = number(field(fields, "begin"), "part begin", 1);
        lastByte = number(field(fields, "end"), "part end", firstByte);
        if (lastByte > fileSize) throw invalid("part range exceeds file size");
        state = State.DATA;
    }

    private void decodeLine(int length) throws IOException {
        int outputLength = 0;
        for (int i = 0; i < length; i++) {
            int value = line[i] & 255;
            if (value == '=') {
                if (++i == length) throw invalid("incomplete escape");
                value = (line[i] & 255) - 64;
            } else if (value == 0 || value == '\r') {
                throw invalid("unescaped control byte");
            }
            line[outputLength++] = (byte) (value - 42);
        }
        long expectedBytes = lastByte - firstByte + 1;
        if (outputLength > expectedBytes - decodedBytes) {
            throw invalid("decoded data exceeds declared size");
        }
        destination.write(line, 0, outputLength);
        crc.update(line, 0, outputLength);
        decodedBytes += outputLength;
    }

    private void validateTrailer(int length) throws IOException {
        String fields = new String(line, END.length(), length - END.length(),
                StandardCharsets.US_ASCII);
        long expectedBytes = lastByte - firstByte + 1;
        if (decodedBytes != expectedBytes
                || number(field(fields, "size"), "trailer size", 0) != decodedBytes) {
            throw invalid("decoded size does not match header and trailer");
        }

        String part = field(fields, "part");
        if (part != null && number(part, "trailer part", 1) != partNumber) {
            throw invalid("part number does not match header");
        }
        String partChecksum = field(fields, "pcrc32");
        if (partChecksum != null && checksum(partChecksum) != crc.getValue()) {
            throw invalid("part CRC32 mismatch");
        }
        String wholeChecksum = field(fields, "crc32");
        if (wholeChecksum != null) {
            fileChecksum = checksum(wholeChecksum);
            if (decodedBytes == fileSize && fileChecksum != crc.getValue()) {
                throw invalid("file CRC32 mismatch");
            }
        }
    }

    private boolean startsWith(String marker, int length) {
        if (length < marker.length()) return false;
        for (int i = 0; i < marker.length(); i++) {
            if (line[i] != marker.charAt(i)) return false;
        }
        return true;
    }

    private static String field(String fields, String name) throws IOException {
        String key = name + "=";
        String value = null;
        for (String token : fields.split(" +")) {
            if (token.startsWith(key)) {
                if (value != null) throw invalid("duplicate " + name + " field");
                value = token.substring(key.length());
            }
        }
        return value;
    }

    private static long number(String value, String name, long minimum) throws IOException {
        if (value != null && value.matches("[0-9]+")) {
            try {
                long number = Long.parseLong(value);
                if (number >= minimum) return number;
            } catch (NumberFormatException ignored) {
                // Values outside the supported range are invalid.
            }
        }
        throw invalid("invalid " + name);
    }

    private static long checksum(String value) throws IOException {
        if (!value.matches("[0-9a-fA-F]{1,8}")) throw invalid("invalid CRC32");
        return Long.parseLong(value, 16);
    }

    private void ensureWritable() throws IOException {
        if (failure != null) throw new IOException(failure.getMessage(), failure);
        if (finished) throw new IOException("yEnc stream is finished");
    }

    private void requireFinished() {
        if (!finished) throw new IllegalStateException("yEnc stream is not finished");
    }

    private static IOException invalid(String detail) {
        return new IOException("Invalid yEnc data: " + detail);
    }
}
