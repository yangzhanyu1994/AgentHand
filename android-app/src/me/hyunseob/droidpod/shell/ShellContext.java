package me.hyunseob.droidpod.shell;

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Process;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Shell / Root 助手进程内的系统上下文包装。
 * 系统服务会校验调用包名是否归属于当前进程 uid，因此以 shell 身份对外声明为 {@code com.android.shell}。
 */
public final class ShellContext extends ContextWrapper {

    public static final String SHELL_PACKAGE = "com.android.shell";
    public static final int SHELL_UID = 2000;

    private final int myUid;

    private ShellContext(Context base, int myUid) {
        super(base);
        this.myUid = myUid;
    }

    @Override
    public String getPackageName() {
        return myUid == SHELL_UID || myUid == 0 ? SHELL_PACKAGE : super.getPackageName();
    }

    @Override
    public String getOpPackageName() {
        return myUid == SHELL_UID || myUid == 0 ? SHELL_PACKAGE : super.getOpPackageName();
    }

    @Override
    public AttributionSource getAttributionSource() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new AttributionSource.Builder(myUid).setPackageName(getPackageName()).build();
        }
        return super.getAttributionSource();
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
    public static Context create() {
        int uid = Process.myUid();
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method currentMethod = at.getMethod("currentActivityThread");
            Object thread = currentMethod.invoke(null);
            if (thread == null) {
                thread = newActivityThread(at);
            }
            Context system = (Context) at.getDeclaredMethod("getSystemContext").invoke(thread);
            ShellContext ctx = new ShellContext(system, uid);
            Field initApp = at.getDeclaredField("mInitialApplication");
            initApp.setAccessible(true);
            if (initApp.get(thread) == null) {
                try {
                    Application app = Instrumentation.newApplication(Application.class, ctx);
                    initApp.set(thread, app);
                } catch (Throwable ignored) {
                }
            }
            return ctx;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to create ShellContext", t);
        }
    }

    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi"})
    private static Object newActivityThread(Class<?> at) throws Exception {
        Constructor<?> ctor = at.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object thread = ctor.newInstance();
        Field sCurrent = at.getDeclaredField("sCurrentActivityThread");
        sCurrent.setAccessible(true);
        sCurrent.set(null, thread);
        Field mSystemThread = at.getDeclaredField("mSystemThread");
        mSystemThread.setAccessible(true);
        mSystemThread.setBoolean(thread, true);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                Class<?> cc = Class.forName("android.app.ConfigurationController");
                Class<?> internal = Class.forName("android.app.ActivityThreadInternal");
                Object controller = cc.getDeclaredConstructor(internal).newInstance(thread);
                Field mCc = at.getDeclaredField("mConfigurationController");
                mCc.setAccessible(true);
                mCc.set(thread, controller);
            } catch (Throwable ignored) {
            }
        }

        try {
            Class<?> abd = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> abdCtor = abd.getDeclaredConstructor();
            abdCtor.setAccessible(true);
            Object data = abdCtor.newInstance();
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = SHELL_PACKAGE;
            Field appInfo = abd.getDeclaredField("appInfo");
            appInfo.setAccessible(true);
            appInfo.set(data, ai);
            Field mBound = at.getDeclaredField("mBoundApplication");
            mBound.setAccessible(true);
            mBound.set(thread, data);
        } catch (Throwable ignored) {
        }
        return thread;
    }
}
