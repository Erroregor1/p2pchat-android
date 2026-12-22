package com.p2pchat;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import com.p2pchat.core.Node;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/**
 * Минимальная замена FileProvider (без библиотек AndroidX):
 *   content://com.p2pchat.files/cam/<имя>     - сюда камера пишет снимок;
 *   content://com.p2pchat.files/f/<fid>/<имя> - открыть полученный файл в другом приложении.
 * Провайдер не экспортирован: доступ выдаётся только через разовые разрешения в Intent.
 */
public class FilesProvider extends ContentProvider {
    static final String AUTH = "com.p2pchat.files";

    static Uri camUri(String name) {
        return Uri.parse("content://" + AUTH + "/cam/" + name);
    }

    static Uri fileUri(String fid, String name) {
        return new Uri.Builder().scheme("content").authority(AUTH).appendPath("f").appendPath(fid).appendPath(name).build();
    }

    static File camDir(android.content.Context c) {
        File d = new File(c.getFilesDir(), "cam");
        d.mkdirs();
        return d;
    }

    private File resolve(Uri uri) {
        List<String> seg = uri.getPathSegments();
        if (seg.size() == 2 && "cam".equals(seg.get(0)) && seg.get(1).matches("[A-Za-z0-9_.-]+")) {
            return new File(camDir(getContext()), seg.get(1));
        }
        if (seg.size() >= 2 && "f".equals(seg.get(0))) {
            Node n = ChatService.node;
            return n == null ? null : n.fileFor(seg.get(1));
        }
        return null;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolve(uri);
        if (f == null) throw new FileNotFoundException(uri.toString());
        boolean cam = "cam".equals(uri.getPathSegments().get(0));
        if (!cam && !"r".equals(mode)) throw new FileNotFoundException("read only");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode));
    }

    @Override
    public String getType(Uri uri) {
        List<String> seg = uri.getPathSegments();
        if (seg.isEmpty()) return null;
        if ("cam".equals(seg.get(0))) return "image/jpeg";
        Node n = ChatService.node;
        String mime = n == null || seg.size() < 2 ? null : n.fileMime(seg.get(1));
        return mime == null || mime.isEmpty() ? "application/octet-stream" : mime;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        File f = resolve(uri);
        if (f == null) return null;
        List<String> seg = uri.getPathSegments();
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[]{seg.get(seg.size() - 1), f.length()});
        return c;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }
}
