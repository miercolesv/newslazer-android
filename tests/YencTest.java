package org.newslazer.mobile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32;

public final class YencTest {
    public static void main(String[] args) throws IOException {
        roundTripAllBytes();
        checksMultipartRangeAndChecksums();
        rejectsCorruptArticles();
        System.out.println("YencTest passed");
    }

    private static void roundTripAllBytes() throws IOException {
        byte[] source = new byte[256];
        for (int i = 0; i < source.length; i++) source[i] = (byte) i;
        ByteArrayOutputStream article = new ByteArrayOutputStream();
        text(article, "Article preamble\r\n=ybegin line=128 size=256 name=test size=8.bin\r\n");
        encode(article, source);
        text(article, "=yend size=256 crc32=29058c73\r\nArticle postamble");
        final boolean[] closed = {false};
        ByteArrayOutputStream decoded = new ByteArrayOutputStream() {
            @Override public void close() {
                closed[0] = true;
            }
        };
        Yenc yenc = new Yenc(decoded);
        byte[] bytes = article.toByteArray();
        yenc.write(bytes[0]);
        for (int start = 1; start < bytes.length; start += 7) {
            yenc.write(bytes, start, Math.min(7, bytes.length - start));
        }
        yenc.close();
        check(Arrays.equals(source, decoded.toByteArray()), "all byte values round-trip");
        check(!closed[0], "destination remains open");
        check("test size=8.bin".equals(yenc.filename()), "filename can contain attribute tokens");
        check(yenc.begin() == 1 && yenc.end() == 256 && yenc.totalSize() == 256,
                "single-part range");
        check(yenc.fileCrc32() == 0x29058c73L, "whole-file CRC");
    }

    private static void checksMultipartRangeAndChecksums() throws IOException {
        byte[] firstPart = {1, 2, 3};
        byte[] secondPart = {4, 5, 6, 7};
        byte[] source = {1, 2, 3, 4, 5, 6, 7};
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        Yenc first = new Yenc(decoded);
        first.write(part(1, 1, firstPart, ""));
        first.finish();
        Yenc second = new Yenc(decoded);
        second.write(part(2, 4, secondPart, " crc32=" + crc32(source)));
        second.finish();
        check(Arrays.equals(source, decoded.toByteArray()), "multipart bytes accumulate");
        check(first.begin() == 1 && first.end() == 3 && first.totalSize() == source.length,
                "first part range");
        check(second.begin() == 4 && second.end() == 7 && second.totalSize() == source.length,
                "second part range");
        check(first.fileCrc32() == -1, "first part has no file CRC");
        check(second.fileCrc32() == Long.parseLong(crc32(source), 16), "last part has file CRC");

        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        Yenc emptyDecoder = new Yenc(empty);
        emptyDecoder.write(("=ybegin line=128 size=0 name=empty.bin\n=yend size=0")
                .getBytes(StandardCharsets.US_ASCII));
        emptyDecoder.finish();
        check(emptyDecoder.begin() == 1 && emptyDecoder.end() == 0 && empty.size() == 0,
                "empty single-part block without CRC or final newline");
    }

    private static void rejectsCorruptArticles() throws IOException {
        String header = "=ybegin line=128 size=1 name=a.bin\r\n";
        rejected("empty article", "");
        rejected("missing trailer", header + "A\r\n");
        rejected("premature trailer", header + "=yend size=1\r\n");
        rejected("size mismatch", header + "A\r\n=yend size=2\r\n");
        rejected("too much data", header + "AB\r\n=yend size=1\r\n");
        rejected("dangling escape", header + "=\r\n=yend size=1\r\n");
        rejected("wrong CRC", header + "A\r\n=yend size=1 crc32=0\r\n");
        rejected("duplicate CRC", header + "A\r\n=yend size=1 crc32=0 crc32=1\r\n");
        rejected("wrong part CRC", "=ybegin part=2 size=2 name=a.bin\r\n"
                + "=ypart begin=2 end=2\r\nA\r\n=yend size=1 part=2 pcrc32=0\r\n");
        rejected("wrong part number", "=ybegin part=2 size=2 name=a.bin\r\n"
                + "=ypart begin=2 end=2\r\nA\r\n=yend size=1 part=1\r\n");
        rejected("out of range offset", "=ybegin part=2 size=2 name=a.bin\r\n"
                + "=ypart begin=2 end=3\r\nAA\r\n=yend size=2\r\n");
        rejected("missing part header", "=ybegin part=2 size=2 name=a.bin\r\n"
                + "A\r\n=yend size=1\r\n");
        rejected("second block", header + "A\r\n=yend size=1\r\n"
                + header + "A\r\n=yend size=1\r\n");

        byte[] longLine = new byte[64 * 1024 + 1];
        Arrays.fill(longLine, (byte) 'A');
        rejected("oversized line", new String(longLine, StandardCharsets.US_ASCII));
    }

    private static void rejected(String scenario, String article) throws IOException {
        Yenc decoder = new Yenc(new ByteArrayOutputStream());
        try {
            decoder.write(article.getBytes(StandardCharsets.US_ASCII));
            decoder.finish();
            throw new AssertionError("Unexpected success for " + scenario);
        } catch (IOException expected) {
            try {
                decoder.finish();
                throw new AssertionError("Decoder lost failure for " + scenario);
            } catch (IOException preserved) {
                check(expected.getMessage().equals(preserved.getMessage()), "failure preserved");
            }
        }
    }

    private static byte[] part(int number, long offset, byte[] data, String extra) {
        ByteArrayOutputStream article = new ByteArrayOutputStream();
        text(article, "=ybegin part=" + number + " total=2 line=128 size=7 name=sample.bin\r\n");
        text(article, "=ypart begin=" + offset + " end=" + (offset + data.length - 1) + "\r\n");
        encode(article, data);
        text(article, "=yend size=" + data.length + " part=" + number + " pcrc32=" + crc32(data)
                + extra + "\r\n");
        return article.toByteArray();
    }

    private static void encode(ByteArrayOutputStream article, byte[] data) {
        for (int i = 0; i < data.length; i++) {
            int value = (data[i] + 42) & 255;
            if (value == 0 || value == '\n' || value == '\r' || value == '=') {
                article.write('=');
                value += 64;
            }
            article.write(value);
            if ((i + 1) % 70 == 0) text(article, "\r\n");
        }
        if (data.length % 70 != 0) text(article, "\r\n");
    }

    private static String crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return String.format(Locale.ROOT, "%08x", crc.getValue());
    }

    private static void text(ByteArrayOutputStream article, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        article.write(bytes, 0, bytes.length);
    }

    private static void check(boolean passed, String scenario) {
        if (!passed) throw new AssertionError(scenario);
    }
}
