package org.newslazer.mobile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Private download metadata. The caller serializes reads and writes. */
final class TransferQueue {
    private static final String INDEX = "transfers.idx";
    private static final int INDEX_MAGIC = 0x4e4c5131; // NLQ1
    private static final int LEGACY_ITEM_MAGIC = 0x4e4c4931; // NLI1
    private static final int ITEM_MAGIC = 0x4e4c4932; // NLI2
    private static final int MAX_ITEMS = 16;
    private static final int MAX_FILES = 4000;
    private static final int MAX_ITEM_SEGMENTS = 100000;
    private static final int MAX_QUEUE_SEGMENTS = 200000;
    private static final int MAX_RECORD_BYTES = 28 * 1024 * 1024;
    private static final int HASH_BYTES = 32;

    static final class Item {
        final String id;
        final List<Nzb.Entry> entries;
        final String folder;
        final boolean process, onlyExtracted, deferParity;
        private final byte[] account;

        Item(String host, int port, String user, List<Nzb.Entry> entries,
                boolean process, boolean onlyExtracted, boolean deferParity) {
            this(host, port, user, entries, "", process, onlyExtracted, deferParity);
        }

        Item(String host, int port, String user, List<Nzb.Entry> entries,
                String folder, boolean process, boolean onlyExtracted, boolean deferParity) {
            this(UUID.randomUUID().toString(), fingerprint(host, port, user),
                    entries, folder, process, onlyExtracted, deferParity);
        }

        private Item(String id, byte[] account, List<Nzb.Entry> entries,
                String folder, boolean process, boolean onlyExtracted, boolean deferParity) {
            this.id = id;
            this.account = account;
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.folder = folder;
            this.process = process;
            this.onlyExtracted = process && onlyExtracted;
            this.deferParity = process && deferParity;
        }

        boolean matches(String host, int port, String user) {
            return MessageDigest.isEqual(account, fingerprint(host, port, user));
        }
    }

    private TransferQueue() {}

    static void validate(List<Item> items) throws IOException {
        if (items.size() > MAX_ITEMS) throw new IOException("The download queue is full.");
        int remaining = MAX_QUEUE_SEGMENTS;
        Set<String> ids = new HashSet<>();
        for (Item item : items) {
            if (!ids.add(item.id)) throw new IOException("Duplicate queued download.");
            if (!validFolder(item.folder)) throw new IOException("Invalid download folder.");
            if (item.entries.isEmpty() || item.entries.size() > MAX_FILES) {
                throw new IOException("Invalid number of files in queued download.");
            }
            int parts = 0;
            for (Nzb.Entry entry : item.entries) {
                int count = entry.segments.size();
                if (count < 1 || count > MAX_ITEM_SEGMENTS - parts || count > remaining) {
                    throw new IOException("Too many parts in the download queue.");
                }
                parts += count;
                remaining -= count;
            }
        }
    }

    static List<Item> load(File root) throws IOException {
        Path directory = root.toPath();
        List<String> ids = readIndex(directory.resolve(INDEX));
        List<Item> items = new ArrayList<>(ids.size());
        int remaining = MAX_QUEUE_SEGMENTS;
        for (String id : ids) {
            Item item = readItem(directory.resolve(id + ".queue"), id, remaining);
            for (Nzb.Entry entry : item.entries) remaining -= entry.segments.size();
            items.add(item);
        }
        return items;
    }

    static void save(File root, List<Item> items) throws IOException {
        validate(items);
        Path directory = Files.createDirectories(root.toPath());
        Set<String> live = new HashSet<>();
        for (Item item : items) {
            String name = item.id + ".queue";
            live.add(name);
            Path record = directory.resolve(name);
            // An ID belongs to one immutable item. Reordering the queue only writes its index.
            if (!Files.exists(record)) writeAtomically(record, out -> writeItem(out, item));
        }
        writeAtomically(directory.resolve(INDEX), out -> {
            out.writeInt(INDEX_MAGIC);
            out.writeInt(items.size());
            for (Item item : items) {
                UUID id = UUID.fromString(item.id);
                out.writeLong(id.getMostSignificantBits());
                out.writeLong(id.getLeastSignificantBits());
            }
        });

        // A crash before committing the index may leave an unused record or temporary file.
        // Cleanup is optional once the index has committed.
        try (DirectoryStream<Path> records = Files.newDirectoryStream(directory, entry -> {
            String name = entry.getFileName().toString();
            return !live.contains(name) && (name.endsWith(".queue") || name.startsWith(".queue-write-"));
        })) {
            for (Path record : records) {
                if (Files.isRegularFile(record)) Files.deleteIfExists(record);
            }
        } catch (IOException ignored) {
            // A later save retries cleanup. Only the index determines the queue contents.
        }
    }

    private static List<String> readIndex(Path index) throws IOException {
        try (DataInputStream in = read(index)) {
            if (in.readInt() != INDEX_MAGIC) throw invalid();
            int count = in.readInt();
            if (count < 0 || count > MAX_ITEMS) throw invalid();
            List<String> ids = new ArrayList<>(count);
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < count; i++) {
                String id = new UUID(in.readLong(), in.readLong()).toString();
                if (!seen.add(id)) throw invalid();
                ids.add(id);
            }
            if (in.read() != -1) throw invalid();
            return ids;
        } catch (NoSuchFileException missing) {
            return Collections.emptyList();
        }
    }

    private static Item readItem(Path path, String id, int remaining) throws IOException {
        if (Files.size(path) > MAX_RECORD_BYTES) throw invalid();
        try (DataInputStream in = read(path)) {
            int version = in.readInt();
            if (version != ITEM_MAGIC && version != LEGACY_ITEM_MAGIC) throw invalid();
            byte[] account = new byte[HASH_BYTES];
            in.readFully(account);
            int flags = in.readUnsignedByte();
            if ((flags & ~7) != 0 || (flags != 0 && (flags & 1) == 0)) throw invalid();
            int count = in.readInt();
            if (count < 1 || count > MAX_FILES) throw invalid();
            List<Nzb.Entry> entries = new ArrayList<>(count);
            int capacity = Math.min(remaining, MAX_ITEM_SEGMENTS);
            for (int i = 0; i < count; i++) {
                String name = in.readUTF();
                long bytes = in.readLong();
                int parts = in.readInt();
                if (parts < 1 || parts > capacity) throw invalid();
                capacity -= parts;
                List<String> segments = new ArrayList<>(parts);
                for (int part = 0; part < parts; part++) segments.add(in.readUTF());
                entries.add(Nzb.restoreEntry(name, bytes, segments));
            }
            // A legacy transfer may have already published some files to the root folder.
            String folder = version == LEGACY_ITEM_MAGIC ? "" : in.readUTF();
            if (!validFolder(folder) || in.read() != -1) throw invalid();
            return new Item(id, account, entries, folder, (flags & 1) != 0,
                    (flags & 2) != 0, (flags & 4) != 0);
        }
    }

    private static void writeItem(DataOutputStream out, Item item) throws IOException {
        out.writeInt(ITEM_MAGIC);
        out.write(item.account);
        out.writeByte((item.process ? 1 : 0) | (item.onlyExtracted ? 2 : 0)
                | (item.deferParity ? 4 : 0));
        out.writeInt(item.entries.size());
        for (Nzb.Entry entry : item.entries) {
            out.writeUTF(entry.name);
            out.writeLong(entry.bytes);
            out.writeInt(entry.segments.size());
            for (String segment : entry.segments) out.writeUTF(segment);
        }
        out.writeUTF(item.folder);
    }

    private static boolean validFolder(String folder) {
        return folder != null && (folder.isEmpty() || folder.equals(FileLabels.folder(folder, "")));
    }

    private static DataInputStream read(Path path) throws IOException {
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(path)));
    }

    @FunctionalInterface
    private interface RecordWriter {
        void write(DataOutputStream out) throws IOException;
    }

    private static void writeAtomically(Path target, RecordWriter writer) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".queue-write-", ".tmp");
        try {
            try (FileOutputStream stream = new FileOutputStream(temporary.toFile());
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(stream))) {
                writer.write(out);
                out.flush();
                stream.getFD().sync();
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static byte[] fingerprint(String host, int port, String user) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hostBytes = host.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(8).putInt(hostBytes.length).putInt(port).array());
            digest.update(hostBytes);
            return digest.digest(user.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static IOException invalid() {
        return new IOException("Invalid saved download queue.");
    }
}
