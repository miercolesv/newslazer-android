package org.newslazer.mobile;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** File coordinators must never occupy the workers whose segments they await. */
final class BatchDownload implements Closeable {
    private static final int LIMIT = NntpPool.MAX_CONNECTIONS;
    private static final Pattern VOLUME = Pattern.compile("(?i)\\.vol\\d+\\+\\d+\\.par2$");

    interface Progress {
        void segment(int index, String displayName, int completed) throws IOException;
    }
    private final ExecutorService files = Executors.newFixedThreadPool(LIMIT);
    private final ExecutorService segments = Executors.newFixedThreadPool(LIMIT);
    private final Staging.Fetch fetch;
    private final File incoming, checkpoints;
    private final List<Nzb.Entry> entries;
    private final Progress progress;
    private int completed;
    final Set<Integer> skipped = new HashSet<>();
    final Set<String> incomplete = new HashSet<>();
    final Set<String> badParity = new HashSet<>();
    private final Set<String> dataFiles = new HashSet<>();

    BatchDownload(File work, List<Nzb.Entry> entries, Staging.Fetch fetch, Progress progress) {
        this.incoming = new File(work, "incoming");
        this.checkpoints = new File(work, "parts");
        this.entries = entries;
        this.fetch = fetch;
        this.progress = progress;
    }

    /** Only defer conventional volumes accompanied by their matching base index. */
    void receive(boolean defer, Set<String> verified) throws IOException {
        if (!checkpoints.mkdirs() && !checkpoints.isDirectory()) throw new IOException("Cannot create checkpoints.");
        Staging.prepareResume(incoming, checkpoints, entries);
        File[] stale = checkpoints.listFiles((dir, name) -> name.endsWith(".tmp")
                && (name.startsWith(".part-") || name.startsWith(".checkpoint-")));
        if (stale != null) for (File file : stale) file.delete();
        Set<String> indexes = new HashSet<>();
        if (defer) for (Nzb.Entry entry : entries) {
            String name = entry.name.toLowerCase(Locale.ROOT);
            if (name.endsWith(".par2") && !VOLUME.matcher(name).find()) indexes.add(name);
        }
        List<Integer> first = new ArrayList<>(), later = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            String name = entries.get(i).name.toLowerCase(Locale.ROOT);
            java.util.regex.Matcher volume = VOLUME.matcher(name);
            if (volume.find() && indexes.contains(name.substring(0, volume.start()) + ".par2")) later.add(i);
            else first.add(i);
        }
        run(first);
        if (later.isEmpty()) return;
        if (incomplete.isEmpty() && badParity.isEmpty() && !dataFiles.isEmpty()) {
            try {
                if (!Par2.needsRecovery(incoming, verified) && verified.containsAll(dataFiles)) {
                    skipped.addAll(later);
                    return;
                }
            } catch (IOException failure) {
                if (Thread.currentThread().isInterrupted()) throw failure;
                // Missing or damaged metadata can be present in a recovery volume.
            }
            verified.clear();
        }
        run(later);
    }

    private static final class Finished {
        final int index, width;
        final Staging.Result result;
        Finished(int index, int width, Staging.Result result) {
            this.index = index;
            this.width = width;
            this.result = result;
        }
    }

    private synchronized void advance(int index, String name, int count) throws IOException {
        completed += count;
        progress.segment(index, name, completed);
    }

    private void run(List<Integer> order) throws IOException {
        CompletionService<Finished> done = new ExecutorCompletionService<>(files);
        int next = 0, available = LIMIT;
        try {
            while (next < order.size() || available != LIMIT) {
                while (next < order.size() && available > 0) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    int index = order.get(next);
                    Nzb.Entry entry = entries.get(index);
                    int count = entry.segments.size();
                    if (count < 1) throw new IOException("Missing segments.");
                    if (count > available && available < LIMIT / 2) break;
                    int width = Math.min(available, count);
                    next++;
                    available -= width;
                    done.submit(() -> {
                        String name = FileLabels.display(entry.name, "", index + 1);
                        File checkpoint = new File(checkpoints, Integer.toString(index));
                        int[] previous = {0};
                        return new Finished(index, width, Staging.receiveFile(incoming, entry, fetch, n -> {
                            advance(index, name, n - previous[0]);
                            previous[0] = n;
                        }, width, segments, checkpoint));
                    });
                }
                Finished file = done.take().get();
                available += file.width;
                Staging.Result result = file.result;
                String name = result.file == null ? entries.get(file.index).name : result.file.getName();
                if (name.toLowerCase(Locale.ROOT).endsWith(".par2")) {
                    if (!result.complete) {
                        badParity.add(name);
                        skipped.add(file.index);
                    }
                } else {
                    dataFiles.add(name);
                    if (!result.complete) incomplete.add(name);
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Transfer interrupted.");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof IOException) throw (IOException)cause;
            if (cause instanceof Error) throw (Error)cause;
            throw new IOException("File download failed.", cause);
        }
    }

    @Override public void close() {
        files.shutdownNow();
        try { fetch.abort(); } catch (IOException ignored) {}
        // Coordinators may be draining submitted segments. Let queued tasks observe cancellation.
        segments.shutdown();
        boolean interrupted = Thread.interrupted();
        for (ExecutorService pool : new ExecutorService[]{files, segments}) {
            while (!pool.isTerminated()) {
                try { pool.awaitTermination(1, TimeUnit.SECONDS); }
                catch (InterruptedException stopped) { interrupted = true; }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
