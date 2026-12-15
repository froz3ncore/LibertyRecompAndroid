package com.libertyrecomp;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Read-only provider exposing exported diagnostic archives in
 * {@code files/shared_logs/} to the system share sheet without external deps.
 */
public final class LogShareProvider extends ContentProvider {

    static final String SHARED_DIR = "shared_logs";

    static Uri uriFor(Context context, File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(context.getPackageName() + ".logprovider")
                .appendPath(file.getName())
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        String name = uri != null ? uri.getLastPathSegment() : null;
        if (name != null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
            return "application/zip";
        }
        return "text/plain";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File file = resolveSharedFile(uri);
        String[] cols = projection != null && projection.length > 0
                ? projection
                : new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        if (file == null || !file.isFile()) {
            return cursor;
        }
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; ++i) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = file.length();
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode == null || !mode.startsWith("r")) {
            throw new SecurityException("Read-only provider");
        }
        File file = resolveSharedFile(uri);
        if (file == null || !file.isFile()) {
            throw new FileNotFoundException("Missing log archive");
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private File resolveSharedFile(Uri uri) {
        Context context = getContext();
        if (context == null || uri == null) return null;
        String segment = uri.getLastPathSegment();
        if (segment == null || segment.isEmpty() || segment.contains("/") || segment.contains("\\")) {
            return null;
        }
        try {
            File dir = new File(context.getFilesDir(), SHARED_DIR).getCanonicalFile();
            File candidate = new File(dir, segment).getCanonicalFile();
            if (!dir.equals(candidate.getParentFile())) {
                return null;
            }
            return candidate;
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
