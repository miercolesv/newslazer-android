package org.newslazer.mobile;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.SQLException;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SavedDownload {
    final String folder;
    final String name;
    final long bytes;
    final long addedMillis;

    private final Uri uri;
    private final String mimeType;

    private SavedDownload(String folder, String name, long bytes, long addedMillis, Uri uri, String mimeType) {
        this.folder = folder;
        this.name = name;
        this.bytes = bytes;
        this.addedMillis = addedMillis;
        this.uri = uri;
        this.mimeType = mimeType;
    }

    static List<SavedDownload> load(Context context, CancellationSignal cancellation) throws IOException {
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String[] columns = {
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.RELATIVE_PATH
        };
        String selection = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND "
                + MediaStore.MediaColumns.IS_PENDING + " = 0";
        String[] selectionArgs = {DownloadPublisher.DOWNLOADS + "%"};
        String sortOrder = MediaStore.MediaColumns.DATE_ADDED + " DESC, "
                + MediaStore.MediaColumns._ID + " DESC";

        List<SavedDownload> downloads = new ArrayList<>();
        try (Cursor cursor = context.getContentResolver().query(
                collection, columns, selection, selectionArgs, sortOrder, cancellation)) {
            if (cursor == null) {
                throw new IOException("Could not load saved downloads.");
            }
            int id = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID);
            int displayName = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME);
            int size = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE);
            int dateAdded = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED);
            int mime = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE);
            int path = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH);
            while (cursor.moveToNext()) {
                String relative = cursor.getString(path);
                String folder = relative.substring(DownloadPublisher.DOWNLOADS.length());
                if (folder.endsWith("/")) folder = folder.substring(0, folder.length() - 1);
                downloads.add(new SavedDownload(folder,
                        cursor.getString(displayName),
                        cursor.getLong(size),
                        cursor.getLong(dateAdded) * 1000L,
                        ContentUris.withAppendedId(collection, cursor.getLong(id)),
                        cursor.getString(mime)));
            }
        } catch (IllegalArgumentException | SQLException | SecurityException e) {
            throw new IOException("Could not load saved downloads.", e);
        }
        return downloads;
    }

    private static final String TREE = "downloads_tree";
    private static final String FOLDER = "primary:" + Environment.DIRECTORY_DOWNLOADS + "/NewsLazer";

    static Intent folderPicker() {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", FOLDER))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    }

    static void link(Context context, Uri tree) {
        if (!"com.android.externalstorage.documents".equals(tree.getAuthority())
                || !FOLDER.equalsIgnoreCase(DocumentsContract.getTreeDocumentId(tree))) {
            throw new IllegalArgumentException("Select Download / NewsLazer.");
        }
        context.getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        context.getSharedPreferences("reader", Context.MODE_PRIVATE).edit().putString(TREE, tree.toString()).apply();
    }

    // Older builds may have a different app ID. MediaStore hides their downloads.
    static boolean includeLinkedFolder(Context context, List<SavedDownload> items,
                                       CancellationSignal cancellation) {
        String saved = context.getSharedPreferences("reader", Context.MODE_PRIVATE).getString(TREE, null);
        if (saved == null) return false;
        Uri tree = Uri.parse(saved);
        Set<String> names = new HashSet<>();
        for (SavedDownload item : items) names.add(item.folder + "/" + item.name);
        Map<String, String> folders = new LinkedHashMap<>();
        try {
            if (!readChildren(context, tree, DocumentsContract.getTreeDocumentId(tree), "",
                    folders, names, items, cancellation)) return false;
            for (Map.Entry<String, String> entry : folders.entrySet()) {
                readChildren(context, tree, entry.getValue(), entry.getKey(), null, names, items, cancellation);
            }
        } catch (SecurityException | IllegalArgumentException | SQLException unavailable) {
            return false;
        }
        items.sort((a,b) -> Long.compare(b.addedMillis, a.addedMillis));
        return true;
    }

    // Only the root and its immediate release folders are created by NewsLazer.
    private static boolean readChildren(Context context, Uri tree, String parent, String folder,
            Map<String, String> folders, Set<String> names, List<SavedDownload> items,
            CancellationSignal cancellation) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent);
        String[] columns = { Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_MIME_TYPE };
        try (Cursor cursor = context.getContentResolver().query(children, columns, null, null, null, cancellation)) {
            if (cursor == null) return false;
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                String mime = cursor.getString(4);
                if (name == null || name.startsWith(".")) continue;
                if (Document.MIME_TYPE_DIR.equals(mime)) {
                    if (folders != null) folders.put(name, cursor.getString(0));
                } else if (names.add(folder + "/" + name)) {
                    items.add(new SavedDownload(folder, name, cursor.getLong(2), cursor.getLong(3),
                            DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)), mime));
                }
            }
        }
        return true;
    }

    static final class Group {
        final String folder;
        final List<SavedDownload> files = new ArrayList<>();
        long bytes;

        Group(String folder) {
            this.folder = folder;
        }
    }

    // Input is newest first. Keep legacy files at the root individually accessible.
    static List<Group> group(List<SavedDownload> items) {
        List<Group> groups = new ArrayList<>();
        Map<String, Group> folders = new LinkedHashMap<>();
        for (SavedDownload item : items) {
            Group group = folders.get(item.folder);
            if (group == null) {
                group = new Group(item.folder);
                if (!item.folder.isEmpty()) folders.put(item.folder, group);
                groups.add(group);
            }
            group.files.add(item);
            group.bytes += item.bytes;
        }
        return groups;
    }

    void open(Activity activity) {
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, mimeType == null ? "application/octet-stream" : mimeType);
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            activity.startActivity(view);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(activity, "No app can open this file.", Toast.LENGTH_SHORT).show();
        } catch (SecurityException e) {
            Toast.makeText(activity, "This file could not be opened.", Toast.LENGTH_SHORT).show();
        }
    }
}
