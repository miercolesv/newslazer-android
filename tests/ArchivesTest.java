package org.newslazer.mobile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class ArchivesTest {
    public static void main(String[] args) throws Exception {
        Path build = new File("build").toPath();
        Files.createDirectories(build);
        Path directory = Files.createDirectory(build.resolve("archive-fixture-" + System.nanoTime()));
        try {
            validArchives(directory);
            repeatedFlatNames(directory);
            rejectsTraversalAndRollsBack(directory);
            rejectsCorruption(directory);
            respectsCancellation(directory);
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
            }
        }
        System.out.println("ArchivesTest passed.");
    }

    private static void validArchives(Path directory) throws Exception {
        Path input = Files.createDirectory(directory.resolve("valid"));
        Path output = Files.createDirectory(directory.resolve("extracted"));
        write(output.resolve("photo.txt"), "existing");
        write(input.resolve("untouched.txt"), "original");
        zip(input.resolve("fixture.zip"), new String[]{"nested/PHOTO.txt", "folder/other.txt"}, new String[]{"photo", "other"});
        gzip(input.resolve("something.txt.gz"), "gzip".getBytes(StandardCharsets.UTF_8));
        tar(input.resolve("fixture.tar"), "deeper/one.txt", "first", false);
        tar(input.resolve("fixture.tgz"), "deeper/two.txt", "second", true);

        check(Archives.extract(input.toFile(), output.toFile()) == 5, "file count");
        expect(output.resolve("photo.txt"), "existing");
        expect(output.resolve("PHOTO (2).txt"), "photo");
        expect(output.resolve("other.txt"), "other");
        expect(output.resolve("something.txt"), "gzip");
        expect(output.resolve("one.txt"), "first");
        expect(output.resolve("two.txt"), "second");
        expect(input.resolve("untouched.txt"), "original");
        check(Files.isRegularFile(input.resolve("fixture.zip")), "source ZIP was preserved");
    }

    private static void repeatedFlatNames(Path directory) throws Exception {
        Path input = Files.createDirectory(directory.resolve("duplicate-zip"));
        Path output = Files.createDirectory(directory.resolve("duplicate-zip-output"));
        write(output.resolve("shared.txt"), "existing");
        write(output.resolve("shared (3).txt"), "reserved");
        String[] names = new String[64];
        String[] bodies = new String[names.length];
        for (int i = 0; i < names.length; i++) {
            names[i] = "directory" + i + "/shared.txt";
            bodies[i] = "entry " + i;
        }
        zip(input.resolve("duplicate.zip"), names, bodies);

        check(Archives.extract(input.toFile(), output.toFile()) == names.length, "all duplicates extracted");
        expect(output.resolve("shared.txt"), "existing");
        expect(output.resolve("shared (3).txt"), "reserved");
        for (int i = 0; i < names.length; i++) {
            int suffix = i == 0 ? 2 : i + 3;
            expect(output.resolve("shared (" + suffix + ").txt"), bodies[i]);
        }
    }

    private static void rejectsTraversalAndRollsBack(Path directory) throws Exception {
        Path input = Files.createDirectory(directory.resolve("traversal"));
        Path output = Files.createDirectory(directory.resolve("blocked"));
        write(output.resolve("existing.txt"), "existing");
        zip(input.resolve("traversal.zip"), new String[]{"ok.txt", "../existing.txt"}, new String[]{"partial", "malicious"});
        try {
            Archives.extract(input.toFile(), output.toFile());
            throw new AssertionError("Expected traversal rejection.");
        } catch (IOException expected) {
            check(expected.getMessage().contains("unsafe"), "traversal was rejected");
        }
        expect(output.resolve("existing.txt"), "existing");
        check(!Files.exists(output.resolve("ok.txt")), "partial extraction was removed");
        check(!Files.exists(directory.resolve("existing.txt")), "nothing escaped the directory");
    }

    private static void rejectsCorruption(Path directory) throws Exception {
        Path input = Files.createDirectory(directory.resolve("corrupt"));
        Path output = Files.createDirectory(directory.resolve("incomplete"));
        Path compressed = input.resolve("bad.tar.gz");
        tar(compressed, "inside.txt", "collapsed", true);
        byte[] bytes = Files.readAllBytes(compressed);
        bytes[bytes.length - 8] ^= 0x11; // GZIP CRC trailer
        Files.write(compressed, bytes);
        try {
            Archives.extract(input.toFile(), output.toFile());
            throw new AssertionError("Expected checksum failure.");
        } catch (IOException expected) {
            check(!Files.exists(output.resolve("inside.txt")), "corrupt extraction was removed");
        }
    }

    private static void respectsCancellation(Path directory) throws Exception {
        File input = directory.resolve("valid").toFile();
        File output = directory.resolve("cancel").toFile();
        Thread.currentThread().interrupt();
        try {
            Archives.extract(input, output);
            throw new AssertionError("Expected cancellation.");
        } catch (InterruptedIOException expected) {
            check(Thread.currentThread().isInterrupted(), "interrupt flag survived");
        } finally {
            Thread.interrupted();
        }
        check(!output.exists(), "cancellation created no output");
    }

    private static void zip(Path target, String[] names, String[] bodies) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(target))) {
            for (int i = 0; i < names.length; i++) {
                zip.putNextEntry(new ZipEntry(names[i]));
                zip.write(bodies[i].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    private static void gzip(Path target, byte[] body) throws IOException {
        try (GZIPOutputStream gzip = new GZIPOutputStream(new FileOutputStream(target.toFile()))) {
            gzip.write(body);
        }
    }

    private static void tar(Path target, String name, String content, boolean compressed) throws IOException {
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        byte[] header = new byte[512];
        copyAscii(header, 0, name);
        copyAscii(header, 100, "0000644");
        copyAscii(header, 124, String.format(Locale.ROOT, "%011o", data.length));
        copyAscii(header, 257, "ustar\0");
        header[156] = '0';
        Arrays.fill(header, 148, 156, (byte) ' ');
        int checksum = 0;
        for (byte value : header) checksum += value & 255;
        copyAscii(header, 148, String.format(Locale.ROOT, "%06o\0 ", checksum));
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        archive.write(header);
        archive.write(data);
        archive.write(new byte[512 - data.length]);
        archive.write(new byte[1024]);
        if (compressed) gzip(target, archive.toByteArray());
        else Files.write(target, archive.toByteArray());
    }

    private static void copyAscii(byte[] target, int offset, String value) {
        byte[] ascii = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ascii, 0, target, offset, ascii.length);
    }

    private static void write(Path file, String data) throws IOException {
        Files.write(file, data.getBytes(StandardCharsets.UTF_8));
    }

    private static void expect(Path path, String content) throws IOException {
        check(new String(Files.readAllBytes(path), StandardCharsets.UTF_8).equals(content),
                "output differs for " + path.getFileName());
    }

    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
