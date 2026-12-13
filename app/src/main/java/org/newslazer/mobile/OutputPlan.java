package org.newslazer.mobile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Records the outputs to publish before any of the staged files can be removed. */
final class OutputPlan {
    private static final String MANIFEST = "outputs.plan";
    private static final int MAGIC = 0x4e4c4f31; // NLO1
    private static final int MAX_FILES = 20_000;
    private static final int MAX_INPUTS = 4_000;
    private static final int MAX_SUMMARY_LENGTH = 4_096;
    private static final long MAX_FILE_SIZE = 64L << 30;

    final List<Entry> files;
    final String summary;
    final Set<Integer> skipped;

    static final class Entry {
        final String key;
        final long size;

        private Entry(String key, long size) {
            this.key = key;
            this.size = size;
        }
    }

    private OutputPlan(List<Entry> files, String summary, Set<Integer> skipped) {
        this.files = Collections.unmodifiableList(files);
        this.summary = summary;
        this.skipped = Collections.unmodifiableSet(skipped);
    }

    static OutputPlan load(File work) throws IOException {
        Path manifest = work.toPath().resolve(MANIFEST);
        DataInputStream stream;
        try {
            stream = new DataInputStream(new BufferedInputStream(
                    Files.newInputStream(manifest, LinkOption.NOFOLLOW_LINKS)));
        } catch (NoSuchFileException missing) {
            return null;
        }
        try (DataInputStream input = stream) {
            if (input.readInt() != MAGIC) throw invalidPlan();
            int count = input.readInt();
            validateFileCount(count);
            List<Entry> files = new ArrayList<>(count);
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < count; i++) {
                String key = input.readUTF();
                long size = input.readLong();
                validateKey(key);
                validateSize(size);
                if (!seen.add(key)) throw invalidPlan();
                files.add(new Entry(key, size));
            }
            String summary = input.readUTF();
            validateSummary(summary);
            int skippedCount = input.readInt();
            if (skippedCount < 0 || skippedCount > MAX_INPUTS) throw invalidPlan();
            Set<Integer> skipped = new TreeSet<>();
            for (int i = 0; i < skippedCount; i++) {
                int index = input.readInt();
                validateIndex(index);
                if (!skipped.add(index)) throw invalidPlan();
            }
            if (input.read() != -1) throw invalidPlan();
            return new OutputPlan(files, summary, skipped);
        }
    }

    static OutputPlan commit(File work, List<String> keys, String summary, Set<Integer> skipped)
            throws IOException {
        validateFileCount(keys.size());
        validateSummary(summary);
        if (skipped.size() > MAX_INPUTS) throw invalidPlan();
        Set<Integer> indices = new TreeSet<>();
        for (Integer index : skipped) {
            if (index == null) throw invalidPlan();
            validateIndex(index);
            indices.add(index);
        }

        Path directory = work.toPath();
        List<Entry> files = new ArrayList<>(keys.size());
        Set<String> seen = new HashSet<>();
        for (String key : keys) {
            validateKey(key);
            if (!seen.add(key)) throw invalidPlan();
            Path source = directory.resolve(key);
            if (!Files.isDirectory(source.getParent(), LinkOption.NOFOLLOW_LINKS)) {
                throw invalidPlan();
            }
            BasicFileAttributes attributes = Files.readAttributes(
                    source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile()) throw invalidPlan();
            long size = attributes.size();
            validateSize(size);
            files.add(new Entry(key, size));
        }

        Path manifest = directory.resolve(MANIFEST);
        Path temporary = Files.createTempFile(directory, "outputs-", ".tmp");
        try {
            try (FileOutputStream stream = new FileOutputStream(temporary.toFile());
                    DataOutputStream output = new DataOutputStream(new BufferedOutputStream(stream))) {
                output.writeInt(MAGIC);
                output.writeInt(files.size());
                for (Entry file : files) {
                    output.writeUTF(file.key);
                    output.writeLong(file.size);
                }
                output.writeUTF(summary);
                output.writeInt(indices.size());
                for (int index : indices) output.writeInt(index);
                output.flush();
                stream.getFD().sync();
            }
            Files.move(temporary, manifest, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return new OutputPlan(files, summary, indices);
    }

    private static void validateFileCount(int count) throws IOException {
        if (count < 1 || count > MAX_FILES) throw invalidPlan();
    }

    private static void validateKey(String key) throws IOException {
        if (key == null || (!key.startsWith("incoming/") && !key.startsWith("extracted/"))) {
            throw invalidPlan();
        }
        String name = key.substring(key.indexOf('/') + 1);
        if (name.isEmpty() || name.length() > 255 || name.equals(".") || name.equals("..")) {
            throw invalidPlan();
        }
        for (int i = 0; i < name.length(); i++) {
            char character = name.charAt(i);
            if (character == '/' || character == '\\' || character == ':'
                    || character < 0x20 || character == 0x7f) throw invalidPlan();
        }
    }

    private static void validateSize(long size) throws IOException {
        if (size < 0 || size > MAX_FILE_SIZE) throw invalidPlan();
    }

    private static void validateSummary(String summary) throws IOException {
        if (summary == null || summary.length() > MAX_SUMMARY_LENGTH) throw invalidPlan();
    }

    private static void validateIndex(int index) throws IOException {
        if (index < 0 || index >= MAX_INPUTS) throw invalidPlan();
    }

    private static IOException invalidPlan() {
        return new IOException("Invalid download publication plan.");
    }
}
