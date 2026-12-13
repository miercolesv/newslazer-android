package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class NetworkJobTest {
    public static void main(String[] args) throws Exception {
        cancellationUnblocksNextRequest();
        cancelledBeforeStart();
        browseReusesThenReconnects();
        System.out.println("Network job tests passed.");
    }

    private static void cancellationUnblocksNextRequest() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0);
             Socket client = new Socket("127.0.0.1", server.getLocalPort());
             Socket peer = server.accept()) {
            client.setSoTimeout(20000);
            CountDownLatch reading = new CountDownLatch(1);
            NetworkJob job = new NetworkJob();
            Future<Integer> stalled = worker.submit(() -> job.run(() -> {
                NetworkJob.track(client);
                reading.countDown();
                return client.getInputStream().read();
            }));
            if (!reading.await(3, TimeUnit.SECONDS)) throw new AssertionError("Read did not start");
            job.cancel();
            Future<Integer> next = worker.submit(() -> new NetworkJob().run(() -> 7));
            try {
                stalled.get(3, TimeUnit.SECONDS);
                throw new AssertionError("Cancelled read returned");
            } catch (ExecutionException expected) {
                if (!(expected.getCause() instanceof IOException)) throw expected;
            }
            if (next.get(3, TimeUnit.SECONDS) != 7) throw new AssertionError("Next request did not run");
        } finally {
            worker.shutdownNow();
        }
    }

    private static void cancelledBeforeStart() throws Exception {
        NetworkJob job = new NetworkJob();
        job.cancel();
        try {
            job.run(() -> { throw new AssertionError("Cancelled work started"); });
            throw new AssertionError("Cancelled job returned");
        } catch (InterruptedIOException expected) {}
    }

    private static void browseReusesThenReconnects() throws IOException {
        AtomicInteger opens = new AtomicInteger();
        BrowseSession browse = new BrowseSession((host, port, user, password) -> {
            opens.incrementAndGet();
            String script = "200 Ready\r\n215 List\r\nalt.test 1 1 y\r\n.\r\n"
                    + "215 List\r\nalt.test 1 1 y\r\n.\r\n";
            return new Nntp(() -> {}, new ByteArrayInputStream(script.getBytes(StandardCharsets.US_ASCII)),
                    new ByteArrayOutputStream(), "", "");
        });
        try {
            for (int i = 0; i < 3; i++) {
                if (!browse.run("example.test", 563, "user", "secret", client -> client.groups("test"))
                        .contains("alt.test"))
                    throw new AssertionError("Expected group");
            }
            if (opens.get() != 2) throw new AssertionError("Expected reuse, then stale-connection retry");
            browse.run("example.test", 563, "changed", "secret", client -> client.groups("test"));
            if (opens.get() != 3) throw new AssertionError("Account change reused connection");
        } finally {
            browse.reset();
        }
    }
}
