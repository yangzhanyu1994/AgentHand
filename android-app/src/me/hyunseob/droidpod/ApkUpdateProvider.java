package me.hyunseob.droidpod;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;

/**
 * 仅用于将本地缓存的更新 APK 以只读 content:// URI 授权给系统安装器。
 * 不引入 AndroidX FileProvider 依赖，且 exported=false。
 */
public final class ApkUpdateProvider extends ContentProvider {
    public static final String AUTHORITY = "me.hyunseob.droidpod.updates";
    public static final String FILE_NAME = "AgentHand-update.apk";
    private static final String PATH_UPDATE = "/update.apk";

    public static File updateFile(Context ctx) {
        File dir = new File(ctx.getCacheDir(), "updates");
        return new File(dir, FILE_NAME);
    }

    public static Uri updateUri() {
        return Uri.parse("content://" + AUTHORITY + PATH_UPDATE);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null || uri == null || !PATH_UPDATE.equals(uri.getPath())) {
            throw new FileNotFoundException("Invalid update uri");
        }
        if (mode != null && !mode.equals("r")) {
            throw new FileNotFoundException("Read-only");
        }
        File target = updateFile(ctx);
        if (!target.isFile()) {
            throw new FileNotFoundException("Update APK not found");
        }
        return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] p, String s, String[] sa, String so) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String s, String[] sa) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String s, String[] sa) {
        return 0;
    }
}
