package me.hyunseob.droidpod.shell;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.lang.reflect.Method;
import moe.shizuku.api.BinderContainer;

/**
 * 供 {@code adb shell} 或 {@code su} 通过 {@code app_process} 直接拉起的常驻助手入口。
 * 用法：
 * {@code CLASSPATH=<apk> app_process / me.hyunseob.droidpod.shell.ShellHelperMain <pkg> <uid> <nonce>}
 */
public final class ShellHelperMain {

    private static final String TAG = "DroidPodShellMain";
    public static final String METHOD_HANDOFF = "droidpod_shell_handoff";
    public static final String EXTRA_BINDER = "droidpod_shell_binder";
    public static final String EXTRA_NONCE = "droidpod_shell_nonce";

    private ShellHelperMain() {
    }

    public static void main(String[] args) {
        if (args == null || args.length < 3) {
            System.err.println("Usage: ShellHelperMain <package> <appUid> <nonce>");
            System.exit(2);
            return;
        }
        String pkg = args[0];
        int appUid = Integer.parseInt(args[1]);
        String nonce = args[2];

        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }

        ShellServiceImpl service = new ShellServiceImpl(appUid);
        service.recoverMuted();

        if (!sendBinderToApp(pkg, nonce, service.asBinder())) {
            Log.e(TAG, "Failed to hand off binder to " + pkg);
            System.exit(1);
            return;
        }
        Log.i(TAG, "DroidPod shell helper handed off and running");
        Looper.loop();
    }

    @SuppressLint("PrivateApi")
    private static boolean sendBinderToApp(String pkg, String nonce, IBinder serviceBinder) {
        Uri uri = Uri.parse("content://" + pkg + ".shizuku");
        Bundle extras = new Bundle();
        extras.putString(EXTRA_NONCE, nonce);
        extras.putParcelable(EXTRA_BINDER, new BinderContainer(serviceBinder));

        // 优先走系统 Context 的 ContentResolver；在纯 app_process 下不可用时反射 IActivityManager.getContentProviderExternal
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                Context ctx = ShellContext.create();
                ContentResolver cr = ctx.getContentResolver();
                Bundle reply = cr.call(uri, METHOD_HANDOFF, null, extras);
                if (reply != null && reply.getBoolean("ok", false)) return true;
            } catch (Throwable t) {
                if (tryCallViaAms(pkg + ".shizuku", extras)) return true;
                Log.w(TAG, "Handoff attempt " + (attempt + 1) + " failed: " + t.getMessage());
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        return false;
    }

    @SuppressLint("PrivateApi")
    private static boolean tryCallViaAms(String authority, Bundle extras) {
        try {
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            if (am == null) return false;
            IBinder token = new android.os.Binder();
            Method getProvider = null;
            for (Method m : am.getClass().getMethods()) {
                if ("getContentProviderExternal".equals(m.getName()) && m.getParameterTypes().length == 4) {
                    getProvider = m;
                    break;
                }
            }
            if (getProvider == null) return false;
            Object holder = getProvider.invoke(am, authority, 0, token, authority);
            if (holder == null) return false;
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null) return false;
            try {
                for (Method m : provider.getClass().getMethods()) {
                    if ("call".equals(m.getName())) {
                        Class<?>[] pt = m.getParameterTypes();
                        Bundle reply = null;
                        if (pt.length == 5) {
                            // AttributionSource, authority, method, arg, extras
                            Object attr = Class.forName("android.content.AttributionSource$Builder")
                                    .getConstructor(int.class).newInstance(android.os.Process.myUid());
                            Object built = attr.getClass().getMethod("setPackageName", String.class)
                                    .invoke(attr, ShellContext.SHELL_PACKAGE);
                            Object as = built.getClass().getMethod("build").invoke(built);
                            reply = (Bundle) m.invoke(provider, as, authority, METHOD_HANDOFF, null, extras);
                        } else if (pt.length == 4) {
                            reply = (Bundle) m.invoke(provider, ShellContext.SHELL_PACKAGE, METHOD_HANDOFF, null, extras);
                        }
                        if (reply != null && reply.getBoolean("ok", false)) return true;
                    }
                }
            } finally {
                try {
                    am.getClass().getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                            .invoke(am, authority, token, 0);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
