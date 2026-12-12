package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class PipelineTest {
    public static void main(String[] args) throws Exception {
        String xml = "<nzb><file subject='&quot;sample.bin&quot;'><segments>"
            + "<segment bytes='6' number='1'>one@example.org</segment></segments></file></nzb>";
        Nzb.Entry entry = Nzb.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))).get(0);
        // Dot-stuffed yEnc payload for 04 17 18.
        String wire = "200 test server ready\r\n222 article follows\r\n"
            + "=ybegin line=128 size=3 name=sample.bin\r\n..AB\r\n=yend size=3\r\n.\r\n";
        ByteArrayOutputStream commands = new ByteArrayOutputStream();
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try (Nntp client = new Nntp(commands,
                new ByteArrayInputStream(wire.getBytes(StandardCharsets.US_ASCII)),commands,"","")) {
            Download.run(entry, client::binary, file, n -> {
                if (n != 1) throw new AssertionError("Wrong progress");
            });
        }
        if (!commands.toString("US-ASCII").equals("BODY <one@example.org>\r\n")
                || !Arrays.equals(file.toByteArray(), new byte[]{4,23,24})) {
            throw new AssertionError("NZB to NNTP to yEnc pipeline failed");
        }
        System.out.println("PipelineTest passed");
    }
}
