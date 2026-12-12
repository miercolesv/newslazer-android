package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

public final class DownloadTest {
    public static void main(String[] args) throws IOException {
        String check = checksum("abcdefg");
        byte[] first = part(1, 1, 7, "sample.bin", "abc", "");
        byte[] last = part(2, 4, 7, "sample.bin", "defg", check);

        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override
            public void close() {
                throw new AssertionError("The caller owns the output stream.");
            }
        };
        List<Integer> completed = new ArrayList<>();
        Nzb.Entry twoParts = entry(2);
        Download.run(twoParts, (id, stream) -> {
            int index = twoParts.segments.indexOf(id);
            stream.write(index == 0 ? first : last);
        }, output, completed::add);
        if (!output.toString("UTF-8").equals("abcdefg")) {
            throw new AssertionError("Unexpected assembled data.");
        }
        if (!completed.equals(Arrays.asList(1, 2))) {
            throw new AssertionError("Download progress is out of order.");
        }

        fails("gap or overlap", first, part(2, 5, 7, "sample.bin", "efg", ""));
        fails("gap or overlap", first, part(2, 3, 7, "sample.bin", "cdefg", ""));
        fails("different files", first, part(2, 4, 7, "other.bin", "defg", ""));
        fails("different files", first, part(2, 4, 8, "sample.bin", "defg", ""));
        fails("incomplete", first);
        fails("checksum does not match", first,
                part(2, 4, 7, "sample.bin", "defg", "12345678"));
        fails("additional segments", first, last, last);
        System.out.println("Download tests passed.");
    }

    private static void fails(String expected, byte[]... parts) throws IOException {
        Nzb.Entry entry = entry(parts.length);
        List<Integer> updates = new ArrayList<>();
        try {
            Download.run(entry, (id, stream) -> stream.write(parts[entry.segments.indexOf(id)]),
                    new ByteArrayOutputStream(), updates::add);
        } catch (IOException error) {
            if (!error.getMessage().contains(expected)) {
                throw error;
            }
            if (updates.contains(parts.length)) {
                throw new AssertionError("Progress reported completion for a failed download.");
            }
            return;
        }
        throw new AssertionError("Expected failure for " + expected);
    }

    private static Nzb.Entry entry(int segments) throws IOException {
        StringBuilder xml = new StringBuilder("<nzb xmlns=\"http://www.newzbin.com/DTD/2003/nzb\">"
                + "<file poster=\"test\" date=\"1\" subject=\"&quot;sample.bin&quot; yEnc\">"
                + "<groups><group>alt.test</group></groups><segments>");
        for (int i = 1; i <= segments; i++) {
            xml.append("<segment bytes=\"10\" number=\"").append(i)
                    .append("\">mock").append(i).append("@test.example</segment>");
        }
        xml.append("</segments></file></nzb>");
        return Nzb.parse(new ByteArrayInputStream(
                xml.toString().getBytes(StandardCharsets.UTF_8))).get(0);
    }

    private static byte[] part(int number, int start, int size, String name, String data,
            String fileChecksum) {
        int end = start + data.length() - 1;
        StringBuilder article = new StringBuilder("=ybegin part=").append(number)
                .append(" line=128 size=").append(size).append(" name=").append(name)
                .append("\r\n=ypart begin=").append(start).append(" end=").append(end)
                .append("\r\n");
        for (byte value : data.getBytes(StandardCharsets.US_ASCII)) {
            int encoded = (value + 42) & 255;
            if (encoded == 0 || encoded == '\r' || encoded == '\n' || encoded == '=') {
                article.append('=');
                encoded = (encoded + 64) & 255;
            }
            article.append((char) encoded);
        }
        article.append("\r\n=yend size=").append(data.length()).append(" part=").append(number)
                .append(" pcrc32=").append(checksum(data));
        if (!fileChecksum.isEmpty()) {
            article.append(" crc32=").append(fileChecksum);
        }
        article.append("\r\n");
        return article.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String checksum(String value) {
        CRC32 crc = new CRC32();
        crc.update(value.getBytes(StandardCharsets.US_ASCII));
        return String.format(Locale.ROOT, "%08x", crc.getValue());
    }
}
