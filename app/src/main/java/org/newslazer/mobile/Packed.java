package org.newslazer.mobile;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.sevenz.SevenZFileOptions;
import org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel;

/** Unpacks 7z and stored RAR files. Call with private staging directories. */
public final class Packed {
    private static final long MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024;
    private static final int MAX_ENTRIES = 4096;
    private static final int MAX_VOLUMES = 256;
    private static final int MAX_RAR_BLOCKS = 8192;
    private static final int MAX_RAR5_HEADER = 2 * 1024 * 1024;
    private static final int MAX_7Z_MEMORY_KIB = 64 * 1024;
    private static final int MAX_7Z_HEADER_BYTES = 2 * 1024 * 1024;
    private static final int MAX_BUFFER = 64 * 1024;
    private static final Pattern RAR_VOLUME = Pattern.compile("^(.+\\.part)([0-9]{1,6})\\.rar$");
    private static final Pattern SEVEN_Z_VOLUME = Pattern.compile("^(.+\\.7z\\.)([0-9]{3})$");
    private static final byte[] RAR_MAGIC = {'R', 'a', 'r', '!', 0x1a, 7};

    private Packed() {}

    /**
     * Extracts regular files to fresh names and removes outputs from this call on failure.
     * Text filenames are flattened and never interpreted as filesystem paths.
     */
    public static int extract(File inputDirectory, File outputDirectory) throws IOException {
        if (inputDirectory.getCanonicalFile().equals(outputDirectory.getCanonicalFile())) {
            throw new IOException("Archive input and output directories must be separate.");
        }
        File[] source = inputDirectory.listFiles(file ->
                Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS));
        if (source == null) throw new IOException("Cannot list downloaded archives.");
        if (source.length > MAX_ENTRIES) throw new IOException("Too many downloaded files.");
        Arrays.sort(source, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        Map<String, File> byName = new HashMap<>();
        for (File file : source) byName.put(file.getName().toLowerCase(Locale.ROOT), file);

        Files.createDirectories(outputDirectory.toPath());
        Extraction extraction = new Extraction(outputDirectory);
        boolean complete = false;
        try {
            for (File file : source) {
                checkInterrupted();
                String name = file.getName().toLowerCase(Locale.ROOT);
                Matcher numberedRar = RAR_VOLUME.matcher(name);
                Matcher numbered7z = SEVEN_Z_VOLUME.matcher(name);
                if (numberedRar.matches()) {
                    int digits = numberedRar.group(2).length();
                    String base = numberedRar.group(1);
                    if (Integer.parseInt(numberedRar.group(2)) == 1) {
                        extraction.rar(file, byName, base, digits);
                    } else if (!hasFirstRarVolume(byName, base)) {
                        throw new IOException("Missing the first RAR archive volume.");
                    }
                } else if (name.endsWith(".rar") || name.endsWith(".cbr")) {
                    extraction.rar(file, byName, null, 0);
                } else if (numbered7z.matches()) {
                    String base = numbered7z.group(1);
                    if (numbered7z.group(2).equals("001")) {
                        extraction.sevenZ(sevenZVolumes(byName, base));
                    } else if (!byName.containsKey(base + "001")) {
                        throw new IOException("Missing the first 7z archive volume.");
                    }
                } else if (name.endsWith(".7z")) {
                    extraction.sevenZ(new File[]{file});
                }
            }
            complete = true;
            return extraction.created.size();
        } finally {
            if (!complete) extraction.rollback();
        }
    }

    private static File[] sevenZVolumes(Map<String, File> files, String base) throws IOException {
        List<File> volumes = new ArrayList<>();
        for (int i = 1; i <= MAX_VOLUMES; i++) {
            File part = files.get(base + volumeNumber(3, i));
            if (part == null) break;
            if (part.length() == 0) throw new IOException("An archive volume is empty.");
            volumes.add(part);
        }
        return volumes.toArray(new File[0]);
    }

    private static boolean hasFirstRarVolume(Map<String, File> files, String base) {
        for (int digits = 1; digits <= 6; digits++) {
            if (files.containsKey(base + volumeNumber(digits, 1) + ".rar")) return true;
        }
        return false;
    }

    private static final class Extraction {
        final File directory;
        final List<Path> created = new ArrayList<>();
        final Map<String, Integer> nextSuffix = new HashMap<>();
        final byte[] buffer = new byte[MAX_BUFFER];
        long bytes;
        int blocks;
        Partial partial;

        Extraction(File directory) {
            this.directory = directory;
        }

        void rollback() {
            for (Path path : created) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Output is private and will also be cleaned by the calling job.
                }
            }
        }

        OutputStream create(String entryName, long size) throws IOException {
            if (size < 0 || size > MAX_TOTAL_BYTES - bytes || created.size() >= MAX_ENTRIES) {
                throw new IOException("Extracted archives exceed the size or file count limit.");
            }
            bytes += size;
            String name = flatName(entryName);
            int dot = name.lastIndexOf('.');
            boolean hasExtension = dot > 0 && name.length() - dot <= 32;
            String prefix = hasExtension ? name.substring(0, dot) : name;
            String extension = hasExtension ? name.substring(dot) : "";
            int start = nextSuffix.getOrDefault(name, 0);
            for (int i = start; i <= MAX_ENTRIES; i++) {
                checkInterrupted();
                String candidate = i == 0 ? name : prefix + " (" + i + ")" + extension;
                Path path = new File(directory, candidate).toPath();
                try {
                    OutputStream out = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE);
                    created.add(path);
                    nextSuffix.put(name, i + 1);
                    return new BufferedOutputStream(out, MAX_BUFFER);
                } catch (java.nio.file.FileAlreadyExistsException ignored) {
                    // Another extracted entry already uses that name.
                }
            }
            throw new IOException("Too many files with the same archive name.");
        }

        void sevenZ(File[] parts) throws IOException {
            SevenZFileOptions options = SevenZFileOptions.builder()
                    .withMaxMemoryLimitInKb(MAX_7Z_MEMORY_KIB).build();
            try (SeekableByteChannel concatenated = parts.length == 1
                         ? Files.newByteChannel(parts[0].toPath(), StandardOpenOption.READ)
                         : MultiReadOnlySeekableByteChannel.forFiles(parts)) {
                verifySevenZHeaderBounds(concatenated);
                try (SevenZFile archive = new SevenZFile(concatenated, parts[0].getName(), options)) {
                    unpackSevenZEntries(archive);
                }
            } catch (IllegalArgumentException | IndexOutOfBoundsException | ArithmeticException
                     | BufferUnderflowException | NegativeArraySizeException e) {
                throw new IOException("Malformed 7z archive.", e);
            }
        }

        void unpackSevenZEntries(SevenZFile archive) throws IOException {
            int entryCount = 0;
            SevenZArchiveEntry entry;
            while ((entry = archive.getNextEntry()) != null) {
                checkInterrupted();
                if (++entryCount > MAX_ENTRIES) throw new IOException("Too many 7z entries.");
                if (entry.isDirectory() || entry.isAntiItem()) continue;
                if (entry.getHasWindowsAttributes()) {
                    int attrs = entry.getWindowsAttributes();
                    int unixType = (attrs >>> 16) & 0170000;
                    if ((attrs & 0x400) != 0 || (unixType != 0 && unixType != 0100000)) {
                        throw new IOException("7z links and special files cannot be extracted.");
                    }
                }
                CRC32 crc = new CRC32();
                try (OutputStream out = create(entry.getName(), entry.getSize())) {
                    long remaining = entry.getSize();
                    while (remaining > 0) {
                        checkInterrupted();
                        int count = archive.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                        if (count < 1) throw new IOException("A 7z file entry is incomplete.");
                        out.write(buffer, 0, count);
                        crc.update(buffer, 0, count);
                        remaining -= count;
                    }
                }
                if (entry.getHasCrc() && entry.getCrcValue() != crc.getValue()) {
                    throw new IOException("A 7z file entry failed checksum verification.");
                }
            }
        }

        void rar(File first, Map<String, File> files, String base, int digits) throws IOException {
            blocks = 0;
            try {
                File volume = first;
                for (int index = 1; index <= MAX_VOLUMES; index++) {
                    checkInterrupted();
                    boolean next;
                    try (RandomAccessFile file = new RandomAccessFile(volume, "r")) {
                        byte[] signature = new byte[RAR_MAGIC.length];
                        file.readFully(signature);
                        if (!Arrays.equals(signature, RAR_MAGIC)) throw invalidRar();
                        int version = file.readUnsignedByte();
                        if (version == 0) {
                            next = rar4(file);
                        } else if (version == 1 && file.readUnsignedByte() == 0) {
                            next = rar5(file, index);
                        } else {
                            throw invalidRar();
                        }
                    }
                    if (!next) {
                        if (partial != null) throw new IOException("Missing continuation RAR volume.");
                        return;
                    }
                    String nextName = base == null ? legacyVolumeName(first, index - 1)
                            : base + volumeNumber(digits, index + 1) + ".rar";
                    volume = files.get(nextName);
                    if (volume == null) throw new IOException("Missing a RAR archive volume.");
                }
                throw new IOException("Too many RAR volumes.");
            } finally {
                if (partial != null) {
                    partial.out.close();
                    partial = null;
                }
            }
        }

        boolean rar4(RandomAccessFile file) throws IOException {
            boolean main = false;
            while (file.getFilePointer() < file.length()) {
                block();
                int expected = little16(file);
                int type = file.readUnsignedByte();
                int flags = little16(file);
                int size = little16(file);
                if (size < 7) throw invalidRar();
                file.seek(file.getFilePointer() - 5);
                byte[] header = new byte[size - 2];
                file.readFully(header);
                CRC32 headerCrc = new CRC32();
                headerCrc.update(header);
                if ((headerCrc.getValue() & 0xffffL) != expected) throw invalidRar();
                if (!main && type != 0x73) throw invalidRar();
                long dataSize = (flags & 0x8000) == 0 ? 0 : unsigned32(header, 5);
                if (type == 0x73) {
                    if (main || (flags & 0x80) != 0) throw new IOException("Encrypted RAR is unsupported.");
                    main = true;
                } else if (type == 0x74) {
                    rar4File(file, header, flags);
                    continue;
                } else if (type == 0x7b) {
                    return (flags & 1) != 0;
                }
                seekDataEnd(file, dataSize);
            }
            throw invalidRar();
        }

        void rar4File(RandomAccessFile file, byte[] header, int flags) throws IOException {
            int nameOffset = (flags & 0x100) == 0 ? 30 : 38;
            if (header.length < nameOffset) throw invalidRar();
            long packed = unsigned32(header, 5);
            long size = unsigned32(header, 9);
            if ((flags & 0x100) != 0) {
                packed = addHighWord(packed, unsigned32(header, 30));
                size = addHighWord(size, unsigned32(header, 34));
            }
            int nameLength = (header[24] & 255) | ((header[25] & 255) << 8);
            if (nameOffset + nameLength > header.length) throw invalidRar();
            int plainLength = 0;
            while (plainLength < nameLength && header[nameOffset + plainLength] != 0) plainLength++;
            String name = new String(header, nameOffset, plainLength,
                    (flags & 0x200) == 0 ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
            if ((flags & 0xe0) == 0xe0) {
                seekDataEnd(file, packed);
                return;
            }
            long attrs = unsigned32(header, 26);
            int host = header[13] & 255;
            if ((host == 3 && !regularUnix(attrs)) || (host == 2 && (attrs & 0x400) != 0)) {
                throw new IOException("RAR links and special files cannot be extracted.");
            }
            if ((flags & 4) != 0) throw new IOException("Encrypted RAR is unsupported.");
            if ((header[23] & 255) != 0x30) throw new IOException("Compressed RAR is unsupported.");
            copyRar(file, name, size, packed, unsigned32(header, 14), (flags & 1) != 0, (flags & 2) != 0);
        }

        boolean rar5(RandomAccessFile file, int volume) throws IOException {
            boolean main = false;
            while (file.getFilePointer() < file.length()) {
                block();
                long checksum = Integer.toUnsignedLong(Integer.reverseBytes(file.readInt()));
                CRC32 crc = new CRC32();
                long length = readHeaderLength(file, crc);
                if (length < 2 || length > MAX_RAR5_HEADER) throw invalidRar();
                byte[] data = new byte[(int) length];
                file.readFully(data);
                crc.update(data);
                if (crc.getValue() != checksum) throw invalidRar();
                ByteArrayInputStream header = new ByteArrayInputStream(data);
                long type = vint(header);
                long flags = vint(header);
                long extra = (flags & 1) != 0 ? vint(header) : 0;
                long packed = (flags & 2) != 0 ? vint(header) : 0;
                if (extra > header.available()) throw invalidRar();
                if (type == 4) throw new IOException("Encrypted RAR is unsupported.");
                if (!main && type != 1) throw invalidRar();
                ByteArrayInputStream metadata = new ByteArrayInputStream(data,
                        data.length - header.available(), header.available() - (int) extra);
                if (type == 1) {
                    if (main) throw invalidRar();
                    long archiveFlags = vint(metadata);
                    long number = (archiveFlags & 2) != 0 ? vint(metadata) : 0;
                    if (number != volume - 1) throw new IOException("RAR volumes are out of sequence.");
                    main = true;
                } else if (type == 2) {
                    rar5File(file, data, metadata, (int) extra, packed, flags);
                    continue;
                } else if (type == 5) {
                    return (vint(metadata) & 1) != 0;
                }
                seekDataEnd(file, packed);
            }
            throw invalidRar();
        }

        void rar5File(RandomAccessFile file, byte[] data, ByteArrayInputStream metadata,
                      int extra, long packed, long flags) throws IOException {
            long fileFlags = vint(metadata);
            long size = vint(metadata);
            long attrs = vint(metadata);
            if ((fileFlags & 2) != 0) little32(metadata);
            long crc = (fileFlags & 4) != 0 ? little32(metadata) : -1;
            long compression = vint(metadata);
            long host = vint(metadata);
            long nameLength = vint(metadata);
            if (nameLength < 1 || nameLength > 4096 || nameLength > metadata.available()) throw invalidRar();
            byte[] name = new byte[(int) nameLength];
            if (metadata.read(name, 0, name.length) != name.length) throw invalidRar();
            if ((fileFlags & 1) != 0) {
                seekDataEnd(file, packed);
                return;
            }
            if ((host == 1 && !regularUnix(attrs)) || (host == 0 && (attrs & 0x400) != 0)) {
                throw new IOException("RAR links and special files cannot be extracted.");
            }
            checkRar5Extras(new ByteArrayInputStream(data, data.length - extra, extra));
            if ((compression & 0x380) != 0) throw new IOException("Compressed RAR is unsupported.");
            if ((fileFlags & 8) != 0) throw new IOException("RAR entry with unknown size is unsupported.");
            copyRar(file, new String(name, StandardCharsets.UTF_8), size, packed, crc,
                    (flags & 8) != 0, (flags & 16) != 0);
        }

        void copyRar(RandomAccessFile file, String name, long size, long packed, long checksum,
                     boolean fromPrevious, boolean toNext) throws IOException {
            if (fromPrevious) {
                if (partial == null || !partial.name.equals(name) || partial.size != size) throw invalidRar();
            } else {
                if (partial != null) throw invalidRar();
                partial = new Partial(name, size, create(name, size));
            }
            if (packed > partial.size - partial.written || packed > file.length() - file.getFilePointer()) {
                throw invalidRar();
            }
            CRC32 partChecksum = new CRC32();
            long remaining = packed;
            while (remaining > 0) {
                checkInterrupted();
                int count = (int) Math.min(remaining, buffer.length);
                file.readFully(buffer, 0, count);
                partial.out.write(buffer, 0, count);
                partial.checksum.update(buffer, 0, count);
                if (toNext) partChecksum.update(buffer, 0, count);
                partial.written += count;
                remaining -= count;
            }
            if (checksum >= 0 && checksum != (toNext ? partChecksum.getValue() : partial.checksum.getValue())) {
                throw new IOException("A RAR file entry failed checksum verification.");
            }
            if (!toNext) {
                if (partial.written != partial.size) throw invalidRar();
                partial.out.close();
                partial = null;
            }
        }

        void block() throws IOException {
            checkInterrupted();
            if (++blocks > MAX_RAR_BLOCKS) throw new IOException("Too many RAR blocks.");
        }
    }

    private static final class Partial {
        final String name;
        final long size;
        final OutputStream out;
        final CRC32 checksum = new CRC32();
        long written;

        Partial(String name, long size, OutputStream out) {
            this.name = name;
            this.size = size;
            this.out = out;
        }
    }

    // Commons Compress limits the decoder dictionary but separately allocates archive
    // headers. Bound both the outer and decoded header before creating SevenZFile.
    private static void verifySevenZHeaderBounds(SeekableByteChannel channel) throws IOException {
        final int signatureHeaderSize = 32;
        ByteBuffer signature = ByteBuffer.allocate(signatureHeaderSize).order(ByteOrder.LITTLE_ENDIAN);
        fill(channel, signature);
        if (!SevenZFile.matches(signature.array(), signatureHeaderSize)) throw invalid7z();
        long offset = signature.getLong(12);
        long size = signature.getLong(20);
        long available = channel.size() - signatureHeaderSize;
        if (offset < 0 || size < 1 || size > MAX_7Z_HEADER_BYTES
                || offset > available || size > available - offset) {
            throw invalid7z();
        }
        channel.position(signatureHeaderSize + offset);
        ByteBuffer header = ByteBuffer.allocate((int) size);
        fill(channel, header);
        ByteArrayInputStream encoded = new ByteArrayInputStream(header.array());
        int type = encoded.read();
        if (type == 0x17) {
            verifyEncodedHeaderBounds(encoded, offset);
        } else if (type != 0x01) {
            throw invalid7z();
        }
        channel.position(0);
    }

    private static void verifyEncodedHeaderBounds(ByteArrayInputStream header, long available) throws IOException {
        // A 7z metadata stream is a single folder containing a simple decoder chain.
        // The regular library parses the full header and validates its CRC and codec.
        if (header.read() != 0x06) throw invalid7z();
        long offset = sevenZInteger(header);
        if (sevenZInteger(header) != 1 || header.read() != 0x09) throw invalid7z();
        long packedSize = sevenZInteger(header);
        if (offset > available || packedSize > available - offset || packedSize > MAX_7Z_HEADER_BYTES) {
            throw invalid7z();
        }
        int packEnd = header.read();
        if (packEnd == 0x0a) {
            int digests = header.read();
            if (digests < 0) throw invalid7z();
            boolean present = digests != 0 || (header.read() & 0x80) != 0;
            if (present && header.skip(4) != 4) throw invalid7z();
            packEnd = header.read();
        }
        if (packEnd != 0 || header.read() != 0x07 || header.read() != 0x0b
                || sevenZInteger(header) != 1 || header.read() != 0) {
            throw invalid7z();
        }
        long coders = sevenZInteger(header);
        if (coders < 1 || coders > 8) throw invalid7z();
        for (int i = 0; i < coders; i++) {
            int info = header.read();
            if (info < 0 || (info & 0xd0) != 0) throw invalid7z();
            long methodIdSize = info & 0xf;
            if (methodIdSize == 0 || header.skip(methodIdSize) != methodIdSize) throw invalid7z();
            if ((info & 0x20) != 0) {
                long properties = sevenZInteger(header);
                if (properties > 128 || header.skip(properties) != properties) throw invalid7z();
            }
        }
        for (int i = 1; i < coders; i++) {
            if (sevenZInteger(header) >= coders || sevenZInteger(header) >= coders) throw invalid7z();
        }
        if (header.read() != 0x0c) throw invalid7z();
        for (int i = 0; i < coders; i++) {
            if (sevenZInteger(header) > MAX_7Z_HEADER_BYTES) throw invalid7z();
        }
    }

    private static long sevenZInteger(ByteArrayInputStream in) throws IOException {
        int first = in.read();
        if (first < 0) throw invalid7z();
        int mask = 0x80;
        long result = 0;
        for (int i = 0; i < 8; i++) {
            if ((first & mask) == 0) return result | ((long) (first & (mask - 1)) << (8 * i));
            int next = in.read();
            if (next < 0 || (i == 7 && (next & 0x80) != 0)) throw invalid7z();
            result |= (long) next << (8 * i);
            mask >>>= 1;
        }
        return result;
    }

    private static void fill(SeekableByteChannel channel, ByteBuffer out) throws IOException {
        while (out.hasRemaining()) {
            checkInterrupted();
            if (channel.read(out) <= 0) throw invalid7z();
        }
    }

    private static IOException invalid7z() {
        return new IOException("Invalid 7z header or archive metadata exceeds supported limits.");
    }

    private static void checkRar5Extras(ByteArrayInputStream extra) throws IOException {
        while (extra.available() != 0) {
            long recordLength = vint(extra);
            int beforeType = extra.available();
            if (recordLength < 1 || recordLength > beforeType) throw invalidRar();
            long type = vint(extra);
            long remaining = recordLength - (beforeType - extra.available());
            if (remaining < 0 || extra.skip(remaining) != remaining) throw invalidRar();
            if (type == 1) throw new IOException("Encrypted RAR is unsupported.");
            if (type == 5) throw new IOException("RAR links and special files cannot be extracted.");
        }
    }

    private static String legacyVolumeName(File first, int index) {
        String base = first.getName().toLowerCase(Locale.ROOT);
        return base.substring(0, base.lastIndexOf('.')) + "." + (char) ('r' + index / 100)
                + String.format(Locale.ROOT, "%02d", index % 100);
    }

    private static String volumeNumber(int digits, int index) {
        return String.format(Locale.ROOT, "%0" + digits + "d", index);
    }

    private static boolean regularUnix(long attrs) {
        long type = attrs & 0170000;
        return type == 0 || type == 0100000;
    }

    private static long addHighWord(long low, long high) throws IOException {
        if (high > 0x7fffffffL) throw invalidRar();
        return (high << 32) | low;
    }

    private static void seekDataEnd(RandomAccessFile file, long size) throws IOException {
        long position = file.getFilePointer();
        if (size > file.length() - position) throw invalidRar();
        file.seek(position + size);
    }

    private static long readHeaderLength(RandomAccessFile file, CRC32 crc) throws IOException {
        int length = 0;
        for (int shift = 0; shift < 21; shift += 7) {
            int value = file.readUnsignedByte();
            crc.update(value);
            length |= (value & 127) << shift;
            if ((value & 128) == 0) return length;
        }
        throw invalidRar();
    }

    private static long vint(ByteArrayInputStream in) throws IOException {
        long result = 0;
        for (int shift = 0; shift <= 63; shift += 7) {
            int value = in.read();
            if (value == -1 || (shift == 63 && value != 0)) throw invalidRar();
            result |= (long) (value & 127) << shift;
            if ((value & 128) == 0) return result;
        }
        throw invalidRar();
    }

    private static int little16(RandomAccessFile file) throws IOException {
        return Short.toUnsignedInt(Short.reverseBytes(file.readShort()));
    }

    private static long little32(ByteArrayInputStream in) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            int next = in.read();
            if (next == -1) throw invalidRar();
            value |= (long) next << shift;
        }
        return value;
    }

    private static long unsigned32(byte[] data, int index) throws IOException {
        if (index + 4 > data.length) throw invalidRar();
        return ((long) (data[index + 3] & 255) << 24) | ((data[index + 2] & 255) << 16)
                | ((data[index + 1] & 255) << 8) | (data[index] & 255);
    }

    private static IOException invalidRar() {
        return new EOFException("Invalid or incomplete RAR archive.");
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Extraction canceled.");
    }

    private static String flatName(String name) throws IOException {
        if (name == null || name.indexOf(0) >= 0) throw new IOException("Invalid archived filename.");
        String normalized = Normalizer.normalize(name, Normalizer.Form.NFC).replace('\\', '/');
        String leaf = normalized.substring(normalized.lastIndexOf('/') + 1);
        leaf = leaf.replaceAll("[<>:\"|?*\\p{Cntrl}]", "_").replaceAll("^[. ]+|[. ]+$", "");
        if (leaf.isEmpty()) throw new IOException("Invalid archived filename.");
        if (leaf.codePointCount(0, leaf.length()) > 52) {
            leaf = leaf.substring(0, leaf.offsetByCodePoints(0, 52));
        }
        if (leaf.matches("(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?$")) leaf = "_" + leaf;
        return leaf;
    }
}
