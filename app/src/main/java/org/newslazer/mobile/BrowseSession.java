package org.newslazer.mobile;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Account scoped, accessed by the activity worker. Reset can also run on the UI thread. */
final class BrowseSession {
    private static final long IDLE_SECONDS = 30;
    private static final long SNAPSHOT_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final ScheduledThreadPoolExecutor EXPIRY = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "NewsLazer-BrowseExpiry");
        thread.setDaemon(true);
        return thread;
    });

    static {
        EXPIRY.setRemoveOnCancelPolicy(true);
    }

    interface Action<T> {
        T run(Nntp client) throws IOException;
    }

    interface OpenConnection {
        Nntp open(String host, int port, String user, String password) throws IOException;
    }

    private final OpenConnection opener;
    private String host, user, password, catalogPin;
    private int port;
    private long epoch, expiryStamp;
    private Nntp connection;
    private NetworkJob owner;
    private ScheduledFuture<?> idleExpiry;
    private Catalog catalog;
    private final Map<String, Snapshot> snapshots = new LinkedHashMap<>(16, .75f, true);

    BrowseSession() {
        this(Nntp::new);
    }

    BrowseSession(OpenConnection opener) {
        this.opener = opener;
    }

    <T> T run(String host, int port, String user, String password, Action<T> action) throws IOException {
        final long stamp;
        final Nntp existing;
        synchronized (this) {
            if (!usesAccount(host, port, user, password)) {
                reset();
                this.host = host;
                this.port = port;
                this.user = user;
                this.password = password;
            }
            cancelExpiry();
            if (connection != null && (connection.isClosed() || owner != null && owner.wasCancelled())) {
                NetworkJob.closeAsync(connection);
                connection = null;
            }
            existing = connection;
            stamp = epoch;
        }
        if (existing != null) {
            try {
                return execute(existing, stamp, action);
            } catch (IOException failure) {
                if (!existing.isClosed() || NetworkJob.cancelled()) throw failure;
                // The idle socket was dropped by the server. Retry this read-only operation once.
            }
        }
        return execute(opener.open(host, port, user, password), stamp, action);
    }

    private boolean usesAccount(String host, int port, String user, String password) {
        return this.port == port && host.equalsIgnoreCase(this.host) && user.equals(this.user)
                && password.equals(this.password);
    }

    private <T> T execute(Nntp client, long stamp, Action<T> action) throws IOException {
        try {
            synchronized (this) {
                if (epoch != stamp || NetworkJob.cancelled())
                    throw new InterruptedIOException("Request cancelled.");
                connection = client;
                owner = NetworkJob.current();
            }
            NetworkJob.track(client);
            return action.run(client);
        } finally {
            synchronized (this) {
                if (connection == client && !client.isClosed() && !NetworkJob.cancelled()) {
                    long token = ++expiryStamp;
                    idleExpiry = EXPIRY.schedule(() -> expire(client, token), IDLE_SECONDS, TimeUnit.SECONDS);
                } else {
                    if (connection == client) {
                        connection = null;
                        owner = null;
                    }
                    NetworkJob.closeAsync(client);
                }
            }
        }
    }

    synchronized Catalog catalog(String host, String user, String password, String fingerprint) throws IOException {
        // Catalog requests can arrive before any NNTP browsing. Use independent credentials for this cache.
        if (catalog == null || !Catalog.supports(host) || !catalog.usesAccount(user, password)
                || !Objects.equals(catalogPin, fingerprint)) {
            catalog = Catalog.forAccount(host, user, password, fingerprint);
            catalogPin = fingerprint;
        }
        return catalog;
    }

    HeaderSearch.Index recent(String host, int port, String user, String password, List<String> groups,
            boolean refresh, Consumer<String> progress) throws IOException {
        if (!refresh) {
            List<HeaderSearch.Index> cached = new ArrayList<>();
            synchronized (this) {
                if (usesAccount(host, port, user, password)) {
                    for (String group : groups) {
                        Snapshot snapshot = freshSnapshot(group);
                        if (snapshot != null) cached.add(snapshot.index);
                    }
                }
            }
            if (!cached.isEmpty() && cached.size() == groups.size())
                return HeaderSearch.combine(cached);
        }
        return run(host, port, user, password, client -> {
            List<HeaderSearch.Index> parts = new ArrayList<>();
            for (String group : groups) {
                if (NetworkJob.cancelled()) throw new InterruptedIOException("Search cancelled.");
                Snapshot cached;
                synchronized (this) {
                    cached = refresh ? null : freshSnapshot(group);
                }
                if (cached != null) {
                    parts.add(cached.index);
                    continue;
                }
                progress.accept(group);
                HeaderSearch.Index fresh = HeaderSearch.buildGroup(client, group);
                if (fresh == null) {
                    synchronized (this) { snapshots.remove(group); }
                    continue;
                }
                synchronized (this) {
                    if (connection == client && !NetworkJob.cancelled()) {
                        snapshots.put(group, new Snapshot(fresh));
                        if (snapshots.size() > HeaderSearch.MAX_GROUPS)
                            snapshots.remove(snapshots.keySet().iterator().next());
                    }
                }
                parts.add(fresh);
            }
            return HeaderSearch.combine(parts);
        });
    }

    private Snapshot freshSnapshot(String group) {
        Snapshot snapshot = snapshots.get(group);
        return snapshot != null && System.nanoTime() - snapshot.at < SNAPSHOT_NANOS ? snapshot : null;
    }

    synchronized void releaseConnection() {
        epoch++;
        cancelExpiry();
        NetworkJob.closeAsync(connection);
        connection = null;
        owner = null;
    }

    synchronized void reset() {
        releaseConnection();
        host = user = password = null;
        port = 0;
        snapshots.clear();
        catalog = null;
        catalogPin = null;
    }

    private synchronized void expire(Nntp expected, long token) {
        if (connection != expected || idleExpiry == null || token != expiryStamp) return;
        connection = null;
        owner = null;
        idleExpiry = null;
        NetworkJob.closeAsync(expected);
    }

    private void cancelExpiry() {
        expiryStamp++;
        if (idleExpiry != null) {
            idleExpiry.cancel(false);
            idleExpiry = null;
        }
    }

    private static final class Snapshot {
        final HeaderSearch.Index index;
        final long at = System.nanoTime();

        Snapshot(HeaderSearch.Index index) {
            this.index = index;
        }
    }
}
