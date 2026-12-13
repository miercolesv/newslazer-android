package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class NntpPoolTest {
    public static void main(String[] args) throws Exception {
        reuseAfterMissingArticle();
        tenConnectionsCapAndReuse();
        recoverAfterCapacityRejection();
        abortClosesSessionsAndWakesWaiters();
        retryStaleConnectionBeforeOutput();
        discardTruncatedConnectionAfterOutput();
        preserveSinkFailure();
        System.out.println("NNTP pool tests passed.");
    }

    private static void reuseAfterMissingArticle() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        try (NntpPool pool = new NntpPool(10, () -> {
            opened.incrementAndGet();
            return session(() -> {}, "430 Not found", "222 Body follows", "test", ".");
        })) {
            try {
                pool.get("missing@local", new ByteArrayOutputStream());
                throw new AssertionError("Expected missing article");
            } catch (Nntp.ArticleUnavailableException expected) {
                // This reply did not interrupt the connection.
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pool.get("available@local", out);
            require("test\r\n".equals(out.toString("US-ASCII")), "Wrong article body");
            require(opened.get() == 1, "The connection was not reused");
        }
    }

    private static void tenConnectionsCapAndReuse() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(NntpPool.MAX_CONNECTIONS);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(11);
        try (NntpPool pool = new NntpPool(10, () -> {
            require(opened.incrementAndGet() <= 10, "Opened more than ten connections");
            return session(closed::incrementAndGet, "222 Body follows", "result", ".",
                    "222 Body follows", "result", ".");
        })) {
            List<Future<?>> transfers = new ArrayList<>();
            for (int i = 0; i < 11; i++) {
                transfers.add(transfer(workers, pool, new Gate(started, finish)));
            }
            await(started);
            require(opened.get() == 10, "Transfers did not overlap on ten connections");
            require(pool.active() == 10, "Live connection count is wrong");
            finish.countDown();
            for (Future<?> transfer : transfers) {
                transfer.get(10, TimeUnit.SECONDS);
            }
            require(pool.active() == 0, "Idle connections counted as active");
            require(pool.bytesReceived() == 11 * 8, "Byte count must include NNTP line endings");
            require(pool.statistics().startsWith("10 peak connections"), "Missing peak connection count");
        } finally {
            finish.countDown();
            workers.shutdownNow();
        }
        require(closed.get() == 10, "Did not close every pooled connection");
    }

    private static void recoverAfterCapacityRejection() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        CountDownLatch denied = new CountDownLatch(1);
        CountDownLatch firstWorking = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try (NntpPool pool = new NntpPool(10, () -> {
            if (opened.incrementAndGet() != 1) {
                denied.countDown();
                throw new IOException("Sign-in failed (NNTP 502).");
            }
            return session(() -> {}, "222 Body follows", "first", ".", "222 Body follows", "next", ".");
        })) {
            Future<?> first = transfer(workers, pool, new Gate(firstWorking, finish));
            await(firstWorking);
            ByteArrayOutputStream secondBody = new ByteArrayOutputStream();
            Future<?> second = transfer(workers, pool, secondBody);
            await(denied);
            finish.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            require("next\r\n".equals(secondBody.toString("US-ASCII")), "Capacity fallback failed");
            require(opened.get() == 2, "Capacity fallback attempted more sign-ins");
        } finally {
            finish.countDown();
            workers.shutdownNow();
        }
    }

    private static void abortClosesSessionsAndWakesWaiters() throws Exception {
        CountDownLatch firstWorking = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        AtomicInteger closed = new AtomicInteger();
        try (NntpPool pool = new NntpPool(1, () ->
                session(closed::incrementAndGet, "222 Body follows", "first", "."))) {
            Future<?> first = transfer(workers, pool, new Gate(firstWorking, finish));
            await(firstWorking);
            Future<?> second = transfer(workers, pool, new ByteArrayOutputStream());
            pool.abort();
            try {
                second.get(10, TimeUnit.SECONDS);
                throw new AssertionError("Expected cancelled checkout");
            } catch (ExecutionException expected) {
                require(expected.getCause() instanceof InterruptedIOException, "Wrong cancellation error");
            }
            require(closed.get() == 1, "Abort did not close the active connection");
            finish.countDown();
            first.get(10, TimeUnit.SECONDS);
        } finally {
            finish.countDown();
            workers.shutdownNow();
        }
    }

    private static void retryStaleConnectionBeforeOutput() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        try (NntpPool pool = new NntpPool(1, () ->
                opened.incrementAndGet() == 1
                        ? session(() -> {})
                        : session(() -> {}, "222 Body follows", "result", "."))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pool.get("segment@local", out);
            require("result\r\n".equals(out.toString("US-ASCII")), "Stale connection retry failed");
            require(opened.get() == 2, "The failed socket was not replaced on retry");
        }
    }

    private static void discardTruncatedConnectionAfterOutput() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        try (NntpPool pool = new NntpPool(1, () ->
                opened.incrementAndGet() == 1
                        ? session(() -> {}, "222 Body follows", "partial")
                        : session(() -> {}, "222 Body follows", "done", "."))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                pool.get("truncated@local", out);
                throw new AssertionError("Expected truncated article failure");
            } catch (NntpPool.PartialTransferException expected) {
                require(expected.getCause() instanceof EOFException, "Expected transport cause");
                require(pool.bytesReceived() == 9, "Did not count output before transport failure");
                require("partial\r\n".equals(out.toString("US-ASCII")), "Unexpected partial body");
                require(opened.get() == 1, "Retried after returning partial bytes");
            }
            out.reset();
            pool.get("next@local", out);
            require("done\r\n".equals(out.toString("US-ASCII")), "Failed to replace broken connection");
            require(opened.get() == 2, "Expected one replacement connection");
            require(pool.bytesReceived() == 15, "Did not count all delivered bytes");
        }
    }

    private static void preserveSinkFailure() throws Exception {
        IOException diskFailure = new EOFException("fixture write failure");
        try (NntpPool pool = new NntpPool(1, () ->
                session(() -> {}, "222 Body follows", "test", "."))) {
            try {
                pool.get("segment@local", new OutputStream() {
                    @Override public void write(int value) throws IOException {
                        throw diskFailure;
                    }
                });
                throw new AssertionError("Expected sink failure");
            } catch (IOException expected) {
                require(expected == diskFailure, "Sink failure was wrapped or retried");
            }
        }
    }

    private static Future<?> transfer(ExecutorService workers, NntpPool pool, OutputStream out) {
        return workers.submit(() -> {
            pool.get("segment@local", out);
            return null;
        });
    }

    private static Nntp session(Closeable close, String... replies) throws IOException {
        String script = "200 Ready\r\n" + String.join("\r\n", replies);
        if (replies.length > 0) {
            script += "\r\n";
        }
        return new Nntp(close, new ByteArrayInputStream(script.getBytes(StandardCharsets.US_ASCII)),
                new ByteArrayOutputStream(), "", "");
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            require(latch.await(10, TimeUnit.SECONDS), "Test latch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new AssertionError(reason);
        }
    }

    private static final class Gate extends OutputStream {
        private final CountDownLatch started;
        private final CountDownLatch finish;
        private boolean entered;

        Gate(CountDownLatch started, CountDownLatch finish) {
            this.started = started;
            this.finish = finish;
        }

        @Override public void write(int value) throws IOException {
            if (!entered) {
                entered = true;
                started.countDown();
                await(finish);
            }
        }
    }
}
