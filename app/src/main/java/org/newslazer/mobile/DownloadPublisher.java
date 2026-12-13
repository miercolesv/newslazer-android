package org.newslazer.mobile;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.MimeTypeMap;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.UUID;

/** Publishes verified files to Downloads and records their MediaStore rows for resume. */
final class DownloadPublisher {
    private static final String TAG = "DownloadPublisher";
    private static final int MAGIC = 0x4e4c5031; // NLP1
    private static final String PREFIX = "newslazer-pending-";
    static final String DOWNLOADS = Environment.DIRECTORY_DOWNLOADS + "/NewsLazer/";
    private static final Uri COLLECTION = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);

    private final File journal;
    private final ContentResolver resolver;
    private final String owner;
    private final byte[] buffer = new byte[128 * 1024];

    private final String destination;

    static String path(String folder) {
        return folder.isEmpty() ? DOWNLOADS : DOWNLOADS + folder + "/";
    }

    DownloadPublisher(Context context, File root, String folder) throws IOException {
        this(context, root, folder, true);
    }

    private DownloadPublisher(Context context, File root, String folder, boolean createJournal) throws IOException {
        destination = path(folder);
        resolver = context.getContentResolver();
        owner = context.getPackageName();
        journal = new File(root, "publication");
        if (createJournal) Files.createDirectories(journal.toPath());
    }

    boolean isPublished(String key, long size) throws IOException {
        checkInterrupted();
        return isPublished(read(recordFile(key)), size);
    }

    void publish(File source, String key) throws IOException {
        checkInterrupted();
        if (!source.isFile()) throw new IOException("Verified download is missing.");
        long size = source.length();
        File file = recordFile(key);
        Record old = read(file);
        if (isPublished(old, size)) return;
        try {
            if (old != null) removePending(old);
            // Persist an identifier before inserting. If insertion succeeds and the process
            // dies before persisting the row ID, the identifier locates the pending row.
            Record intent = new Record(UUID.randomUUID(), -1, size);
            write(file, intent);
            publish(source, size, file, intent);
        } catch (RuntimeException error) {
            throw new IOException("Could not save the verified download.", error);
        }
    }

    private void publish(File source, long size, File file, Record intent) throws IOException {
        Record row = intent;
        try {
            ContentValues values = new ContentValues();
            String name = source.getName();
            int dot = name.lastIndexOf('.');
            String extension = dot > 0 && name.length() - dot <= 32
                    ? name.substring(dot) : "";
            String mime = extension.length() > 1 ? MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(extension.substring(1).toLowerCase(Locale.ROOT)) : null;
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, intent.pendingName() + extension);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, destination);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            if (mime != null) values.put(MediaStore.MediaColumns.MIME_TYPE, mime);

            Uri uri = resolver.insert(COLLECTION, values);
            if (uri == null) throw new IOException("Could not create download.");
            row = new Record(intent.token, ContentUris.parseId(uri), size);
            write(file, row);
            copy(source, uri, size);

            checkInterrupted();
            values.clear();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, values, pendingNamed(row)) != 1)
                throw new IOException("Could not publish download.");
        } catch (IOException | RuntimeException failure) {
            try {
                removePending(row);
            } catch (RuntimeException | IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private void copy(File source, Uri uri, long expectedBytes) throws IOException {
        try (FileInputStream in = new FileInputStream(source)) {
            ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "w");
            if (fd == null) throw new IOException("Could not open download destination.");
            try (FileOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
                long written = 0;
                for (int count; (count = in.read(buffer)) != -1;) {
                    checkInterrupted();
                    written += count;
                    if (written > expectedBytes)
                        throw new IOException("Verified download changed during publication.");
                    out.write(buffer, 0, count);
                }
                if (written != expectedBytes)
                    throw new IOException("Verified download changed during publication.");
                checkInterrupted();
                out.getFD().sync();
            }
        }
    }

    private boolean isPublished(Record record, long size) throws IOException {
        if (record == null || record.id < 0 || record.size != size) return false;
        Uri uri = ContentUris.withAppendedId(COLLECTION, record.id);
        Bundle selection = new Bundle();
        selection.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME + " = ? AND "
                + MediaStore.MediaColumns.IS_PENDING + " = 0");
        selection.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{owner});
        try (Cursor cursor = resolver.query(uri, new String[]{MediaStore.MediaColumns.SIZE}, selection, null)) {
            if (cursor == null) throw new IOException("Could not verify published download.");
            return cursor.moveToFirst() && !cursor.isNull(0) && cursor.getLong(0) == size;
        } catch (RuntimeException error) {
            throw new IOException("Could not verify published download.", error);
        }
    }

    private Bundle pendingNamed(Record record) {
        Bundle selection = new Bundle();
        selection.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        selection.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME + " = ? AND "
                + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND "
                + MediaStore.MediaColumns.IS_PENDING + " = 1 AND "
                + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?");
        selection.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                new String[]{owner, DOWNLOADS + "%", record.pendingName() + "%"});
        return selection;
    }

    private void removePending(Record record) throws IOException {
        Bundle selection = pendingNamed(record);
        if (record.id >= 0) {
            resolver.delete(ContentUris.withAppendedId(COLLECTION, record.id), selection);
            return;
        }
        // The collection can only be used to find the pending row. Delete the item URI.
        String[] columns = {MediaStore.MediaColumns._ID};
        try (Cursor cursor = resolver.query(COLLECTION, columns, selection, null)) {
            if (cursor == null) throw new IOException("Could not locate pending download.");
            while (cursor.moveToNext()) {
                resolver.delete(ContentUris.withAppendedId(COLLECTION, cursor.getLong(0)), selection);
            }
        }
    }

    static void cleanup(Context context, File root) {
        try {
            DownloadPublisher publisher = new DownloadPublisher(context, root, "", false);
            File[] files = publisher.journal.listFiles((dir, name) -> name.endsWith(".record"));
            if (files == null) return;
            for (File file : files) {
                try {
                    Record record = read(file);
                    if (record != null) publisher.removePending(record);
                } catch (IOException | RuntimeException error) {
                    Log.w(TAG, "Could not remove a pending download.");
                }
            }
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not open the publication journal.");
        }
    }

    private File recordFile(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            StringBuilder name = new StringBuilder(digest.length * 2);
            for (byte value : digest) name.append(hex[(value & 255) >>> 4]).append(hex[value & 15]);
            return new File(journal, name + ".record");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static Record read(File file) throws IOException {
        try (DataInputStream input = new DataInputStream(Files.newInputStream(file.toPath()))) {
            if (input.readInt() != MAGIC) throw new IOException("Invalid download publication journal.");
            UUID token = new UUID(input.readLong(), input.readLong());
            long id = input.readLong();
            long size = input.readLong();
            if (id < -1 || size < 0 || input.read() != -1)
                throw new IOException("Invalid download publication record.");
            return new Record(token, id, size);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private static void write(File file, Record record) throws IOException {
        File temporary = new File(file.getPath() + ".tmp");
        try {
            try (FileOutputStream stream = new FileOutputStream(temporary);
                 DataOutputStream output = new DataOutputStream(stream)) {
                output.writeInt(MAGIC);
                output.writeLong(record.token.getMostSignificantBits());
                output.writeLong(record.token.getLeastSignificantBits());
                output.writeLong(record.id);
                output.writeLong(record.size);
                output.flush();
                stream.getFD().sync();
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Download publication interrupted.");
    }

    private static final class Record {
        final UUID token;
        final long id;
        final long size;

        Record(UUID token, long id, long size) {
            this.token = token;
            this.id = id;
            this.size = size;
        }

        String pendingName() {
            return PREFIX + token;
        }
    }
}
