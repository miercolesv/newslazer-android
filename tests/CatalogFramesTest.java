package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class CatalogFramesTest {
    public static void main(String[] args) throws IOException {
        byte[] query = "<groups><searchterm>caf\u00e9</searchterm></groups>".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        CatalogFrames.write(wire, query);
        byte[] plain = wire.toByteArray();
        byte[] header = (query.length + "\r\n").getBytes(StandardCharsets.US_ASCII);
        assert Arrays.equals(header, Arrays.copyOf(plain, header.length));
        assert Arrays.equals(query, CatalogFrames.read(new ByteArrayInputStream(plain)));

        wire.reset();
        CatalogFrames.write(wire, query, true);
        byte[] compressed = wire.toByteArray();
        assert compressed[0] == 'C';
        assert Arrays.equals(query, CatalogFrames.read(new ByteArrayInputStream(compressed)));
        assert Arrays.equals(query, CatalogFrames.read(new ByteArrayInputStream(
                compressed, 1, compressed.length - 1)));
        int body = 0;
        while (compressed[body++] != '\n') { }
        int legacyLength = query.length + query.length / 100 + 17;
        ByteArrayOutputStream legacy = new ByteArrayOutputStream();
        legacy.write((legacyLength + "\r\n").getBytes(StandardCharsets.US_ASCII));
        legacy.write(Arrays.copyOfRange(compressed, body, body + legacyLength));
        assert Arrays.equals(query, CatalogFrames.read(new ByteArrayInputStream(legacy.toByteArray())));

        wire.write(plain);
        ByteArrayInputStream twoFrames = new ByteArrayInputStream(wire.toByteArray());
        assert Arrays.equals(query, CatalogFrames.read(twoFrames));
        assert Arrays.equals(query, CatalogFrames.read(twoFrames));
        assert twoFrames.read() == -1;

        rejects("16777217\r\n".getBytes(StandardCharsets.US_ASCII));
        rejects("42949672960\n".getBytes(StandardCharsets.US_ASCII));
        rejects("C3\nabc".getBytes(StandardCharsets.US_ASCII));
        rejects("5\nabc".getBytes(StandardCharsets.US_ASCII));
        rejects(Arrays.copyOf(compressed, compressed.length - 2));
        compressed[body + 3] = 1;
        rejects(compressed);
        System.out.println("CatalogFramesTest passed");
    }

    private static void rejects(byte[] invalid) {
        try {
            CatalogFrames.read(new ByteArrayInputStream(invalid));
            throw new AssertionError("Invalid catalog frame accepted.");
        } catch (IOException expected) {
            // Expected.
        }
    }
}
