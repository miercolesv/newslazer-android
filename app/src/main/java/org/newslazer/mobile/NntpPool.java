package org.newslazer.mobile;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Reuses authenticated NNTP connections across concurrent NZB segment downloads. */
public final class NntpPool implements Closeable, Staging.Fetch {
    public static final int MAX_CONNECTIONS = 10;

    @FunctionalInterface
    interface ConnectionFactory {
        Nntp open() throws IOException;
    }

    private final ConnectionFactory factory;
    private final Set<Nntp> sessions = new HashSet<>();
    private final ArrayDeque<Nntp> idle = new ArrayDeque<>();
    private int limit;
    private int opening;
    private int peak, refusals, retries;
    private final java.util.concurrent.atomic.AtomicLong received = new java.util.concurrent.atomic.AtomicLong();

    long bytesReceived() { return received.get(); }
    synchronized int active() { return sessions.size() - idle.size(); }
    synchronized String statistics() {
        return peak + " peak connections, " + refusals + " refused, " + retries + " retries";
    }
    private volatile boolean closed;

    public NntpPool(String host, int port, String user, String password, int limit) {
        this(limit, () -> new Nntp(host, port, user, password));
    }

    NntpPool(int limit, ConnectionFactory factory) {
        if (limit < 1 || limit > MAX_CONNECTIONS) {
            throw new IllegalArgumentException("Connection limit must be between 1 and 10.");
        }
        this.limit = limit;
        this.factory = factory;
    }

    @Override public void get(String id, OutputStream out) throws IOException {
        for (int attempt = 0; ; attempt++) {
            Nntp session = acquire();
            TrackingOutput sink = new TrackingOutput(out);
            boolean reusable = false;
            try {
                session.binary(id, sink);
                reusable = true;
                return;
            } catch (Nntp.ArticleUnavailableException unavailable) {
                reusable = true;
                throw unavailable;
            } catch (IOException failure) {
                if (sink.failed || !retryable(failure) || closed
                        || Thread.currentThread().isInterrupted()) {
                    throw failure;
                }
                if (sink.started) {
                    throw new PartialTransferException(failure);
                }
                if (attempt != 0) {
                    throw failure;
                }
            } finally {
                sink.flushCount();
                release(session, reusable);
            }
            // A stale connection can fail before the segment has reached the output.
            synchronized (this) { retries++; }
            pauseBeforeRetry();
        }
    }

    private Nntp acquire() throws IOException {
        while (true) {
            synchronized (this) {
                while (true) {
                    if (closed || Thread.currentThread().isInterrupted()) {
                        throw interrupted();
                    }
                    Nntp session = idle.pollFirst();
                    if (session != null) {
                        peak = Math.max(peak, active());
                        return session;
                    }
                    // Confirm credentials on one session before issuing parallel sign-ins.
                    int allowed = sessions.isEmpty() ? 1 : limit;
                    if (sessions.size() + opening < allowed) {
                        opening++;
                        break;
                    }
                    try {
                        wait();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw interrupted();
                    }
                }
            }
            Nntp session = openReserved();
            if (session != null) {
                return session;
            }
        }
    }

    private Nntp openReserved() throws IOException {
        Nntp session = null;
        try {
            session = factory.open();
            synchronized (this) {
                if (!closed && sessions.size() < limit) {
                    sessions.add(session);
                    peak = Math.max(peak, active());
                    return session;
                }
            }
            closeQuietly(session);
            return null;
        } catch (IOException failure) {
            synchronized (this) {
                if (closed) {
                    throw interrupted();
                }
                if (!sessions.isEmpty() && capacityRejection(failure)) {
                    // The provider is accepting fewer sessions than requested.
                    // Serve the remaining requests through the accepted sessions.
                    refusals++;
                    // Keep the slots of other sign-ins still in flight.
                    limit = Math.min(limit, sessions.size() + opening - 1);
                    return null;
                }
            }
            throw failure;
        } finally {
            synchronized (this) {
                opening--;
                notifyAll();
            }
        }
    }

    private void release(Nntp session, boolean reusable) {
        synchronized (this) {
            if (reusable && !closed) {
                idle.addLast(session);
                notifyAll();
                return;
            }
        }
        closeQuietly(session);
        synchronized (this) {
            sessions.remove(session);
            notifyAll();
        }
    }

    @Override public void close() {
        List<Nntp> snapshot;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            snapshot = new ArrayList<>(sessions);
            sessions.clear();
            idle.clear();
            notifyAll();
        }
        for (Nntp session : snapshot) {
            closeQuietly(session);
        }
    }

    @Override public void abort() {
        close();
    }

    private static boolean capacityRejection(IOException failure) {
        String message = failure.getMessage();
        // Nntp exposes sanitized status codes without server response text.
        return "Connection failed (NNTP 400).".equals(message)
                || "Connection failed (NNTP 502).".equals(message)
                || "Sign-in failed (NNTP 400).".equals(message)
                || "Sign-in failed (NNTP 502).".equals(message);
    }

    private static boolean retryable(IOException failure) {
        return failure instanceof EOFException || failure instanceof SocketException
                || failure instanceof SocketTimeoutException
                || "Read download segment failed (NNTP 400).".equals(failure.getMessage());
    }

    private static void pauseBeforeRetry() throws InterruptedIOException {
        try {
            Thread.sleep(2000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted();
        }
    }

    private static InterruptedIOException interrupted() {
        return new InterruptedIOException("The NNTP download was stopped.");
    }

    private static void closeQuietly(Nntp session) {
        try {
            session.close();
        } catch (IOException ignored) {
            // The connection is being discarded.
        }
    }

    /** A transient network failure that requires the caller to discard its partial data. */
    static final class PartialTransferException extends IOException {
        private static final long serialVersionUID = 1L;

        PartialTransferException(IOException cause) {
            super("The NNTP connection failed during a segment download.", cause);
        }
    }

    private final class TrackingOutput extends OutputStream {
        private static final int ACCOUNTING_CHUNK_BYTES = 64 * 1024;
        private final OutputStream out;
        private int pending;
        boolean started;
        boolean failed;

        TrackingOutput(OutputStream out) {
            this.out = out;
        }

        @Override public void write(int value) throws IOException {
            try {
                out.write(value);
            } catch (IOException failure) {
                failed = true;
                throw failure;
            }
            count(1);
        }

        @Override public void write(byte[] buffer, int offset, int length) throws IOException {
            try {
                out.write(buffer, offset, length);
            } catch (IOException failure) {
                failed = true;
                throw failure;
            }
            count(length);
        }

        private void count(int length) {
            started |= length > 0;
            pending += length;
            if (pending >= ACCOUNTING_CHUNK_BYTES) {
                flushCount();
            }
        }

        void flushCount() {
            if (pending != 0) {
                received.addAndGet(pending);
                pending = 0;
            }
        }
    }
}
