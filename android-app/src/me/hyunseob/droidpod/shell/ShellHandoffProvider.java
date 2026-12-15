package me.hyunseob.droidpod.shell;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import moe.shizuku.api.BinderContainer;

/**
 * 接收来自 Shizuku 服务端（{@code sendBinder}）以及 Root / ADB 常驻助手
 * （{@code droidpod_shell_handoff}）主动交接的 Binder。
 * 在 Manifest 中受 {@code android.permission.INTERACT_ACROSS_USERS_FULL} 保护，仅 uid 0 / 2000 与系统可调用。
 */
public final class ShellHandoffProvider extends ContentProvider {

    private static final String TAG = "DroidPodShellProvider";
    private static final String METHOD_SHIZUKU_SEND_BINDER = "sendBinder";
    private static final String EXTRA_SHIZUKU_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (extras == null || method == null) return null;
        Context ctx = getContext();
        if (ctx == null) return null;

        if (METHOD_SHIZUKU_SEND_BINDER.equals(method)) {
            extras.setClassLoader(BinderContainer.class.getClassLoader());
            BinderContainer container = extras.getParcelable(EXTRA_SHIZUKU_BINDER);
            if (container != null && container.binder != null) {
                Log.i(TAG, "Received Shizuku server binder");
                ShellManager.get().onShizukuServerBinder(ctx, container.binder);
            }
            return new Bundle();
        }

        if (ShellHelperMain.METHOD_HANDOFF.equals(method)) {
            int caller = Binder.getCallingUid();
            if (caller != 0 && caller != 2000 && caller != Process.myUid()) {
                Log.w(TAG, "Rejected shell handoff from unexpected uid=" + caller);
                return null;
            }
            extras.setClassLoader(BinderContainer.class.getClassLoader());
            String nonce = extras.getString(ShellHelperMain.EXTRA_NONCE, "");
            BinderContainer container = extras.getParcelable(ShellHelperMain.EXTRA_BINDER);
            boolean ok = container != null && container.binder != null
                    && ShellManager.get().onHelperHandoff(ctx, nonce, container.binder, caller);
            Bundle reply = new Bundle();
            reply.putBoolean("ok", ok);
            return reply;
        }

        return null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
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
