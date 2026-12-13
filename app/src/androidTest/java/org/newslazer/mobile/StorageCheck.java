package org.newslazer.mobile;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** Run twice with the same random UUID to exercise process death between staging and publication. */
public final class StorageCheck extends Instrumentation {
    private Bundle args;

    @Override public void onCreate(Bundle arguments) {
        args = arguments;
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            String phase = args == null ? null : args.getString("phase");
            if (phase == null) {
                String id = UUID.randomUUID().toString();
                verify(getTargetContext(), id, "stage");
                verify(getTargetContext(), id, "resume");
                phase = "storage";
            } else {
                verify(getTargetContext(), UUID.fromString(args.getString("id")).toString(), phase);
            }
            result.putString("stream", "PASS " + phase);
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("stream", Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private static void verify(Context app, String id, String phase) throws Exception {
        File root = new File(app.getCacheDir(), "check-" + id);
        File work = new File(root, "fixture");
        File incoming = new File(work, "incoming");
        String folder = "Storage check " + id;
        String name = "check-" + id + ".txt";
        String key = "incoming/" + name;
        File source = new File(incoming, name);
        if ("stage".equals(phase)) {
            require(!root.exists() && incoming.mkdirs(), "Test directory unavailable");
            Nzb.Entry entry = Nzb.fromHeaders(name, Collections.singletonList(id + "@test"));
            TransferQueue.Item item = new TransferQueue.Item("example.invalid", 563, "fixture",
                    Collections.singletonList(entry), folder, false, false, false);
            TransferQueue.save(root, Collections.singletonList(item));
            try (BatchDownload task = new BatchDownload(work, item.entries, (message, out) -> {
                String article = "=ybegin line=128 size=3 name=" + name + "\r\nABC\r\n=yend size=3\r\n";
                out.write(article.getBytes(StandardCharsets.US_ASCII));
            }, (index, label, count) -> {})) {
                task.receive(false, new HashSet<>());
                require(task.incomplete.isEmpty() && source.length() == 3, "Staging failed");
            }
            return;
        }
        require("resume".equals(phase), "Expected stage or resume");
        ContentResolver resolver = app.getContentResolver();
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String where = "_display_name = ? AND relative_path = ? AND owner_package_name = ?";
        String[] params = {name, "Download/NewsLazer/" + folder + "/", app.getPackageName()};
        List<TransferQueue.Item> queue = TransferQueue.load(root);
        require(queue.size() == 1 && queue.get(0).matches("example.invalid", 563, "fixture")
                && folder.equals(queue.get(0).folder) && queue.get(0).entries.size() == 1 && name.equals(queue.get(0).entries.get(0).name),
                "Queue restoration failed");
        try {
            try (BatchDownload task = new BatchDownload(work, queue.get(0).entries,
                    (message, out) -> { throw new AssertionError("Re-fetched valid data"); },
                    (index, label, count) -> {})) {
                task.receive(false, new HashSet<>());
                require(task.incomplete.isEmpty() && source.length() == 3, "Checkpoint restoration failed");
            }
            OutputPlan.commit(work, Collections.singletonList(key), "OK", Collections.emptySet());
            DownloadPublisher publisher = new DownloadPublisher(app, work, queue.get(0).folder);
            publisher.publish(source, key);
            DownloadPublisher retry = new DownloadPublisher(app, work, queue.get(0).folder);
            retry.publish(source, key);
            Files.delete(source.toPath());
            require(retry.isPublished(key, OutputPlan.load(work).files.get(0).size), "Missing publication");
            DownloadPublisher.cleanup(app, work);
            int matches = 0;
            for (SavedDownload.Group group : SavedDownload.group(SavedDownload.load(app, null))) {
                if (!folder.equals(group.folder)) continue;
                require(group.files.size() == 1 && group.bytes == 3
                        && name.equals(group.files.get(0).name), "Wrong folder contents");
                matches++;
            }
            require(matches == 1, "Expected exactly one completed folder");
            try (Cursor rows = resolver.query(collection, new String[]{"_id"}, where, params, null)) {
                require(rows != null && rows.getCount() == 1 && rows.moveToFirst(), "Expected one MediaStore row");
                Uri uri = ContentUris.withAppendedId(collection, rows.getLong(0));
                try (InputStream in = resolver.openInputStream(uri)) {
                    require(in != null && in.read() == 23 && in.read() == 24 && in.read() == 25
                            && in.read() == -1, "Published bytes changed");
                }
            }
        } finally {
            DownloadPublisher.cleanup(app, work);
            try (Cursor rows = resolver.query(collection, new String[]{"_id"}, where, params, null)) {
                while (rows != null && rows.moveToNext())
                    resolver.delete(ContentUris.withAppendedId(collection, rows.getLong(0)), where, params);
            }
            remove(root);
        }
    }

    private static void remove(File file) throws Exception {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) remove(child);
        Files.deleteIfExists(file.toPath());
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
