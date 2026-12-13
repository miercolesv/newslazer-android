package org.newslazer.mobile;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Tracks the transports owned by a single cancellable worker operation. */
final class NetworkJob {
    private static final ThreadLocal<NetworkJob> CURRENT = new ThreadLocal<>();
    private static final ExecutorService CLOSER = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "NewsLazer-NetworkClose");
        thread.setDaemon(true);
        return thread;
    });

    private final Set<Closeable> transports = new LinkedHashSet<>();
    private volatile boolean cancelled;

    <T> T run(Callable<T> work) throws Exception {
        checkCancellation();
        NetworkJob previous = CURRENT.get();
        CURRENT.set(this);
        try {
            checkCancellation();
            T result = work.call();
            checkCancellation();
            return result;
        } finally {
            synchronized (this) { transports.clear(); }
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static void track(Closeable transport) throws IOException {
        NetworkJob job = CURRENT.get();
        if (job != null) job.add(transport);
    }

    static NetworkJob current() { return CURRENT.get(); }

    boolean wasCancelled() { return cancelled; }

    static boolean cancelled() {
        NetworkJob job = CURRENT.get();
        return Thread.currentThread().isInterrupted() || (job != null && job.cancelled);
    }

    private void add(Closeable transport) throws IOException {
        synchronized (this) {
            if (!cancelled) {
                transports.add(transport);
                return;
            }
        }
        closeAsync(transport);
        throw new InterruptedIOException("Request cancelled.");
    }

    void cancel() {
        List<Closeable> toClose;
        synchronized (this) {
            if (cancelled) return;
            cancelled = true;
            toClose = new ArrayList<>(transports);
            transports.clear();
        }
        if (!toClose.isEmpty()) CLOSER.execute(() -> toClose.forEach(NetworkJob::closeQuietly));
    }

    static void closeAsync(Closeable transport) {
        if (transport != null) CLOSER.execute(() -> closeQuietly(transport));
    }

    static void closeQuietly(Closeable transport) {
        try {
            transport.close();
        } catch (IOException | RuntimeException ignored) {
            // A cancellation or failed request has already ended the operation.
        }
    }

    private void checkCancellation() throws InterruptedIOException {
        if (cancelled || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Request cancelled.");
    }
}
