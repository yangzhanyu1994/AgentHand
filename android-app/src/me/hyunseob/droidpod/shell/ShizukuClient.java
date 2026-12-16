package me.hyunseob.droidpod.shell;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * 零依赖 Shizuku Binder 客户端。
 * 无需引入 Shizuku AAR/Maven 依赖，直接按官方 AIDL 事务号与 {@code moe.shizuku.server.IShizukuService} 握手。
 */
public final class ShizukuClient {

    private static final String TAG = "DroidPodShizuku";
    public static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String SERVICE_TAG = "agenthand_shell";

    private static final String DESC_SERVICE = "moe.shizuku.server.IShizukuService";
    private static final String DESC_APP = "moe.shizuku.server.IShizukuApplication";
    private static final String DESC_CONN = "moe.shizuku.server.IShizukuServiceConnection";

    // IShizukuService 事务号（IBinder.FIRST_CALL_TRANSACTION + AIDL 编号）
    private static final int TX_GET_VERSION = IBinder.FIRST_CALL_TRANSACTION + 2;
    private static final int TX_GET_UID = IBinder.FIRST_CALL_TRANSACTION + 3;
    private static final int TX_ADD_USER_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 11;
    private static final int TX_REMOVE_USER_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 12;
    private static final int TX_REQUEST_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 14;
    private static final int TX_CHECK_SELF_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 15;
    private static final int TX_ATTACH_APP_V11 = 14;
    private static final int TX_ATTACH_APP_V13 = IBinder.FIRST_CALL_TRANSACTION + 17;

    // IShizukuApplication 事务号
    private static final int TX_APP_BIND_APPLICATION = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final int TX_APP_DISPATCH_PERM = IBinder.FIRST_CALL_TRANSACTION + 2;

    // IShizukuServiceConnection 事务号（AIDL 未写显式编号，从 FIRST_CALL_TRANSACTION+0 起算）
    private static final int TX_CONN_CONNECTED = IBinder.FIRST_CALL_TRANSACTION;
    private static final int TX_CONN_DIED = IBinder.FIRST_CALL_TRANSACTION + 1;

    // ShizukuApiConstants Bundle 键名
    private static final int SERVER_VERSION = 13;
    private static final String ATTACH_API_VERSION = "shizuku:attach-api-version";
    private static final String ATTACH_PACKAGE_NAME = "shizuku:attach-package-name";
    private static final String BIND_SERVER_VERSION = "shizuku:attach-reply-version";
    private static final String BIND_SERVER_UID = "shizuku:attach-reply-uid";
    private static final String BIND_PERMISSION_GRANTED = "shizuku:attach-reply-permission-granted";
    private static final String REQUEST_PERMISSION_ALLOWED = "shizuku:request-permission-reply-allowed";

    private static final String ARG_TAG = "shizuku:user-service-arg-tag";
    private static final String ARG_COMPONENT = "shizuku:user-service-arg-component";
    private static final String ARG_DEBUGGABLE = "shizuku:user-service-arg-debuggable";
    private static final String ARG_VERSION_CODE = "shizuku:user-service-arg-version-code";
    private static final String ARG_PROCESS_NAME = "shizuku:user-service-arg-process-name";
    private static final String ARG_DAEMON = "shizuku:user-service-arg-daemon";
    private static final String ARG_USE_32BIT = "shizuku:user-service-arg-use-32-bit-app-process";
    private static final String ARG_REMOVE = "shizuku:user-service-remove";

    public interface Listener {
        void onShizukuStateChanged();

        void onUserServiceConnected(IBinder serviceBinder);

        void onUserServiceDied();
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile IBinder serverBinder;
    private volatile int serverUid = -1;
    private volatile int serverVersion = -1;
    private volatile boolean permissionGranted = false;
    private volatile boolean attached = false;
    private volatile Listener listener;
    private volatile IBinder activeConnBinder;
    private volatile int appVersionCode = 1;
    private volatile String appPackageName = "";

    private final IBinder.DeathRecipient serverDeathRecipient = () -> {
        serverBinder = null;
        attached = false;
        permissionGranted = false;
        serverUid = -1;
        serverVersion = -1;
        notifyState();
    };

    private final Binder appCallback = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(DESC_APP);
                return true;
            }
            if (code == TX_APP_BIND_APPLICATION) {
                data.enforceInterface(DESC_APP);
                Bundle b = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : new Bundle();
                serverUid = b.getInt(BIND_SERVER_UID, -1);
                serverVersion = b.getInt(BIND_SERVER_VERSION, -1);
                permissionGranted = b.getBoolean(BIND_PERMISSION_GRANTED, false);
                attached = true;
                Log.i(TAG, "Shizuku attached: uid=" + serverUid + " ver=" + serverVersion + " granted=" + permissionGranted);
                notifyState();
                return true;
            }
            if (code == TX_APP_DISPATCH_PERM) {
                data.enforceInterface(DESC_APP);
                data.readInt(); // requestCode
                Bundle b = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : new Bundle();
                permissionGranted = b.getBoolean(REQUEST_PERMISSION_ALLOWED, false);
                Log.i(TAG, "Shizuku permission result: granted=" + permissionGranted);
                notifyState();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isInstalled(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.getPackageManager().getPackageInfo(SHIZUKU_PACKAGE, PackageManager.PackageInfoFlags.of(0));
            } else {
                ctx.getPackageManager().getPackageInfo(SHIZUKU_PACKAGE, 0);
            }
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    public boolean isRunning() {
        IBinder b = serverBinder;
        return b != null && b.pingBinder();
    }

    public boolean isPermissionGranted() {
        if (permissionGranted) return true;
        IBinder b = serverBinder;
        if (b == null || !b.pingBinder()) return false;
        try {
            boolean ok = queryBool(b, TX_CHECK_SELF_PERMISSION);
            permissionGranted = ok;
            return ok;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public int getServerUid() {
        if (serverUid >= 0) return serverUid;
        IBinder b = serverBinder;
        if (b == null || !b.pingBinder()) return -1;
        try {
            serverUid = queryInt(b, TX_GET_UID);
        } catch (Throwable ignored) {
        }
        return serverUid;
    }

    public synchronized void onBinderReceived(IBinder newBinder, Context ctx) {
        if (newBinder == null || newBinder == serverBinder) return;
        if (serverBinder != null) {
            try {
                serverBinder.unlinkToDeath(serverDeathRecipient, 0);
            } catch (Throwable ignored) {
            }
        }
        serverBinder = newBinder;
        appPackageName = ctx.getPackageName();
        try {
            appVersionCode = (int) ctx.getPackageManager().getPackageInfo(appPackageName, 0).getLongVersionCode();
        } catch (Throwable ignored) {
            appVersionCode = 1;
        }
        try {
            newBinder.linkToDeath(serverDeathRecipient, 0);
        } catch (Throwable ignored) {
        }
        attachApplication(newBinder, appPackageName);
    }

    private void attachApplication(IBinder binder, String pkg) {
        try {
            if (!attachV13(binder, pkg)) {
                attachV11(binder, pkg);
            }
        } catch (Throwable t) {
            Log.w(TAG, "attachApplication failed", t);
        }
    }

    private boolean attachV13(IBinder binder, String pkg) throws RemoteException {
        Bundle args = new Bundle();
        args.putInt(ATTACH_API_VERSION, SERVER_VERSION);
        args.putString(ATTACH_PACKAGE_NAME, pkg);
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            data.writeStrongBinder(appCallback);
            data.writeInt(1);
            args.writeToParcel(data, 0);
            boolean ok = binder.transact(TX_ATTACH_APP_V13, data, reply, 0);
            reply.readException();
            return ok;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean attachV11(IBinder binder, String pkg) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            data.writeStrongBinder(appCallback);
            data.writeString(pkg);
            boolean ok = binder.transact(TX_ATTACH_APP_V11, data, reply, 0);
            reply.readException();
            return ok;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public boolean requestPermission(int requestCode) {
        IBinder b = serverBinder;
        if (b == null || !b.pingBinder()) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            data.writeInt(requestCode);
            b.transact(TX_REQUEST_PERMISSION, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "requestPermission failed", t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public boolean openShizukuApp(Context ctx) {
        Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(SHIZUKU_PACKAGE);
        if (launch == null) return false;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(launch);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public synchronized boolean bindUserService(Context ctx) {
        IBinder b = serverBinder;
        if (b == null || !b.pingBinder() || !isPermissionGranted()) return false;
        String pkg = appPackageName.isEmpty() ? ctx.getPackageName() : appPackageName;
        ComponentName cmp = new ComponentName(pkg, ShizukuShellUserService.class.getName());
        Bundle args = new Bundle();
        args.putParcelable(ARG_COMPONENT, cmp);
        args.putBoolean(ARG_DEBUGGABLE, false);
        args.putInt(ARG_VERSION_CODE, appVersionCode);
        args.putBoolean(ARG_DAEMON, false);
        args.putBoolean(ARG_USE_32BIT, false);
        args.putString(ARG_PROCESS_NAME, "shizuku");
        args.putString(ARG_TAG, SERVICE_TAG);

        IBinder conn = new Binder() {
            private IBinder boundService;

            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) {
                    if (reply != null) reply.writeString(DESC_CONN);
                    return true;
                }
                if (code == TX_CONN_CONNECTED) {
                    data.enforceInterface(DESC_CONN);
                    IBinder svc = data.readStrongBinder();
                    this.boundService = svc;
                    if (svc != null) {
                        try {
                            svc.linkToDeath(() -> {
                                boundService = null;
                                Listener l = listener;
                                if (l != null) l.onUserServiceDied();
                            }, 0);
                        } catch (Throwable ignored) {
                        }
                        Listener l = listener;
                        if (l != null) l.onUserServiceConnected(svc);
                    }
                    return true;
                }
                if (code == TX_CONN_DIED) {
                    data.enforceInterface(DESC_CONN);
                    this.boundService = null;
                    Listener l = listener;
                    if (l != null) l.onUserServiceDied();
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
        };
        activeConnBinder = conn;

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            data.writeStrongBinder(conn);
            data.writeInt(1);
            args.writeToParcel(data, 0);
            b.transact(TX_ADD_USER_SERVICE, data, reply, 0);
            reply.readException();
            reply.readInt();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "bindUserService failed", t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public synchronized void unbindUserService(Context ctx, boolean remove) {
        IBinder b = serverBinder;
        if (b == null || !b.pingBinder()) return;
        String pkg = appPackageName.isEmpty() ? ctx.getPackageName() : appPackageName;
        ComponentName cmp = new ComponentName(pkg, ShizukuShellUserService.class.getName());
        Bundle args = new Bundle();
        args.putParcelable(ARG_COMPONENT, cmp);
        args.putString(ARG_TAG, SERVICE_TAG);
        args.putBoolean(ARG_REMOVE, remove);
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            data.writeStrongBinder(remove ? null : activeConnBinder);
            data.writeInt(1);
            args.writeToParcel(data, 0);
            b.transact(TX_REMOVE_USER_SERVICE, data, reply, 0);
            reply.readException();
        } catch (Throwable t) {
            Log.w(TAG, "unbindUserService failed", t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void notifyState() {
        Listener l = listener;
        if (l != null) {
            mainHandler.post(l::onShizukuStateChanged);
        }
    }

    private static boolean queryBool(IBinder b, int tx) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            b.transact(tx, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static int queryInt(IBinder b, int tx) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            b.transact(tx, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
