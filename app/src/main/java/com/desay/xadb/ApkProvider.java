package com.desay.xadb;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 极简文件暴露器：把上传上来的 APK 以 content:// 形式交给系统安装器读取。
 *
 * <p>为什么不用 {@code FileProvider}：本工程为了能离线编译只依赖 zxing，
 * 没有引入 support/androidx，拿不到 {@code android.support.v4.content.FileProvider}，
 * 所以这里自己实现一个最小可用的 Provider（只需要支持 openFile）。
 *
 * <p>安全约束：只暴露 cacheDir/share 下面的单个文件，
 * Provider 声明为 exported=false，调用方靠 Intent 的 read 授权临时获得读权限。
 */
public class ApkProvider extends ContentProvider {

    static final String AUTHORITY = "com.desay.xadb.apk";
    private static final String DIR = "share";
    private static final String MIME_APK = "application/vnd.android.package-archive";

    /** 取得（必要时创建）用于对外暴露的目录。 */
    static File shareDir(Context c) {
        File d = new File(c.getCacheDir(), DIR);
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    /** 构造某个文件的 content:// 地址。 */
    static Uri uriFor(String fileName) {
        return Uri.parse("content://" + AUTHORITY + "/" + fileName);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("..")) {
            throw new FileNotFoundException("非法文件名: " + name);
        }
        File f = new File(shareDir(getContext()), name);
        if (!f.isFile()) {
            throw new FileNotFoundException("不存在: " + f);
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return MIME_APK;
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
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
