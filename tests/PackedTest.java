package org.newslazer.mobile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.zip.CRC32;

public final class PackedTest {
    // LZMA2 fixture generated with the 7-Zip CLI. Contains sample.txt in a directory.
    private static final String SEVEN_Z =
            "N3q8ryccAATYvMKuNQAAAAAAAACKAAAAAAAAAERkfSDgBwcALV0AKhoJJ2Qch4pPyOH3Nhp9gCfawPbEt6lPhph0RUoKzYjfJqTaEG7ULft9JwYAAAEEBgABCTUABwsBAAEhIQEADIcIAAgKAe0TwlwAAAUBGQsAAAAAAAAAAAAAABFFAC4AdABvAG8AbABzAC8AcABhAGMAawBlAGQALwBmAGkAeAB0AHUAcgBlAHMALwBzAGEAbQBwAGwAZQAuAHQAeAB0AAAAFAoBAGZi4eRfit0BFQYBACAAAAAAAA==";
    private static final byte[] RAR_MAGIC = {'R', 'a', 'r', '!', 0x1a, 7};
    private static final byte[] PAYLOAD = "NewsLazer".getBytes(StandardCharsets.US_ASCII);

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("packed-test");
        try {
            split7z(root);
            storedRar4(root);
            repeatedFlatNames(root);
            splitRar5(root);
            damagedRar(root);
            canceled(root);
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("Packed archive tests passed.");
    }

    private static void split7z(Path root) throws IOException {
        Path in = Files.createDirectory(root.resolve("7z-in"));
        Path out = Files.createDirectory(root.resolve("7z-out"));
        byte[] archive = Base64.getDecoder().decode(SEVEN_Z);
        Files.write(in.resolve("fixture.7z.001"), Arrays.copyOf(archive, 109));
        Files.write(in.resolve("fixture.7z.002"), Arrays.copyOfRange(archive, 109, archive.length));
        Files.write(out.resolve("sample.txt"), new byte[]{5});
        check(Packed.extract(in.toFile(), out.toFile()) == 1, "7z result count");
        byte[] decoded = Files.readAllBytes(out.resolve("sample (1).txt"));
        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < 60; i++) expected.append("This is a compressed fixture. ");
        check(expected.toString().equals(new String(decoded, StandardCharsets.US_ASCII)), "7z bytes");
        check(Arrays.equals(new byte[]{5}, Files.readAllBytes(out.resolve("sample.txt"))), "existing file");
    }

    private static void storedRar4(Path root) throws IOException {
        Path in = Files.createDirectory(root.resolve("rar4-in"));
        Path out = Files.createDirectory(root.resolve("rar4-out"));
        byte[] archived = rar4(PAYLOAD, checksum(PAYLOAD));
        Path archive = Files.write(in.resolve("fixture.rar"), archived);
        check(Packed.extract(in.toFile(), out.toFile()) == 1, "RAR4 result count");
        check(Arrays.equals(PAYLOAD, Files.readAllBytes(out.resolve("fixture.bin"))), "RAR4 bytes");
        check(Arrays.equals(archived, Files.readAllBytes(archive)), "RAR4 source preserved");
    }

    private static void repeatedFlatNames(Path root) throws IOException {
        Path in = Files.createDirectory(root.resolve("duplicate-rar"));
        Path out = Files.createDirectory(root.resolve("duplicate-rar-output"));
        Files.write(out.resolve("fixture.bin"), new byte[]{100});
        Files.write(out.resolve("fixture (2).bin"), new byte[]{101});
        int count = 64;
        for (int i = 0; i < count; i++) {
            byte[] data = {(byte) i};
            Files.write(in.resolve("fixture-" + (100 + i) + ".rar"), rar4(data, checksum(data)));
        }

        check(Packed.extract(in.toFile(), out.toFile()) == count, "all RAR duplicates extracted");
        check(Arrays.equals(new byte[]{100}, Files.readAllBytes(out.resolve("fixture.bin"))), "base preserved");
        check(Arrays.equals(new byte[]{101}, Files.readAllBytes(out.resolve("fixture (2).bin"))), "suffix preserved");
        for (int i = 0; i < count; i++) {
            int suffix = i == 0 ? 1 : i + 2;
            Path extracted = out.resolve("fixture (" + suffix + ").bin");
            check(Arrays.equals(new byte[]{(byte) i}, Files.readAllBytes(extracted)), "RAR duplicate bytes");
        }
    }

    private static void splitRar5(Path root) throws IOException {
        Path in = Files.createDirectory(root.resolve("rar5-in"));
        Path out = Files.createDirectory(root.resolve("rar5-out"));
        Files.write(in.resolve("fixture.part1.rar"), rar5part(0, Arrays.copyOf(PAYLOAD, 4), true));
        Files.write(in.resolve("fixture.part2.rar"), rar5part(1, Arrays.copyOfRange(PAYLOAD, 4, PAYLOAD.length), false));
        check(Packed.extract(in.toFile(), out.toFile()) == 1, "RAR5 result count");
        check(Arrays.equals(PAYLOAD, Files.readAllBytes(out.resolve("fixture.bin"))), "RAR5 bytes");
    }

    private static void damagedRar(Path root) throws IOException {
        Path in = Files.createDirectory(root.resolve("bad-in"));
        Path out = Files.createDirectory(root.resolve("bad-out"));
        Files.write(in.resolve("bad.rar"), rar4(PAYLOAD, 0));
        Files.write(out.resolve("preserve.txt"), new byte[]{1});
        try {
            Packed.extract(in.toFile(), out.toFile());
            throw new AssertionError("Corrupt RAR was accepted.");
        } catch (IOException expected) {
            check(!Files.exists(out.resolve("fixture.bin")), "partial output removed");
            check(Files.exists(out.resolve("preserve.txt")), "existing file preserved");
        }
    }

    private static void canceled(Path root) throws IOException {
        Thread.currentThread().interrupt();
        try {
            Packed.extract(root.resolve("rar4-in").toFile(), root.resolve("rar4-out").toFile());
            throw new AssertionError("Interruption was ignored.");
        } catch (java.io.InterruptedIOException expected) {
            check(Thread.currentThread().isInterrupted(), "interrupt retained");
        } finally {
            Thread.interrupted();
        }
    }

    private static byte[] rar4(byte[] data, long crc) throws IOException {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        archive.write(RAR_MAGIC);
        archive.write(0);
        rar4block(archive, 0x73, 0, new byte[6]);
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        byte[] name = "directory\\fixture.bin".getBytes(StandardCharsets.US_ASCII);
        little(payload, data.length, 4);
        little(payload, data.length, 4);
        payload.write(2);
        little(payload, crc, 4);
        little(payload, 0, 4);
        payload.write(20);
        payload.write(0x30);
        little(payload, name.length, 2);
        little(payload, 0x20, 4);
        payload.write(name);
        rar4block(archive, 0x74, 0x8000, payload.toByteArray());
        archive.write(data);
        rar4block(archive, 0x7b, 0, new byte[0]);
        return archive.toByteArray();
    }

    private static void rar4block(ByteArrayOutputStream archive, int type, int flags, byte[] payload)
            throws IOException {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        header.write(type);
        little(header, flags, 2);
        little(header, payload.length + 7, 2);
        header.write(payload);
        little(archive, checksum(header.toByteArray()), 2);
        header.writeTo(archive);
    }

    private static byte[] rar5part(int index, byte[] part, boolean next) throws IOException {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        archive.write(RAR_MAGIC);
        archive.write(1);
        archive.write(0);
        rar5block(archive, index == 0 ? new byte[]{1, 0, 1} : new byte[]{1, 0, 3, 1});
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        header.write(2);
        header.write(2 | (next ? 16 : 8));
        header.write(part.length);
        header.write(4);
        header.write(PAYLOAD.length);
        header.write(0x20);
        little(header, checksum(next ? part : PAYLOAD), 4);
        header.write(0);
        header.write(0);
        byte[] name = "directory/fixture.bin".getBytes(StandardCharsets.US_ASCII);
        header.write(name.length);
        header.write(name);
        rar5block(archive, header.toByteArray());
        archive.write(part);
        rar5block(archive, new byte[]{5, 0, (byte) (next ? 1 : 0)});
        return archive.toByteArray();
    }

    private static void rar5block(ByteArrayOutputStream out, byte[] header) throws IOException {
        ByteArrayOutputStream checked = new ByteArrayOutputStream();
        checked.write(header.length);
        checked.write(header);
        little(out, checksum(checked.toByteArray()), 4);
        checked.writeTo(out);
    }

    private static long checksum(byte[] bytes) {
        CRC32 result = new CRC32();
        result.update(bytes);
        return result.getValue();
    }

    private static void little(ByteArrayOutputStream out, long value, int bytes) {
        for (int i = 0; i < bytes; i++) out.write((int) (value >>> (i * 8)));
    }

    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
