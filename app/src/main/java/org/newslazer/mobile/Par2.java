package org.newslazer.mobile;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/** Repairs ordinary PAR2 recovery sets in a private download directory. */
public final class Par2 {
    private static final byte[] MAGIC = {'P', 'A', 'R', '2', 0, 'P', 'K', 'T'};
    private static final int HEADER_SIZE = 64;
    private static final int WORD_ORDER = 65535;
    private static final int MAX_SLICES = 32768;
    private static final int MAX_REPAIR_SLICES = 256;
    private static final int MAX_BLOCK_SIZE = 256 * 1024 * 1024;
    private static final int MAX_METADATA = 24 * 1024 * 1024;
    private static final int MAX_PACKETS = 100000;
    private static final int MAX_FILES = 4000;
    private static final int MAX_SETS = 128;
    private static final int CHUNK_SIZE = 64 * 1024;
    private static final int MAX_STRIPE_SIZE = 256 * 1024;
    private static final int STRIPE_MEMORY = 8 * 1024 * 1024;
    private static final long MAX_REPAIR_WORDS = 2L << 30;
    private static final long MAX_FILE_BYTES = 64L << 30;
    private static final long MAX_PAR_BYTES = 8L << 30;
    private static final AtomicLong TEMP_SEQUENCE = new AtomicLong();
    private static final int[] EXPONENT = new int[WORD_ORDER * 2];
    private static final int[] LOGARITHM = new int[WORD_ORDER + 1];

    static {
        int value = 1;
        for (int i = 0; i < WORD_ORDER; i++) {
            EXPONENT[i] = EXPONENT[i + WORD_ORDER] = value;
            LOGARITHM[value] = i;
            value <<= 1;
            if ((value & 65536) != 0) value ^= 0x1100B;
        }
    }

    private Par2() {}

    /** Returns the number of files restored. Failed verification leaves the source files in place. */
    public static int repair(File directory) throws IOException {
        return repair(directory, new HashSet<>());
    }

    /** Adds the exact names verified by each completed recovery set to the caller's set. */
    public static int repair(File directory, Set<String> verified) throws IOException {
        return process(directory, verified, false);
    }

    /** Returns true when the available metadata cannot establish that all protected files are intact. */
    static boolean needsRecovery(File directory, Set<String> verified) throws IOException {
        Set<String> intact = new HashSet<>();
        try {
            if (process(directory, intact, true) < 0) return true;
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException unavailable) {
            return true;
        }
        verified.addAll(intact);
        return false;
    }

    static boolean needsRecovery(File directory) throws IOException {
        return needsRecovery(directory, new HashSet<>());
    }

    private static int process(File directory, Set<String> verified, boolean verifyOnly) throws IOException {
        File root = directory.getCanonicalFile();
        File[] entries = root.listFiles();
        if (entries == null) throw invalid("cannot read download directory");
        Index index = new Index();
        for (File entry : entries) {
            checkCancelled();
            if (entry.getName().toLowerCase(Locale.ROOT).endsWith(".par2")
                    && Files.isRegularFile(entry.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                index.scan(entry);
            }
        }
        if (!index.seenVolume) return verifyOnly ? -1 : 0;
        int repaired = 0;
        boolean foundMain = false;
        for (RecoverySet set : index.sets.values()) {
            if (set.main == null) continue;
            foundMain = true;
            int result = repairSet(root, index, set, verified, verifyOnly);
            if (result < 0) return -1;
            repaired += result;
        }
        if (!foundMain) throw invalid("no valid main packet in the supplied volumes");
        return repaired;
    }

    private static int repairSet(File root, Index index, RecoverySet set, Set<String> verified,
                                 boolean verifyOnly) throws IOException {
        ByteBuffer main = littleEndian(set.main);
        if (main.remaining() < 12 || (main.remaining() - 12) % 16 != 0) {
            throw invalid("malformed main packet");
        }
        long length = main.getLong();
        int fileCount = main.getInt();
        if (length <= 0 || length > MAX_BLOCK_SIZE || length % 4 != 0
                || fileCount < 0 || fileCount > MAX_FILES || fileCount > main.remaining() / 16) {
            throw invalid("recovery set exceeds the supported size");
        }
        int sliceSize = (int) length;
        List<Source> files = new ArrayList<>();
        List<Slice> slices = new ArrayList<>();
        List<Slice> missing = new ArrayList<>();
        Set<String> names = new HashSet<>();
        byte[] scratch = new byte[CHUNK_SIZE];
        long fileBytes = 0;
        int constantPower = 0;
        int sliceCount = 0;
        for (int i = 0; i < fileCount; i++) {
            String id = key(take(main, 16));
            Source source = readSource(root, set, id);
            if (!names.add(source.path.getName().toLowerCase(Locale.ROOT))) {
                throw invalid("multiple files share a name");
            }
            if (source.size > MAX_FILE_BYTES - fileBytes) throw invalid("protected files are too large");
            fileBytes += source.size;
            long count = source.size == 0 ? 0 : (source.size - 1) / sliceSize + 1;
            if (count > MAX_SLICES - sliceCount) throw invalid("too many source slices");
            sliceCount += (int) count;
            byte[] checksums = set.checksums.get(id);
            if (checksums != null && checksums.length != 16 + count * 20) {
                throw invalid("wrong slice checksum count");
            }
            source.firstSlice = slices.size();
            source.sliceCount = (int) count;
            source.intact = source.path.isFile() && source.path.length() == source.size
                    && Arrays.equals(source.digest, digest(source.path, scratch));
            files.add(source);
            if (verifyOnly) {
                if (!source.intact) return -1;
                continue;
            }
            try (RandomAccessFile input = !source.intact && source.path.isFile()
                    ? new RandomAccessFile(source.path, "r") : null) {
                for (int part = 0; part < count; part++) {
                    checkCancelled();
                    constantPower = nextConstant(constantPower);
                    long offset = (long) part * sliceSize;
                    int actualSize = (int) Math.min(sliceSize, source.size - offset);
                    boolean valid = source.intact || input != null && checksums != null
                            && input.length() >= offset + actualSize
                            && validSlice(input, offset, actualSize, sliceSize, checksums, 16 + part * 20, scratch);
                    Slice slice = new Slice(source, offset, actualSize, constantPower, valid);
                    slices.add(slice);
                    if (!valid) missing.add(slice);
                }
            }
        }
        if (missing.size() > MAX_REPAIR_SLICES
                || (long) missing.size() * slices.size() * (sliceSize / 2) > MAX_REPAIR_WORDS) {
            throw invalid("repair exceeds the mobile processing limit");
        }
        List<Recovery> recovery = independentRecovery(index, set, missing, sliceSize);
        List<Source> staged = new ArrayList<>();
        try {
            for (Source source : files) {
                if (source.intact) continue;
                checkCancelled();
                source.staging = createStagingFile(root);
                staged.add(source);
                copyValidSlices(source, slices, scratch);
            }
            if (!missing.isEmpty()) recover(slices, missing, recovery, sliceSize);
            for (Source source : staged) {
                if (!Arrays.equals(source.digest, digest(source.staging, scratch))) {
                    throw invalid("reconstructed file did not match its checksum");
                }
            }
            checkCancelled();
            for (Source source : staged) {
                Files.move(source.staging.toPath(), source.path.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            }
            for (Source source : files) verified.add(source.path.getName());
            return staged.size();
        } finally {
            for (Source source : staged) Files.deleteIfExists(source.staging.toPath());
        }
    }

    private static File createStagingFile(File root) throws IOException {
        for (int attempt = 0; attempt < 16; attempt++) {
            File path = new File(root, ".repair-" + Long.toHexString(System.nanoTime())
                    + "-" + TEMP_SEQUENCE.incrementAndGet() + ".tmp");
            try {
                Files.createFile(path.toPath());
                return path;
            } catch (FileAlreadyExistsException collision) {
                // Retry using a new name. Never modify a download with the same name.
            }
        }
        throw invalid("unable to create a repair file");
    }

    private static Source readSource(File root, RecoverySet set, String id) throws IOException {
        byte[] description = set.descriptions.get(id);
        if (description == null || description.length <= 56) throw invalid("missing file description");
        ByteBuffer packet = littleEndian(description);
        packet.position(16);
        byte[] checksum = take(packet, 16);
        packet.position(48);
        long size = packet.getLong();
        int end = description.length;
        while (end > 56 && description[end - 1] == 0) end--;
        String name = new String(description, 56, end - 56, StandardCharsets.UTF_8);
        if (size < 0 || size > MAX_FILE_BYTES || end == 56 || end - 56 > 240
                || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.chars().anyMatch(value -> value < 32 || value == 127 || value == 0xfffd)
                || name.toLowerCase(Locale.ROOT).endsWith(".par2")) {
            throw invalid("unsupported or unsafe protected filename");
        }
        File path = new File(root, name);
        if (!path.getCanonicalFile().getParentFile().equals(root)
                || Files.isSymbolicLink(path.toPath())
                || path.exists() && !path.isFile()) {
            throw invalid("unsafe file location");
        }
        return new Source(path, size, checksum);
    }

    private static void copyValidSlices(Source source, List<Slice> slices, byte[] buffer)
            throws IOException {
        try (RandomAccessFile output = new RandomAccessFile(source.staging, "rw");
             RandomAccessFile input = source.path.isFile() ? new RandomAccessFile(source.path, "r") : null) {
            output.setLength(source.size);
            for (int i = source.firstSlice; input != null && i < source.firstSlice + source.sliceCount; i++) {
                Slice slice = slices.get(i);
                if (!slice.valid) continue;
                input.seek(slice.offset);
                output.seek(slice.offset);
                int remaining = slice.length;
                while (remaining > 0) {
                    checkCancelled();
                    int amount = Math.min(buffer.length, remaining);
                    input.readFully(buffer, 0, amount);
                    output.write(buffer, 0, amount);
                    remaining -= amount;
                }
            }
        }
    }

    private static boolean validSlice(RandomAccessFile source, long offset, int actualSize,
                                      int sliceSize, byte[] checksums, int checksumOffset,
                                      byte[] buffer) throws IOException {
        MessageDigest md5 = md5();
        CRC32 crc = new CRC32();
        source.seek(offset);
        int remaining = actualSize;
        while (remaining > 0) {
            checkCancelled();
            int amount = Math.min(buffer.length, remaining);
            source.readFully(buffer, 0, amount);
            md5.update(buffer, 0, amount);
            crc.update(buffer, 0, amount);
            remaining -= amount;
        }
        remaining = sliceSize - actualSize;
        if (remaining > 0) Arrays.fill(buffer, (byte) 0);
        while (remaining > 0) {
            checkCancelled();
            int amount = Math.min(buffer.length, remaining);
            md5.update(buffer, 0, amount);
            crc.update(buffer, 0, amount);
            remaining -= amount;
        }
        int expectedCrc = littleEndian(checksums).getInt(checksumOffset + 16);
        return expectedCrc == (int) crc.getValue()
                && Arrays.equals(md5.digest(), Arrays.copyOfRange(checksums, checksumOffset, checksumOffset + 16));
    }

    /** Select a full-rank set of recovery rows, even if a subset of exponents is singular. */
    private static List<Recovery> independentRecovery(Index index, RecoverySet set, List<Slice> missing, int size)
            throws IOException {
        int count = missing.size();
        List<Recovery> selected = new ArrayList<>();
        if (count == 0) return selected;
        int[][] pivots = new int[count][];
        long steps = 0;
        Map<Integer, List<Recovery>> byExponent = index.recoveryBySet.get(set.id);
        if (byExponent == null) throw invalid("insufficient recovery data for " + count + " missing or damaged slices");
        for (Map.Entry<Integer, List<Recovery>> candidates : byExponent.entrySet()) {
            checkCancelled();
            int[] row = new int[count];
            for (int i = 0; i < count; i++) row[i] = coefficient(missing.get(i), candidates.getKey());
            for (int col = 0; col < count; col++) {
                if (row[col] == 0) continue;
                if (pivots[col] == null) {
                    Recovery valid = null;
                    for (Recovery recovery : candidates.getValue()) {
                        if (recovery.length == size && index.validate(recovery)) {
                            valid = recovery;
                            break;
                        }
                    }
                    if (valid != null) {
                        int inverse = inverse(row[col]);
                        for (int i = col; i < count; i++) row[i] = multiply(row[i], inverse);
                        pivots[col] = row;
                        selected.add(valid);
                    }
                    break;
                }
                int scale = row[col];
                steps += count - col;
                if (steps > 20000000) throw invalid("too many dependent recovery slices");
                for (int i = col; i < count; i++) row[i] ^= multiply(pivots[col][i], scale);
            }
            if (selected.size() == count) return selected;
        }
        throw invalid("insufficient recovery data for " + count + " missing or damaged slices");
    }

    private static void recover(List<Slice> slices, List<Slice> missing, List<Recovery> recovery,
                                int size) throws IOException {
        int count = missing.size();
        int[][] missingMatrix = new int[count][count];
        for (int row = 0; row < count; row++) {
            for (int col = 0; col < count; col++) {
                missingMatrix[row][col] = coefficient(missing.get(col), recovery.get(row).exponent);
            }
        }
        int[][] inverse = invert(missingMatrix);
        // One stripe per recovery row plus the source and decoded buffers.
        int stripe = Math.min(size, Math.min(MAX_STRIPE_SIZE, (STRIPE_MEMORY / (count + 2)) & ~3));
        byte[][] remainders = new byte[count][stripe];
        byte[] scratch = new byte[stripe];
        byte[] decoded = new byte[stripe];
        try (OpenFiles files = new OpenFiles()) {
            for (int start = 0; start < size; start += stripe) {
                checkCancelled();
                int amount = Math.min(stripe, size - start);
                for (int row = 0; row < count; row++) {
                    Recovery parity = recovery.get(row);
                    RandomAccessFile input = files.open(parity.path, false);
                    input.seek(parity.offset + start);
                    input.readFully(remainders[row], 0, amount);
                }
                for (int i = 0; i < slices.size(); i++) {
                    Slice slice = slices.get(i);
                    if (!slice.valid || start >= slice.length) continue;
                    checkCancelled();
                    RandomAccessFile input = files.open(slice.source.path, false);
                    input.seek(slice.offset + start);
                    int available = Math.min(amount, slice.length - start);
                    input.readFully(scratch, 0, available);
                    if ((available & 1) != 0) scratch[available++] = 0;
                    for (int row = 0; row < count; row++) {
                        addProduct(remainders[row], scratch, available, coefficient(slice, recovery.get(row).exponent));
                    }
                }
                for (int i = 0; i < count; i++) {
                    Slice slice = missing.get(i);
                    if (start >= slice.length) continue;
                    checkCancelled();
                    Arrays.fill(decoded, (byte) 0);
                    for (int row = 0; row < count; row++) {
                        addProduct(decoded, remainders[row], amount, inverse[i][row]);
                    }
                    RandomAccessFile output = files.open(slice.source.staging, true);
                    output.seek(slice.offset + start);
                    output.write(decoded, 0, Math.min(amount, slice.length - start));
                }
            }
        }
    }

    private static void addProduct(byte[] target, byte[] source, int length, int coefficient) {
        if (coefficient == 0) return;
        if (coefficient == 1) {
            for (int i = 0; i < length; i++) target[i] ^= source[i];
            return;
        }
        int log = LOGARITHM[coefficient];
        for (int i = 0; i < length; i += 2) {
            int word = (source[i] & 255) | ((source[i + 1] & 255) << 8);
            if (word == 0) continue;
            int value = EXPONENT[log + LOGARITHM[word]];
            target[i] ^= (byte) value;
            target[i + 1] ^= (byte) (value >>> 8);
        }
    }

    private static int[][] invert(int[][] matrix) throws IOException {
        int size = matrix.length;
        int[][] inverse = new int[size][size];
        for (int i = 0; i < size; i++) inverse[i][i] = 1;
        for (int col = 0; col < size; col++) {
            checkCancelled();
            int pivot = col;
            while (pivot < size && matrix[pivot][col] == 0) pivot++;
            if (pivot == size) throw invalid("singular recovery matrix");
            int[] swap = matrix[pivot];
            matrix[pivot] = matrix[col];
            matrix[col] = swap;
            swap = inverse[pivot];
            inverse[pivot] = inverse[col];
            inverse[col] = swap;
            int scale = inverse(matrix[col][col]);
            for (int index = 0; index < size; index++) {
                matrix[col][index] = multiply(matrix[col][index], scale);
                inverse[col][index] = multiply(inverse[col][index], scale);
            }
            for (int row = 0; row < size; row++) {
                if (row == col || matrix[row][col] == 0) continue;
                scale = matrix[row][col];
                for (int i = 0; i < size; i++) {
                    matrix[row][i] ^= multiply(matrix[col][i], scale);
                    inverse[row][i] ^= multiply(inverse[col][i], scale);
                }
            }
        }
        return inverse;
    }

    private static int nextConstant(int power) {
        do {
            power++;
        } while (power % 3 == 0 || power % 5 == 0 || power % 17 == 0 || power % 257 == 0);
        return power;
    }

    private static int coefficient(Slice slice, int exponent) {
        return EXPONENT[(int) ((long) slice.constantPower * exponent % WORD_ORDER)];
    }

    private static int inverse(int a) {
        return EXPONENT[WORD_ORDER - LOGARITHM[a]];
    }

    private static int multiply(int a, int b) {
        return a == 0 || b == 0 ? 0 : EXPONENT[LOGARITHM[a] + LOGARITHM[b]];
    }

    private static MessageDigest md5() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] digest(File file, byte[] buffer) throws IOException {
        MessageDigest md5 = md5();
        try (InputStream input = Files.newInputStream(file.toPath())) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                checkCancelled();
                md5.update(buffer, 0, read);
            }
        }
        return md5.digest();
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Repair cancelled");
    }

    private static IOException invalid(String detail) {
        return new IOException("PAR2: " + detail);
    }

    private static String key(byte[] digest) {
        return Base64.getEncoder().encodeToString(digest);
    }

    private static ByteBuffer littleEndian(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static byte[] take(ByteBuffer buffer, int count) {
        byte[] bytes = new byte[count];
        buffer.get(bytes);
        return bytes;
    }

    private static final class Index {
        final Map<String, RecoverySet> sets = new LinkedHashMap<>();
        final Map<String, TreeMap<Integer, List<Recovery>>> recoveryBySet = new HashMap<>();
        final byte[] buffer = new byte[CHUNK_SIZE];
        boolean seenVolume;
        int packets;
        long metadataBytes;
        long scannedBytes;
        long hashedBytes;

        void scan(File file) throws IOException {
            seenVolume = true;
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                long end = input.length();
                scannedBytes += end;
                if (scannedBytes > MAX_PAR_BYTES) throw invalid("too much parity data");
                byte[] header = new byte[HEADER_SIZE];
                long offset = 0;
                while (offset <= end - HEADER_SIZE) {
                    checkCancelled();
                    input.seek(offset);
                    input.readFully(header);
                    long size = littleEndian(header).getLong(8);
                    if (!matchesMagic(header) || size < HEADER_SIZE || size % 4 != 0 || size > end - offset) {
                        offset = nextPacket(input, offset + 1, end, buffer);
                        continue;
                    }
                    if (++packets > MAX_PACKETS) throw invalid("too many packets");
                    String type = new String(header, 48, 16, StandardCharsets.US_ASCII);
                    int bodyLimit = packetLimit(type);
                    if (bodyLimit == 0 || size - HEADER_SIZE > bodyLimit) {
                        offset += size;
                        continue;
                    }
                    int bodyLength = (int) (size - HEADER_SIZE);
                    String setId = key(Arrays.copyOfRange(header, 32, 48));
                    byte[] expected = Arrays.copyOfRange(header, 16, 32);
                    if (type.equals("PAR 2.0\0RecvSlic")) {
                        if (bodyLength > 4) {
                            int exponent = Integer.reverseBytes(input.readInt());
                            Recovery candidate = new Recovery(file, offset + HEADER_SIZE + 4,
                                    bodyLength - 4, exponent, expected);
                            // Verify packets with an unexpected boundary before skipping their body.
                            if (offset + size <= end - HEADER_SIZE
                                    && !packetStartsAt(input, offset + size) && !validate(candidate)) {
                                offset = nextPacket(input, offset + 1, end, buffer);
                                continue;
                            }
                            if (exponent >= 0 && exponent <= WORD_ORDER) {
                                recoveryBySet.computeIfAbsent(setId, ignored -> new TreeMap<>())
                                        .computeIfAbsent(exponent % WORD_ORDER, ignored -> new ArrayList<>())
                                        .add(candidate);
                            }
                        }
                        offset += size;
                        continue;
                    }
                    accountHashing(bodyLength);
                    byte[] data = new byte[bodyLength];
                    input.readFully(data);
                    MessageDigest hash = md5();
                    hash.update(header, 32, 32);
                    hash.update(data);
                    if (Arrays.equals(hash.digest(), expected)) {
                        add(type, setId, data);
                        offset += size;
                    } else {
                        offset = nextPacket(input, offset + 1, end, buffer);
                    }
                }
            }
        }

        private static boolean packetStartsAt(RandomAccessFile file, long offset) throws IOException {
            file.seek(offset);
            for (byte value : MAGIC) if (file.read() != (value & 255)) return false;
            return true;
        }

        boolean validate(Recovery candidate) throws IOException {
            checkCancelled();
            accountHashing((long) candidate.length + 36);
            MessageDigest hash = md5();
            try (RandomAccessFile input = new RandomAccessFile(candidate.path, "r")) {
                // Hash set ID, type, exponent and data, starting just after the packet checksum.
                input.seek(candidate.offset - 36);
                int remaining = candidate.length + 36;
                while (remaining > 0) {
                    checkCancelled();
                    int count = Math.min(buffer.length, remaining);
                    input.readFully(buffer, 0, count);
                    hash.update(buffer, 0, count);
                    remaining -= count;
                }
            }
            return MessageDigest.isEqual(hash.digest(), candidate.expected);
        }

        private void accountHashing(long bytes) throws IOException {
            hashedBytes += bytes;
            if (hashedBytes > MAX_PAR_BYTES * 2) throw invalid("too many overlapping packets");
        }

        private void add(String type, String setId, byte[] data) throws IOException {
            RecoverySet set = sets.get(setId);
            if (set == null) {
                if (sets.size() >= MAX_SETS) throw invalid("too many recovery sets");
                set = new RecoverySet(setId);
                sets.put(setId, set);
            }
            if (type.equals("PAR 2.0\0Main\0\0\0\0")) {
                if (set.main != null && !Arrays.equals(set.main, data)) throw invalid("conflicting main packets");
                if (set.main == null) {
                    recordMetadata(data.length);
                    set.main = data;
                }
            } else if (data.length >= 16) {
                String id = key(Arrays.copyOf(data, 16));
                Map<String, byte[]> records = type.equals("PAR 2.0\0FileDesc") ? set.descriptions : set.checksums;
                byte[] existing = records.get(id);
                if (existing == null) {
                    if (records.size() >= MAX_FILES) throw invalid("too many file descriptions");
                    recordMetadata(data.length);
                    records.put(id, data);
                } else if (!Arrays.equals(existing, data)) {
                    throw invalid("conflicting file metadata");
                }
            }
        }

        private void recordMetadata(int size) throws IOException {
            metadataBytes += size + 96;
            if (metadataBytes > MAX_METADATA) throw invalid("too much recovery metadata");
        }

        private static int packetLimit(String type) {
            switch (type) {
                case "PAR 2.0\0RecvSlic": return MAX_BLOCK_SIZE + 4;
                case "PAR 2.0\0Main\0\0\0\0": return 12 + MAX_FILES * 32;
                case "PAR 2.0\0FileDesc": return 4096;
                case "PAR 2.0\0IFSC\0\0\0\0": return 16 + MAX_SLICES * 20;
                default: return 0;
            }
        }

        private static boolean matchesMagic(byte[] header) {
            for (int i = 0; i < MAGIC.length; i++) if (header[i] != MAGIC[i]) return false;
            return true;
        }

        private static long nextPacket(RandomAccessFile file, long start, long end, byte[] buffer)
                throws IOException {
            file.seek(start);
            int matched = 0;
            long position = start;
            while (position < end) {
                checkCancelled();
                int read = file.read(buffer);
                if (read == -1) throw new EOFException("PAR2 volume changed while reading");
                for (int i = 0; i < read; i++, position++) {
                    byte value = buffer[i];
                    if (value == MAGIC[matched]) {
                        if (++matched == MAGIC.length) return position + 1 - MAGIC.length;
                    } else {
                        matched = value == MAGIC[0] ? 1 : 0;
                    }
                }
            }
            return end;
        }
    }

    private static final class RecoverySet {
        byte[] main;
        final Map<String, byte[]> descriptions = new HashMap<>();
        final Map<String, byte[]> checksums = new HashMap<>();
        final String id;

        RecoverySet(String id) { this.id = id; }
    }

    private static final class Source {
        final File path;
        final long size;
        final byte[] digest;
        boolean intact;
        int firstSlice;
        int sliceCount;
        File staging;

        Source(File path, long size, byte[] digest) {
            this.path = path;
            this.size = size;
            this.digest = digest;
        }
    }

    private static final class Slice {
        final Source source;
        final long offset;
        final int length;
        final int constantPower;
        final boolean valid;

        Slice(Source source, long offset, int length, int constantPower, boolean valid) {
            this.source = source;
            this.offset = offset;
            this.length = length;
            this.constantPower = constantPower;
            this.valid = valid;
        }
    }

    private static final class Recovery {
        final File path;
        final long offset;
        final int length;
        final int exponent;
        final byte[] expected;

        Recovery(File path, long offset, int length, int exponent, byte[] expected) {
            this.path = path;
            this.offset = offset;
            this.length = length;
            this.exponent = exponent;
            this.expected = expected;
        }
    }

    private static final class OpenFiles implements AutoCloseable {
        private final LinkedHashMap<File, RandomAccessFile> files = new LinkedHashMap<>(16, .75f, true);

        RandomAccessFile open(File path, boolean output) throws IOException {
            RandomAccessFile existing = files.get(path);
            if (existing != null) return existing;
            if (files.size() >= 32) {
                File eldest = files.keySet().iterator().next();
                files.remove(eldest).close();
            }
            RandomAccessFile opened = new RandomAccessFile(path, output ? "rw" : "r");
            files.put(path, opened);
            return opened;
        }

        @Override public void close() throws IOException {
            IOException failure = null;
            for (RandomAccessFile file : files.values()) {
                try {
                    file.close();
                } catch (IOException e) {
                    if (failure == null) failure = e;
                    else failure.addSuppressed(e);
                }
            }
            if (failure != null) throw failure;
        }
    }
}
