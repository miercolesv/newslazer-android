package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

public final class TransferQueueTest {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("download-queue");
        try {
            roundTrip(directory);
            System.out.println("Transfer queue tests passed.");
        } finally {
            try (Stream<Path> paths = Files.walk(directory)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void roundTrip(Path directory) throws Exception {
        Path root = directory.resolve("pending");
        assert TransferQueue.load(root.toFile()).isEmpty();
        String xml = "<nzb><file subject='&quot;part yEnc name.rar&quot;'><segments>"
                + "<segment number='2' bytes='29'>second@example.test</segment>"
                + "<segment number='1' bytes='12'>first@example.test</segment>"
                + "</segments></file></nzb>";
        List<Nzb.Entry> entries = Nzb.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        TransferQueue.Item first = new TransferQueue.Item("news.example.test", 563, "Account",
                entries, "Example release - 9a4f5c2e", true, true, true);
        TransferQueue.Item second = new TransferQueue.Item("news.example.test", 563, "Account",
                entries, false, true, true);
        TransferQueue.save(root.toFile(), Arrays.asList(first, second));

        // The v1 format used the same fields before the trailing folder name.
        Path secondRecord = root.resolve(second.id + ".queue");
        byte[] record = Files.readAllBytes(secondRecord);
        ByteBuffer.wrap(record).putInt(0x4e4c4931);
        Files.write(secondRecord, Arrays.copyOf(record, record.length - Short.BYTES));

        List<TransferQueue.Item> restored = TransferQueue.load(root.toFile());
        assert restored.size() == 2;
        TransferQueue.Item restoredFirst = restored.get(0);
        assert restoredFirst.id.equals(first.id);
        assert restoredFirst.folder.equals("Example release - 9a4f5c2e");
        assert restoredFirst.process && restoredFirst.onlyExtracted && restoredFirst.deferParity;
        assert restoredFirst.matches("NEWS.Example.Test", 563, "Account");
        assert !restoredFirst.matches("news.example.test", 564, "Account");
        assert !restoredFirst.matches("news.example.test", 563, "account");
        assert !restoredFirst.matches("other.example.test", 563, "Account");
        Nzb.Entry entry = restoredFirst.entries.get(0);
        assert entry.bytes == 41;
        assert entry.name.equals("part yEnc name.rar");
        assert entry.segments.equals(Arrays.asList("first@example.test", "second@example.test"));
        TransferQueue.Item restoredSecond = restored.get(1);
        assert restoredSecond.id.equals(second.id);
        assert restoredSecond.folder.isEmpty();
        assert !restoredSecond.process && !restoredSecond.onlyExtracted && !restoredSecond.deferParity;

        Path firstRecord = root.resolve(first.id + ".queue");
        String stored = new String(Files.readAllBytes(firstRecord), StandardCharsets.ISO_8859_1);
        assert !stored.contains("news.example.test") && !stored.contains("Account");
        TransferQueue.save(root.toFile(), Arrays.asList(restoredSecond, restoredFirst));
        assert TransferQueue.load(root.toFile()).get(0).id.equals(second.id);
        assert new String(Files.readAllBytes(firstRecord), StandardCharsets.ISO_8859_1).equals(stored);

        try {
            TransferQueue.save(root.toFile(), Arrays.asList(first, first));
            throw new AssertionError("Expected duplicate ID to fail");
        } catch (IOException expected) {
            assert TransferQueue.load(root.toFile()).get(0).id.equals(second.id);
        }
        try {
            TransferQueue.validate(Collections.nCopies(17, first));
            throw new AssertionError("Expected queue limit failure");
        } catch (IOException expected) {
            assert TransferQueue.load(root.toFile()).size() == 2;
        }

        TransferQueue.Item invalidFolder = new TransferQueue.Item("news.example.test", 563, "Account",
                entries, "../outside-downloads", false, false, false);
        try {
            TransferQueue.validate(Collections.singletonList(invalidFolder));
            throw new AssertionError("Expected unsafe folder to fail");
        } catch (IOException expected) {
            assert TransferQueue.load(root.toFile()).size() == 2;
        }

        // A truncated referenced record reports the problem rather than silently losing entries.
        Files.write(firstRecord, new byte[3]);
        try {
            TransferQueue.load(root.toFile());
            throw new AssertionError("Expected truncated record to fail");
        } catch (IOException expected) {
            TransferQueue.save(root.toFile(), Collections.emptyList());
        }
        assert !Files.exists(firstRecord);
        assert !Files.exists(secondRecord);
        assert TransferQueue.load(root.toFile()).isEmpty();
    }
}
