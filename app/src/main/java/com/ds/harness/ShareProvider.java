package com.ds.harness;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/**
 * F-19：向系统分享面板临时开放文档的只读 content:// 通道。
 * 不依赖 AndroidX FileProvider；两个只读段均经白名单校验：
 *   doc/<name> → files/docs/<name>        文档库原件
 *   tmp/<name> → files/share/<name>       附件解析文本的临时副本
 */
public final class ShareProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolve(Uri uri) {
        if (uri == null || getContext() == null) return null;
        String authority = getContext().getPackageName() + ".share";
        if (!authority.equals(uri.getAuthority())) return null;
        List<String> parts = uri.getPathSegments();
        if (parts.size() != 2) return null;
        String root = parts.get(0);
        if ("doc".equals(root)) {
            return DocShare.resolve(new File(getContext().getFilesDir(), "docs"), parts.get(1));
        }
        if ("tmp".equals(root)) {
            return DocShare.resolve(new File(getContext().getFilesDir(), "share"), parts.get(1));
        }
        return null;
    }

    @Override
    public String getType(Uri uri) {
        File file = resolve(uri);
        return file == null ? "application/octet-stream" : DocShare.mimeFor(file.getName());
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read only");
        File file = resolve(uri);
        if (file == null || !file.isFile()) throw new FileNotFoundException("invalid document");
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File file = resolve(uri);
        if (file == null || !file.isFile()) return null;
        String[] columns = projection == null
                ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        MatrixCursor out = new MatrixCursor(columns, 1);
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i] = file.getName();
            else if (OpenableColumns.SIZE.equals(columns[i])) row[i] = Long.valueOf(file.length());
        }
        out.addRow(row);
        return out;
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
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
