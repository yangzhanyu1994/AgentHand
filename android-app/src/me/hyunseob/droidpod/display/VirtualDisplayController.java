package me.hyunseob.droidpod.display;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import me.hyunseob.droidpod.shell.ShellBridge;
import me.hyunseob.droidpod.shell.ShellManager;
import me.hyunseob.droidpod.shell.ShellPolicy;

/**
 * 管理后台虚拟屏及其 {@link ImageReader} 帧管线：
 * - 懒创建虚拟屏（短边缩放至 720px 以兼顾渲染与截屏编码速度）；
 * - 普通状态下限速 <=10fps 生成缩略帧推给 {@link PipOverlay}；
 * - 手动接管时升至 <=30fps / 720px；
 * - 截屏 RPC 直接读取最新内存帧（<20ms，无系统 1 秒限频）；
 * - 空闲超时自动销毁并恢复系统动画与音频静音。
 */
public final class VirtualDisplayController {

    private static final String TAG = "DroidPodVDisplay";
    private static final int TARGET_SHORT_SIDE = 720;
    private static final int MIN_SHORT_SIDE = 480;
    private static final int PREVIEW_SHORT_SIDE = 360;
    private static final int INTERACTIVE_SHORT_SIDE = 720;
    private static final long NORMAL_INTERVAL_MS = 100L;
    private static final long INTERACTIVE_INTERVAL_MS = 33L;
    private static final long RELEASE_GRACE_AFTER_HIDE_MS = ShellPolicy.VIRTUAL_DISPLAY_IDLE_RELEASE_GRACE_MS;
    private static final long MAX_TRACKED_GAP_MS = 60_000L;
    private static final long CPU_WAKE_LOCK_TIMEOUT_MS = 180_000L;

    public interface FrameListener {
        void onPreviewFrame(Bitmap preview, int logicalWidth, int logicalHeight);

        void onPipIdleHide();

        void onTaskCompleted();

        void onDisplayReleased();
    }

    private static final VirtualDisplayController INSTANCE = new VirtualDisplayController();

    public static VirtualDisplayController get() {
        return INSTANCE;
    }

    private final Object lifecycleLock = new Object();
    private final Object frameLock = new Object();
    private final Object idleTimerLock = new Object();
    private final Object wakeLockSync = new Object();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-vdisplay-bg");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService idleExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "droidpod-vdisplay-idle");
        t.setDaemon(true);
        return t;
    });

    private DisplayManager displayManager;
    private HandlerThread readerThread;
    private Handler readerHandler;
    private ImageReader reader;

    private volatile int displayId = -1;
    private IBinder ownerBinder;
    private int bufferWidth;
    private int bufferHeight;
    private int bufferDpi;

    private Bitmap fullFrame;
    private boolean hasFrame;
    private boolean hasNonBlackFrame;
    private int frameRotation = Surface.ROTATION_0;
    private long frameTimestampNanos;
    private int[] latestLuma;
    private long lastProcessedAt;
    private boolean framePending;
    private int consecutiveStuckInputs;
    private long lastNonBlackFrameUptimeMs;

    private static final long RECOVERABLE_PACKAGE_TTL_MS = 5 * 60_000L;
    private static final long SESSION_OPENED_TTL_MS = 10 * 60_000L;

    private volatile boolean interactiveQuality;
    private volatile boolean manualTakeover;
    private volatile boolean pipExpanded;
    private volatile boolean pipAllowed;
    private volatile boolean displayTrusted;
    private volatile String activeCallerName = "";
    private volatile String activePackage = "";
    private volatile String lastAppPackage = "";
    private volatile long lastRebuildAtMs = 0L;
    private volatile int rebuildCount = 0;
    private volatile String lastRebuildReason = "";
    private volatile long lastAppPackageAtUptimeMs;
    private volatile String activeStepText = "";
    private volatile FrameListener frameListener;
    private ScheduledFuture<?> pipHideFuture;
    private ScheduledFuture<?> idleFuture;
    private PowerManager.WakeLock cpuWakeLock;
    private PowerManager.WakeLock screenDimWakeLock;
    private Context appContext;
    private int inFlightActions;
    private long lastActionEndUptimeMs;
    private final long[] recentGaps = new long[3];
    private int recentGapIdx;
    private int recentGapCount;

    private final Set<String> mutedPackages = new HashSet<>();
    private final Set<String> userUnmutedPackages = new HashSet<>();
    private final LinkedHashMap<String, Long> sessionOpenedPackages = new LinkedHashMap<>();

    private final Runnable processRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (frameLock) {
                framePending = false;
                lastProcessedAt = SystemClock.uptimeMillis();
            }
            processLatestImage();
        }
    };

    private VirtualDisplayController() {
    }

    public void setFrameListener(FrameListener listener) {
        this.frameListener = listener;
    }

    public boolean isActive() {
        return displayId > Display.DEFAULT_DISPLAY;
    }

    public int getDisplayId() {
        return displayId;
    }

    public boolean isDisplayTrusted() {
        return displayTrusted;
    }

    public String getActiveCallerName() {
        return activeCallerName;
    }

    public void setActiveCallerName(String callerName) {
        this.activeCallerName = callerName == null ? "" : callerName;
    }

    public String getActivePackage() {
        return activePackage;
    }

    public void setActivePackage(String pkg) {
        String next = pkg == null ? "" : pkg.trim();
        Context ctx = appContext;
        String selfPkg = ctx != null ? ctx.getPackageName() : "";
        // no_active_window 或系统遮罩瞬态下绝不覆盖已有业务包名记忆，保证冻结重建能自动拉回原应用
        if (!ShellPolicy.isRecoverableAppPackage(next, selfPkg)) {
            return;
        }
        synchronized (this) {
            if (!next.equals(this.activePackage)) {
                consecutiveStuckInputs = 0;
            }
        }
        this.activePackage = next;
        this.lastAppPackage = next;
        this.lastAppPackageAtUptimeMs = SystemClock.uptimeMillis();
        recordSessionOpenedPackage(next);
    }

    /** 记录近期在后台虚拟屏会话中打开过的业务包名，供任务结束一键清理（不受释放虚拟屏影响）。 */
    public void recordSessionOpenedPackage(String pkg) {
        String next = pkg == null ? "" : pkg.trim();
        Context ctx = appContext;
        String selfPkg = ctx != null ? ctx.getPackageName() : "";
        if (!ShellPolicy.isRecoverableAppPackage(next, selfPkg)) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        synchronized (sessionOpenedPackages) {
            sessionOpenedPackages.remove(next);
            sessionOpenedPackages.put(next, now);
        }
    }

    /** 返回 10 分钟内后台虚拟屏打开过的全部有效业务包名副本，并顺带清理过期项。 */
    public List<String> getRecentSessionOpenedPackages() {
        long now = SystemClock.uptimeMillis();
        List<String> out = new ArrayList<>();
        synchronized (sessionOpenedPackages) {
            Iterator<Map.Entry<String, Long>> it = sessionOpenedPackages.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Long> e = it.next();
                Long at = e.getValue();
                if (at == null || at <= 0L || (now - at) > SESSION_OPENED_TTL_MS) {
                    it.remove();
                } else {
                    out.add(e.getKey());
                }
            }
        }
        return out;
    }

    /** 在应用被强停后移除会话记录与可恢复记忆，避免后续被误自动拉回。 */
    public void markPackageClosed(String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        String target = pkg.trim();
        synchronized (sessionOpenedPackages) {
            sessionOpenedPackages.remove(target);
        }
        synchronized (this) {
            if (target.equals(this.activePackage)) {
                this.activePackage = "";
                consecutiveStuckInputs = 0;
            }
            if (target.equals(this.lastAppPackage)) {
                this.lastAppPackage = "";
                this.lastAppPackageAtUptimeMs = 0L;
            }
        }
    }

    /** 主屏息屏时强制复位浮窗展开与接管态，避免虚拟屏整晚无法空闲回收。 */
    public void onMainScreenOff() {
        this.pipExpanded = false;
        this.manualTakeover = false;
        this.pipAllowed = false;
        setInteractiveQuality(false);
        if (isActive()) {
            synchronized (idleTimerLock) {
                if (inFlightActions == 0) {
                    scheduleIdleReleaseLocked();
                }
            }
        }
    }

    /** 获取可用于自动重建恢复的目标业务包名（优先当前包，其次 5 分钟内的最近有效记忆）。 */
    public String getRecoverablePackage() {
        Context ctx = appContext;
        String selfPkg = ctx != null ? ctx.getPackageName() : "";
        String cur = this.activePackage;
        if (ShellPolicy.isRecoverableAppPackage(cur, selfPkg)) {
            return cur;
        }
        String remembered = this.lastAppPackage;
        long at = this.lastAppPackageAtUptimeMs;
        if (ShellPolicy.isRecoverableAppPackage(remembered, selfPkg)
                && at > 0L
                && (SystemClock.uptimeMillis() - at) <= RECOVERABLE_PACKAGE_TTL_MS) {
            return remembered;
        }
        return "";
    }

    public String getActiveStepText() {
        return activeStepText;
    }

    public void setActiveStepText(String stepText) {
        this.activeStepText = stepText == null ? "" : stepText;
    }

    public boolean isManualTakeover() {
        return manualTakeover;
    }

    public void setManualTakeover(boolean takeover) {
        this.manualTakeover = takeover;
        setInteractiveQuality(takeover);
        if (!takeover && !pipExpanded && isActive()) {
            synchronized (idleTimerLock) {
                scheduleIdleReleaseLocked();
            }
        }
    }

    public void setPipExpanded(boolean expanded) {
        this.pipExpanded = expanded;
        if (!expanded && !manualTakeover && isActive()) {
            synchronized (idleTimerLock) {
                scheduleIdleReleaseLocked();
            }
        }
    }

    public boolean isPipExpanded() {
        return pipExpanded;
    }

    public boolean hasFrame() {
        synchronized (frameLock) {
            return hasFrame && fullFrame != null && !fullFrame.isRecycled();
        }
    }

    public boolean hasVisibleFrame() {
        synchronized (frameLock) {
            return hasFrame && hasNonBlackFrame && fullFrame != null && !fullFrame.isRecycled();
        }
    }

    public void setPipAllowed(boolean allowed) {
        this.pipAllowed = allowed;
    }

    public boolean isPipAllowed() {
        return pipAllowed;
    }

    public int getLogicalWidth() {
        int rot = currentRotation();
        return (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) ? bufferHeight : bufferWidth;
    }

    public int getLogicalHeight() {
        int rot = currentRotation();
        return (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) ? bufferWidth : bufferHeight;
    }

    private int currentRotation() {
        int id = displayId;
        DisplayManager dm = displayManager;
        if (id <= 0 || dm == null) return Surface.ROTATION_0;
        Display d = dm.getDisplay(id);
        return d != null ? d.getRotation() : Surface.ROTATION_0;
    }

    public boolean ensureDisplay(Context ctx) {
        ShellBridge bridge = ShellManager.get().bridge();
        if (bridge == null) return false;
        this.appContext = ctx.getApplicationContext();

        synchronized (lifecycleLock) {
            touchActivityLocked();
            displayManager = (DisplayManager) appContext.getSystemService(Context.DISPLAY_SERVICE);
            if (displayId > Display.DEFAULT_DISPLAY) {
                boolean sameOwner = ownerBinder != null && ownerBinder == bridge.asBinder();
                Display live = displayManager != null ? displayManager.getDisplay(displayId) : null;
                if (sameOwner && live != null) {
                    renewCpuWakeLock();
                    return true;
                }
                Log.w(TAG, "Detaching stale virtual display id=" + displayId
                        + " sameOwner=" + sameOwner + " live=" + (live != null));
                resetLocalStateLocked();
            }
            int[] sizeAndDpi = computeTargetSpec(ctx);
            bufferWidth = sizeAndDpi[0];
            bufferHeight = sizeAndDpi[1];
            bufferDpi = sizeAndDpi[2];

            readerThread = new HandlerThread("droidpod-vdisplay");
            readerThread.start();
            readerHandler = new Handler(readerThread.getLooper());
            reader = ImageReader.newInstance(bufferWidth, bufferHeight, PixelFormat.RGBA_8888, 3);

            int createdId;
            try {
                createdId = bridge.createDisplay(reader.getSurface(), bufferWidth, bufferHeight, bufferDpi);
            } catch (Throwable t) {
                Log.w(TAG, "createDisplay RPC failed", t);
                cleanupLocalLocked();
                return false;
            }
            if (createdId <= Display.DEFAULT_DISPLAY) {
                cleanupLocalLocked();
                return false;
            }
            displayId = createdId;
            ownerBinder = bridge.asBinder();
            try {
                displayTrusted = bridge.isDisplayTrusted(createdId);
            } catch (Throwable ignored) {
                displayTrusted = false;
            }
            renewCpuWakeLock();
            reader.setOnImageAvailableListener(r -> scheduleFrame(), readerHandler);
            scheduleFrame();
            Log.i(TAG, "Created virtual display id=" + createdId + " " + bufferWidth + "x" + bufferHeight
                    + "@" + bufferDpi + " trusted=" + displayTrusted);
            return true;
        }
    }

    @SuppressWarnings("deprecation")
    private void renewCpuWakeLock() {
        Context ctx = appContext;
        if (ctx == null) return;
        synchronized (wakeLockSync) {
            try {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                if (cpuWakeLock == null) {
                    cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidPod:VDisplayCpu");
                    cpuWakeLock.setReferenceCounted(false);
                }
                cpuWakeLock.acquire(CPU_WAKE_LOCK_TIMEOUT_MS);

                KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
                boolean locked = km != null && km.isKeyguardLocked();
                if (ShellPolicy.shouldWakeMainScreenForVirtualDisplay(displayTrusted, pm.isInteractive(), locked)) {
                    if (screenDimWakeLock == null) {
                        screenDimWakeLock = pm.newWakeLock(
                                PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                                "DroidPod:VDisplayDim");
                        screenDimWakeLock.setReferenceCounted(false);
                    }
                    screenDimWakeLock.acquire(CPU_WAKE_LOCK_TIMEOUT_MS);
                } else if (screenDimWakeLock != null && screenDimWakeLock.isHeld()) {
                    screenDimWakeLock.release();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void releaseCpuWakeLock() {
        synchronized (wakeLockSync) {
            if (screenDimWakeLock != null) {
                try {
                    if (screenDimWakeLock.isHeld()) screenDimWakeLock.release();
                } catch (Throwable ignored) {
                }
            }
            if (cpuWakeLock != null) {
                try {
                    if (cpuWakeLock.isHeld()) cpuWakeLock.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public void beginAction() {
        synchronized (idleTimerLock) {
            if (inFlightActions == 0 && lastActionEndUptimeMs > 0L) {
                long gap = SystemClock.uptimeMillis() - lastActionEndUptimeMs;
                if (gap > 0L && gap <= MAX_TRACKED_GAP_MS) {
                    recentGaps[recentGapIdx] = gap;
                    recentGapIdx = (recentGapIdx + 1) % recentGaps.length;
                    if (recentGapCount < recentGaps.length) recentGapCount++;
                }
            }
            inFlightActions++;
            cancelIdleTimersLocked();
        }
        if (isActive()) renewCpuWakeLock();
        scheduleFrame();
    }

    public void endAction() {
        synchronized (idleTimerLock) {
            if (inFlightActions > 0) {
                inFlightActions--;
            }
            if (inFlightActions == 0) {
                lastActionEndUptimeMs = SystemClock.uptimeMillis();
                if (isActive()) {
                    scheduleIdleReleaseLocked();
                }
            }
        }
        if (isActive()) renewCpuWakeLock();
    }

    private long maxRecentGapLocked() {
        long max = 0L;
        for (int i = 0; i < recentGapCount; i++) {
            if (recentGaps[i] > max) max = recentGaps[i];
        }
        return max;
    }

    public boolean isActionInFlight() {
        synchronized (idleTimerLock) {
            return inFlightActions > 0;
        }
    }

    public void touchActivity() {
        synchronized (lifecycleLock) {
            if (displayId > Display.DEFAULT_DISPLAY) {
                touchActivityLocked();
            }
        }
    }

    private void touchActivityLocked() {
        synchronized (idleTimerLock) {
            scheduleIdleReleaseLocked();
        }
    }

    private void cancelIdleTimersLocked() {
        if (pipHideFuture != null) {
            pipHideFuture.cancel(false);
            pipHideFuture = null;
        }
        if (idleFuture != null) {
            idleFuture.cancel(false);
            idleFuture = null;
        }
    }

    private boolean isIdleEligible() {
        synchronized (idleTimerLock) {
            return inFlightActions == 0 && !manualTakeover && !pipExpanded && isActive();
        }
    }

    private void scheduleIdleReleaseLocked() {
        if (inFlightActions > 0) {
            cancelIdleTimersLocked();
            return;
        }
        cancelIdleTimersLocked();
        long hideMs = ShellPolicy.adaptivePipHideMs(maxRecentGapLocked());
        long releaseMs = hideMs + RELEASE_GRACE_AFTER_HIDE_MS;
        pipHideFuture = idleExec.schedule(() -> {
            if (isIdleEligible()) {
                Log.i(TAG, "Auto-hiding idle PiP overlay (hideMs=" + hideMs + ")");
                pipAllowed = false;
                ShellManager.get().restoreAnimationsAsync();
                FrameListener l = frameListener;
                if (l != null) l.onPipIdleHide();
            }
        }, hideMs, TimeUnit.MILLISECONDS);
        idleFuture = idleExec.schedule(() -> {
            if (isIdleEligible()) {
                Log.i(TAG, "Releasing idle virtual display (releaseMs=" + releaseMs + ")");
                release();
            }
        }, releaseMs, TimeUnit.MILLISECONDS);
    }

    public void setInteractiveQuality(boolean enabled) {
        if (this.interactiveQuality == enabled) return;
        this.interactiveQuality = enabled;
        pushCachedPreview();
    }

    public void pushCachedPreview() {
        Handler h = readerHandler;
        if (h == null || !isActive()) return;
        h.post(() -> {
            Bitmap preview = null;
            int lw = 0;
            int lh = 0;
            synchronized (frameLock) {
                if (hasFrame && hasNonBlackFrame && fullFrame != null && !fullFrame.isRecycled()) {
                    int[] wh = logicalSizeFor(frameRotation);
                    lw = wh[0];
                    lh = wh[1];
                    int limit = previewWidthLimit(lw, lh);
                    preview = renderUpright(fullFrame, frameRotation, limit);
                }
            }
            if (preview != null) {
                dispatchPreview(preview, lw, lh);
            } else {
                scheduleFrame();
            }
        });
    }

    public boolean isPackageMuted(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        synchronized (mutedPackages) {
            return mutedPackages.contains(pkg);
        }
    }

    public void muteForAgentIfAllowed(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        synchronized (mutedPackages) {
            if (userUnmutedPackages.contains(pkg) || mutedPackages.contains(pkg)) return;
        }
        bgExec.execute(() -> {
            if (!isActive()) return;
            synchronized (mutedPackages) {
                if (userUnmutedPackages.contains(pkg) || mutedPackages.contains(pkg)) return;
            }
            ShellBridge b = ShellManager.get().bridge();
            if (b == null) return;
            try {
                if (b.setAudioMuted(pkg, true)) {
                    synchronized (mutedPackages) {
                        if (isActive()) {
                            mutedPackages.add(pkg);
                        } else {
                            try {
                                b.setAudioMuted(pkg, false);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        });
    }

    public boolean toggleMutePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        ShellBridge b = ShellManager.get().bridge();
        if (b == null) return false;
        boolean currentlyMuted = isPackageMuted(pkg);
        boolean nextMute = !currentlyMuted;
        try {
            if (b.setAudioMuted(pkg, nextMute)) {
                synchronized (mutedPackages) {
                    if (nextMute) {
                        mutedPackages.add(pkg);
                        userUnmutedPackages.remove(pkg);
                    } else {
                        mutedPackages.remove(pkg);
                        userUnmutedPackages.add(pkg);
                    }
                }
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void resetLocalStateLocked() {
        displayId = -1;
        ownerBinder = null;
        manualTakeover = false;
        pipExpanded = false;
        pipAllowed = false;
        displayTrusted = false;
        interactiveQuality = false;
        activeCallerName = "";
        activePackage = "";
        activeStepText = "";
        synchronized (idleTimerLock) {
            inFlightActions = 0;
            lastActionEndUptimeMs = 0L;
            recentGapIdx = 0;
            recentGapCount = 0;
            cancelIdleTimersLocked();
        }
        cleanupLocalLocked();
    }

    /** 助手进程断连或重连时立即注销本地死屏状态，不访问远端 Binder，避免锁反转与幽灵黑屏。 */
    public void detachDeadDisplay() {
        boolean hadDisplay;
        synchronized (lifecycleLock) {
            hadDisplay = displayId > Display.DEFAULT_DISPLAY || reader != null || readerThread != null;
            if (hadDisplay) {
                resetLocalStateLocked();
            } else {
                ownerBinder = null;
            }
        }
        synchronized (mutedPackages) {
            mutedPackages.clear();
            userUnmutedPackages.clear();
        }
        releaseCpuWakeLock();
        if (hadDisplay) {
            FrameListener l = frameListener;
            if (l != null) l.onDisplayReleased();
        }
    }

    /** 判断当前是否已过重建冷却窗口，避免短时间连续摧毁重开虚拟屏。 */
    public boolean canRebuildNow() {
        return ShellPolicy.canRebuildVirtualDisplay(SystemClock.uptimeMillis(), lastRebuildAtMs);
    }

    /** 记录本次重建时间戳与原因用于冷却防抖及诊断；由调用方在触发重建时调用。 */
    public void markRebuiltNow() {
        markRebuiltNow("");
    }

    public void markRebuiltNow(String reason) {
        lastRebuildAtMs = SystemClock.uptimeMillis();
        rebuildCount++;
        lastRebuildReason = reason != null ? reason : "";
    }

    public int getRebuildCount() {
        return rebuildCount;
    }

    public String getLastRebuildReason() {
        return lastRebuildReason;
    }

    public void release() {
        releaseInternal(false);
    }

    /** 释放后台虚拟屏并回调任务完成事件，由灵动岛闪烁提示后自动隐藏。 */
    public void finishAndRelease() {
        releaseInternal(true);
    }

    private void releaseInternal(boolean completed) {
        if (completed) {
            lastAppPackage = "";
            lastAppPackageAtUptimeMs = 0L;
            lastRebuildAtMs = 0L;
            rebuildCount = 0;
            lastRebuildReason = "";
        }
        int idToRelease;
        synchronized (lifecycleLock) {
            idToRelease = displayId;
            resetLocalStateLocked();
        }
        releaseCpuWakeLock();

        ShellBridge b = ShellManager.get().bridge();
        if (b != null) {
            Set<String> toRestore;
            synchronized (mutedPackages) {
                toRestore = new HashSet<>(mutedPackages);
                mutedPackages.clear();
                userUnmutedPackages.clear();
            }
            for (String pkg : toRestore) {
                try {
                    b.setAudioMuted(pkg, false);
                } catch (Throwable ignored) {
                }
            }
            if (idToRelease > Display.DEFAULT_DISPLAY) {
                try {
                    b.releaseDisplay(idToRelease);
                } catch (Throwable ignored) {
                }
            }
        }
        ShellManager.get().restoreAnimations();
        FrameListener l = frameListener;
        if (l != null) {
            if (completed) l.onTaskCompleted();
            else l.onDisplayReleased();
        }
    }

    private void cleanupLocalLocked() {
        Handler h = readerHandler;
        ImageReader r = reader;
        HandlerThread t = readerThread;
        readerHandler = null;
        reader = null;
        readerThread = null;
        final Bitmap oldFrame;
        synchronized (frameLock) {
            framePending = false;
            lastProcessedAt = 0L;
            hasFrame = false;
            hasNonBlackFrame = false;
            lastNonBlackFrameUptimeMs = 0L;
            latestLuma = null;
            oldFrame = fullFrame;
            fullFrame = null;
        }
        resetStuckCounter();
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            h.post(() -> {
                if (r != null) {
                    try {
                        r.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (oldFrame != null && !oldFrame.isRecycled()) {
                    oldFrame.recycle();
                }
            });
        } else {
            if (r != null) {
                try {
                    r.close();
                } catch (Throwable ignored) {
                }
            }
            if (oldFrame != null && !oldFrame.isRecycled()) {
                oldFrame.recycle();
            }
        }
        if (t != null) {
            t.quitSafely();
        }
    }

    private void scheduleFrame() {
        Handler h = readerHandler;
        if (h == null || displayId <= 0) return;
        synchronized (frameLock) {
            if (framePending) return;
            framePending = true;
            long interval = (interactiveQuality || isActionInFlight())
                    ? INTERACTIVE_INTERVAL_MS
                    : NORMAL_INTERVAL_MS;
            long wait = lastProcessedAt + interval - SystemClock.uptimeMillis();
            if (wait > 0) h.postDelayed(processRunnable, wait);
            else h.post(processRunnable);
        }
    }

    private void processLatestImage() {
        ImageReader r = reader;
        if (r == null || displayId <= 0) return;
        Image image;
        try {
            image = r.acquireLatestImage();
        } catch (Throwable t) {
            return;
        }
        if (image == null) return;

        Bitmap preview = null;
        boolean blackFrame = false;
        int lw = 0;
        int lh = 0;
        try {
            Image.Plane plane = image.getPlanes()[0];
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int strideWidth = pixelStride > 0 ? rowStride / pixelStride : bufferWidth;
            int rot = currentRotation();

            synchronized (frameLock) {
                if (fullFrame == null || fullFrame.getWidth() != strideWidth || fullFrame.getHeight() != bufferHeight) {
                    if (fullFrame != null) fullFrame.recycle();
                    fullFrame = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888);
                }
                ByteBuffer buf = plane.getBuffer();
                buf.rewind();
                fullFrame.copyPixelsFromBuffer(buf);
                hasFrame = true;
                frameRotation = rot;
                frameTimestampNanos = image.getTimestamp();

                int[] wh = logicalSizeFor(rot);
                lw = wh[0];
                lh = wh[1];
                int limit = previewWidthLimit(lw, lh);
                preview = renderUpright(fullFrame, rot, limit);
                if (preview != null) {
                    final Bitmap pRef = preview;
                    latestLuma = FrameMath.lumaGrid(pRef.getWidth(), pRef.getHeight(), pRef::getPixel);
                    blackFrame = FrameMath.isBlack(pRef.getWidth(), pRef.getHeight(), pRef::getPixel);
                    if (!blackFrame) {
                        hasNonBlackFrame = true;
                        lastNonBlackFrameUptimeMs = SystemClock.uptimeMillis();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "processLatestImage failed", t);
        } finally {
            image.close();
        }

        if (preview != null) {
            if (blackFrame) {
                preview.recycle();
            } else {
                dispatchPreview(preview, lw, lh);
            }
        }
    }

    private void dispatchPreview(Bitmap preview, int lw, int lh) {
        FrameListener l = frameListener;
        if (l != null) {
            l.onPreviewFrame(preview, lw, lh);
        } else {
            preview.recycle();
        }
    }

    /** 获取当前虚拟屏转正后的全分辨率位图（调用方使用后必须 recycle）。无帧时返回 null。 */
    public Bitmap latestFrameBitmap() {
        synchronized (frameLock) {
            if (!hasFrame || fullFrame == null || fullFrame.isRecycled()) return null;
            int[] wh = logicalSizeFor(frameRotation);
            return renderUpright(fullFrame, frameRotation, wh[0]);
        }
    }

    public int[] latestLumaGrid() {
        synchronized (frameLock) {
            return latestLuma;
        }
    }

    public long lastFrameNanos() {
        synchronized (frameLock) {
            return frameTimestampNanos;
        }
    }

    /** 记录一次有效操控后画面/树是否发生变化；有变化则清零连续停滞计数。 */
    public synchronized void recordInputOutcome(boolean changed) {
        if (changed) {
            consecutiveStuckInputs = 0;
        } else {
            consecutiveStuckInputs++;
        }
    }

    public synchronized void resetStuckCounter() {
        consecutiveStuckInputs = 0;
    }

    public synchronized int getConsecutiveStuckInputs() {
        return consecutiveStuckInputs;
    }

    /** 返回最近一次收到非黑可见帧至今经过的毫秒数，尚未出非黑帧返回 Long.MAX_VALUE。 */
    public long lastFrameAgeMs() {
        synchronized (frameLock) {
            if (!hasNonBlackFrame || lastNonBlackFrameUptimeMs <= 0L) {
                return Long.MAX_VALUE;
            }
            return Math.max(0L, SystemClock.uptimeMillis() - lastNonBlackFrameUptimeMs);
        }
    }

    /** 判断虚拟屏当前是否处于可疑冻结状态（仅由操控卡死触发，不误伤静态页）。 */
    public boolean isPossiblyFrozen() {
        return ShellPolicy.isVirtualDisplayFrozen(
                getConsecutiveStuckInputs(), lastFrameAgeMs(), hasVisibleFrame());
    }

    private int[] logicalSizeFor(int rotation) {
        boolean sideways = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        return sideways ? new int[]{bufferHeight, bufferWidth} : new int[]{bufferWidth, bufferHeight};
    }

    private int previewWidthLimit(int logicalW, int logicalH) {
        int shortSide = interactiveQuality ? INTERACTIVE_SHORT_SIDE : PREVIEW_SHORT_SIDE;
        if (logicalW > logicalH && logicalH > 0) {
            return Math.max(1, (int) ((long) logicalW * shortSide / logicalH));
        }
        return shortSide;
    }

    private Bitmap renderUpright(Bitmap buffer, int rotation, int maxWidth) {
        int[] wh = logicalSizeFor(rotation);
        int lw = wh[0];
        int lh = wh[1];
        if (lw <= 0 || lh <= 0) return null;
        int outW = Math.min(maxWidth, lw);
        int outH = Math.max(1, (int) ((long) lh * outW / lw));
        Bitmap result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(result);
        canvas.scale((float) outW / lw, (float) outH / lh);
        if (rotation == Surface.ROTATION_90) {
            canvas.translate(0f, bufferWidth);
            canvas.rotate(-90f);
        } else if (rotation == Surface.ROTATION_180) {
            canvas.translate(bufferWidth, bufferHeight);
            canvas.rotate(180f);
        } else if (rotation == Surface.ROTATION_270) {
            canvas.translate(bufferHeight, 0f);
            canvas.rotate(90f);
        }
        Rect content = new Rect(0, 0, bufferWidth, bufferHeight);
        canvas.drawBitmap(buffer, content, content, paint);
        return result;
    }

    @SuppressWarnings("deprecation")
    private static int[] computeTargetSpec(Context ctx) {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null && wm.getDefaultDisplay() != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
        } else {
            dm = ctx.getResources().getDisplayMetrics();
        }
        int realW = Math.max(480, dm.widthPixels);
        int realH = Math.max(800, dm.heightPixels);
        int realDpi = Math.max(160, dm.densityDpi);

        int shortSide = Math.min(realW, realH);
        int longSide = Math.max(realW, realH);
        int targetShort = Math.max(MIN_SHORT_SIDE, Math.min(TARGET_SHORT_SIDE, shortSide));
        double scale = (double) targetShort / shortSide;
        int targetLong = Math.max(targetShort, (int) Math.round(longSide * scale));

        int w = (realW <= realH ? targetShort : targetLong) & ~1;
        int h = (realW <= realH ? targetLong : targetShort) & ~1;
        int dpi = Math.max(160, Math.min(480, (int) Math.round(realDpi * scale)));
        return new int[]{w, h, dpi};
    }
}
