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
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.zip.CRC32;

/** Stages verified yEnc ranges in a private directory for optional PAR2 repair. */
public final class Staging {
    private static final long MAX_FILE_SIZE = 64L * 1024 * 1024 * 1024;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int MEMORY_PART_LIMIT = 1024 * 1024;
    private static final int JOURNAL_MAGIC = 0x4e4c5231; // NLR1
    private static final int RECORD_BYTES = 40;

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

    /** Leaves completed ranges available for PAR2 even when parts are missing. */
    public static Result receiveFile(File directory, Nzb.Entry entry, Fetch fetch,
            Download.Progress progress) throws IOException {
        return receiveFile(directory, entry, fetch, progress, 1, null, null);
    }

    /** Standalone staging owns its executor and aborts in-flight fetches on failure. */
    public static Result receiveFile(File directory, Nzb.Entry entry, Fetch fetch,
            Download.Progress progress, int parallelism) throws IOException {
        validateWidth(parallelism);
        if (parallelism == 1) return receiveFile(directory, entry, fetch, progress);
        ExecutorService workers = Executors.newFixedThreadPool(Math.min(
                Math.max(1, entry.segments.size()), parallelism));
        boolean success = false;
        try {
            Result result = receiveFile(directory, entry, fetch, progress, parallelism, workers, null);
            success = true;
            return result;
        } finally {
            workers.shutdownNow();
            boolean interrupted = Thread.interrupted();
            if (!success) {
                try { fetch.abort(); } catch (IOException ignored) {}
            }
            while (!workers.isTerminated()) {
                try { workers.awaitTermination(1, TimeUnit.SECONDS); }
                catch (InterruptedException stopped) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Stages one entry using a caller-owned executor. The caller owns cancellation of
     * the shared transport and must keep the checkpoint directory outside incoming.
     */
    public static Result receiveFile(File directory, Nzb.Entry entry, Fetch fetch,
            Download.Progress progress, int parallelism, ExecutorService workers, File checkpoint)
            throws IOException {
        validateWidth(parallelism);
        checkCancellation();
        File base = directory.getCanonicalFile();
        int count = entry.segments.size();
        if (!base.isDirectory() || count == 0) throw new IOException("Missing staging directory or segments.");
        if (workers == null && parallelism != 1) throw new IllegalArgumentException("Expected a segment executor");

        List<Slot> slots = new ArrayList<>();
        try (ByteRangeFile ranges = new ByteRangeFile(base, checkpoint, entry)) {
            int done = ranges.restored;
            if (done > 0) progress.done(done);
            if (done == count) return ranges.result(true);

            int next = nextPart(ranges, 0);
            boolean valid = true;
            if (workers == null) {
                Slot slot = new Slot(ranges.scratch);
                slots.add(slot);
                while (next < count) {
                    slot.read(fetch, entry.segments.get(next), next);
                    valid &= ranges.add(slot);
                    progress.done(++done);
                    next = nextPart(ranges, next + 1);
                }
            } else {
                CompletionService<Slot> finished = new ExecutorCompletionService<>(workers);
                while (slots.size() < parallelism && next < count) {
                    Slot slot = new Slot(ranges.scratch);
                    slots.add(slot);
                    submit(finished, slot, fetch, entry, next);
                    next = nextPart(ranges, next + 1);
                }
                while (done < count) {
                    checkCancellation();
                    Slot slot = finished.take().get();
                    valid &= ranges.add(slot);
                    progress.done(++done);
                    if (next < count) {
                        submit(finished, slot, fetch, entry, next);
                        next = nextPart(ranges, next + 1);
                    }
                }
            }
            checkCancellation();
            return ranges.result(valid);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Download cancelled.");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof IOException) throw (IOException)cause;
            if (cause instanceof Error) throw (Error)cause;
            throw new IOException("Segment download failed.", cause);
        } finally {
            for (Slot slot : slots) slot.close();
        }
    }

    private static void validateWidth(int parallelism) {
        if (parallelism < 1 || parallelism > 10) {
            throw new IllegalArgumentException("Expected 1 to 10 workers");
        }
    }

    private static int nextPart(ByteRangeFile ranges, int index) {
        while (index < ranges.parts.length && ranges.parts[index] != null) index++;
        return index;
    }

    private static void submit(CompletionService<Slot> queue, Slot slot, Fetch fetch,
            Nzb.Entry entry, int index) {
        queue.submit(() -> {
            slot.read(fetch, entry.segments.get(index), index);
            return slot;
        });
    }

    /** One reusable sink per in-flight slot. Most parts never make a temporary file. */
    private static final class Slot extends OutputStream {
        private final File directory;
        private final CRC32 checksum = new CRC32();
        private byte[] memory;
        private int size;
        private File spill;
        private OutputStream disk;
        private boolean running;
        private boolean closed;
        private Yenc part;
        private int index;

        Slot(File directory) { this.directory = directory; }

        void read(Fetch fetch, String id, int index) throws IOException {
            synchronized (this) {
                if (closed) throw new InterruptedIOException("Download cancelled.");
                running = true;
            }
            this.index = index;
            try {
                for (int attempt = 0; ; attempt++) {
                    checkCancellation();
                    size = 0;
                    checksum.reset();
                    GuardedDecoder decoder = new GuardedDecoder(this);
                    try {
                        fetch.get(id, decoder);
                        part = decoder.finish();
                        break;
                    } catch (Nntp.ArticleUnavailableException unavailable) {
                        part = null;
                        break;
                    } catch (NntpPool.PartialTransferException transientFailure) {
                        if (attempt != 0) throw transientFailure;
                    } finally {
                        if (disk != null) {
                            OutputStream stream = disk;
                            disk = null;
                            stream.close();
                        }
                    }
                }
            } finally {
                synchronized (this) {
                    running = false;
                    if (closed) removeSpill();
                }
            }
        }

        @Override public void write(int value) throws IOException {
            if (disk == null && size == MEMORY_PART_LIMIT) startSpill();
            if (disk != null) disk.write(value);
            else {
                reserve(size + 1);
                memory[size++] = (byte)value;
            }
            checksum.update(value);
        }

        @Override public void write(byte[] buffer, int offset, int count) throws IOException {
            if (count == 0) return;
            if (disk == null && count > MEMORY_PART_LIMIT - size) startSpill();
            if (disk != null) disk.write(buffer, offset, count);
            else {
                reserve(size + count);
                System.arraycopy(buffer, offset, memory, size, count);
                size += count;
            }
            checksum.update(buffer, offset, count);
        }

        private void reserve(int required) {
            if (memory == null) memory = new byte[Math.max(required, BUFFER_SIZE)];
            else if (required > memory.length) {
                memory = Arrays.copyOf(memory, Math.min(MEMORY_PART_LIMIT, Math.max(required, memory.length * 2)));
            }
        }

        private void startSpill() throws IOException {
            if (spill == null) spill = Files.createTempFile(directory.toPath(), ".part-", ".tmp").toFile();
            disk = new BufferedOutputStream(new FileOutputStream(spill), BUFFER_SIZE);
            if (size > 0) disk.write(memory, 0, size);
            size = -1;
        }

        void copyTo(RandomAccessFile output, byte[] buffer) throws IOException {
            if (size >= 0) {
                if (size > 0) output.write(memory, 0, size);
                return;
            }
            try (FileInputStream input = new FileInputStream(spill)) {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    checkCancellation();
                    output.write(buffer, 0, count);
                }
            }
        }

        @Override public synchronized void close() {
            closed = true;
            if (!running) removeSpill();
        }

        private void removeSpill() {
            if (spill == null) return;
            try { Files.deleteIfExists(spill.toPath()); } catch (IOException ignored) {}
        }
    }

    private static final class Range {
        final long start;
        final long end;
        final long checksum;
        final long fileChecksum;
        Range(long start, long end, long checksum, long fileChecksum) {
            this.start = start;
            this.end = end;
            this.checksum = checksum;
            this.fileChecksum = fileChecksum;
        }
    }

    private static final class ByteRangeFile implements Closeable {
        private final File directory;
        private final File scratch;
        private final File checkpoint;
        private final byte[] identity;
        private final TreeMap<Long, Long> ranges = new TreeMap<>();
        private final Range[] parts;
        private final byte[] buffer = new byte[BUFFER_SIZE];
        private final CRC32 validation = new CRC32();
        private final ByteBuffer record = ByteBuffer.allocate(RECORD_BYTES);
        private File file;
        private RandomAccessFile output;
        private RandomAccessFile journal;
        private String filename;
        private long totalSize;
        private long expectedCrc = -1;
        private long received;
        private int restored;
        private boolean verifiedComplete;

        ByteRangeFile(File directory, File checkpoint, Nzb.Entry entry) throws IOException {
            this.directory = directory;
            this.checkpoint = checkpoint == null ? null : checkpoint.getCanonicalFile();
            scratch = checkpoint == null ? directory : this.checkpoint.getParentFile();
            parts = new Range[entry.segments.size()];
            identity = checkpoint == null ? null : identity(entry);
            if (checkpoint != null) {
                if (scratch.toPath().startsWith(directory.toPath())) {
                    throw new IOException("Download checkpoint must be stored outside incoming.");
                }
                Files.createDirectories(scratch.toPath());
            }
            if (checkpoint != null && this.checkpoint.isFile()) {
                try {
                    restore();
                } catch (IOException | RuntimeException failure) {
                    try { close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                    throw failure;
                }
            }
        }

        private static byte[] identity(Nzb.Entry entry) {
            MessageDigest hash;
            try { hash = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException missing) { throw new AssertionError(missing); }
            for (String id : entry.segments) {
                hash.update(id.getBytes(StandardCharsets.US_ASCII));
                hash.update((byte)0);
            }
            return hash.digest();
        }

        private void restore() throws IOException {
            Range[] saved = new Range[parts.length];
            try (RandomAccessFile input = new RandomAccessFile(checkpoint, "r")) {
                byte[] key = new byte[identity.length];
                if (input.readInt() != JOURNAL_MAGIC) throw new IOException("Unknown download checkpoint.");
                input.readFully(key);
                if (!Arrays.equals(identity, key)) throw new IOException("Download checkpoint does not match the entry.");
                filename = input.readUTF();
                totalSize = input.readLong();
                if (totalSize < 0 || totalSize > MAX_FILE_SIZE) throw new IOException("Invalid download checkpoint.");
                long end = input.length();
                while (end - input.getFilePointer() >= RECORD_BYTES) {
                    checkCancellation();
                    input.readFully(record.array());
                    record.clear();
                    int part = record.getInt();
                    Range range = new Range(record.getLong(), record.getLong(), record.getLong(), record.getLong());
                    if (part >= 0 && part < saved.length && record.getInt() == recordChecksum()) {
                        saved[part] = range;
                    }
                }
            }
            file = new File(directory, safeFilename(filename));
            output = new RandomAccessFile(file, "rw");
            if (output.length() > totalSize) output.setLength(totalSize);
            for (int i = 0; i < saved.length; i++) {
                checkCancellation();
                Range range = saved[i];
                if (range == null || range.end > output.length() || !acceptable(range)) continue;
                if (checksum(range.start, range.end) == range.checksum) {
                    remember(i, range);
                    restored++;
                }
            }
            if (restored == parts.length) verifiedComplete = passesFileChecksum();
            if (restored == parts.length && !verifiedComplete) {
                Arrays.fill(parts, null);
                ranges.clear();
                restored = 0;
                received = 0;
                expectedCrc = -1;
                output.setLength(0);
            }
            replaceJournal();
        }

        private long checksum(long start, long end) throws IOException {
            validation.reset();
            output.seek(start);
            while (start < end) {
                checkCancellation();
                int count = (int)Math.min(buffer.length, end - start);
                output.readFully(buffer, 0, count);
                validation.update(buffer, 0, count);
                start += count;
            }
            return validation.getValue();
        }

        private void replaceJournal() throws IOException {
            File temporary = Files.createTempFile(scratch.toPath(), ".checkpoint-", ".tmp").toFile();
            try {
                try (RandomAccessFile replacement = new RandomAccessFile(temporary, "rw")) {
                    replacement.writeInt(JOURNAL_MAGIC);
                    replacement.write(identity);
                    replacement.writeUTF(filename);
                    replacement.writeLong(totalSize);
                    for (int i = 0; i < parts.length; i++) {
                        if (parts[i] != null) append(replacement, i, parts[i]);
                    }
                    replacement.getFD().sync();
                }
                Files.move(temporary.toPath(), checkpoint.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                journal = new RandomAccessFile(checkpoint, "rw");
                journal.seek(journal.length());
            } finally {
                Files.deleteIfExists(temporary.toPath());
            }
        }

        private void append(RandomAccessFile log, int index, Range range) throws IOException {
            record.clear();
            record.putInt(index).putLong(range.start).putLong(range.end)
                    .putLong(range.checksum).putLong(range.fileChecksum);
            record.putInt(recordChecksum());
            log.write(record.array());
        }

        private int recordChecksum() {
            validation.reset();
            validation.update(record.array(), 0, RECORD_BYTES - Integer.BYTES);
            return (int)validation.getValue();
        }

        private void create(Yenc part) throws IOException {
            filename = part.filename();
            totalSize = part.totalSize();
            if (totalSize > MAX_FILE_SIZE) throw new IOException("Decoded file exceeds the 64 GiB staging limit.");
            file = new File(directory, safeFilename(filename));
            if (!file.createNewFile()) throw new IOException("Duplicate staged filename.");
            output = new RandomAccessFile(file, "rw");
            if (checkpoint != null) replaceJournal();
        }

        boolean add(Slot slot) throws IOException {
            Yenc part = slot.part;
            if (part == null) return false;
            if (file == null) create(part);
            if (!filename.equals(part.filename()) || totalSize != part.totalSize()) return false;
            Range range = new Range(part.begin() - 1, part.end(), slot.checksum.getValue(), part.fileCrc32());
            if (!acceptable(range)) return false;
            output.seek(range.start);
            slot.copyTo(output, buffer);
            if (journal != null) append(journal, slot.index, range);
            remember(slot.index, range);
            return true;
        }

        private boolean acceptable(Range range) {
            if (range.start < 0 || range.end < range.start || range.end > totalSize) return false;
            if (range.fileChecksum != -1 && expectedCrc != -1 && range.fileChecksum != expectedCrc) return false;
            Map.Entry<Long, Long> previous = ranges.floorEntry(range.start);
            Map.Entry<Long, Long> next = ranges.ceilingEntry(range.start);
            return (previous == null || previous.getValue() <= range.start)
                    && (next == null || next.getKey() >= range.end && next.getKey() != range.start);
        }

        private void remember(int index, Range range) {
            parts[index] = range;
            ranges.put(range.start, range.end);
            received += range.end - range.start;
            if (range.fileChecksum != -1) expectedCrc = range.fileChecksum;
        }

        private boolean passesFileChecksum() throws IOException {
            if (received != totalSize) return false;
            if (expectedCrc == -1) return true;
            if (parts.length == 1) return parts[0].checksum == expectedCrc;
            return checksum(0, totalSize) == expectedCrc;
        }

        Result result(boolean valid) throws IOException {
            return new Result(file, valid && file != null && (verifiedComplete || passesFileChecksum()));
        }

        @Override public void close() throws IOException {
            try {
                if (output != null) output.close();
            } finally {
                if (journal != null) journal.close();
            }
        }
    }

    /** Keep only journal-owned files in this batch's private input directory.
     * An interrupted repair or a crash before journal creation can leave other files here.
     * All recorded ranges are independently verified again by restore().
     */
    static void prepareResume(File incoming, File checkpoints, List<Nzb.Entry> entries) throws IOException {
        java.util.Set<String> owned = new java.util.HashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            checkCancellation();
            File checkpoint = new File(checkpoints, Integer.toString(i));
            if (!checkpoint.isFile()) continue;
            try (RandomAccessFile input = new RandomAccessFile(checkpoint, "r")) {
                if (input.readInt() != JOURNAL_MAGIC) throw new IOException("Invalid download checkpoint.");
                byte[] key = new byte[32];
                input.readFully(key);
                if (!Arrays.equals(key, ByteRangeFile.identity(entries.get(i))))
                    throw new IOException("Download checkpoint does not match the entry.");
                File file = new File(incoming, safeFilename(input.readUTF()));
                if (!owned.add(file.getName())) throw new IOException("Duplicate staged filename.");
                if (!file.exists()) Files.createFile(file.toPath());
            }
        }
        File[] files = incoming.listFiles();
        if (files == null) throw new IOException("Cannot read staged files.");
        for (File file : files) {
            if (!owned.contains(file.getName())) Files.delete(file.toPath());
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
