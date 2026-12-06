package com.rajugay.githubbuildagent;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Serves APKs the builder saved inside the app's own storage so the system
 * package installer can read them (file:// URIs are blocked on Android 7+).
 * Only files inside this app's private/external-files dirs are served.
 */
public class ApkProvider extends ContentProvider {

    public static final String AUTHORITY = "com.rajugay.githubbuildagent.files";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String path = uri.getQueryParameter("path");
        if (path == null) throw new FileNotFoundException("missing path");
        File f = new File(path);
        if (!f.isFile()) throw new FileNotFoundException(path);

        boolean allowed = false;
        try {
            String target = f.getCanonicalPath();
            File[] roots = {
                    getContext().getFilesDir(),
                    getContext().getCacheDir(),
                    getContext().getExternalFilesDir(null)
            };
            for (File root : roots) {
                if (root == null) continue;
                String base = root.getCanonicalPath();
                if (target.equals(base) || target.startsWith(base + File.separator)) {
                    allowed = true;
                    break;
                }
            }
        } catch (Exception ignored) {}
        if (!allowed) throw new FileNotFoundException("outside app storage");

        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
