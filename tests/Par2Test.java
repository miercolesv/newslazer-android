package org.newslazer.mobile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.CRC32;

public final class Par2Test {
    private static final byte[] A = {0, 1, 2, 3, 4};
    private static final byte[] B = {7, 8, 9, 10, 11, 12, 13, 14};

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            runInterop(args[0]);
            return;
        }
        Path classes = new File(Par2Test.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toPath();
        Path root = Files.createDirectory(classes.resolve("par2-test-" + System.nanoTime()));
        try {
            assert Par2.repair(root.toFile()) == 0;
            assert Par2.needsRecovery(root.toFile());
            byte[] volumes = fixture("a.bin", "b.bin", 3);
            // Put a corrupt duplicate recovery packet ahead of the valid copy.
            int firstRecovery = volumes.length - 3 * 72;
            byte[] duplicate = Arrays.copyOfRange(volumes, firstRecovery, firstRecovery + 72);
            duplicate[duplicate.length - 1] ^= 1;
            ByteArrayOutputStream mixed = new ByteArrayOutputStream();
            mixed.write(volumes, 0, firstRecovery);
            mixed.write(duplicate);
            mixed.write(volumes, firstRecovery, volumes.length - firstRecovery);
            Files.write(root.resolve("sample.par2"), mixed.toByteArray());
            Files.write(root.resolve("a.bin"), new byte[]{0, 1, 2, 3, 99});
            Set<String> verified = new HashSet<>();
            assert Par2.needsRecovery(root.toFile(), verified);
            assert verified.isEmpty();
            assert Par2.repair(root.toFile(), verified) == 2;
            assert verified.equals(new HashSet<>(Arrays.asList("a.bin", "b.bin")));
            assert Arrays.equals(A, Files.readAllBytes(root.resolve("a.bin")));
            assert Arrays.equals(B, Files.readAllBytes(root.resolve("b.bin")));
            assert Par2.repair(root.toFile()) == 0;
            verified.clear();
            assert !Par2.needsRecovery(root.toFile(), verified);
            assert verified.equals(new HashSet<>(Arrays.asList("a.bin", "b.bin")));

            Files.delete(root.resolve("b.bin"));
            Files.write(root.resolve("a.bin"), new byte[]{0, 1, 2, 3, 99});
            Files.write(root.resolve("sample.par2"), fixture("a.bin", "b.bin", 2));
            expectFailure(root.toFile(), "insufficient");
            assert Files.readAllBytes(root.resolve("a.bin"))[4] == 99;
            assert Files.notExists(root.resolve("b.bin"));

            String escaped = root.getFileName() + "-outside.bin";
            Files.write(root.resolve("sample.par2"), fixture("../" + escaped, "b.bin", 4));
            expectFailure(root.toFile(), "filename");
            assert Files.notExists(root.getParent().resolve(escaped));
            assert root.toFile().list().length == 2;

            widerStripes(root);
            Thread.currentThread().interrupt();
            try {
                expectFailure(root.toFile(), "cancelled");
            } finally {
                Thread.interrupted();
            }
        } finally {
            for (File file : root.toFile().listFiles()) Files.delete(file.toPath());
            Files.delete(root);
        }
        System.out.println("PAR2 tests passed.");
    }

    private static void widerStripes(Path root) throws Exception {
        byte[] source = new byte[300001];
        for (int i = 0; i < source.length; i++) source[i] = (byte) i;
        int sliceSize = 512 * 1024;
        byte[] desc = description("large.bin", source);
        ByteBuffer main = buffer(28);
        main.putLong(sliceSize).putInt(1).put(desc, 0, 16);
        byte[] set = hash(main.array());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(packet(set, "Main", main.array()));
        out.write(packet(set, "FileDesc", desc));
        out.write(packet(set, "RecvSlic", buffer(sliceSize + 4).putInt(0).put(source).array()));
        Files.write(root.resolve("sample.par2"), out.toByteArray());
        assert Par2.repair(root.toFile()) == 1;
        assert Arrays.equals(source, Files.readAllBytes(root.resolve("large.bin")));
        assert !Par2.needsRecovery(root.toFile());
    }

    private static void runInterop(String path) throws Exception {
        Path root = new File(path).toPath();
        Set<String> verified = new HashSet<>();
        assert Par2.repair(root.toFile(), verified) == 2;
        byte[] expected = new byte[40001];
        for (int i = 0; i < expected.length; i++) expected[i] = (byte) i;
        assert Arrays.equals(expected, Files.readAllBytes(root.resolve("alpha.bin")));
        expected = new byte[12000];
        for (int i = 0; i < expected.length; i++) expected[i] = (byte) (i * 13);
        assert Arrays.equals(expected, Files.readAllBytes(root.resolve("beta.bin")));
        assert verified.size() == 2;
        System.out.println("PAR2 interoperability test passed.");
    }

    private static void expectFailure(File root, String message) throws Exception {
        try {
            Par2.repair(root);
            throw new AssertionError("Expected repair failure");
        } catch (IOException expected) {
            assert expected.getMessage().contains(message) : expected;
        }
    }

    private static byte[] fixture(String first, String second, int recoveryCount) throws Exception {
        byte[] firstDesc = description(first, A);
        byte[] secondDesc = description(second, B);
        ByteBuffer main = buffer(44);
        main.putLong(4).putInt(2).put(firstDesc, 0, 16).put(secondDesc, 0, 16);
        byte[] set = hash(main.array());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{1, 2, 3}); // Verify packet resynchronization.
        out.write(packet(set, "Main", main.array()));
        out.write(packet(set, "FileDesc", firstDesc));
        out.write(packet(set, "FileDesc", secondDesc));
        out.write(packet(set, "IFSC", checksums(firstDesc, A)));
        out.write(packet(set, "IFSC", checksums(secondDesc, B)));
        byte[][] slices = {Arrays.copyOf(A, 4), Arrays.copyOfRange(A, 4, 8),
                Arrays.copyOf(B, 4), Arrays.copyOfRange(B, 4, 8)};
        int[] bases = {2, 4, 16, 128}; // First four constants in the PAR2 specification.
        for (int exponent = 0; exponent < recoveryCount; exponent++) {
            ByteBuffer body = buffer(8);
            body.putInt(exponent);
            for (int offset = 0; offset < 4; offset += 2) {
                int word = 0;
                for (int i = 0; i < slices.length; i++) {
                    int source = (slices[i][offset] & 255) | ((slices[i][offset + 1] & 255) << 8);
                    for (int j = 0; j < exponent; j++) source = product(source, bases[i]);
                    word ^= source;
                }
                body.putShort((short) word);
            }
            out.write(packet(set, "RecvSlic", body.array()));
        }
        return out.toByteArray();
    }

    private static byte[] description(String name, byte[] input) throws Exception {
        byte[] text = name.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer identification = buffer(24 + text.length);
        identification.put(hash(input)).putLong(input.length).put(text);
        ByteBuffer body = buffer(56 + ((text.length + 3) & ~3));
        body.put(hash(identification.array())).put(hash(input)).put(identification.array());
        return body.array();
    }

    private static byte[] checksums(byte[] desc, byte[] input) throws Exception {
        ByteBuffer body = buffer(16 + ((input.length + 3) / 4) * 20);
        body.put(desc, 0, 16);
        for (int i = 0; i < input.length; i += 4) {
            byte[] slice = Arrays.copyOfRange(input, i, i + 4);
            CRC32 crc = new CRC32();
            crc.update(slice);
            body.put(hash(slice)).putInt((int) crc.getValue());
        }
        return body.array();
    }

    private static byte[] packet(byte[] set, String type, byte[] body) throws Exception {
        ByteBuffer packet = buffer(64 + body.length);
        packet.put(new byte[]{'P', 'A', 'R', '2', 0, 'P', 'K', 'T'}).putLong(packet.capacity());
        packet.position(32);
        packet.put(set).put(Arrays.copyOf(("PAR 2.0\0" + type).getBytes(StandardCharsets.US_ASCII), 16)).put(body);
        packet.position(16);
        packet.put(hash(Arrays.copyOfRange(packet.array(), 32, packet.capacity())));
        return packet.array();
    }

    private static int product(int x, int y) {
        int result = 0;
        for (; y != 0; y >>>= 1) {
            if ((y & 1) != 0) result ^= x;
            x <<= 1;
            if ((x & 65536) != 0) x ^= 0x1100B;
        }
        return result;
    }

    private static ByteBuffer buffer(int capacity) {
        return ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static byte[] hash(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("MD5").digest(bytes);
    }
}
