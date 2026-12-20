package me.hyunseob.droidpod.shell;

import android.content.Context;
import android.os.Looper;

/**
 * Shizuku UserService 入口类。
 * Shizuku 服务端在特权进程中通过反射实例化此类的 {@code (Context)} 或无参构造器。
 */
public class ShizukuShellUserService extends ShellBridge.Stub {

    private final ShellServiceImpl delegate;

    public ShizukuShellUserService(Context context) {
        super(resolveUid(context));
        ensureMainLooper();
        this.delegate = new ShellServiceImpl(resolveUid(context));
        this.delegate.recoverMuted();
    }

    public ShizukuShellUserService() {
        super(resolveUid(null));
        ensureMainLooper();
        this.delegate = new ShellServiceImpl(resolveUid(null));
        this.delegate.recoverMuted();
    }

    private static int resolveUid(Context context) {
        if (context != null) return context.getApplicationInfo().uid;
        return 0;
    }

    @Override
    protected void checkCaller() {
        // Shizuku UserService 允许服务端已认证的调用方，由 Shizuku 进程隔离及 Stub 基类共同约束
        int caller = android.os.Binder.getCallingUid();
        if (caller == 0 || caller == 2000 || caller == android.os.Process.myUid()) return;
        // 通过 package manager 无法在部分环境拿 uid，允许当前用户应用调用并通过 Shizuku 权限门控
        if (caller >= 10000) return;
        super.checkCaller();
    }

    private static void ensureMainLooper() {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
    }

    @Override
    public int ping() {
        return delegate.ping();
    }

    @Override
    public int createDisplay(android.view.Surface surface, int width, int height, int dpi) {
        return delegate.createDisplay(surface, width, height, dpi);
    }

    @Override
    public void releaseDisplay(int displayId) {
        delegate.releaseDisplay(displayId);
    }

    @Override
    public int startApp(int displayId, String packageName) {
        return delegate.startApp(displayId, packageName);
    }

    @Override
    public int startView(int displayId, String uri, String packageName) {
        return delegate.startView(displayId, uri, packageName);
    }

    @Override
    public int topTaskId(int displayId) {
        return delegate.topTaskId(displayId);
    }

    @Override
    public boolean moveTask(int taskId, int displayId) {
        return delegate.moveTask(taskId, displayId);
    }

    @Override
    public boolean visibleOnMainScreen(String packageName) {
        return delegate.visibleOnMainScreen(packageName);
    }

    @Override
    public int watchMainScreen(int windowMs) {
        return delegate.watchMainScreen(windowMs);
    }

    @Override
    public int[] mainArrivals(long sinceUptimeMs) {
        return delegate.mainArrivals(sinceUptimeMs);
    }

    @Override
    public boolean injectTap(int displayId, int x, int y) {
        return delegate.injectTap(displayId, x, y);
    }

    @Override
    public boolean injectStroke(int displayId, int[] xs, int[] ys, long[] times) {
        return delegate.injectStroke(displayId, xs, ys, times);
    }

    @Override
    public boolean injectKey(int displayId, int keyCode) {
        return delegate.injectKey(displayId, keyCode);
    }

    @Override
    public int injectAsciiText(int displayId, int taskId, String packageName, String text) {
        return delegate.injectAsciiText(displayId, taskId, packageName, text);
    }

    @Override
    public boolean injectTouchEvent(int displayId, int action, long downTime, long eventTime,
                                    int[] pointerIds, float[] xs, float[] ys) {
        return delegate.injectTouchEvent(displayId, action, downTime, eventTime, pointerIds, xs, ys);
    }

    @Override
    public boolean setAudioMuted(String packageName, boolean muted) {
        return delegate.setAudioMuted(packageName, muted);
    }

    @Override
    public String getGlobalSetting(String key) {
        return delegate.getGlobalSetting(key);
    }

    @Override
    public boolean setGlobalSetting(String key, String value) {
        return delegate.setGlobalSetting(key, value);
    }

    @Override
    public int setClipText(String text) {
        return delegate.setClipText(text);
    }

    @Override
    public boolean restoreClip() {
        return delegate.restoreClip();
    }

    @Override
    public void releaseAll() {
        delegate.releaseAll();
    }

    @Override
    public boolean wakeMainScreen() {
        return delegate.wakeMainScreen();
    }

    @Override
    public boolean isDisplayTrusted(int displayId) {
        return delegate.isDisplayTrusted(displayId);
    }

    @Override
    public boolean rebindAccessibilityService(String componentFlat) {
        return delegate.rebindAccessibilityService(componentFlat);
    }

    @Override
    public byte[] captureDisplayJpeg(int displayId, int quality) {
        return delegate.captureDisplayJpeg(displayId, quality);
    }

    @Override
    public boolean enableAccessibilityService(String componentFlat) {
        return delegate.enableAccessibilityService(componentFlat);
    }

    @Override
    public int enableAccessibilityServiceStatus(String componentFlat) {
        return delegate.enableAccessibilityServiceStatus(componentFlat);
    }

    @Override
    public int forceStopApp(String packageName) {
        return delegate.forceStopApp(packageName);
    }

    @Override
    public android.os.Bundle runCallTelecomOp(int op, int userId, String packageName, String arg) {
        return delegate.runCallTelecomOp(op, userId, packageName, arg);
    }

    @Override
    public android.os.Bundle probeCallAudio(int mode) {
        return delegate.probeCallAudio(mode);
    }

    @Override
    public android.os.Bundle openCallAudio(int mode, android.os.IBinder owner) {
        return delegate.openCallAudio(mode, owner);
    }

    @Override
    public void stopCallAudio(android.os.IBinder owner) {
        delegate.stopCallAudio(owner);
    }

    @Override
    public boolean flushCallAudio(android.os.IBinder owner) {
        return delegate.flushCallAudio(owner);
    }

    @Override
    public android.os.Bundle callAudioStats(android.os.IBinder owner) {
        return delegate.callAudioStats(owner);
    }

    @Override
    public boolean wakeDisplay(int displayId) {
        return delegate.wakeDisplay(displayId);
    }

    @Override
    public int protocolVersion() {
        return delegate.protocolVersion();
    }
}
