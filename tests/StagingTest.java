package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class StagingTest {
    public static void main(String[] args) throws Exception {
        File build = Files.createDirectories(new File("build").toPath()).toFile();
        File base = subdirectory(build, "staging-test-" + Long.toHexString(System.nanoTime()));
        try {
            completeOutOfOrder(base);
            incompleteWithGap(base);
            corruptSegment(base);
            overlap(base);
            wrongWholeChecksum(base);
            missingFile(base);
            destinationSafety(base);
            transportAndCancellation(base);
        } finally {
            clean(base);
        }
        System.out.println("StagingTest passed");
    }

    private static void completeOutOfOrder(File base) throws Exception {
        File dir = subdirectory(base, "complete");
        List<Integer> progress = new ArrayList<>();
        Staging.Result result = Staging.receiveFile(dir, entry(2), (id, out) -> out.write(
                id.startsWith("1") ? part("actual.zip", 4, 3, 4, "CD", "db1720a5")
                        : part("actual.zip", 4, 1, 2, "AB", null)), progress::add);
        check(result.complete && "actual.zip".equals(result.file.getName()), "Expected decoded name");
        check(Arrays.equals(Files.readAllBytes(result.file.toPath()), ascii("ABCD")), "Wrong data");
        check(progress.equals(Arrays.asList(1, 2)), "Wrong progress");
        check(dir.list().length == 1, "Temporary data remained");
    }

    private static void incompleteWithGap(File base) throws Exception {
        File dir = subdirectory(base, "gap");
        Staging.Result result = Staging.receiveFile(dir, entry(3), (id, out) -> {
            if (id.startsWith("2")) throw new Nntp.ArticleUnavailableException(430);
            if (id.startsWith("1")) {
                out.write(part("sample.bin", 6, 1, 2, "AB", null));
            } else {
                out.write(part("sample.bin", 6, 5, 6, "EF", null));
            }
        }, count -> {});
        check(!result.complete, "Missing segment marked complete");
        check(Arrays.equals(Files.readAllBytes(result.file.toPath()),
                new byte[] {'A', 'B', 0, 0, 'E', 'F'}), "Valid partial bytes were lost");
    }

    private static void corruptSegment(File base) throws Exception {
        File dir = subdirectory(base, "corrupt");
        Staging.Result result = Staging.receiveFile(dir, entry(2), (id, out) -> {
            if (id.startsWith("1")) {
                out.write(part("sample.bin", 4, 1, 2, "A", null));
                out.write(ascii("Unparsed remainder\n"));
            } else {
                out.write(part("sample.bin", 4, 3, 4, "CD", null));
            }
        }, count -> {});
        check(!result.complete, "Corrupt segment marked complete");
        check(Arrays.equals(Files.readAllBytes(result.file.toPath()), new byte[] {0, 0, 'C', 'D'}),
                "Corrupt segment affected other ranges");
    }

    private static void overlap(File base) throws Exception {
        File dir = subdirectory(base, "overlap");
        Staging.Result result = Staging.receiveFile(dir, entry(2), (id, out) -> out.write(
                id.startsWith("1") ? part("sample.bin", 4, 1, 2, "AB", null)
                        : part("sample.bin", 4, 2, 4, "XYZ", null)), count -> {});
        check(!result.complete, "Overlapping segments marked complete");
        check(Arrays.equals(Files.readAllBytes(result.file.toPath()), ascii("AB")),
                "Overlapping segment overwrote valid data");
    }

    private static void wrongWholeChecksum(File base) throws Exception {
        File dir = subdirectory(base, "crc");
        Staging.Result result = Staging.receiveFile(dir, entry(2), (id, out) -> out.write(
                id.startsWith("1") ? part("sample.bin", 4, 1, 2, "AB", null)
                        : part("sample.bin", 4, 3, 4, "CD", "deadbeef")), count -> {});
        check(!result.complete && result.file.length() == 4, "Wrong whole CRC marked complete");
    }

    private static void missingFile(File base) throws Exception {
        File dir = subdirectory(base, "missing");
        Staging.Result result = Staging.receiveFile(dir, entry(1), (id, out) -> {
            throw new Nntp.ArticleUnavailableException(430);
        }, count -> {});
        check(!result.complete && result.file == null && dir.list().length == 0,
                "Unexpected data for wholly missing file");
    }

    private static void destinationSafety(File base) throws Exception {
        File dir = subdirectory(base, "paths");
        Staging.Result result = Staging.receiveFile(dir, entry(1), (id, out) ->
                out.write(part("../outside.zip", 2, 1, 2, "AB", null)), count -> {});
        check(result.complete && dir.equals(result.file.getParentFile()), "Escaped staging folder");
        check(!new File(base, "outside.zip").exists(), "Overwrote outside staging folder");
        try {
            Staging.receiveFile(dir, entry(1), (id, out) ->
                    out.write(part("../outside.zip", 2, 1, 2, "CD", null)), count -> {});
            throw new AssertionError("Duplicate filename accepted");
        } catch (IOException expected) {
            check(Arrays.equals(Files.readAllBytes(result.file.toPath()), ascii("AB")),
                    "Duplicate replaced original data");
        }
    }

    private static void transportAndCancellation(File base) throws Exception {
        File dir = subdirectory(base, "transport");
        IOException simulated = new IOException("TLS transport failed");
        try {
            Staging.receiveFile(dir, entry(1), (id, out) -> { throw simulated; }, count -> {});
            throw new AssertionError("Transport error was swallowed");
        } catch (IOException failure) {
            check(simulated == failure, "Transport failure was replaced");
        }
        try {
            Staging.receiveFile(dir, entry(1), (id, out) -> {
                Thread.currentThread().interrupt();
                out.write(42);
            }, count -> {});
            throw new AssertionError("Cancellation was ignored");
        } catch (InterruptedIOException expected) {
            check(Thread.currentThread().isInterrupted(), "Cancellation was cleared");
        } finally {
            Thread.interrupted();
        }
        check(dir.list().length == 0, "Failed transport left temporary data");
    }

    private static Nzb.Entry entry(int parts) throws IOException {
        StringBuilder xml = new StringBuilder("<nzb><file subject='estimated.zip'><segments>");
        for (int i = 1; i <= parts; i++) {
            xml.append("<segment bytes='32' number='").append(i).append("'>")
                    .append(i).append("@example.org</segment>");
        }
        xml.append("</segments></file></nzb>");
        return Nzb.parse(new ByteArrayInputStream(ascii(xml.toString()))).get(0);
    }

    private static byte[] part(String filename, int size, int first, int last, String plain,
            String fileCrc) {
        StringBuilder encoded = new StringBuilder("=ybegin part=1 total=2 line=128 size=")
                .append(size).append(" name=").append(filename).append('\n')
                .append("=ypart begin=").append(first).append(" end=").append(last).append('\n');
        for (char value : plain.toCharArray()) encoded.append((char) (value + 42));
        encoded.append("\n=yend size=").append(last - first + 1).append(" part=1");
        if (fileCrc != null) encoded.append(" crc32=").append(fileCrc);
        encoded.append('\n');
        return ascii(encoded.toString());
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static File subdirectory(File base, String name) throws IOException {
        return Files.createDirectory(new File(base, name).toPath()).toFile().getCanonicalFile();
    }

    private static void clean(File path) throws IOException {
        if (path.isDirectory()) {
            for (File child : path.listFiles()) clean(child);
        }
        Files.delete(path.toPath());
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
