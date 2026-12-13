package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
        streamsIntoSax();
        skipsLegacyPadding();
        System.out.println("CatalogFramesTest passed");
    }

    private static void streamsIntoSax() throws IOException {
        byte[] xml = "<groups><group group-id='73'><title>Fixture</title></group></groups>"
                .getBytes(StandardCharsets.UTF_8);
        for (boolean compressed : new boolean[] {false, true}) {
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            CatalogFrames.write(wire, xml, compressed);
            byte[] frame = wire.toByteArray();
            CatalogFrames.write(wire, xml, !compressed);
            ByteArrayInputStream stream = new ByteArrayInputStream(wire.toByteArray());
            try (InputStream first = CatalogFrames.open(stream)) {
                assert stream.available() > wire.size() - frame.length;
                assert CatalogXml.parse(first).get(0).title.equals("Fixture");
            }
            try (InputStream second = CatalogFrames.open(stream)) {
                assert CatalogXml.parse(second).get(0).title.equals("Fixture");
            }
            assert stream.read() == -1;
        }

        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        CatalogFrames.write(wire, xml, true);
        byte[] corrupt = wire.toByteArray();
        corrupt[corrupt.length - 1] ^= 1;
        try (InputStream stream = CatalogFrames.open(new ByteArrayInputStream(corrupt))) {
            CatalogXml.parse(stream);
            throw new AssertionError("Corrupt zlib trailer accepted after valid XML.");
        } catch (IOException expected) {
            // Expected.
        }
    }

    private static void skipsLegacyPadding() throws IOException {
        byte[] xml = new byte[64 * 1024];
        Arrays.fill(xml, (byte) ' ');
        byte[] document = "<groups/>".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(document, 0, xml, 0, document.length);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        CatalogFrames.write(wire, xml, true);
        byte[] frame = wire.toByteArray();
        int body = 0;
        while (frame[body++] != '\n') { }
        int legacyLength = xml.length + xml.length / 100 + 17;
        wire.reset();
        wire.write((legacyLength + "\r\n").getBytes(StandardCharsets.US_ASCII));
        wire.write(Arrays.copyOfRange(frame, body, body + legacyLength));
        wire.write(42);
        ByteArrayInputStream stream = new ByteArrayInputStream(wire.toByteArray());
        try (InputStream input = CatalogFrames.open(stream)) {
            assert CatalogXml.parse(input).isEmpty();
        }
        assert stream.read() == 42;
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
