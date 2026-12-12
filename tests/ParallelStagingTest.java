package org.newslazer.mobile;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

public final class ParallelStagingTest {
    public static void main(String[] args) throws Exception {
        Path build = Files.createDirectories(new File("build").toPath());
        Path root = Files.createDirectory(build.resolve("parallel-" + Long.toHexString(System.nanoTime())));
        try {
            downloadsTenAtOnce(Files.createDirectory(root.resolve("ten")).toFile());
            preservesValidRanges(Files.createDirectory(root.resolve("partial")).toFile());
            assemblesOutOfOrder(Files.createDirectory(root.resolve("order")).toFile());
            cancelsAfterFailure(Files.createDirectory(root.resolve("failure")).toFile());
            cancelsWorkers(Files.createDirectory(root.resolve("cancel")).toFile());
        } finally {
            clean(root.toFile());
        }
        System.out.println("ParallelStagingTest passed");
    }

    private static void downloadsTenAtOnce(File directory) throws Exception {
        int parts = 23;
        byte[] expected = "ABCDEFGHIJKLMNOPQRSTUVW".getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(expected);
        String checksum = String.format(Locale.ROOT, "%08x", crc.getValue());
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        CountDownLatch firstTen = new CountDownLatch(10);
        List<Integer> progress = new ArrayList<>();
        Thread caller = Thread.currentThread();
        Staging.Result result = Staging.receiveFile(directory, entry(parts), (id, out) -> {
            int current = active.incrementAndGet();
            maximum.accumulateAndGet(current, Math::max);
            try {
                firstTen.countDown();
                await(firstTen);
                int number = number(id);
                out.write(encoded(parts, number, number, number, expected[number - 1],
                        number == parts ? checksum : null));
            } finally {
                active.decrementAndGet();
            }
        }, count -> {
            check(Thread.currentThread() == caller, "Progress ran on a download worker");
            progress.add(count);
        }, 10);
        check(maximum.get() == 10, "Expected exactly ten concurrent fetches, saw " + maximum.get());
        check(result.complete, "Valid multipart data was rejected");
        check(Arrays.equals(expected, Files.readAllBytes(result.file.toPath())), "Wrong assembled bytes");
        check(progress.size() == parts, "Progress did not cover all parts");
        for (int i = 0; i < parts; i++) {
            check(progress.get(i) == i + 1, "Progress regressed or skipped a part");
        }
        check(Arrays.equals(directory.list(), new String[] {"actual.bin"}), "Temporary files remained");
    }

    private static void preservesValidRanges(File directory) throws Exception {
        Staging.Result result = Staging.receiveFile(directory, entry(4), (id, out) -> {
            int number = number(id);
            if (number == 2) throw new Nntp.ArticleUnavailableException(430);
            if (number == 3) {
                out.write("broken".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            out.write(encoded(4, number, number, number, 'A' + number - 1, null));
        }, count -> {}, 10);
        check(!result.complete, "Malformed and missing segments were accepted");
        check(Arrays.equals(Files.readAllBytes(result.file.toPath()), new byte[] {'A', 0, 0, 'D'}),
                "Validated data was unavailable for PAR2 recovery");
        check(Arrays.equals(directory.list(), new String[] {"actual.bin"}), "Temporary files remained");
    }

    private static void assemblesOutOfOrder(File directory) throws Exception {
        CountDownLatch committed = new CountDownLatch(1);
        Staging.Result result = Staging.receiveFile(directory, entry(2), (id, out) -> {
            int number = number(id);
            if (number == 1) await(committed);
            out.write(encoded(2, number, number, number, number == 1 ? 'A' : 'B', null));
        }, count -> committed.countDown(), 2);
        check(result.complete, "Out-of-order completion was rejected");
        check(Arrays.equals(Files.readAllBytes(result.file.toPath()), new byte[] {'A', 'B'}),
                "Bytes were written in completion order");
    }

    private static void cancelsAfterFailure(File directory) throws Exception {
        IOException simulated = new IOException("TLS transport failed");
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch secondExited = new CountDownLatch(1);
        try {
            Staging.receiveFile(directory, entry(2), (id, out) -> {
                if (number(id) == 1) {
                    await(secondStarted);
                    throw simulated;
                }
                try {
                    out.write('x');
                    secondStarted.countDown();
                    await(new CountDownLatch(1));
                } finally {
                    secondExited.countDown();
                }
            }, count -> {}, 2);
            throw new AssertionError("Transport error was swallowed");
        } catch (IOException failure) {
            check(failure == simulated || failure.getCause() == simulated, "Transport failure was replaced");
        }
        await(secondExited);
        check(directory.list().length == 0, "Transport failure left temporary files");
    }

    private static void cancelsWorkers(File directory) throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(2);
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                Staging.receiveFile(directory, entry(2), (id, out) -> {
                    try {
                        out.write('x');
                        started.countDown();
                        await(release);
                    } finally {
                        exited.countDown();
                    }
                }, count -> {}, 2);
                outcome.set(new AssertionError("Cancellation returned success"));
            } catch (Throwable failure) {
                outcome.set(failure);
            }
        }, "parallel-staging-test-caller");
        caller.setDaemon(true);
        caller.start();
        try {
            await(started);
            caller.interrupt();
            caller.join(TimeUnit.SECONDS.toMillis(5));
            check(!caller.isAlive(), "Cancellation stalled");
            check(outcome.get() instanceof InterruptedIOException, "Unexpected cancellation: " + outcome.get());
            await(exited);
            check(directory.list().length == 0, "Cancellation left temporary files");
        } finally {
            release.countDown();
            caller.interrupt();
        }
    }

    private static Nzb.Entry entry(int parts) throws IOException {
        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= parts; i++) ids.add(i + "@example.org");
        return Nzb.fromHeaders("expected.bin", ids);
    }

    private static int number(String id) {
        return Integer.parseInt(id.substring(0, id.indexOf('@')));
    }

    private static byte[] encoded(int count, int part, int begin, int end, int value, String checksum) {
        String body = "=ybegin part=" + part + " total=" + count + " line=128 size=" + count + " name=actual.bin\r\n"
                + "=ypart begin=" + begin + " end=" + end + "\r\n"
                + (char) (value + 42) + "\r\n=yend size=1 part=" + part
                + (checksum == null ? "" : " crc32=" + checksum) + "\r\n";
        return body.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IOException("Timed out waiting for fetches");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Fetch cancelled");
        }
    }

    private static void clean(File path) throws IOException {
        File[] children = path.listFiles();
        if (children != null) {
            for (File child : children) clean(child);
        }
        Files.delete(path.toPath());
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
