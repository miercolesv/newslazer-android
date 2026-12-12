package org.newslazer.mobile;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/** Stages verified yEnc ranges in a private directory for optional PAR2 repair. */
public final class Staging {
    private static final long MAX_FILE_SIZE = 64L * 1024 * 1024 * 1024;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final AtomicLong TEMP_SEQUENCE = new AtomicLong();

    private Staging() {}

    @FunctionalInterface
    public interface Fetch {
        /** Writes a dot-unstuffed NNTP article body. */
        void get(String id, OutputStream out) throws IOException;
        default void abort() throws IOException {}
    }

    public static final class Result {
        /** Null when the server provided no usable segment. */
        public final File file;
        /** True if every segment and the assembled file passed validation. */
        public final boolean complete;

        private Result(File file, boolean complete) {
            this.file = file;
            this.complete = complete;
        }
    }

    public static boolean receive(File directory, Nzb.Entry entry, Fetch fetch,
            Download.Progress progress) throws IOException {
        return receiveFile(directory, entry, fetch, progress).complete;
    }

    /**
     * Leaves validated ranges at their advertised offsets, even for an incomplete file.
     * The caller owns the staging directory and decides which files may be published.
     */
    public static Result receiveFile(File directory, Nzb.Entry entry, Fetch fetch,
            Download.Progress progress) throws IOException {
        checkCancellation();
        File base = directory.getCanonicalFile();
        if (!base.isDirectory()) throw new IOException("Download staging directory is missing.");
        if (entry.segments.isEmpty()) throw new IOException("The download has no segments.");

        File spool = new File(base, ".part-" + Long.toHexString(System.nanoTime())
                + "-" + TEMP_SEQUENCE.incrementAndGet() + ".tmp");
        Files.createFile(spool.toPath());
        try (Closeable cleanup = () -> Files.deleteIfExists(spool.toPath())) {
            return stage(base, spool, entry, fetch, progress);
        }
    }

    /** Each worker owns a temporary file. Only the coordinator writes final ranges. */
    public static Result receiveFile(File directory, Nzb.Entry entry, Fetch fetch,
            Download.Progress progress, int parallelism) throws IOException {
        if (parallelism < 1 || parallelism > 10) throw new IllegalArgumentException("Expected 1 to 10 workers");
        if (parallelism == 1) return receiveFile(directory, entry, fetch, progress);
        checkCancellation();
        File base = directory.getCanonicalFile();
        int count = entry.segments.size();
        if (!base.isDirectory() || count == 0) throw new IOException("Missing staging directory or segments.");
        int width = Math.min(count, parallelism);
        ExecutorService workers = Executors.newFixedThreadPool(width);
        CompletionService<Slot> finished = new ExecutorCompletionService<>(workers);
        List<Slot> slots = new ArrayList<>();
        boolean success = false;
        try (ByteRangeFile ranges = new ByteRangeFile(base)) {
            int next = 0;
            while (next < width) {
                Slot slot = new Slot(base);
                slots.add(slot);
                slot.submit(finished, fetch, entry.segments.get(next++));
            }
            boolean valid = true;
            for (int done = 1; done <= count; done++) {
                checkCancellation();
                Slot slot = finished.take().get();
                if (slot.part == null || !ranges.add(slot.spool, slot.part)) valid = false;
                progress.done(done);
                if (next < count) slot.submit(finished, fetch, entry.segments.get(next++));
            }
            checkCancellation();
            Result result = new Result(ranges.file, valid && ranges.valid());
            success = true;
            return result;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Download cancelled.");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof IOException) throw (IOException)cause;
            if (cause instanceof Error) throw (Error)cause;
            throw new IOException("Segment download failed.", cause);
        } finally {
            workers.shutdownNow();
            boolean interrupted = Thread.interrupted();
            if (!success) {
                try { fetch.abort(); } catch (IOException ignored) {}
            }
            while (!workers.isTerminated()) {
                try { workers.awaitTermination(1, TimeUnit.SECONDS); }
                catch (InterruptedException again) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
            for (Slot slot : slots) Files.deleteIfExists(slot.spool.toPath());
        }
    }

    private static final class Slot {
        final File spool;
        Yenc part;
        Slot(File base) throws IOException {
            spool = new File(base, ".part-" + Long.toHexString(System.nanoTime())
                    + "-" + TEMP_SEQUENCE.incrementAndGet() + ".tmp");
            Files.createFile(spool.toPath());
        }
        void submit(CompletionService<Slot> queue, Fetch fetch, String id) {
            queue.submit(() -> {
                checkCancellation();
                part = readPart(spool, fetch, id);
                return this;
            });
        }
    }

    private static Result stage(File base, File spool, Nzb.Entry entry, Fetch fetch,
            Download.Progress progress) throws IOException {
        int processed = 0;
        boolean allPartsValid = true;
        try (ByteRangeFile ranges = new ByteRangeFile(base)) {
            for (String id : entry.segments) {
                checkCancellation();
                Yenc part = readPart(spool, fetch, id);
                if (part == null || !ranges.add(spool, part)) allPartsValid = false;
                progress.done(++processed);
            }
            checkCancellation();
            return new Result(ranges.file, allPartsValid && ranges.valid());
        }
    }

    private static Yenc readPart(File spool, Fetch fetch, String id) throws IOException {
        try (OutputStream disk = new BufferedOutputStream(new FileOutputStream(spool), BUFFER_SIZE)) {
            GuardedDecoder decoder = new GuardedDecoder(disk);
            try {
                fetch.get(id, decoder);
            } catch (Nntp.ArticleUnavailableException unavailable) {
                return null;
            }
            return decoder.finish();
        }
    }

    private static final class ByteRangeFile implements Closeable {
        private final File directory;
        private final TreeMap<Long, Long> ranges = new TreeMap<>();
        private final byte[] buffer = new byte[BUFFER_SIZE];
        private File file;
        private RandomAccessFile output;
        private String filename;
        private long totalSize;
        private long expectedCrc = -1;
        private long received;

        ByteRangeFile(File directory) {
            this.directory = directory;
        }

        boolean add(File spool, Yenc part) throws IOException {
            if (part.totalSize() > MAX_FILE_SIZE) {
                throw new IOException("Decoded file exceeds the 64 GiB staging limit.");
            }
            if (file == null) {
                filename = part.filename();
                totalSize = part.totalSize();
                file = new File(directory, safeFilename(filename));
                if (!file.createNewFile()) throw new IOException("Duplicate staged filename.");
                output = new RandomAccessFile(file, "rw");
            }
            if (!filename.equals(part.filename()) || totalSize != part.totalSize()) return false;
            long partCrc = part.fileCrc32();
            if (partCrc != -1) {
                if (expectedCrc != -1 && expectedCrc != partCrc) return false;
                expectedCrc = partCrc;
            }

            long start = part.begin() - 1;
            long end = part.end();
            Map.Entry<Long, Long> previous = ranges.floorEntry(start);
            Map.Entry<Long, Long> next = ranges.ceilingEntry(start);
            if ((previous != null && previous.getValue() > start)
                    || (next != null && (next.getKey() < end || next.getKey() == start))) {
                return false;
            }

            output.seek(start);
            try (FileInputStream input = new FileInputStream(spool)) {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    checkCancellation();
                    output.write(buffer, 0, count);
                }
            }
            ranges.put(start, end);
            received += end - start;
            return true;
        }

        boolean valid() throws IOException {
            if (file == null || received != totalSize) return false;
            if (expectedCrc == -1) return true;
            CRC32 crc = new CRC32();
            output.seek(0);
            int count;
            while ((count = output.read(buffer)) != -1) {
                checkCancellation();
                crc.update(buffer, 0, count);
            }
            return expectedCrc == crc.getValue();
        }

        @Override public void close() throws IOException {
            if (output != null) output.close();
        }
    }

    private static String safeFilename(String advertised) throws IOException {
        String name = advertised;
        try {
            // yEnc preserves filename bytes as Latin-1. UTF-8 is common in modern posts.
            name = StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(advertised.getBytes(StandardCharsets.ISO_8859_1)))
                    .toString();
        } catch (CharacterCodingException ignored) {
            // Use the advertised Latin-1 name for older posts.
        }
        name = name.replaceAll("[/\\\\:*?\"<>|\\p{Cc}]", "_").trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.endsWith(".") || name.getBytes(StandardCharsets.UTF_8).length > 240) {
            throw new IOException("The yEnc article supplies an invalid filename.");
        }
        return name;
    }

    private static final class StorageException extends IOException {
        private static final long serialVersionUID = 1L;

        StorageException(IOException cause) {
            super("Could not write temporary segment data.", cause);
        }
    }

    private static final class GuardedDecoder extends OutputStream {
        private final Yenc decoder;
        private boolean damaged;

        GuardedDecoder(OutputStream destination) {
            decoder = new Yenc(new OutputStream() {
                @Override public void write(int value) throws IOException {
                    try {
                        destination.write(value);
                    } catch (IOException failure) {
                        throw new StorageException(failure);
                    }
                }

                @Override public void write(byte[] buffer, int start, int count) throws IOException {
                    try {
                        destination.write(buffer, start, count);
                    } catch (IOException failure) {
                        throw new StorageException(failure);
                    }
                }
            });
        }

        @Override public void write(int value) throws IOException {
            checkCancellation();
            if (damaged) return;
            try {
                decoder.write(value);
            } catch (StorageException failure) {
                throw failure;
            } catch (IOException malformed) {
                damaged = true;
            }
        }

        @Override public void write(byte[] buffer, int start, int count) throws IOException {
            checkCancellation();
            if (damaged) return;
            try {
                decoder.write(buffer, start, count);
            } catch (StorageException failure) {
                throw failure;
            } catch (IOException malformed) {
                damaged = true;
            }
        }

        Yenc finish() throws IOException {
            if (damaged) return null;
            try {
                decoder.finish();
                return decoder;
            } catch (StorageException failure) {
                throw failure;
            } catch (IOException malformed) {
                return null;
            }
        }
    }

    private static void checkCancellation() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Download cancelled.");
        }
    }
}
