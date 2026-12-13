package org.newslazer.mobile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Extracts regular files from ZIP, TAR, and GZIP into a flat directory. */
public final class Archives {
    private static final long MAX_BYTES = 16L * 1024 * 1024 * 1024;
    private static final long DISK_RESERVE = 32L * 1024 * 1024;
    private static final int MAX_ENTRIES = 10_000;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int TAR_BLOCK = 512;

    private Archives() {}

    /**
     * Extracts recognized archives and returns the number of files written.
     * Sources and pre-existing destinations are preserved, including on failure.
     */
    public static int extract(File inputDirectory, File outputDirectory) throws IOException {
        File input = inputDirectory.getCanonicalFile();
        File output = outputDirectory.getCanonicalFile();
        if (input.equals(output)) {
            throw new IOException("Extract into a separate directory.");
        }
        File[] sources = input.listFiles();
        if (sources == null) {
            throw new IOException("Cannot read the archive directory.");
        }
        Arrays.sort(sources);
        Extraction extraction = null;
        try {
            for (File source : sources) {
                interrupted();
                if (!Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
                String name = source.getName().toLowerCase(Locale.ROOT);
                boolean zip = name.endsWith(".zip");
                boolean tar = name.endsWith(".tar");
                boolean tarGz = name.endsWith(".tar.gz") || name.endsWith(".tgz");
                boolean gzip = name.endsWith(".gz") || name.endsWith(".gzip");
                if (!(zip || tar || tarGz || gzip)) continue;
                if (extraction == null) extraction = new Extraction(output);
                if (zip) {
                    extraction.zip(source);
                } else {
                    try (InputStream raw = new BufferedInputStream(new FileInputStream(source), BUFFER_SIZE);
                         InputStream stream = tar ? raw : new GZIPInputStream(raw, BUFFER_SIZE)) {
                        if (tar || tarGz) {
                            extraction.tar(stream);
                        } else {
                            String nameWithoutExtension = source.getName().substring(0, name.lastIndexOf('.'));
                            extraction.write(nameWithoutExtension, stream, -1, -1);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            if (extraction != null) extraction.rollback(e);
            throw e;
        }
        return extraction == null ? 0 : extraction.created.size();
    }

    private static final class Extraction {
        private final File directory;
        private final Set<String> names = new HashSet<>();
        private final Map<String, Integer> nextSuffix = new HashMap<>();
        private final List<Path> created = new ArrayList<>();
        private final byte[] buffer = new byte[BUFFER_SIZE];
        private long bytes;
        private long nextDiskCheck;
        private int entries;

        Extraction(File directory) throws IOException {
            this.directory = directory;
            Files.createDirectories(directory.toPath());
            String[] existing = directory.list();
            if (existing == null) throw new IOException("Cannot read the extraction directory.");
            for (String name : existing) names.add(normalized(name));
        }

        void zip(File file) throws IOException {
            checkZipDirectory(file);
            try (ZipFile zip = new ZipFile(file)) {
                Enumeration<? extends ZipEntry> files = zip.entries();
                while (files.hasMoreElements()) {
                    countEntry();
                    ZipEntry entry = files.nextElement();
                    if (entry.isDirectory()) continue;
                    long size = entry.getSize();
                    if (size < 0 || size > MAX_BYTES - bytes || entry.getCrc() < 0) {
                        throw new IOException("Invalid ZIP entry size or checksum.");
                    }
                    try (InputStream stream = zip.getInputStream(entry)) {
                        write(entry.getName(), stream, size, entry.getCrc());
                        if (stream.read() != -1) throw new IOException("ZIP entry is larger than declared.");
                    }
                }
            } catch (IllegalArgumentException e) {
                throw new IOException("ZIP contains an invalid entry.", e);
            }
        }

        void tar(InputStream stream) throws IOException {
            byte[] header = new byte[TAR_BLOCK];
            Map<String, String> global = new HashMap<>();
            Map<String, String> local = new HashMap<>();
            String longPath = null;
            while (true) {
                interrupted();
                readExact(stream, header, header.length);
                if (zeros(header, header.length)) {
                    readExact(stream, header, header.length);
                    if (!zeros(header, header.length)) throw new IOException("Invalid TAR end marker.");
                    // Drain any record padding to verify the enclosing GZIP trailer.
                    int read;
                    while ((read = stream.read(buffer)) != -1) {
                        addBytes(read);
                        if (!zeros(buffer, read)) throw new IOException("Unexpected data after TAR end marker.");
                    }
                    return;
                }
                countEntry();
                addBytes(TAR_BLOCK);
                verifyTarChecksum(header);
                long size = tarSize(header, 124, 12);
                int type = header[156] & 255;
                if (type == 'x' || type == 'g' || type == 'L' || type == 'K') {
                    if (size > 64 * 1024) throw new IOException("TAR metadata exceeds the size limit.");
                    byte[] data = new byte[(int) size];
                    readExact(stream, data, data.length);
                    addBytes(size);
                    switch (type) {
                        case 'x': pax(data, local); break;
                        case 'g': pax(data, global); break;
                        case 'L': longPath = tarText(data, 0, data.length); break;
                        default: break;
                    }
                    skip(stream, padding(size));
                    continue;
                }
                if (type == 'S') throw new IOException("Sparse TAR files are unsupported.");

                String name = tarText(header, 0, 100);
                if ("ustar".equals(tarText(header, 257, 6))) {
                    String prefix = tarText(header, 345, 155);
                    if (!prefix.isEmpty()) name = prefix + "/" + name;
                }
                if (longPath != null) name = longPath;
                if (global.containsKey("path")) name = global.get("path");
                if (local.containsKey("path")) name = local.get("path");
                String paxSize = local.containsKey("size") ? local.get("size") : global.get("size");
                if (paxSize != null) size = decimal(paxSize);
                local.clear();
                longPath = null;

                if (type == 0 || type == '0' || type == '7') write(name, stream, size, -1);
                else skip(stream, size);
                skip(stream, padding(size));
            }
        }

        void countEntry() throws IOException {
            interrupted();
            if (++entries > MAX_ENTRIES) throw new IOException("Archive contains too many entries.");
        }

        void skip(InputStream stream, long count) throws IOException {
            if (count > MAX_BYTES - bytes) throw new IOException("Archive exceeds the unpacked size limit.");
            while (count > 0) {
                interrupted();
                int read = stream.read(buffer, 0, (int) Math.min(count, buffer.length));
                if (read < 0) throw new EOFException("Archive ended within an entry.");
                addBytes(read);
                count -= read;
            }
        }

        void write(String originalName, InputStream stream, long size, long expectedCrc) throws IOException {
            if (size > MAX_BYTES - bytes) throw new IOException("Archive exceeds the unpacked size limit.");
            if (created.size() >= MAX_ENTRIES) throw new IOException("Archive contains too many files.");
            String name = safeName(originalName);
            Path target = unique(name);
            long remaining = size;
            CRC32 crc = expectedCrc < 0 ? null : new CRC32();
            try (OutputStream raw = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                created.add(target);
                try (OutputStream output = new BufferedOutputStream(raw, BUFFER_SIZE)) {
                    while (remaining != 0) {
                        interrupted();
                        int max = size < 0 ? buffer.length : (int) Math.min(remaining, buffer.length);
                        int read = stream.read(buffer, 0, max);
                        if (read == -1) {
                            if (size < 0) break;
                            throw new EOFException("Archive ended within a file.");
                        }
                        addBytes(read);
                        if (crc != null) crc.update(buffer, 0, read);
                        output.write(buffer, 0, read);
                        if (size >= 0) remaining -= read;
                    }
                }
            }
            if (crc != null && crc.getValue() != expectedCrc) {
                throw new IOException("ZIP entry checksum did not match.");
            }
        }

        void addBytes(long count) throws IOException {
            interrupted();
            if (count > MAX_BYTES - bytes) throw new IOException("Archive exceeds the unpacked size limit.");
            bytes += count;
            if (bytes >= nextDiskCheck) {
                nextDiskCheck = bytes + 8L * 1024 * 1024;
                if (directory.getUsableSpace() < DISK_RESERVE) {
                    throw new IOException("Not enough free storage to extract this archive.");
                }
            }
        }

        Path unique(String name) throws IOException {
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String extension = dot > 0 ? name.substring(dot) : "";
            int start = nextSuffix.getOrDefault(name, 0);
            for (int i = start; i <= MAX_ENTRIES; i++) {
                interrupted();
                String candidate = i == 0 ? name : stem + " (" + (i + 1) + ")" + extension;
                Path target = new File(directory, candidate).toPath();
                if (names.add(normalized(candidate)) && !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    nextSuffix.put(name, i + 1);
                    return target;
                }
            }
            throw new IOException("Could not find a unique archive filename.");
        }

        void rollback(Throwable failure) {
            for (Path target : created) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
        }
    }

    private static void checkZipDirectory(File file) throws IOException {
        // Bound the central directory before opening ZipFile, including ZIP64 metadata.
        try (RandomAccessFile zip = new RandomAccessFile(file, "r")) {
            int length = (int) Math.min(zip.length(), 65_557L);
            byte[] tail = new byte[length];
            zip.seek(zip.length() - length);
            zip.readFully(tail);
            for (int i = length - 22; i >= 0; i--) {
                if (little(tail, i, 4) != 0x06054b50L || i + 22 + little(tail, i + 20, 2) != length) continue;
                if (little(tail, i + 4, 4) != 0 || little(tail, i + 8, 2) != little(tail, i + 10, 2)) {
                    throw new IOException("Split ZIP archives are unsupported.");
                }
                long entries = little(tail, i + 10, 2);
                long size = little(tail, i + 12, 4);
                long offset = little(tail, i + 16, 4);
                long directoryLimit = zip.length() - length + i;
                if (entries == 0xffffL || size == 0xffffffffL || offset == 0xffffffffL) {
                    byte[] locator = new byte[20];
                    if (directoryLimit < locator.length) break;
                    zip.seek(directoryLimit - locator.length);
                    zip.readFully(locator);
                    if (little(locator, 0, 4) != 0x07064b50L || little(locator, 4, 4) != 0
                            || little(locator, 16, 4) != 1) break;
                    long recordOffset = little(locator, 8, 8);
                    byte[] record = new byte[56];
                    if (recordOffset < 0 || recordOffset > directoryLimit - locator.length - record.length) break;
                    zip.seek(recordOffset);
                    zip.readFully(record);
                    if (little(record, 0, 4) != 0x06064b50L || little(record, 16, 8) != 0
                            || little(record, 24, 8) != little(record, 32, 8)) break;
                    entries = little(record, 32, 8);
                    size = little(record, 40, 8);
                    offset = little(record, 48, 8);
                    directoryLimit = recordOffset;
                }
                if (entries < 0 || entries > MAX_ENTRIES || size < 0 || size > 64L * 1024 * 1024
                        || offset < 0 || offset > directoryLimit - size) {
                    throw new IOException("ZIP central directory exceeds archive limits.");
                }
                return;
            }
            throw new IOException("ZIP central directory is missing or invalid.");
        }
    }

    private static long little(byte[] data, int start, int count) {
        long result = 0;
        for (int i = count - 1; i >= 0; i--) result = (result << 8) | (data[start + i] & 255);
        return result;
    }

    private static void readExact(InputStream stream, byte[] result, int length) throws IOException {
        int position = 0;
        while (position < length) {
            interrupted();
            int read = stream.read(result, position, length - position);
            if (read < 0) throw new EOFException("Archive ended within a header.");
            position += read;
        }
    }

    private static void verifyTarChecksum(byte[] header) throws IOException {
        int sum = 0;
        int signed = 0;
        for (int i = 0; i < TAR_BLOCK; i++) {
            int value = i >= 148 && i < 156 ? ' ' : header[i];
            sum += value & 255;
            signed += value;
        }
        long expected = tarSize(header, 148, 8);
        if (sum != expected && signed != expected) throw new IOException("TAR header checksum did not match.");
    }

    private static long tarSize(byte[] field, int start, int length) throws IOException {
        long value = 0;
        int end = start + length;
        if ((field[start] & 128) != 0) {
            if ((field[start] & 127) != 0) throw new IOException("Invalid TAR file size.");
            for (int i = start + 1; i < end; i++) {
                if (value > MAX_BYTES / 256) throw new IOException("TAR file exceeds the unpacked size limit.");
                value = value * 256 + (field[i] & 255);
            }
            return value;
        }
        while (start < end && field[start] == ' ') start++;
        while (end > start && (field[end - 1] == 0 || field[end - 1] == ' ')) end--;
        for (int i = start; i < end; i++) {
            if (field[i] < '0' || field[i] > '7' || value > MAX_BYTES / 8) {
                throw new IOException("Invalid TAR numeric field.");
            }
            value = value * 8 + field[i] - '0';
        }
        return value;
    }

    private static String tarText(byte[] header, int start, int count) {
        int length = 0;
        while (length < count && header[start + length] != 0) length++;
        return new String(header, start, length, StandardCharsets.UTF_8);
    }

    private static boolean zeros(byte[] data, int count) {
        for (int i = 0; i < count; i++) if (data[i] != 0) return false;
        return true;
    }

    private static long padding(long size) {
        return (TAR_BLOCK - size % TAR_BLOCK) % TAR_BLOCK;
    }

    private static void pax(byte[] data, Map<String, String> attributes) throws IOException {
        int cursor = 0;
        while (cursor < data.length) {
            int separator = cursor;
            while (separator < data.length && data[separator] != ' ') separator++;
            if (separator == data.length || separator - cursor > 6) throw new IOException("Invalid TAR metadata.");
            long parsed = decimal(new String(data, cursor, separator - cursor, StandardCharsets.US_ASCII));
            if (parsed > data.length - cursor || parsed < separator - cursor + 4) {
                throw new IOException("Invalid TAR metadata length.");
            }
            int end = cursor + (int) parsed;
            int equal = separator + 1;
            while (equal < end && data[equal] != '=') equal++;
            if (data[end - 1] != '\n' || equal == separator + 1 || equal >= end - 1) {
                throw new IOException("Invalid TAR metadata record.");
            }
            String key = new String(data, separator + 1, equal - separator - 1, StandardCharsets.US_ASCII);
            if (key.startsWith("GNU.sparse") || key.equals("SCHILY.realsize")) {
                throw new IOException("Sparse TAR files are unsupported.");
            }
            if (key.equals("size") || key.equals("path")) {
                String value = new String(data, equal + 1, end - equal - 2, StandardCharsets.UTF_8);
                if (value.isEmpty()) attributes.remove(key);
                else attributes.put(key, value);
            }
            cursor = end;
        }
    }

    private static long decimal(String value) throws IOException {
        long result = 0;
        if (value.isEmpty()) throw new IOException("Invalid TAR decimal field.");
        for (int i = 0; i < value.length(); i++) {
            char digit = value.charAt(i);
            if (digit < '0' || digit > '9' || result > MAX_BYTES / 10) {
                throw new IOException("Invalid TAR decimal field.");
            }
            result = result * 10 + digit - '0';
        }
        return result;
    }

    private static String normalized(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static String safeName(String path) throws IOException {
        String relative = path.replace('\\', '/');
        if (relative.startsWith("/") || (relative.length() > 1 && relative.charAt(1) == ':')
                || relative.indexOf('\0') >= 0 || relative.endsWith("/")) {
            throw new IOException("Archive contains an unsafe filename.");
        }
        for (String part : relative.split("/")) {
            if (part.equals("..")) throw new IOException("Archive contains an unsafe filename.");
        }
        String leaf = relative.substring(relative.lastIndexOf('/') + 1);
        String clean = Normalizer.normalize(leaf, Normalizer.Form.NFC)
                .replaceAll("[\\p{Cntrl}\\p{Cf}<>:\"|?*]", "_").trim()
                .replaceAll("^[.]+|[. ]+$", "");
        if (clean.isEmpty()) throw new IOException("Archive entry has no filename.");
        if (clean.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?")) clean = "_" + clean;
        if (clean.codePointCount(0, clean.length()) <= 60) return clean;
        int extension = clean.lastIndexOf('.');
        if (extension > 0 && clean.codePointCount(extension, clean.length()) <= 12) {
            String suffix = clean.substring(extension);
            int crop = clean.offsetByCodePoints(0, 60 - suffix.codePointCount(0, suffix.length()));
            return clean.substring(0, crop) + suffix;
        }
        return clean.substring(0, clean.offsetByCodePoints(0, 60));
    }

    private static void interrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Extraction cancelled.");
    }
}
