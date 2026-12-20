package me.hyunseob.droidpod.shell;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.view.Surface;

/**
 * DroidPod 主进程与 uid 2000 Shell 助手之间的零依赖 Binder 协议。
 * 不使用 aidl 编译链，直接基于 {@link Binder} 与 {@link Parcel} 手写 Stub/Proxy。
 */
public interface ShellBridge extends IInterface {

    String DESCRIPTOR = "me.hyunseob.droidpod.shell.IShellBridge";

    /** 协议版本号：每次新增/变更事务号时递增，供主 App 识别内存中的旧版助手并提示重连。 */
    int PROTOCOL_VERSION = 2;

    int START_OK = 0;
    int START_IN_USE_ON_MAIN = 1;
    int START_NOT_FOUND = 2;
    int START_ERROR = 3;
    int START_UNRESOLVED = 5;

    int TEXT_NOT_SENT = 0;
    int TEXT_DISPATCHED = 1;
    int TEXT_UNCONFIRMED = 2;

    int CLIP_SET = 0;
    int CLIP_UNREADABLE = 1;
    int CLIP_FAILED = 2;

    int ping() throws RemoteException;

    int createDisplay(Surface surface, int width, int height, int dpi) throws RemoteException;

    void releaseDisplay(int displayId) throws RemoteException;

    int startApp(int displayId, String packageName) throws RemoteException;

    int startView(int displayId, String uri, String packageName) throws RemoteException;

    int topTaskId(int displayId) throws RemoteException;

    boolean moveTask(int taskId, int displayId) throws RemoteException;

    boolean visibleOnMainScreen(String packageName) throws RemoteException;

    int watchMainScreen(int windowMs) throws RemoteException;

    int[] mainArrivals(long sinceUptimeMs) throws RemoteException;

    boolean injectTap(int displayId, int x, int y) throws RemoteException;

    boolean injectStroke(int displayId, int[] xs, int[] ys, long[] times) throws RemoteException;

    boolean injectKey(int displayId, int keyCode) throws RemoteException;

    int injectAsciiText(int displayId, int taskId, String packageName, String text) throws RemoteException;

    boolean injectTouchEvent(int displayId, int action, long downTime, long eventTime,
                             int[] pointerIds, float[] xs, float[] ys) throws RemoteException;

    boolean setAudioMuted(String packageName, boolean muted) throws RemoteException;

    String getGlobalSetting(String key) throws RemoteException;

    boolean setGlobalSetting(String key, String value) throws RemoteException;

    int setClipText(String text) throws RemoteException;

    boolean restoreClip() throws RemoteException;

    void releaseAll() throws RemoteException;

    boolean wakeMainScreen() throws RemoteException;

    boolean isDisplayTrusted(int displayId) throws RemoteException;

    boolean rebindAccessibilityService(String componentFlat) throws RemoteException;

    byte[] captureDisplayJpeg(int displayId, int quality) throws RemoteException;

    int ACC_ENABLE_UNKNOWN_FALSE = 0;
    int ACC_ENABLE_OK = 1;
    int ACC_ENABLE_BAD_ARG = 2;
    int ACC_ENABLE_READ_FAILED = 3;
    int ACC_ENABLE_WRITE_FAILED = 4;
    int ACC_ENABLE_VERIFY_FAILED = 5;
    int ACC_ENABLE_REBIND_FAILED = 6;

    boolean enableAccessibilityService(String componentFlat) throws RemoteException;

    int enableAccessibilityServiceStatus(String componentFlat) throws RemoteException;

    // 严禁把 CLOSE_OK 设为 0：旧版助手拒绝未知事务号时 reply.readInt() 会返回默认值 0
    int CLOSE_UNKNOWN_OR_OLD_HELPER = 0;
    int CLOSE_OK = 1;
    int CLOSE_IN_USE_ON_MAIN = 2;
    int CLOSE_PROTECTED = 3;
    int CLOSE_ERROR = 4;

    int forceStopApp(String packageName) throws RemoteException;

    int CALL_TELECOM_OP_GET_APPOP = me.hyunseob.droidpod.calls.CallPolicy.TELECOM_OP_GET_APPOP;
    int CALL_TELECOM_OP_SET_APPOP = me.hyunseob.droidpod.calls.CallPolicy.TELECOM_OP_SET_APPOP;
    int CALL_TELECOM_OP_SET_COMPANION = me.hyunseob.droidpod.calls.CallPolicy.TELECOM_OP_SET_COMPANION;

    Bundle runCallTelecomOp(int op, int userId, String packageName, String arg) throws RemoteException;

    Bundle probeCallAudio(int mode) throws RemoteException;

    Bundle openCallAudio(int mode, IBinder owner) throws RemoteException;

    void stopCallAudio(IBinder owner) throws RemoteException;

    boolean flushCallAudio(IBinder owner) throws RemoteException;

    Bundle callAudioStats(IBinder owner) throws RemoteException;

    boolean wakeDisplay(int displayId) throws RemoteException;

    int protocolVersion() throws RemoteException;

    static ShellBridge asInterface(IBinder binder) {
        if (binder == null) return null;
        IInterface iin = binder.queryLocalInterface(DESCRIPTOR);
        if (iin instanceof ShellBridge) return (ShellBridge) iin;
        return new Proxy(binder);
    }

    abstract class Stub extends Binder implements ShellBridge {
        static final int TX_PING = FIRST_CALL_TRANSACTION;
        static final int TX_CREATE_DISPLAY = FIRST_CALL_TRANSACTION + 1;
        static final int TX_RELEASE_DISPLAY = FIRST_CALL_TRANSACTION + 2;
        static final int TX_START_APP = FIRST_CALL_TRANSACTION + 3;
        static final int TX_START_VIEW = FIRST_CALL_TRANSACTION + 4;
        static final int TX_TOP_TASK_ID = FIRST_CALL_TRANSACTION + 5;
        static final int TX_MOVE_TASK = FIRST_CALL_TRANSACTION + 6;
        static final int TX_VISIBLE_ON_MAIN = FIRST_CALL_TRANSACTION + 7;
        static final int TX_WATCH_MAIN = FIRST_CALL_TRANSACTION + 8;
        static final int TX_MAIN_ARRIVALS = FIRST_CALL_TRANSACTION + 9;
        static final int TX_INJECT_TAP = FIRST_CALL_TRANSACTION + 10;
        static final int TX_INJECT_STROKE = FIRST_CALL_TRANSACTION + 11;
        static final int TX_INJECT_KEY = FIRST_CALL_TRANSACTION + 12;
        static final int TX_INJECT_ASCII = FIRST_CALL_TRANSACTION + 13;
        static final int TX_INJECT_TOUCH = FIRST_CALL_TRANSACTION + 14;
        static final int TX_SET_AUDIO_MUTED = FIRST_CALL_TRANSACTION + 15;
        static final int TX_GET_GLOBAL_SETTING = FIRST_CALL_TRANSACTION + 16;
        static final int TX_SET_GLOBAL_SETTING = FIRST_CALL_TRANSACTION + 17;
        static final int TX_SET_CLIP_TEXT = FIRST_CALL_TRANSACTION + 18;
        static final int TX_RESTORE_CLIP = FIRST_CALL_TRANSACTION + 19;
        static final int TX_RELEASE_ALL = FIRST_CALL_TRANSACTION + 20;
        static final int TX_WAKE_MAIN_SCREEN = FIRST_CALL_TRANSACTION + 21;
        static final int TX_IS_DISPLAY_TRUSTED = FIRST_CALL_TRANSACTION + 22;
        static final int TX_REBIND_ACCESSIBILITY = FIRST_CALL_TRANSACTION + 23;
        static final int TX_CAPTURE_DISPLAY_JPEG = FIRST_CALL_TRANSACTION + 24;
        static final int TX_ENABLE_ACCESSIBILITY = FIRST_CALL_TRANSACTION + 25;
        static final int TX_ENABLE_ACCESSIBILITY_STATUS = FIRST_CALL_TRANSACTION + 26;
        static final int TX_FORCE_STOP_APP = FIRST_CALL_TRANSACTION + 27;
        static final int TX_CALL_TELECOM_OP = FIRST_CALL_TRANSACTION + 28;
        static final int TX_PROBE_CALL_AUDIO = FIRST_CALL_TRANSACTION + 29;
        static final int TX_OPEN_CALL_AUDIO = FIRST_CALL_TRANSACTION + 30;
        static final int TX_STOP_CALL_AUDIO = FIRST_CALL_TRANSACTION + 31;
        static final int TX_FLUSH_CALL_AUDIO = FIRST_CALL_TRANSACTION + 32;
        static final int TX_CALL_AUDIO_STATS = FIRST_CALL_TRANSACTION + 33;
        static final int TX_WAKE_DISPLAY = FIRST_CALL_TRANSACTION + 34;
        static final int TX_PROTOCOL_VERSION = FIRST_CALL_TRANSACTION + 35;
        static final int TX_MAX = TX_PROTOCOL_VERSION;

        /** Shizuku 约定的 UserService 销毁事务号（含 AIDL 偏移与原始编号）。 */
        static final int TX_DESTROY_RAW = 16777114;
        static final int TX_DESTROY_AIDL = FIRST_CALL_TRANSACTION + TX_DESTROY_RAW;

        private final int allowedUid;

        protected Stub(int allowedUid) {
            this.allowedUid = allowedUid;
            attachInterface(this, DESCRIPTOR);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        protected void checkCaller() {
            int caller = Binder.getCallingUid();
            if (caller != allowedUid && caller != Process.myUid() && caller != 2000 && caller != 0) {
                throw new SecurityException("Unauthorized binder caller uid=" + caller);
            }
        }

        protected void onDestroyRequested() {
            try {
                releaseAll();
            } catch (Throwable ignored) {
            }
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ignored) {
                }
                System.exit(0);
            }, "droidpod-shell-exit");
            t.setDaemon(true);
            t.start();
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(DESCRIPTOR);
                return true;
            }
            if (code == TX_DESTROY_AIDL || code == TX_DESTROY_RAW) {
                checkCaller();
                if (reply != null) reply.writeNoException();
                onDestroyRequested();
                return true;
            }
            if (code < TX_PING || code > TX_MAX) {
                return super.onTransact(code, data, reply, flags);
            }
            data.enforceInterface(DESCRIPTOR);
            checkCaller();

            switch (code) {
                case TX_PING: {
                    int res = ping();
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_CREATE_DISPLAY: {
                    Surface surface = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                    int width = data.readInt();
                    int height = data.readInt();
                    int dpi = data.readInt();
                    int res = createDisplay(surface, width, height, dpi);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_RELEASE_DISPLAY: {
                    int displayId = data.readInt();
                    releaseDisplay(displayId);
                    reply.writeNoException();
                    return true;
                }
                case TX_START_APP: {
                    int displayId = data.readInt();
                    String pkg = data.readString();
                    int res = startApp(displayId, pkg);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_START_VIEW: {
                    int displayId = data.readInt();
                    String uri = data.readString();
                    String pkg = data.readString();
                    int res = startView(displayId, uri, pkg);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_TOP_TASK_ID: {
                    int displayId = data.readInt();
                    int res = topTaskId(displayId);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_MOVE_TASK: {
                    int taskId = data.readInt();
                    int displayId = data.readInt();
                    boolean res = moveTask(taskId, displayId);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_VISIBLE_ON_MAIN: {
                    String pkg = data.readString();
                    boolean res = visibleOnMainScreen(pkg);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_WATCH_MAIN: {
                    int windowMs = data.readInt();
                    int res = watchMainScreen(windowMs);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_MAIN_ARRIVALS: {
                    long since = data.readLong();
                    int[] res = mainArrivals(since);
                    reply.writeNoException();
                    reply.writeIntArray(res);
                    return true;
                }
                case TX_INJECT_TAP: {
                    int displayId = data.readInt();
                    int x = data.readInt();
                    int y = data.readInt();
                    boolean res = injectTap(displayId, x, y);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_INJECT_STROKE: {
                    int displayId = data.readInt();
                    int[] xs = data.createIntArray();
                    int[] ys = data.createIntArray();
                    long[] times = data.createLongArray();
                    boolean res = injectStroke(displayId, xs, ys, times);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_INJECT_KEY: {
                    int displayId = data.readInt();
                    int keyCode = data.readInt();
                    boolean res = injectKey(displayId, keyCode);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_INJECT_ASCII: {
                    int displayId = data.readInt();
                    int taskId = data.readInt();
                    String pkg = data.readString();
                    String text = data.readString();
                    int res = injectAsciiText(displayId, taskId, pkg, text);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_INJECT_TOUCH: {
                    int displayId = data.readInt();
                    int action = data.readInt();
                    long downTime = data.readLong();
                    long eventTime = data.readLong();
                    int[] pointerIds = data.createIntArray();
                    float[] xs = data.createFloatArray();
                    float[] ys = data.createFloatArray();
                    boolean res = injectTouchEvent(displayId, action, downTime, eventTime, pointerIds, xs, ys);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_SET_AUDIO_MUTED: {
                    String pkg = data.readString();
                    boolean muted = data.readInt() != 0;
                    boolean res = setAudioMuted(pkg, muted);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_GET_GLOBAL_SETTING: {
                    String key = data.readString();
                    String res = getGlobalSetting(key);
                    reply.writeNoException();
                    reply.writeString(res);
                    return true;
                }
                case TX_SET_GLOBAL_SETTING: {
                    String key = data.readString();
                    String val = data.readString();
                    boolean res = setGlobalSetting(key, val);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_SET_CLIP_TEXT: {
                    String text = data.readString();
                    int res = setClipText(text);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_RESTORE_CLIP: {
                    boolean res = restoreClip();
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_RELEASE_ALL: {
                    releaseAll();
                    reply.writeNoException();
                    return true;
                }
                case TX_WAKE_MAIN_SCREEN: {
                    boolean res = wakeMainScreen();
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_IS_DISPLAY_TRUSTED: {
                    int displayId = data.readInt();
                    boolean res = isDisplayTrusted(displayId);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_REBIND_ACCESSIBILITY: {
                    String componentFlat = data.readString();
                    boolean res = rebindAccessibilityService(componentFlat);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_CAPTURE_DISPLAY_JPEG: {
                    int displayId = data.readInt();
                    int quality = data.readInt();
                    byte[] res = captureDisplayJpeg(displayId, quality);
                    reply.writeNoException();
                    reply.writeByteArray(res);
                    return true;
                }
                case TX_ENABLE_ACCESSIBILITY: {
                    String componentFlat = data.readString();
                    boolean res = enableAccessibilityService(componentFlat);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_ENABLE_ACCESSIBILITY_STATUS: {
                    String componentFlat = data.readString();
                    int res = enableAccessibilityServiceStatus(componentFlat);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_FORCE_STOP_APP: {
                    String packageName = data.readString();
                    int res = forceStopApp(packageName);
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                case TX_CALL_TELECOM_OP: {
                    int op = data.readInt();
                    int userId = data.readInt();
                    String pkg = data.readString();
                    String arg = data.readString();
                    Bundle res = runCallTelecomOp(op, userId, pkg, arg);
                    reply.writeNoException();
                    reply.writeBundle(res);
                    return true;
                }
                case TX_PROBE_CALL_AUDIO: {
                    int mode = data.readInt();
                    Bundle res = probeCallAudio(mode);
                    reply.writeNoException();
                    reply.writeBundle(res);
                    return true;
                }
                case TX_OPEN_CALL_AUDIO: {
                    int mode = data.readInt();
                    IBinder owner = data.readStrongBinder();
                    Bundle res = openCallAudio(mode, owner);
                    reply.writeNoException();
                    reply.writeBundle(res);
                    return true;
                }
                case TX_STOP_CALL_AUDIO: {
                    IBinder owner = data.readStrongBinder();
                    stopCallAudio(owner);
                    reply.writeNoException();
                    return true;
                }
                case TX_FLUSH_CALL_AUDIO: {
                    IBinder owner = data.readStrongBinder();
                    boolean res = flushCallAudio(owner);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_CALL_AUDIO_STATS: {
                    IBinder owner = data.readStrongBinder();
                    Bundle res = callAudioStats(owner);
                    reply.writeNoException();
                    reply.writeBundle(res);
                    return true;
                }
                case TX_WAKE_DISPLAY: {
                    int displayId = data.readInt();
                    boolean res = wakeDisplay(displayId);
                    reply.writeNoException();
                    reply.writeInt(res ? 1 : 0);
                    return true;
                }
                case TX_PROTOCOL_VERSION: {
                    int res = protocolVersion();
                    reply.writeNoException();
                    reply.writeInt(res);
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }

    final class Proxy implements ShellBridge {
        private final IBinder remote;

        Proxy(IBinder remote) {
            this.remote = remote;
        }

        @Override
        public IBinder asBinder() {
            return remote;
        }

        @Override
        public int ping() throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                remote.transact(Stub.TX_PING, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int createDisplay(Surface surface, int width, int height, int dpi) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                if (surface != null) {
                    data.writeInt(1);
                    surface.writeToParcel(data, 0);
                } else {
                    data.writeInt(0);
                }
                data.writeInt(width);
                data.writeInt(height);
                data.writeInt(dpi);
                remote.transact(Stub.TX_CREATE_DISPLAY, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public void releaseDisplay(int displayId) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                remote.transact(Stub.TX_RELEASE_DISPLAY, data, reply, 0);
                reply.readException();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int startApp(int displayId, String packageName) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                data.writeString(packageName);
                remote.transact(Stub.TX_START_APP, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int startView(int displayId, String uri, String packageName) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                data.writeString(uri);
                data.writeString(packageName);
                remote.transact(Stub.TX_START_VIEW, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int topTaskId(int displayId) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                remote.transact(Stub.TX_TOP_TASK_ID, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean moveTask(int taskId, int displayId) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(taskId);
                data.writeInt(displayId);
                remote.transact(Stub.TX_MOVE_TASK, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean visibleOnMainScreen(String packageName) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(packageName);
                remote.transact(Stub.TX_VISIBLE_ON_MAIN, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int watchMainScreen(int windowMs) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(windowMs);
                remote.transact(Stub.TX_WATCH_MAIN, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int[] mainArrivals(long sinceUptimeMs) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeLong(sinceUptimeMs);
                remote.transact(Stub.TX_MAIN_ARRIVALS, data, reply, 0);
                reply.readException();
                return reply.createIntArray();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean injectTap(int displayId, int x, int y) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                data.writeInt(x);
                data.writeInt(y);
                remote.transact(Stub.TX_INJECT_TAP, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean injectStroke(int displayId, int[] xs, int[] ys, long[] times) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                data.writeIntArray(xs);
                data.writeIntArray(ys);
                data.writeLongArray(times);
                remote.transact(Stub.TX_INJECT_STROKE, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean injectKey(int displayId, int keyCode) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                data.writeInt(keyCode);
                remote.transact(Stub.TX_INJECT_KEY, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int injectAsciiText(int displayId, int taskId, String packageName, String text) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                data.writeInt(taskId);
                data.writeString(packageName);
                data.writeString(text);
                remote.transact(Stub.TX_INJECT_ASCII, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean injectTouchEvent(int displayId, int action, long downTime, long eventTime,
                                        int[] pointerIds, float[] xs, float[] ys) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                data.writeInt(action);
                data.writeLong(downTime);
                data.writeLong(eventTime);
                data.writeIntArray(pointerIds);
                data.writeFloatArray(xs);
                data.writeFloatArray(ys);
                remote.transact(Stub.TX_INJECT_TOUCH, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean setAudioMuted(String packageName, boolean muted) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(packageName);
                data.writeInt(muted ? 1 : 0);
                remote.transact(Stub.TX_SET_AUDIO_MUTED, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public String getGlobalSetting(String key) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(key);
                remote.transact(Stub.TX_GET_GLOBAL_SETTING, data, reply, 0);
                reply.readException();
                return reply.readString();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean setGlobalSetting(String key, String value) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(key);
                data.writeString(value);
                remote.transact(Stub.TX_SET_GLOBAL_SETTING, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int setClipText(String text) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(text);
                remote.transact(Stub.TX_SET_CLIP_TEXT, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean restoreClip() throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                remote.transact(Stub.TX_RESTORE_CLIP, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public void releaseAll() throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                remote.transact(Stub.TX_RELEASE_ALL, data, reply, 0);
                reply.readException();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean wakeMainScreen() throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                remote.transact(Stub.TX_WAKE_MAIN_SCREEN, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean isDisplayTrusted(int displayId) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                remote.transact(Stub.TX_IS_DISPLAY_TRUSTED, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean rebindAccessibilityService(String componentFlat) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(componentFlat);
                remote.transact(Stub.TX_REBIND_ACCESSIBILITY, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public byte[] captureDisplayJpeg(int displayId, int quality) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                data.writeInt(quality);
                remote.transact(Stub.TX_CAPTURE_DISPLAY_JPEG, data, reply, 0);
                reply.readException();
                return reply.createByteArray();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean enableAccessibilityService(String componentFlat) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(componentFlat);
                remote.transact(Stub.TX_ENABLE_ACCESSIBILITY, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int enableAccessibilityServiceStatus(String componentFlat) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(componentFlat);
                remote.transact(Stub.TX_ENABLE_ACCESSIBILITY_STATUS, data, reply, 0);
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int forceStopApp(String packageName) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(packageName);
                boolean ok = remote.transact(Stub.TX_FORCE_STOP_APP, data, reply, 0);
                if (!ok) return CLOSE_UNKNOWN_OR_OLD_HELPER;
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public Bundle runCallTelecomOp(int op, int userId, String packageName, String arg) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(op);
                data.writeInt(userId);
                data.writeString(packageName);
                data.writeString(arg);
                boolean ok = remote.transact(Stub.TX_CALL_TELECOM_OP, data, reply, 0);
                if (!ok) {
                    Bundle old = new Bundle();
                    old.putInt("exitCode", -2);
                    old.putBoolean("old_helper", true);
                    old.putString("output", "old_helper");
                    return old;
                }
                reply.readException();
                return reply.readBundle(getClass().getClassLoader());
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public Bundle probeCallAudio(int mode) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(mode);
                boolean ok = remote.transact(Stub.TX_PROBE_CALL_AUDIO, data, reply, 0);
                if (!ok) {
                    Bundle old = new Bundle();
                    old.putBoolean("ready", false);
                    old.putBoolean("old_helper", true);
                    old.putString("reason", "old_helper");
                    return old;
                }
                reply.readException();
                return reply.readBundle(getClass().getClassLoader());
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public Bundle openCallAudio(int mode, IBinder owner) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(mode);
                data.writeStrongBinder(owner);
                boolean ok = remote.transact(Stub.TX_OPEN_CALL_AUDIO, data, reply, 0);
                if (!ok) {
                    Bundle old = new Bundle();
                    old.putBoolean("ready", false);
                    old.putBoolean("old_helper", true);
                    old.putString("reason", "old_helper");
                    return old;
                }
                reply.readException();
                return reply.readBundle(getClass().getClassLoader());
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public void stopCallAudio(IBinder owner) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeStrongBinder(owner);
                boolean ok = remote.transact(Stub.TX_STOP_CALL_AUDIO, data, reply, 0);
                if (!ok) return;
                reply.readException();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean flushCallAudio(IBinder owner) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeStrongBinder(owner);
                boolean ok = remote.transact(Stub.TX_FLUSH_CALL_AUDIO, data, reply, 0);
                if (!ok) return false;
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public Bundle callAudioStats(IBinder owner) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeStrongBinder(owner);
                boolean ok = remote.transact(Stub.TX_CALL_AUDIO_STATS, data, reply, 0);
                if (!ok) {
                    Bundle old = new Bundle();
                    old.putBoolean("old_helper", true);
                    return old;
                }
                reply.readException();
                return reply.readBundle(getClass().getClassLoader());
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean wakeDisplay(int displayId) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(displayId);
                boolean ok = remote.transact(Stub.TX_WAKE_DISPLAY, data, reply, 0);
                if (!ok) return false;
                reply.readException();
                return reply.readInt() != 0;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        @Override
        public int protocolVersion() throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                boolean ok = remote.transact(Stub.TX_PROTOCOL_VERSION, data, reply, 0);
                // 旧版助手不识别新事务号时返回 1（兼容降级，不抛异常）
                if (!ok) return 1;
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
    }
}
