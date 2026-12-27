package me.hyunseob.droidpod;

import static me.hyunseob.droidpod.ScreenTree.boundsJson;
import static me.hyunseob.droidpod.ScreenTree.clip;
import static me.hyunseob.droidpod.ScreenTree.isPasswordNode;
import static me.hyunseob.droidpod.ScreenTree.realText;
import static me.hyunseob.droidpod.ScreenTree.shortResId;
import static me.hyunseob.droidpod.ScreenTree.str;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.InputMethod;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Region;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.SparseArray;
import android.view.Display;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;
import java.lang.reflect.Method;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import me.hyunseob.droidpod.display.ChangeWait;
import me.hyunseob.droidpod.display.FrameMath;
import me.hyunseob.droidpod.display.PipOverlay;
import me.hyunseob.droidpod.display.VirtualDisplayController;
import me.hyunseob.droidpod.shell.ShellBridge;
import me.hyunseob.droidpod.shell.ShellManager;
import me.hyunseob.droidpod.shell.ShellPolicy;
import org.json.JSONArray;
import org.json.JSONObject;

public class PhoneAccessibilityService extends AccessibilityService {
    public static volatile PhoneAccessibilityService instance;
    private static final Object BIND_LOCK = new Object();
    /** Package of the last window-state event. Only a fallback; see {@link #foregroundPackage}. */
    public static volatile String lastPackage = "";

    /** 等待系统重新绑定无障碍服务就绪（可被 onServiceConnected 立即唤醒）。 */
    public static PhoneAccessibilityService waitForBound(long maxWaitMs) {
        PhoneAccessibilityService cur = instance;
        if (cur != null || maxWaitMs <= 0L) return cur;
        long deadline = SystemClock.uptimeMillis() + maxWaitMs;
        synchronized (BIND_LOCK) {
            while (instance == null) {
                long remain = deadline - SystemClock.uptimeMillis();
                if (remain <= 0L) break;
                try {
                    BIND_LOCK.wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return instance;
        }
    }

    private static final int SETTLE_QUIET_MS = 280;
    private static final int SETTLE_MAX_MS = 1400;
    private static final int LAYOUT_SAMPLE_NODES = 80;
    private static final int QUICK_SAMPLE_NODES = 8;
    private static final String EXTRA_SUPPRESS_CLIPBOARD_OVERLAY = "com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY";
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

    private static final String LOCAL_CLIP_LABEL = "AgentHand";
    private static final int CLIP_TASK_PENDING = 0;
    private static final int CLIP_TASK_RUNNING = 1;
    private static final int CLIP_TASK_CANCELLED = 2;
    private static final int CLIP_TASK_DONE = 3;

    // 仅在主线程访问，避免后台线程等待主线程期间持锁导致死锁或超时后残留写入
    private ClipData savedLocalClip;
    private boolean localClipSaved;
    private String ourLocalClipText;
    private String ourLocalClipToken;

    private boolean writeLocalClipOnMain(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return false;
            if (!localClipSaved) {
                try {
                    savedLocalClip = cm.getPrimaryClip();
                } catch (Throwable ignored) {
                    savedLocalClip = null;
                }
                localClipSaved = true;
            }
            String token = java.util.UUID.randomUUID().toString();
            ClipData clip = ClipData.newPlainText(LOCAL_CLIP_LABEL, text);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(EXTRA_SUPPRESS_CLIPBOARD_OVERLAY, true);
            extras.putString(ShellPolicy.EXTRA_TEMP_CLIP_TOKEN, token);
            if (Build.VERSION.SDK_INT >= 33) {
                extras.putBoolean(EXTRA_IS_SENSITIVE, true);
            }
            clip.getDescription().setExtras(extras);
            cm.setPrimaryClip(clip);
            ourLocalClipText = text;
            ourLocalClipToken = token;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isCurrentLocalClipOwned(ClipData current, String expectedToken, String expectedText) {
        if (current == null || current.getItemCount() <= 0) {
            return false;
        }
        ClipDescription desc = current.getDescription();
        PersistableBundle extras = desc != null ? desc.getExtras() : null;
        String actualToken = extras != null ? extras.getString(ShellPolicy.EXTRA_TEMP_CLIP_TOKEN) : null;
        String actualLabel = (desc != null && desc.getLabel() != null) ? desc.getLabel().toString() : null;
        ClipData.Item item = current.getItemAt(0);
        boolean hasNonText = item.getUri() != null || item.getIntent() != null || item.getHtmlText() != null;
        CharSequence curText = item.getText();
        return ShellPolicy.isOwnedTempClip(
                true, current.getItemCount(), actualToken, expectedToken,
                actualLabel, LOCAL_CLIP_LABEL, hasNonText,
                curText != null ? curText.toString() : null, expectedText);
    }

    private void restoreLocalClipOnMain() {
        if (!localClipSaved) return;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            ClipData current = null;
            boolean readOk = false;
            try {
                current = cm.getPrimaryClip();
                readOk = true;
            } catch (Throwable ignored) {
            }
            if (!readOk || !isCurrentLocalClipOwned(current, ourLocalClipToken, ourLocalClipText)) {
                // 无法读取当前剪贴板（归属不明）或用户中途复制了新文本/URI 或清空了剪贴板：绝不覆盖或清空
                return;
            }
            if (savedLocalClip != null) {
                cm.setPrimaryClip(savedLocalClip);
            } else if (Build.VERSION.SDK_INT >= 28) {
                cm.clearPrimaryClip();
            }
        } catch (Throwable ignored) {
        } finally {
            savedLocalClip = null;
            localClipSaved = false;
            ourLocalClipText = null;
            ourLocalClipToken = null;
        }
    }

    /** 本进程剪贴板写入兜底（ShellBridge 不可用或写入失败时使用），带超时取消与延迟写入清理保护。 */
    private boolean setLocalClipText(String text) {
        if (text == null) return false;
        Looper main = Looper.getMainLooper();
        if (main == null) return false;
        if (Looper.myLooper() == main) {
            return writeLocalClipOnMain(text);
        }
        final AtomicInteger state = new AtomicInteger(CLIP_TASK_PENDING);
        final boolean[] ok = {false};
        final Handler mainHandler = new Handler(main);
        final CountDownLatch latch = new CountDownLatch(1);
        final Runnable task = () -> {
            if (!state.compareAndSet(CLIP_TASK_PENDING, CLIP_TASK_RUNNING)) {
                latch.countDown();
                return;
            }
            boolean written = false;
            try {
                written = writeLocalClipOnMain(text);
                ok[0] = written;
            } finally {
                if (!state.compareAndSet(CLIP_TASK_RUNNING, CLIP_TASK_DONE)) {
                    // 写入过程中调用方已超时/中断：立即就地还原，避免临时正文遗留剪贴板
                    if (written) {
                        restoreLocalClipOnMain();
                    }
                    ok[0] = false;
                }
                latch.countDown();
            }
        };
        mainHandler.post(task);
        boolean completed;
        try {
            completed = latch.await(1000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            completed = false;
        }
        if (!completed) {
            mainHandler.removeCallbacks(task);
            int prev = state.getAndSet(CLIP_TASK_CANCELLED);
            if (prev == CLIP_TASK_DONE && ok[0]) {
                mainHandler.post(this::restoreLocalClipOnMain);
            }
            return false;
        }
        return ok[0];
    }

    /** 还原由本进程临时写入的剪贴板；若期间用户复制了新文本/URI 或清空了剪贴板则不覆盖。 */
    private void restoreLocalClip() {
        Looper main = Looper.getMainLooper();
        if (main == null) return;
        if (Looper.myLooper() == main) {
            restoreLocalClipOnMain();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        new Handler(main).post(() -> {
            try {
                restoreLocalClipOnMain();
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(1000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    private static final int FINISH_TOTAL_BUDGET_MS = 2200;
    /** A performAction() that fails only after this long may still have been delivered. */
    private static final int SLOW_ACTION_MS = 2000;
    static final int MAX_VISIT = 2000;
    static final long CAPTURE_BUDGET_MS = 2500;
    /** Loops (wait, scroll-until) stop this long before the RPC deadline so a tree still fits. */
    private static final long TREE_RESERVE_MS = 1500;
    private static final long SCROLL_LOOP_BUDGET_MS = 12000;
    private static final long WAIT_MAX_MS = 10000;

    private static final int IDS_PER_GEN = 1000;
    private static final int GEN_MOD = 100000;
    private static final int GEN_BLOCK = 500;
    private static final String KEY_GEN_BASE = "tree_gen_base";

    private static final int UI_EVENT_MASK = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            | AccessibilityEvent.TYPE_WINDOWS_CHANGED
            | AccessibilityEvent.TYPE_VIEW_SCROLLED
            | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            | AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
            | AccessibilityEvent.TYPE_VIEW_FOCUSED
            | AccessibilityEvent.TYPE_VIEW_CLICKED
            | AccessibilityEvent.TYPE_VIEW_SELECTED;

    private volatile long lastUiEventAt;
    private volatile long lastVirtualUiEventAt;
    private volatile String lastMainAppPackage = "";
    private volatile String lastVirtualAppPackage = "";
    private volatile AgentOverlay overlay;
    private volatile PipOverlay pipOverlay;
    private BroadcastReceiver screenOnReceiver;
    private volatile Set<Integer> virtualWindowIds = Collections.emptySet();
    private volatile int[] stepBeforeLuma;
    private volatile String stepBeforeTreeSig;
    private static volatile Method eventGetDisplayIdMethod;
    private static volatile boolean eventDisplayIdProbed;
    final ControlScreenHold screenHold = new ControlScreenHold(this);

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        synchronized (BIND_LOCK) {
            BIND_LOCK.notifyAll();
        }
        overlay = new AgentOverlay(this);
        PipOverlay.Labels labels = new PipOverlay.Labels();
        labels.pillText = getString(R.string.pip_pill_label);
        labels.callerExecFormat = getString(R.string.pip_caller_executing);
        labels.workingText = getString(R.string.pip_island_working);
        labels.completedText = getString(R.string.pip_step_done);
        labels.loadingPreview = getString(R.string.pip_loading_preview);
        labels.takeover = getString(R.string.pip_takeover);
        labels.handBack = getString(R.string.pip_hand_back);
        labels.back = getString(R.string.pip_back);
        labels.mute = getString(R.string.pip_mute);
        labels.unmute = getString(R.string.pip_unmute);
        labels.hide = getString(R.string.pip_hide);
        labels.close = getString(R.string.pip_close);
        labels.pause = getString(R.string.pip_pause);
        pipOverlay = new PipOverlay(this, labels, () -> BridgeService.setPaused(this, true));
        VirtualDisplayController.get().setFrameListener(new VirtualDisplayController.FrameListener() {
            @Override
            public void onPreviewFrame(Bitmap preview, int logicalWidth, int logicalHeight) {
                PipOverlay pip = pipOverlay;
                if (pip == null) {
                    if (preview != null && !preview.isRecycled()) preview.recycle();
                    return;
                }
                if (pip.isShown()) {
                    pip.updateFrame(preview, logicalWidth, logicalHeight);
                    return;
                }
                if (VirtualDisplayController.get().isPipAllowed() && isScreenOn() && !isLocked()) {
                    pip.showWithFrame(preview, logicalWidth, logicalHeight);
                } else if (preview != null && !preview.isRecycled()) {
                    preview.recycle();
                }
            }

            @Override
            public void onPipIdleHide() {
                PipOverlay pip = pipOverlay;
                if (pip != null) pip.hide();
            }

            @Override
            public void onTaskCompleted() {
                PipOverlay pip = pipOverlay;
                if (pip != null) pip.flashCompletionAndHide();
            }

            @Override
            public void onDisplayReleased() {
                PipOverlay pip = pipOverlay;
                if (pip != null) pip.hide();
            }
        });
        // Loads the pairing code so it is redacted from the first tree on.
        Prefs.getPairingCode(this);
        // The system rebinds this service after boot, app updates and process
        // death, which makes it the most dependable place to bring the bridge back.
        if (!BridgeState.get().serviceRunning) {
            BridgeService.ensureStarted(this);
        }
        registerScreenOnReceiver();
    }

    private void registerScreenOnReceiver() {
        try {
            screenOnReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String act = intent.getAction();
                    VirtualDisplayController vd = VirtualDisplayController.get();
                    if ((Intent.ACTION_SCREEN_ON.equals(act) || Intent.ACTION_USER_PRESENT.equals(act))
                            && isScreenOn() && !isLocked()
                            && vd.isActive()
                            && (vd.isActionInFlight() || vd.isManualTakeover() || vd.isPipExpanded())) {
                        vd.setPipAllowed(true);
                        showPipOverlay();
                        if (vd.hasVisibleFrame()) {
                            vd.pushCachedPreview();
                        }
                    }
                }
            };
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOnReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenOnReceiver, filter);
            }
        } catch (Throwable ignored) {
            screenOnReceiver = null;
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        int eventDisplay = resolveEventDisplayId(event);
        if (me.hyunseob.droidpod.skills.TeachingSession.get().isActive()) {
            me.hyunseob.droidpod.skills.TeachingSession.get().onAccessibilityEvent(event, eventDisplay, isLocked());
        }
        int vDisplayId = targetDisplayId();
        boolean isVirtualEvent = vDisplayId > Display.DEFAULT_DISPLAY && eventDisplay == vDisplayId;
        if ((type & UI_EVENT_MASK) != 0) {
            long nowMs = SystemClock.uptimeMillis();
            if (isVirtualEvent) {
                lastVirtualUiEventAt = nowMs;
            } else if (eventDisplay <= Display.DEFAULT_DISPLAY) {
                lastUiEventAt = nowMs;
            }
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (vDisplayId > Display.DEFAULT_DISPLAY) {
                refreshVirtualWindowIds(vDisplayId);
            }
            if (!isVirtualEvent) {
                String pkg = event.getPackageName() == null ? null : event.getPackageName().toString();
                if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != null) lastPackage = pkg;
                // A protected secondary window can appear without changing the foreground package.
                screenHold.checkWindow(pkg);
            }
        }
    }

    @Override
    public void onInterrupt() {
        me.hyunseob.droidpod.skills.TeachingSession.get().onAccessibilityDisconnected();
        screenHold.cancel();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        me.hyunseob.droidpod.skills.TeachingSession.get().onAccessibilityDisconnected();
        currentEditor = null;
        if (instance == this) instance = null;
        screenHold.cancel();
        VirtualDisplayController vd = VirtualDisplayController.get();
        if (vd.isActive()) {
            // 异步释放虚拟屏，避免在系统解绑主线程回调中发生 Binder 等待
            Thread t = new Thread(vd::release, "agenthand-unbind-vd-release");
            t.setDaemon(true);
            t.start();
        }
        if (!BridgeState.get().serviceRunning) {
            BridgeService.ensureStarted(getApplicationContext());
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        me.hyunseob.droidpod.skills.TeachingSession.get().onAccessibilityDisconnected();
        currentEditor = null;
        if (instance == this) instance = null;
        VirtualDisplayController vd = VirtualDisplayController.get();
        if (vd.isActive()) {
            Thread t = new Thread(vd::release, "agenthand-destroy-vd-release");
            t.setDaemon(true);
            t.start();
        }
        if (screenOnReceiver != null) {
            try {
                unregisterReceiver(screenOnReceiver);
            } catch (Throwable ignored) {
            }
            screenOnReceiver = null;
        }
        screenHold.cancel();
        VirtualDisplayController.get().setFrameListener(null);
        super.onDestroy();
        if (overlay != null) {
            overlay.destroy();
            overlay = null;
        }
        if (pipOverlay != null) {
            pipOverlay.destroy();
            pipOverlay = null;
        }
    }

    /** 单次显式主屏前台调用（on_main_screen=true）的线程局部深度计数，仅对本次 RPC 生效，不影响平时虚拟屏强隔离。 */
    private final ThreadLocal<Integer> mainScreenOverrideDepth = new ThreadLocal<>();

    public void beginMainScreenOverride() {
        Integer cur = mainScreenOverrideDepth.get();
        mainScreenOverrideDepth.set(cur == null ? 1 : cur + 1);
    }

    public void endMainScreenOverride() {
        Integer cur = mainScreenOverrideDepth.get();
        if (cur == null || cur <= 1) {
            mainScreenOverrideDepth.remove();
        } else {
            mainScreenOverrideDepth.set(cur - 1);
        }
    }

    private boolean isMainScreenOverrideActive() {
        Integer cur = mainScreenOverrideDepth.get();
        return cur != null && cur > 0;
    }

    private int targetDisplayId() {
        if (isMainScreenOverrideActive()) {
            return Display.DEFAULT_DISPLAY;
        }
        VirtualDisplayController vd = VirtualDisplayController.get();
        return vd.isActive() ? vd.getDisplayId() : Display.DEFAULT_DISPLAY;
    }

    private boolean isVirtualMode() {
        return Build.VERSION.SDK_INT >= 30 && targetDisplayId() > Display.DEFAULT_DISPLAY;
    }

    /** 是否已配置后台虚拟屏强隔离模式：启用后所有读写/截图/注入严禁回落到真主屏（显式 on_main_screen=true 除外）。 */
    private boolean isVirtualDisplayStrictlyEnforced() {
        if (isMainScreenOverrideActive()) {
            return false;
        }
        return Build.VERSION.SDK_INT >= 30
                && Prefs.virtualDisplayEnabled(this)
                && ShellManager.get().hasEverBeenConfigured(this);
    }

    private int resolveEventDisplayId(AccessibilityEvent event) {
        if (!eventDisplayIdProbed) {
            eventDisplayIdProbed = true;
            try {
                eventGetDisplayIdMethod = AccessibilityEvent.class.getMethod("getDisplayId");
            } catch (Throwable ignored) {
            }
        }
        if (eventGetDisplayIdMethod != null) {
            try {
                Object val = eventGetDisplayIdMethod.invoke(event);
                if (val instanceof Integer) return (Integer) val;
            } catch (Throwable ignored) {
            }
        }
        int vId = targetDisplayId();
        if (vId > Display.DEFAULT_DISPLAY) {
            int wid = event.getWindowId();
            if (wid >= 0 && virtualWindowIds.contains(wid)) return vId;
        }
        return Display.DEFAULT_DISPLAY;
    }

    private void refreshVirtualWindowIds(int vDisplayId) {
        if (Build.VERSION.SDK_INT < 30 || vDisplayId <= Display.DEFAULT_DISPLAY) {
            virtualWindowIds = Collections.emptySet();
            return;
        }
        try {
            SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> ws = all == null ? null : all.get(vDisplayId);
            if (ws == null || ws.isEmpty()) {
                virtualWindowIds = Collections.emptySet();
                return;
            }
            Set<Integer> ids = new HashSet<>(ws.size());
            for (AccessibilityWindowInfo w : ws) {
                if (!isOwnOverlay(w)) ids.add(w.getId());
            }
            virtualWindowIds = ids;
        } catch (Throwable ignored) {
        }
    }

    public void showPipOverlay() {
        PipOverlay pip = pipOverlay;
        if (pip != null) {
            pip.show();
            pip.refreshControls();
        }
    }

    public void refreshPipOverlay() {
        PipOverlay pip = pipOverlay;
        if (pip != null) {
            pip.refreshControls();
        }
    }

    /** 在当前后台虚拟屏灵动岛中实时刷新本地代理（phone_agent）步骤进度与注意态边框。 */
    public void updatePipAgentProgress(String callerName, String stepText, boolean needsAttention) {
        VirtualDisplayController vd = VirtualDisplayController.get();
        if (!vd.isActive()) return;
        if (callerName != null && !callerName.trim().isEmpty()) {
            vd.setActiveCallerName(callerName.trim());
        }
        if (stepText != null && !stepText.trim().isEmpty()) {
            vd.setActiveStepText(stepText.trim());
        }
        PipOverlay pip = pipOverlay;
        if (pip == null) return;
        pip.setNeedsAttention(needsAttention);
        if (isScreenOn() && !isLocked() && !pip.isShown()) {
            vd.setPipAllowed(true);
            pip.show();
        }
        pip.refreshControls();
    }

    public boolean isPipShown() {
        PipOverlay pip = pipOverlay;
        return pip != null && pip.isShown();
    }

    public void hidePipOverlay() {
        PipOverlay pip = pipOverlay;
        if (pip != null) pip.hide();
    }

    public void hidePipOverlayImmediately() {
        PipOverlay pip = pipOverlay;
        if (pip != null) pip.hideImmediately();
    }

    public void beginVirtualStep() {
        if (!isVirtualMode()) {
            stepBeforeLuma = null;
            stepBeforeTreeSig = null;
            return;
        }
        stepBeforeLuma = VirtualDisplayController.get().latestLumaGrid();
        stepBeforeTreeSig = quickTreeSignature();
    }

    // ---------------------------------------------------------------- overlay

    public void overlayActionStart(String callerName, String action) {
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) {
            ov.onActionStart(callerName, action);
        }
    }

    public void overlayActionEnd(long leaseTtlMs) {
        AgentOverlay ov = overlay;
        if (ov != null) {
            ov.onActionEnd(leaseTtlMs);
        }
    }

    public void hideOverlay() {
        AgentOverlay ov = overlay;
        if (ov != null) ov.hideNow();
    }

    static void releaseScreenHold() {
        PhoneAccessibilityService ax = instance;
        if (ax != null) ax.screenHold.cancel();
    }

    public static void hideOverlayNow() {
        PhoneAccessibilityService ax = instance;
        if (ax != null) ax.hideOverlay();
    }

    /**
     * Glides the agent cursor to a point and waits for it to arrive, so the
     * input that follows lands as the pointer does. Adds at most
     * AgentOverlay.GLIDE_CAP_MS and nothing at all while the control indicator
     * is off or not showing. Called on the RPC thread with inputLock held; the
     * wait is a bounded sleep that takes no other lock.
     *
     * The screen had time to change during the wait, so the checks that
     * allowed this input are run again before it goes out.
     */
    private void aimCursor(int x, int y) throws BridgeException {
        if (isVirtualMode() || Prefs.fastModeEnabled(this)) return;
        AgentOverlay ov = overlay;
        if (ov == null || !Prefs.showOverlayEnabled(this)) return;
        if (ov.glideTo(x, y) > 0) recheckScreen();
    }

    /** aimCursor for a whole node: its centre, or wherever in it the cursor already rests. */
    private void aimCursorAt(AccessibilityNodeInfo node, boolean keepIfInside) throws BridgeException {
        if (isVirtualMode() || Prefs.fastModeEnabled(this)) return;
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !Prefs.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r == null) return;
        long waited = keepIfInside ? ov.glideInto(r) : ov.glideTo(r.centerX(), r.centerY());
        if (waited > 0) recheckScreen();
    }

    private void recheckScreen() throws BridgeException {
        if (Prefs.isPaused(this)) {
            throw BridgeException.guarded("paused", "AgentHand is paused on the phone.");
        }
        guardScreen(true);
    }

    /** The part of a node that is on screen, or null when there is too little to point at. */
    private Rect visibleBounds(AccessibilityNodeInfo node) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        int[] size = screenSize();
        if (!r.intersect(0, 0, size[0], size[1]) || r.width() < 4 || r.height() < 4) return null;
        return r;
    }

    /** The cursor presses at a point for as long as the real contact lasts. */
    private void cursorPress(int x, int y, long holdMs) {
        if (isVirtualMode()) return;
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) ov.press(x, y, holdMs);
    }

    /** A click or long click delivered as a node action: press at the node's centre. */
    private void cursorPressNode(AccessibilityNodeInfo node, boolean longClick) {
        if (isVirtualMode()) return;
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !Prefs.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r != null) ov.press(r.centerX(), r.centerY(), longClick ? AgentOverlay.NODE_LONG_HOLD_MS : TAP_MS);
    }

    private void cursorDrag(int x1, int y1, int x2, int y2, long durationMs) {
        if (isVirtualMode()) return;
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) ov.drag(x1, y1, x2, y2, durationMs);
    }

    /** A scroll delivered as a node action has no finger path; the cursor nudges the way it went. */
    private void cursorNudgeNode(AccessibilityNodeInfo node, String dir) {
        if (isVirtualMode()) return;
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !Prefs.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r == null) return;
        int dx = "left".equals(dir) ? -1 : "right".equals(dir) ? 1 : 0;
        int dy = "up".equals(dir) ? -1 : "down".equals(dir) ? 1 : 0;
        ov.nudge(r.centerX(), r.centerY(), dx, dy);
    }

    // ---------------------------------------------------------------- small helpers

    private static long now() {
        return SystemClock.uptimeMillis();
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static Integer optInt(JSONObject p, String key) {
        if (!p.has(key) || p.isNull(key)) return null;
        try {
            return p.getInt(key);
        } catch (Exception e) {
            return null;
        }
    }

    private static String optStr(JSONObject p, String key) {
        if (!p.has(key) || p.isNull(key)) return null;
        String s = p.optString(key, "");
        return s.isEmpty() ? null : s;
    }

    /**
     * A text to look for (wait text, until_text, stop_on_text): null when
     * not given, invalid_args when it shows nothing (only spaces or
     * zero-width characters), since it would then match every text.
     */
    private static String optQuery(JSONObject p, String key, boolean input) throws BridgeException {
        String s = optStr(p, key);
        if (s == null || !Selector.blank(s)) return s;
        String msg = key + " is blank: give a text with at least one visible character.";
        throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private void refreshCache() {
        // Without this the client-side node cache can still answer with the
        // pre-action state right after an input.
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                clearCache();
            } catch (Throwable ignored) {
            }
        }
    }

    private long activeUiEventAt() {
        return isVirtualMode() ? lastVirtualUiEventAt : lastUiEventAt;
    }

    /** Waits for a quiet stretch of accessibility events after an input, bounded by maxMs. */
    private void settle(long actionAt, int quietMs, int maxMs) {
        long end = actionAt + maxMs;
        while (true) {
            long t = now();
            long last = Math.max(activeUiEventAt(), actionAt);
            if (t - last >= quietMs || t >= end) return;
            sleep(Math.min(50, quietMs - (t - last)));
        }
    }

    /**
     * Window ids and bounds, or null while an active/focused window is still
     * sliding onto the screen: mid-transition it reports bounds partly off
     * screen, and every node under it inherits the offset.
     */
    private String windowsSignature() {
        int[] size = screenSize();
        StringBuilder sb = new StringBuilder();
        Rect b = new Rect();
        for (AccessibilityWindowInfo w : windowsSafe()) {
            w.getBoundsInScreen(b);
            if ((w.isActive() || w.isFocused())
                    && (b.left < 0 || b.top < 0 || b.right > size[0] || b.bottom > size[1])) {
                return null;
            }
            sb.append(w.getId()).append(':').append(b.flattenToString()).append(';');
        }
        return sb.toString();
    }

    /**
     * Window bounds plus a BFS sample of visible node bounds in the active
     * window. Bottom sheets and modal dialogs often keep a full-screen Window
     * while animating an inner container's translationY; sampling the active
     * tree detects those slides even when no accessibility events fire during
     * the property animation.
     */
    private String layoutSignature() {
        String winSig = windowsSignature();
        if (winSig == null) return null;
        StringBuilder sb = new StringBuilder(winSig);
        AccessibilityNodeInfo root = getActiveRoot();
        if (root != null) {
            Rect b = new Rect();
            int hash = 17;
            int visited = 0;
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
            q.add(root);
            while (!q.isEmpty() && visited < LAYOUT_SAMPLE_NODES) {
                AccessibilityNodeInfo n = q.poll();
                visited++;
                n.getBoundsInScreen(b);
                hash = 31 * hash + b.left;
                hash = 31 * hash + b.top;
                hash = 31 * hash + b.right;
                hash = 31 * hash + b.bottom;
                int cc = n.getChildCount();
                hash = 31 * hash + cc;
                for (int i = 0; i < cc && visited + q.size() < LAYOUT_SAMPLE_NODES; i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null && c.isVisibleToUser()) q.add(c);
                }
            }
            sb.append("r:").append(root.getWindowId()).append(':').append(visited).append(':').append(hash);
        }
        sb.append(":e").append(lastUiEventAt);
        return sb.toString();
    }

    /** 轻量节点布局指纹，避免反复清缓存，仅用于判断树是否发生结构/文本变动。 */
    private String quickTreeSignature() {
        String winSig = windowsSignature();
        if (winSig == null) return null;
        StringBuilder sb = new StringBuilder(winSig);
        AccessibilityNodeInfo root = getActiveRoot();
        if (root != null) {
            Rect b = new Rect();
            int hash = 17;
            int visited = 0;
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
            q.add(root);
            while (!q.isEmpty() && visited < QUICK_SAMPLE_NODES) {
                AccessibilityNodeInfo n = q.poll();
                visited++;
                n.getBoundsInScreen(b);
                hash = 31 * hash + b.left;
                hash = 31 * hash + b.top;
                hash = 31 * hash + b.right;
                hash = 31 * hash + b.bottom;
                CharSequence txt = n.getText();
                if (txt != null) hash = 31 * hash + txt.toString().hashCode();
                int cc = n.getChildCount();
                hash = 31 * hash + cc;
                for (int i = 0; i < cc && visited + q.size() < QUICK_SAMPLE_NODES; i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null && c.isVisibleToUser()) q.add(c);
                }
            }
            sb.append("r:").append(root.getWindowId()).append(':').append(visited).append(':').append(hash);
        }
        return sb.toString();
    }

    /** Waits until two consecutive looks at windows and active layout agree, i.e. transitions have finished. */
    private void waitLayoutStable(long maxMs) {
        long stepMs = Prefs.fastModeEnabled(this) ? 50L : 100L;
        long end = now() + maxMs;
        String prev = null;
        while (true) {
            refreshCache();
            String sig = layoutSignature();
            if (sig != null && sig.equals(prev)) return;
            if (now() >= end) return;
            prev = sig;
            sleep(stepMs);
        }
    }

    public boolean isScreenOn() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isInteractive();
    }

    public boolean isLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    private int[] screenSize() {
        if (isVirtualMode()) {
            VirtualDisplayController vd = VirtualDisplayController.get();
            int lw = vd.getLogicalWidth();
            int lh = vd.getLogicalHeight();
            if (lw > 0 && lh > 0) return new int[]{lw, lh};
        }
        DisplayMetrics dm = new DisplayMetrics();
        try {
            DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display d = dmgr == null ? null : dmgr.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                d.getRealMetrics(dm);
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return new int[] {dm.widthPixels, dm.heightPixels};
            }
        } catch (Exception ignored) {
        }
        dm = getResources().getDisplayMetrics();
        return new int[] {dm.widthPixels, dm.heightPixels};
    }

    /**
     * Rejects UI input that cannot land: screen off, or the keyguard is up.
     * A keyguard with no credential can still be swiped away, so coordinate
     * swipes pass allowInsecureKeyguard.
     */
    private void guardInput(boolean allowInsecureKeyguard) throws BridgeException {
        if (isVirtualMode()) return;
        if (!isScreenOn()) {
            throw BridgeException.notSent("screen_off", "The screen is off.");
        }
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            if (allowInsecureKeyguard && !km.isDeviceSecure()) return;
            throw BridgeException.notSent("device_locked", "The phone is locked.");
        }
    }

    // ---------------------------------------------------------------- windows

    private static boolean isOwnOverlay(AccessibilityWindowInfo w) {
        if (w.getType() != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return false;
        String title = str(w.getTitle());
        if (AgentOverlay.WINDOW_TITLE.equals(title) || PipOverlay.WINDOW_TITLE.equals(title)) return true;
        return BridgeService.PACKAGE.equals(windowPackage(w));
    }

    private List<AccessibilityWindowInfo> windowsSafe() {
        if (isVirtualDisplayStrictlyEnforced() && !isVirtualMode()) {
            // 虚拟屏模式已配置但当前无活跃虚拟屏时，绝不把真屏（抖音/小红书）窗口泄入读屏
            return Collections.emptyList();
        }
        return windowsOnDisplay(targetDisplayId());
    }

    private List<AccessibilityWindowInfo> windowsOnDisplay(int displayId) {
        try {
            List<AccessibilityWindowInfo> ws;
            if (Build.VERSION.SDK_INT >= 30) {
                SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
                ws = all == null ? null : all.get(displayId);
            } else {
                ws = displayId == Display.DEFAULT_DISPLAY ? getWindows() : null;
            }
            if (ws == null || ws.isEmpty()) return Collections.emptyList();
            List<AccessibilityWindowInfo> filtered = new ArrayList<>(ws.size());
            for (AccessibilityWindowInfo w : ws) {
                if (w == null || isOwnOverlay(w)) continue;
                if (Build.VERSION.SDK_INT >= 30 && w.getDisplayId() != displayId) continue;
                filtered.add(w);
            }
            return filtered;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private AccessibilityNodeInfo getActiveRoot() {
        if (!isVirtualMode()) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) return root;
        }
        List<AccessibilityWindowInfo> windows = windowsSafe();
        // 1. Focused window (covers dialogs/popups)
        for (AccessibilityWindowInfo w : windows) {
            if (w.isFocused()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        // 2. Application windows
        for (AccessibilityWindowInfo w : windows) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        // 3. System / overlay windows fallback
        for (AccessibilityWindowInfo w : windows) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_SYSTEM
                    || w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        return null;
    }

    private static String windowPackage(AccessibilityWindowInfo w) {
        try {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null && r.getPackageName() != null) return r.getPackageName().toString();
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String cachedWindowPackage(AccessibilityWindowInfo w, Map<Integer, String> pkgCache) {
        if (pkgCache == null) return windowPackage(w);
        int id = w.getId();
        if (pkgCache.containsKey(id)) return pkgCache.get(id);
        String pkg = windowPackage(w);
        pkgCache.put(id, pkg);
        return pkg;
    }

    /**
     * The app the user is in: the active (else focused, else topmost) application
     * window. Raw event packages are useless for this, because system UI and the
     * keyboard emit events all the time.
     */
    private String foregroundPackage(List<AccessibilityWindowInfo> ws) {
        return foregroundPackage(ws, null);
    }

    private String foregroundPackage(List<AccessibilityWindowInfo> ws, Map<Integer, String> pkgCache) {
        return foregroundPackageOnWindows(ws, pkgCache, isVirtualMode());
    }

    private String foregroundPackageOnWindows(List<AccessibilityWindowInfo> ws, Map<Integer, String> pkgCache, boolean forVirtual) {
        for (int pass = 0; pass < 3; pass++) {
            for (AccessibilityWindowInfo w : ws) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (pass == 0 && !w.isActive()) continue;
                if (pass == 1 && !w.isFocused()) continue;
                String pkg = cachedWindowPackage(w, pkgCache);
                if (pkg != null) {
                    if (forVirtual) lastVirtualAppPackage = pkg;
                    else lastMainAppPackage = pkg;
                    return pkg;
                }
            }
        }
        // The notification shade and the keyguard hide every app window; the
        // app underneath is still the one in the foreground.
        if (forVirtual) {
            String rec = VirtualDisplayController.get().getRecoverablePackage();
            return !rec.isEmpty() ? rec : lastVirtualAppPackage;
        }
        return !lastMainAppPackage.isEmpty() ? lastMainAppPackage : lastPackage;
    }

    public String foregroundPackage() {
        return foregroundPackage(windowsSafe());
    }

    /** 单独读取物理主屏当前前台包名（不与虚拟屏混合）。 */
    public String mainForegroundPackage() {
        return foregroundPackageOnWindows(windowsOnDisplay(Display.DEFAULT_DISPLAY), null, false);
    }

    /** 单独读取后台虚拟屏当前前台包名（虚拟屏未激活时返回最近有效目标或空串）。 */
    public String virtualForegroundPackage() {
        if (!isVirtualMode()) {
            return "";
        }
        return foregroundPackageOnWindows(windowsOnDisplay(targetDisplayId()), null, true);
    }

    /** 仅从窗口树读取当前窗口列表里的真实应用包名，找不到时返回空串（不回落缓存）。 */
    private static String realForegroundPackageOnWindows(List<AccessibilityWindowInfo> ws) {
        for (int pass = 0; pass < 3; pass++) {
            for (AccessibilityWindowInfo w : ws) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (pass == 0 && !w.isActive()) continue;
                if (pass == 1 && !w.isFocused()) continue;
                String pkg = windowPackage(w);
                if (pkg != null && !pkg.isEmpty()) return pkg;
            }
        }
        return "";
    }

    /** 读取虚拟屏窗口树中的真实前台应用包名，不回落到 activePackage 缓存。 */
    private String realVirtualForegroundPackage() {
        if (!isVirtualMode()) return "";
        return realForegroundPackageOnWindows(windowsOnDisplay(targetDisplayId()));
    }

    private static String windowTypeName(int type) {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "app";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "ime";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "system";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "overlay";
            case AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER:
                return "divider";
            default:
                return "other";
        }
    }

    /** @param guard leave out the title of a protected app's window, which the app chooses freely */
    private static JSONObject windowJson(AccessibilityWindowInfo w, boolean guard) throws Exception {
        return windowJson(w, guard, null);
    }

    private static JSONObject windowJson(AccessibilityWindowInfo w, boolean guard, Map<Integer, String> pkgCache)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", windowTypeName(w.getType()));
        String pkg = cachedWindowPackage(w, pkgCache);
        if (pkg != null) o.put("package", pkg);
        String title = str(w.getTitle());
        if (!title.isEmpty() && !(guard && SensitiveApps.isSensitive(pkg))) o.put("title", clip(title, 60));
        Rect b = new Rect();
        w.getBoundsInScreen(b);
        o.put("bounds", boundsJson(b));
        if (w.isActive()) o.put("active", true);
        return o;
    }

    private JSONArray windowsJson(List<AccessibilityWindowInfo> ws, int max) {
        return windowsJson(ws, max, null);
    }

    private JSONArray windowsJson(List<AccessibilityWindowInfo> ws, int max, Map<Integer, String> pkgCache) {
        boolean guard = Prefs.sensitiveGuardEnabled(this);
        JSONArray arr = new JSONArray();
        for (AccessibilityWindowInfo w : ws) {
            if (arr.length() >= max) break;
            try {
                arr.put(windowJson(w, guard, pkgCache));
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private static Rect imeBounds(List<AccessibilityWindowInfo> ws) {
        for (AccessibilityWindowInfo w : ws) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                Rect b = new Rect();
                w.getBoundsInScreen(b);
                if (!b.isEmpty()) return b;
            }
        }
        return null;
    }

    private static boolean windowContains(AccessibilityWindowInfo w, int x, int y) {
        if (Build.VERSION.SDK_INT >= 33) {
            Region region = new Region();
            w.getRegionInScreen(region);
            return region.contains(x, y);
        }
        Rect b = new Rect();
        w.getBoundsInScreen(b);
        return b.contains(x, y);
    }

    /**
     * Refuses a gesture whose point is covered by a window the caller did not
     * mean to touch: a heads-up notification, an overlay, the status or
     * navigation bar, and (unless the caller gave explicit coordinates) the
     * keyboard or another app window.
     *
     * @param nodeWindowId window the target node lives in, or -1 for raw coordinates
     * @param allowIme whether touching the keyboard is acceptable
     */
    private void rejectIfCovered(int x, int y, int nodeWindowId, boolean allowIme) throws BridgeException {
        AccessibilityWindowInfo top = null;
        for (AccessibilityWindowInfo w : windowsSafe()) { // topmost first
            if (windowContains(w, x, y)) {
                top = w;
                break;
            }
        }
        if (top == null || top.isActive()) return;
        int type = top.getType();
        if (nodeWindowId >= 0) {
            if (top.getId() == nodeWindowId) return;
        } else {
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION) return;
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && allowIme) return;
        }
        BridgeException e = BridgeException.notSent("obscured",
                "Point (" + x + "," + y + ") is covered by a " + windowTypeName(type) + " window.");
        try {
            e.put("covered_by", windowJson(top, Prefs.sensitiveGuardEnabled(this)));
        } catch (Exception ignored) {
        }
        throw e.withScreen();
    }

    // ---------------------------------------------------------------- protected screens

    /**
     * The app covered by Sensitive App Guard that is on screen, or null. A
     * protected app in any window counts, not only the foreground one: a
     * screenshot or a coordinate tap reaches split-screen and floating
     * windows just the same. Always null while the guard is switched off.
     */
    public String sensitiveOnScreen() {
        return sensitiveOnScreen(windowsSafe());
    }

    private String sensitiveOnScreen(List<AccessibilityWindowInfo> ws) {
        return sensitiveOnScreen(ws, null);
    }

    private String sensitiveOnScreen(List<AccessibilityWindowInfo> ws, Map<Integer, String> pkgCache) {
        boolean on = Prefs.sensitiveGuardEnabled(this);
        // Every path that reads the screen comes through here first, so this
        // is where the per-node checks below learn the current setting.
        guardOn = on;
        hiddenTexts = on ? NotificationBridgeService.protectedTexts() : Collections.<String>emptySet();
        if (!on) return null;
        String fg = foregroundPackage(ws, pkgCache);
        if (SensitiveApps.isSensitive(fg)) return fg;
        for (AccessibilityWindowInfo w : ws) {
            String pkg = cachedWindowPackage(w, pkgCache);
            if (SensitiveApps.isSensitive(pkg)) return pkg;
        }
        return null;
    }

    /**
     * Refuses to read or touch the screen while a protected app is on it.
     *
     * @param alsoOwnUi also refuse while DroidPod's own screen is showing. That
     *     screen holds the pairing code and the switches for these very
     *     protections, so a client may read its (redacted) tree but never
     *     capture its pixels or operate it.
     */
    public void guardScreen(boolean alsoOwnUi) throws BridgeException {
        List<AccessibilityWindowInfo> ws = windowsSafe();
        String blocked = sensitiveOnScreen(ws);
        if (blocked != null) throw BridgeException.blockedApp(blocked);
        if (!alsoOwnUi) return;
        for (AccessibilityWindowInfo w : ws) {
            if (BridgeService.PACKAGE.equals(windowPackage(w))) {
                throw BridgeException.guarded("protected_ui",
                        "AgentHand's own screen cannot be operated or captured remotely.");
            }
        }
    }

    /** Text read from DroidPod's own windows, with the pairing code and the webhook settings blanked out. */
    static String ownSafe(AccessibilityNodeInfo n, String s) {
        if (s.isEmpty()) return s;
        CharSequence pkg = n.getPackageName();
        if (pkg == null || !BridgeService.PACKAGE.contentEquals(pkg)) return s;
        return Prefs.redactOwnSecrets(s);
    }

    // A protected app's content also turns up outside its own windows, where
    // the window check above cannot see it: the system UI draws its
    // notifications (shade, lock screen, heads-up banner), a window of another
    // app can embed one of its views, and the recents screen shows a picture
    // of it. The three checks below cover those.

    private static final String SYSTEM_UI = "com.android.systemui";

    /** Sensitive App Guard as of the last {@link #sensitiveOnScreen}. */
    private static volatile boolean guardOn;
    /** What protected apps' notifications say, as of the last {@link #sensitiveOnScreen}; empty while the guard is off. */
    private static volatile Set<String> hiddenTexts = Collections.emptySet();

    private static final String ACTIVITY_LOG_ID = BridgeService.PACKAGE + ":id/activity_log";
    private static final String SKILL_MEMORY_PANEL_ID = BridgeService.PACKAGE + ":id/skill_memory_panel";

    /** A view of DroidPod's own that shows the activity log: what one client did is not for another to read. */
    static boolean isActivityLogNode(AccessibilityNodeInfo n) {
        CharSequence pkg = n.getPackageName();
        return pkg != null && BridgeService.PACKAGE.contentEquals(pkg)
                && ACTIVITY_LOG_ID.equals(n.getViewIdResourceName());
    }

    /** 手机端技能记忆管理面板视图：禁止远程读屏、搜索与截图接触。 */
    static boolean isSkillMemoryPanelNode(AccessibilityNodeInfo n) {
        CharSequence pkg = n.getPackageName();
        return pkg != null && BridgeService.PACKAGE.contentEquals(pkg)
                && SKILL_MEMORY_PANEL_ID.equals(n.getViewIdResourceName());
    }

    /**
     * A node that is left out of every tree and search with everything in it:
     * one a protected app put into somebody else's window, the activity log, or the skill memory panel.
     */
    static boolean isProtectedNode(AccessibilityNodeInfo n) {
        if (isActivityLogNode(n) || isSkillMemoryPanelNode(n)) return true;
        if (!guardOn) return false;
        CharSequence pkg = n.getPackageName();
        return pkg != null && SensitiveApps.isSensitive(pkg.toString());
    }

    /** Whether s, shown by the system UI, is text of a protected app's notification. */
    static boolean isProtectedText(AccessibilityNodeInfo n, String s) {
        Set<String> hidden = hiddenTexts;
        if (hidden.isEmpty() || s.isEmpty()) return false;
        CharSequence pkg = n.getPackageName();
        return pkg != null && SYSTEM_UI.contentEquals(pkg) && GuardText.matches(s, hidden);
    }

    private static final long APP_NAMES_TTL_MS = 60_000;
    private volatile Map<String, String> protectedAppNames = Collections.emptyMap();
    private volatile long protectedAppNamesAt;

    /** Normalized display name -> package, for the installed apps the guard covers. */
    private Map<String, String> protectedAppNames() {
        long t = now();
        if (protectedAppNamesAt != 0 && t - protectedAppNamesAt < APP_NAMES_TTL_MS) return protectedAppNames;
        Map<String, String> names = new HashMap<>();
        try {
            PackageManager pm = getPackageManager();
            for (ApplicationInfo app : pm.getInstalledApplications(0)) {
                if (!SensitiveApps.isSensitive(app.packageName)) continue;
                putName(names, app.loadLabel(pm), app.packageName);
                // A task is named after its activity, which may carry a label of its own.
                Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(app.packageName);
                for (ResolveInfo ri : pm.queryIntentActivities(launch, 0)) {
                    putName(names, ri.loadLabel(pm), app.packageName);
                }
            }
        } catch (Exception ignored) {
            // Without the list of apps there are no names to look for.
        }
        protectedAppNames = names;
        protectedAppNamesAt = t;
        return names;
    }

    private static void putName(Map<String, String> names, CharSequence label, String pkg) {
        String name = GuardText.normalize(label);
        if (name.length() >= 2) names.put(name, pkg);
    }

    /**
     * Refuses a screenshot that would show a protected app from outside its
     * own windows. The tree leaves such content out node by node; pixels
     * cannot be cut out of a picture as reliably, so the picture is not taken.
     */
    public void guardPixels() throws BridgeException {
        List<AccessibilityWindowInfo> ws = windowsSafe();
        String blocked = sensitiveOnScreen(ws);
        if (blocked != null) throw BridgeException.blockedApp(blocked);
        if (!guardOn) return;
        final long screenArea = (long) screenSize()[0] * screenSize()[1];
        final Map<String, String> names = protectedAppNames();
        final boolean texts = !hiddenTexts.isEmpty();
        if (!texts && names.isEmpty()) return;
        final Rect r = new Rect();
        for (AccessibilityWindowInfo w : ws) {
            final boolean systemUi = SYSTEM_UI.equals(windowPackage(w));
            final boolean app = w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION;
            if (!(systemUi && texts) && !(app && !names.isEmpty())) continue;
            AccessibilityNodeInfo root;
            try {
                root = w.getRoot();
            } catch (Exception e) {
                continue;
            }
            final String[] found = new String[2];
            walk(root, n -> {
                String text = isPasswordNode(n) ? "" : str(n.getText());
                String desc = str(n.getContentDescription());
                if (systemUi && (isProtectedText(n, text) || isProtectedText(n, desc))) {
                    found[0] = "blocked_notification";
                    return false;
                }
                if (app) {
                    // A big element named after a protected app is a picture of
                    // it: its card on the recents screen, or one of its widgets.
                    String pkg = names.get(GuardText.normalize(desc));
                    if (pkg == null) pkg = names.get(GuardText.normalize(text));
                    if (pkg != null) {
                        n.getBoundsInScreen(r);
                        if (GuardText.isPreviewSized((long) r.width() * r.height(), screenArea)) {
                            found[0] = "blocked_app";
                            found[1] = pkg;
                            return false;
                        }
                    }
                }
                return true;
            });
            if ("blocked_notification".equals(found[0])) {
                throw BridgeException.guarded("blocked_notification",
                        "A notification from an app protected by Sensitive App Guard is on screen,"
                                + " so the screen is not captured.");
            }
            if (found[0] != null) throw BridgeException.blockedApp(found[1]);
        }
    }

    /** What the user is looking at, reduced to what tells two screens apart. */
    public static final class Snapshot {
        String fgPkg;
        int windowId = -1;
        String title = "";
        String rootPkg = "";

        boolean sameWindow(Snapshot o) {
            return windowId == o.windowId && eq(title, o.title) && eq(rootPkg, o.rootPkg);
        }
    }

    public Snapshot snapshot() {
        return snapshot(windowsSafe(), getActiveRoot());
    }

    private Snapshot snapshot(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root) {
        return snapshot(ws, root, null);
    }

    private Snapshot snapshot(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root,
            Map<Integer, String> pkgCache) {
        Snapshot s = new Snapshot();
        s.fgPkg = foregroundPackage(ws, pkgCache);
        if (root != null) {
            s.windowId = root.getWindowId();
            s.rootPkg = str(root.getPackageName());
        }
        for (AccessibilityWindowInfo w : ws) {
            if (w.getId() == s.windowId) {
                s.title = str(w.getTitle());
                break;
            }
        }
        return s;
    }

    public void fillStatus(JSONObject out) throws Exception {
        List<AccessibilityWindowInfo> ws = windowsSafe();
        String mainFg = mainForegroundPackage();
        String virtualFg = virtualForegroundPackage();
        boolean virtualScope = isVirtualMode() || isVirtualDisplayStrictlyEnforced();
        out.put("main_foreground_package", mainFg);
        out.put("virtual_foreground_package", virtualFg);
        out.put("foreground_package", virtualScope ? virtualFg : mainFg);
        out.put("ime_visible", imeBounds(ws) != null);
        int[] size = screenSize();
        out.put("screen_size", new JSONArray().put(size[0]).put(size[1]));
        out.put("windows", windowsJson(ws, 5));
        // What the system actually granted this service, as opposed to what the XML asks for.
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            if (Build.VERSION.SDK_INT >= 31) out.put("accessibility_tool", info.isAccessibilityTool());
            if (Build.VERSION.SDK_INT >= 33) {
                out.put("ime_editor", (info.flags & AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR) != 0
                        && getInputMethod() != null);
            }
        }
    }

    /** 等待目标应用真正出现在前台窗口；虚拟屏下要求真实窗口与根节点均已就绪，杜绝缓存假返回。 */
    public boolean waitForForeground(String pkg, long maxMs) {
        if (pkg == null || pkg.isEmpty()) return false;
        long end = now() + maxMs;
        while (true) {
            if (isVirtualMode()) {
                if (pkg.equals(realVirtualForegroundPackage()) && getActiveRoot() != null) {
                    return true;
                }
            } else {
                if (pkg.equals(foregroundPackage())) return true;
            }
            if (now() >= end) return false;
            sleep(50);
        }
    }

    /**
     * 等待后台虚拟屏出现可交互窗口根节点，避免重建或启动瞬态读树返回 no_active_window (nodes=0)。
     */
    public boolean waitForVirtualWindowReady(String expectedPkg, long maxMs) {
        if (!isVirtualMode()) return getActiveRoot() != null;
        long start = now();
        long end = start + Math.max(0L, maxMs);
        String want = expectedPkg == null ? "" : expectedPkg.trim();
        while (true) {
            List<AccessibilityWindowInfo> ws = windowsOnDisplay(targetDisplayId());
            AccessibilityNodeInfo root = getActiveRoot();
            if (root != null) {
                boolean hasKids = root.getChildCount() > 0 || (now() - start >= 350L);
                if (want.isEmpty()) {
                    if (hasKids) return true;
                } else {
                    String fg = realForegroundPackageOnWindows(ws);
                    String rootPkg = str(root.getPackageName());
                    if ((want.equals(fg) || want.equals(rootPkg)) && hasKids) {
                        return true;
                    }
                }
            }
            if (now() >= end) {
                return getActiveRoot() != null;
            }
            sleep(60);
        }
    }

    /** 判断当前虚拟屏是否存在可访问的活跃窗口根节点（零副作用，供防误杀守卫使用）。 */
    public boolean hasActiveVirtualWindow() {
        return isVirtualMode() && getActiveRoot() != null;
    }

    /** Polls until the active window or foreground app differs from before. */
    public boolean waitForChange(Snapshot before, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            Snapshot s = snapshot();
            if (!s.sameWindow(before) || !eq(s.fgPkg, before.fgPkg)) return true;
            if (now() >= end) return false;
            sleep(35);
        }
    }

    // ---------------------------------------------------------------- generations

    private static final class Entry {
        AccessibilityNodeInfo node;
        String cls;
        String resId;
        String text;
        String desc;
        boolean volatileText;

        /** Whether d still shows what this entry recorded (the check resolveNode makes). */
        boolean shows(ScreenTree.N d) {
            return d.cls.equals(cls) && d.resId.equals(resId) && d.desc.equals(desc)
                    && (volatileText || d.text.equals(text));
        }
    }

    /**
     * One captured tree. node_id = gen * 1000 + index, so an id from an older
     * tree can never resolve against a newer one.
     */
    private static final class Generation {
        final int gen;
        final int windowId;
        final int displayId;
        /** {@link #inputSeq} when the tree was taken: an input since then means a fresh tree. */
        final long inputMark;
        /** The window the tree was taken of; null for a tree with no nodes. */
        final Snapshot snap;
        final Map<Integer, Entry> byId = new HashMap<>();
        final Map<AccessibilityNodeInfo, Integer> index = new HashMap<>();
        final Map<String, ArrayDeque<Integer>> stableIds = new HashMap<>();
        int nextSeq = 0;

        Generation(int gen, int windowId, int displayId) {
            this(gen, windowId, displayId, -1, null);
        }

        Generation(int gen, int windowId, int displayId, long inputMark, Snapshot snap) {
            this.gen = gen;
            this.windowId = windowId;
            this.displayId = displayId;
            this.inputMark = inputMark;
            this.snap = snap;
        }

        synchronized Map<String, ArrayDeque<Integer>> copyStableIds() {
            Map<String, ArrayDeque<Integer>> copy = new HashMap<>(stableIds.size());
            for (Map.Entry<String, ArrayDeque<Integer>> e : stableIds.entrySet()) {
                copy.put(e.getKey(), new ArrayDeque<>(e.getValue()));
            }
            return copy;
        }

        static String stableKey(ScreenTree.N n) {
            int flags = (n.clickable ? 1 : 0)
                    | (n.longClickable ? 2 : 0)
                    | (n.editable ? 4 : 0)
                    | (n.scrollable ? 8 : 0)
                    | (n.checkable ? 16 : 0)
                    | (n.checked ? 32 : 0)
                    | (n.focused ? 64 : 0)
                    | (n.selected ? 128 : 0)
                    | (n.enabled ? 256 : 0)
                    | (n.password ? 512 : 0)
                    | (n.hasValue ? 1024 : 0);
            return n.cls + "|" + n.resId + "|" + ScreenTree.label(n) + "|" + n.desc + "|" + n.hint
                    + "|" + flags + "|" + n.b.left + "," + n.b.top + "," + n.b.right + "," + n.b.bottom;
        }

        synchronized int idFor(ScreenTree.N n) {
            return idFor(n, null);
        }

        /**
         * The id of n in this tree. A node recorded earlier keeps its id
         * while it shows the same content; in the same window a node whose
         * content, flags, and bounds are unchanged reuses its prior id bound
         * to the live node so incremental screen diffs keep valid node_ids.
         */
        synchronized int idFor(ScreenTree.N n, Map<String, ArrayDeque<Integer>> reusable) {
            Integer known = index.get(n.node);
            if (known != null) {
                Entry old = get(known);
                if (old != null && old.shows(n)) return known;
                byId.remove(known);
                index.remove(n.node);
            }
            Entry e = new Entry();
            e.node = n.node;
            e.cls = n.cls;
            e.resId = n.resId;
            e.text = n.text;
            e.desc = n.desc;
            // Field contents change as the agent types; that is not a recycled view.
            e.volatileText = n.editable || n.password;

            String key = stableKey(n);
            Integer id = null;
            if (reusable != null) {
                ArrayDeque<Integer> pool = reusable.get(key);
                while (pool != null && !pool.isEmpty()) {
                    Integer cand = pool.pollFirst();
                    if (cand != null && !byId.containsKey(cand)) {
                        id = cand;
                        break;
                    }
                }
            }
            if (id == null) {
                if (nextSeq >= IDS_PER_GEN - 1) return -1;
                nextSeq++;
                id = gen * IDS_PER_GEN + nextSeq;
            }
            byId.put(id, e);
            index.put(n.node, id);
            ArrayDeque<Integer> list = stableIds.get(key);
            if (list == null) {
                list = new ArrayDeque<>(1);
                stableIds.put(key, list);
            }
            list.addLast(id);
            return id;
        }

        synchronized Entry get(int id) {
            return byId.get(id);
        }

        /** How many more ids this tree can give. */
        synchronized int free() {
            return IDS_PER_GEN - 1 - nextSeq;
        }
    }

    private volatile Generation current;
    private final Object genLock = new Object();
    private int genNext = -1;
    private int genLimit = -1;
    /** Counts inputs sent (RpcDispatcher calls {@link #noteInput} before each). */
    private final java.util.concurrent.atomic.AtomicLong inputSeq = new java.util.concurrent.atomic.AtomicLong();

    /** An input is about to run: the next read-only find takes a fresh tree. */
    public void noteInput() {
        inputSeq.incrementAndGet();
    }

    /**
     * The latest tree when a read-only lookup (find) may add to it instead of
     * starting a new one, so the node_ids an earlier find or read returned
     * stay valid: the same active window and foreground app, no input since
     * it was taken, and no protected app on screen. Otherwise null. Ids keep
     * their own check (resolveNode), so a node that changed is still stale.
     */
    private Generation reusableGeneration(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root) {
        Generation g = current;
        if (g == null || g.snap == null || root == null || g.windowId != root.getWindowId()) return null;
        if (g.inputMark != inputSeq.get()) return null;
        Snapshot now = snapshot(ws, root);
        if (!g.snap.sameWindow(now) || !eq(g.snap.fgPkg, now.fgPkg)) return null;
        if (sensitiveOnScreen(ws) != null) return null;
        return g;
    }

    /** Generation numbers are reserved in persisted blocks so ids stay unique across restarts. */
    private int nextGen() {
        synchronized (genLock) {
            if (genNext < 0 || genNext >= genLimit) {
                SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
                int base = sp.getInt(KEY_GEN_BASE, 1);
                if (base < 1 || base >= GEN_MOD) base = 1;
                genNext = base;
                genLimit = base + GEN_BLOCK;
                sp.edit().putInt(KEY_GEN_BASE, genLimit >= GEN_MOD ? 1 : genLimit).apply();
            }
            return genNext++;
        }
    }

    private static BridgeException stale(int nodeId, String why) {
        return BridgeException.notSent("stale_node", "node_id " + nodeId + " is stale: " + why).withScreen();
    }

    /**
     * Turns a node_id back into a live node, or fails with stale_node when the
     * id is from an older tree, the node left the active window, or the view
     * was recycled for other content (RecyclerView / LazyColumn).
     */
    private AccessibilityNodeInfo resolveNode(int nodeId) throws BridgeException {
        Generation g = current;
        Entry e = g == null ? null : g.get(nodeId);
        if (e == null) throw stale(nodeId, "it does not belong to the latest tree");
        int curDid = targetDisplayId();
        if (!ShellPolicy.isSameDisplayScope(g.displayId, curDid)) {
            throw stale(nodeId, "it belongs to display " + g.displayId + " while current display is " + curDid);
        }
        AccessibilityNodeInfo n = e.node;
        if (!n.refresh()) throw stale(nodeId, "the node is gone");
        if (!n.isVisibleToUser()) throw stale(nodeId, "the node is no longer visible");
        AccessibilityNodeInfo root = getActiveRoot();
        if (root == null || root.getWindowId() != n.getWindowId()) {
            throw stale(nodeId, "its window is no longer the active window");
        }
        if (!e.shows(ScreenTree.describe(n))) {
            throw stale(nodeId, "the view now shows different content");
        }
        return n;
    }

    /**
     * 点击场景下的 stale_node 自动唯一重定位兜底：
     * 仅当 node_id 属于当前最新 Generation 且因视图瞬态刷新（refresh 失败/暂时不可见）失效、
     * 仍在同一活动窗口与同一屏幕且无敏感遮挡时，才重读最新树按原节点精确文案唯一重定位；
     * 命中 0 个或多个歧义候选时绝不盲点，原样抛出 stale_node。
     */
    private AccessibilityNodeInfo resolveNodeForClick(int nodeId, boolean longClick, boolean[] reboundOut)
            throws BridgeException {
        try {
            return resolveNode(nodeId);
        } catch (BridgeException staleEx) {
            if (!"stale_node".equals(staleEx.code)) throw staleEx;
            Generation g = current;
            Entry e = g == null ? null : g.get(nodeId);
            if (e == null || e.volatileText) throw staleEx;
            int curDid = targetDisplayId();
            if (!ShellPolicy.isSameDisplayScope(g.displayId, curDid)) throw staleEx;
            String wantText = e.text == null ? "" : e.text.trim();
            String wantDesc = e.desc == null ? "" : e.desc.trim();
            if (wantText.isEmpty() && wantDesc.isEmpty()) throw staleEx;
            // 若原节点本身仍存活且可见，说明是内容变更或切窗，禁止按旧文案猜点
            if (e.node != null && e.node.refresh() && e.node.isVisibleToUser()) {
                throw staleEx;
            }
            List<AccessibilityWindowInfo> ws = windowsSafe();
            if (sensitiveOnScreen(ws) != null) throw staleEx;
            AccessibilityNodeInfo root = getActiveRoot();
            if (root == null || root.getWindowId() != g.windowId) throw staleEx;
            if (g.snap != null) {
                Snapshot nowSnap = snapshot(ws, root);
                if (!eq(g.snap.fgPkg, nowSnap.fgPkg)) throw staleEx;
            }

            final Map<AccessibilityNodeInfo, AccessibilityNodeInfo> exactTargets = new LinkedHashMap<>();
            final Map<AccessibilityNodeInfo, AccessibilityNodeInfo> textTargets = new LinkedHashMap<>();
            walk(root, n -> {
                if (!n.isVisibleToUser() || !n.isEnabled() || n.isPassword()) return true;
                ScreenTree.N d = ScreenTree.describe(n);
                if (d.password) return true;
                String dt = d.text == null ? "" : d.text.trim();
                String dd = d.desc == null ? "" : d.desc.trim();
                boolean textOk = !wantText.isEmpty() ? wantText.equals(dt) : wantDesc.equals(dd);
                boolean descOk = wantDesc.isEmpty() || wantDesc.equals(dd);
                if (!textOk || !descOk) return true;
                AccessibilityNodeInfo actionable = actionableAncestor(n, longClick);
                AccessibilityNodeInfo keyNode = actionable != null ? actionable : n;
                if (d.cls.equals(e.cls) && d.resId.equals(e.resId)) {
                    exactTargets.putIfAbsent(keyNode, n);
                }
                textTargets.putIfAbsent(keyNode, n);
                return true;
            }, Long.MAX_VALUE);

            AccessibilityNodeInfo matched = null;
            if (exactTargets.size() == 1) {
                matched = exactTargets.values().iterator().next();
            } else if (exactTargets.isEmpty() && textTargets.size() == 1) {
                matched = textTargets.values().iterator().next();
            }
            if (matched == null) throw staleEx;
            if (reboundOut != null && reboundOut.length > 0) reboundOut[0] = true;
            return matched;
        }
    }

    // ---------------------------------------------------------------- tree capture

    private static final class Capture {
        JSONObject screen;
        Snapshot snap;
    }

    public JSONObject captureScreen(JSONObject p) throws Exception {
        return capture(p).screen;
    }

    private Capture capture(JSONObject p) throws Exception {
        boolean compact = !"json".equals(p.optString("format", "compact"));
        boolean onlyInteractive = p.optBoolean("only_interactive", true);
        int limit = Math.max(10, Math.min(p.optInt("max_nodes", 120), 300));

        List<AccessibilityWindowInfo> ws = windowsSafe();
        Map<Integer, String> pkgCache = new HashMap<>(ws.size());
        AccessibilityNodeInfo root = getActiveRoot();
        if (isVirtualMode() && root == null && sensitiveOnScreen(ws, pkgCache) == null) {
            // 虚拟屏页面切换或弹窗过渡期短等待 1 秒，消化瞬态空窗
            long waitEnd = now() + 1000L;
            while (now() < waitEnd) {
                sleep(80);
                ws = windowsSafe();
                pkgCache.clear();
                if (sensitiveOnScreen(ws, pkgCache) != null) break;
                root = getActiveRoot();
                if (root != null) break;
            }
        }
        Capture cap = new Capture();
        cap.snap = snapshot(ws, root, pkgCache);
        if (isVirtualMode() && ShellPolicy.isRecoverableAppPackage(cap.snap.fgPkg, getPackageName())) {
            VirtualDisplayController.get().setActivePackage(cap.snap.fgPkg);
        }
        if (isVirtualMode()) {
            PipOverlay pip = pipOverlay;
            if (pip != null) pip.refreshControls();
        }

        JSONObject screen = new JSONObject();
        cap.screen = screen;
        screen.put("format", compact ? "compact" : "json");
        screen.put("package", cap.snap.fgPkg);
        if (root != null && !cap.snap.rootPkg.isEmpty() && !cap.snap.rootPkg.equals(cap.snap.fgPkg)) {
            screen.put("tree_package", cap.snap.rootPkg);
        }
        screen.put("screen_on", isScreenOn());
        screen.put("is_locked", isLocked());
        screen.put("display_mode", isVirtualMode() ? "virtual" : "main");
        screen.put("ime_visible", imeBounds(ws) != null);
        screen.put("windows", windowsJson(ws, 5, pkgCache));

        // Every tree a client ever receives is built here, so this one check
        // also covers the screen an allowed input led into (a tap on a
        // launcher icon, a link, the back button).
        String blocked = sensitiveOnScreen(ws, pkgCache);
        if (isVirtualMode() && pipOverlay != null) {
            pipOverlay.setNeedsAttention(blocked != null);
        }
        if (blocked != null) {
            current = new Generation(nextGen(), -1, targetDisplayId());
            screen.put("truncated", false);
            screen.put("node_count", 0);
            screen.put("error", "blocked_app");
            screen.put("blocked_package", blocked);
            if (compact) screen.put("tree", "");
            else screen.put("nodes", new JSONArray());
            return cap;
        }

        if (root == null) {
            current = new Generation(nextGen(), -1, targetDisplayId());
            screen.put("truncated", false);
            screen.put("node_count", 0);
            screen.put("error", "no_active_window");
            if (compact) screen.put("tree", "");
            else screen.put("nodes", new JSONArray());
            return cap;
        }

        int[] capSize = screenSize();
        screen.put("screen_width", capSize[0]);
        screen.put("screen_height", capSize[1]);
        boolean[] truncated = {false};
        int[] hidden = {0};
        List<ScreenTree.N> kept = ScreenTree.lines(root, onlyInteractive, truncated, hidden, capSize[0], capSize[1]);

        int omitted = 0;
        if (kept.size() > limit) {
            omitted = kept.size() - limit;
            kept = ScreenTree.trim(kept, limit, capSize[1]);
            truncated[0] = true;
        }

        Generation prev = current;
        Map<String, ArrayDeque<Integer>> reusable = null;
        if (prev != null && prev.snap != null && prev.windowId == root.getWindowId()
                && prev.snap.sameWindow(cap.snap) && eq(prev.snap.fgPkg, cap.snap.fgPkg)) {
            reusable = prev.copyStableIds();
        }

        Generation g = new Generation(nextGen(), root.getWindowId(), targetDisplayId(), inputSeq.get(), cap.snap);
        StringBuilder lines = new StringBuilder();
        JSONArray nodes = new JSONArray();
        int count = 0;
        for (ScreenTree.N n : kept) {
            int id = g.idFor(n, reusable);
            if (id < 0) {
                truncated[0] = true;
                break;
            }
            count++;
            if (compact) {
                if (lines.length() > 0) lines.append('\n');
                ScreenTree.appendLine(lines, id, n);
            } else {
                nodes.put(ScreenTree.nodeJson(id, n));
            }
        }
        current = g;

        screen.put("truncated", truncated[0]);
        screen.put("node_count", count);
        if (omitted > 0) screen.put("omitted", omitted);
        // Says only that something was left out, never what.
        if (hidden[0] > 0) screen.put("hidden_protected", hidden[0]);
        if (compact) screen.put("tree", lines.toString());
        else screen.put("nodes", nodes);
        return cap;
    }

    /** A selectable target, addressed by an id from the generation attached to the same result. */
    private JSONObject candidateJson(AccessibilityNodeInfo node, String matched) throws Exception {
        ScreenTree.N n = ScreenTree.describe(node);
        JSONObject o = new JSONObject();
        Generation g = current;
        int id = g == null ? -1 : g.idFor(n);
        if (id > 0) o.put("node_id", id);
        o.put("class", n.cls);
        String text = !n.text.isEmpty() ? n.text : (matched != null ? matched : "");
        if (!text.isEmpty()) o.put("text", clip(text, 120));
        if (!n.desc.isEmpty()) o.put("desc", clip(n.desc, 120));
        if (!n.hint.isEmpty()) o.put("hint", clip(n.hint, 80));
        if (!n.resId.isEmpty()) o.put("res_id", n.resId);
        if (n.password) o.put("password", true);
        o.put("bounds", boundsJson(n.b));
        return o;
    }

    /** A text match, reported as the row it belongs to so its id is one the tree shows. */
    private JSONObject matchJson(AccessibilityNodeInfo match, String matched) throws Exception {
        AccessibilityNodeInfo row = actionableAncestor(match, false);
        return candidateJson(row != null ? row : match, matched);
    }

    /**
     * For reads that no input preceded: if the screen is in the middle of a
     * transition, let it finish, since a tree taken halfway mixes two screens
     * and reports bounds that are still moving.
     */
    private void steadyScreen() {
        long t = now();
        long eventAt = activeUiEventAt();
        boolean busy = t - eventAt < 150;
        if (isVirtualMode()) {
            if (busy) settle(t, 120, 450);
            refreshCache();
            return;
        }
        if (busy) settle(t, 150, 700);
        String sig = windowsSignature();
        if (busy || sig == null) {
            waitLayoutStable(Prefs.fastModeEnabled(this) ? 500 : 900);
            refreshCache();
        }
    }

    public JSONObject getTree(JSONObject p) throws Exception {
        steadyScreen();
        return new JSONObject().put("screen", captureScreen(p));
    }

    /**
     * 无副作用只读起点探测：绝不自动新建虚拟屏或启动应用，仅读取当前指定屏幕的受保护状态、帧时间戳与轻量界面树。
     */
    public JSONObject probeScreenPassive(boolean wantVirtual) throws Exception {
        JSONObject out = new JSONObject();
        VirtualDisplayController vd = VirtualDisplayController.get();
        boolean vActive = vd.isActive();
        out.put("ok", true);
        out.put("display_mode", wantVirtual ? "virtual" : "main");
        out.put("virtual_active", vActive);
        out.put("virtual_display_active", vActive);
        out.put("virtual_enabled", Prefs.virtualDisplayEnabled(this));
        out.put("screen_on", isScreenOn());
        out.put("is_locked", isLocked());
        if (wantVirtual) {
            if (!vActive) {
                out.put("screen_available", false);
                out.put("display_id", -1);
                out.put("package", "");
                out.put("frame_nanos", 0L);
                return out;
            }
            out.put("display_id", vd.getDisplayId());
            out.put("frame_nanos", vd.lastFrameNanos());
            if (sensitiveOnScreen() != null) {
                out.put("screen_available", false);
                out.put("protected", true);
                out.put("package", "");
                return out;
            }
            JSONObject treeParams = new JSONObject()
                    .put("compact", true)
                    .put("only_interactive", false)
                    .put("max_nodes", 240);
            JSONObject scr = captureScreen(treeParams);
            out.put("screen_available", true);
            out.put("package", scr.optString("package", vd.getActivePackage()));
            out.put("screen", scr);
            return out;
        }
        beginMainScreenOverride();
        try {
            out.put("display_id", Display.DEFAULT_DISPLAY);
            out.put("frame_nanos", System.nanoTime());
            if (sensitiveOnScreen() != null) {
                out.put("screen_available", false);
                out.put("protected", true);
                out.put("package", "");
                return out;
            }
            JSONObject treeParams = new JSONObject()
                    .put("compact", true)
                    .put("only_interactive", false)
                    .put("max_nodes", 240);
            JSONObject scr = captureScreen(treeParams);
            out.put("screen_available", true);
            out.put("package", scr.optString("package", lastPackage == null ? "" : lastPackage));
            out.put("screen", scr);
            return out;
        } finally {
            endMainScreenOverride();
        }
    }

    /**
     * Settles after an input and attaches the resulting screen. window_changed
     * and app_changed are observations of what the input led to, not errors.
     */
    public void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p) throws Exception {
        finishAction(out, before, actionAt, p, ChangeWait.CAP_MS, null);
    }

    public void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p,
            long maxCapMs) throws Exception {
        finishAction(out, before, actionAt, p, maxCapMs, null);
    }

    private void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p,
            ChangeWait.BoolSupplier clickFallback) throws Exception {
        finishAction(out, before, actionAt, p, ChangeWait.CAP_MS, clickFallback);
    }

    private void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p,
            long maxCapMs, ChangeWait.BoolSupplier clickFallback) throws Exception {
        boolean tree = p.optBoolean("return_tree", true);
        // A click may be followed by a guarded screenshot RPC instead of a tree.
        if (!tree && !Boolean.TRUE.equals(p.opt("return_screenshot"))) return;

        if (isVirtualMode()) {
            final int[] beforeLuma = stepBeforeLuma;
            final String beforeSig = stepBeforeTreeSig;
            stepBeforeLuma = null;
            stepBeforeTreeSig = null;
            long remaining = Math.max(180L, (actionAt + FINISH_TOTAL_BUDGET_MS) - now());
            long capMs = Math.min(Math.min(ChangeWait.CAP_MS, maxCapMs), remaining);
            final long[] lastTreeEvent = { -1L };
            final long[] lastTreeCheckAt = { 0L };
            final boolean[] lastTreeDiff = { false };
            ChangeWait.awaitStableChange(
                    PhoneAccessibilityService::now,
                    PhoneAccessibilityService::sleep,
                    () -> VirtualDisplayController.get().latestLumaGrid(),
                    () -> Math.max(0L, now() - Math.max(lastVirtualUiEventAt, actionAt)),
                    () -> {
                        if (beforeSig == null) return false;
                        if (lastTreeDiff[0]) return true;
                        long ev = lastVirtualUiEventAt;
                        long t = now();
                        if (ev == lastTreeEvent[0] && t - lastTreeCheckAt[0] < 60L) {
                            return false;
                        }
                        lastTreeEvent[0] = ev;
                        lastTreeCheckAt[0] = t;
                        refreshCache();
                        String cur = quickTreeSignature();
                        lastTreeDiff[0] = cur == null || !cur.equals(beforeSig);
                        return lastTreeDiff[0];
                    },
                    beforeLuma,
                    clickFallback,
                    capMs);
            refreshCache();
        } else if (Prefs.fastModeEnabled(this)) {
            settle(actionAt, 160, 900);
            long stableBudget = Math.min(700, Math.max(250, (actionAt + FINISH_TOTAL_BUDGET_MS) - now()));
            waitLayoutStable(stableBudget);
            refreshCache();
        } else {
            settle(actionAt, SETTLE_QUIET_MS, SETTLE_MAX_MS);
            long stableBudget = Math.min(1200, Math.max(400, (actionAt + FINISH_TOTAL_BUDGET_MS) - now()));
            waitLayoutStable(stableBudget);
            refreshCache();
        }

        if (!tree) return;
        Capture cap = capture(p);
        if (before != null) {
            out.put("window_changed", !before.sameWindow(cap.snap));
            out.put("app_changed", !eq(before.fgPkg, cap.snap.fgPkg));
        }
        out.put("screen", cap.screen);
    }

    /** The screen attached to a failed input, after whatever it set off has settled. */
    public JSONObject captureAfterFailure(JSONObject p) throws Exception {
        settle(now(), 150, 600);
        waitLayoutStable(800);
        refreshCache();
        return captureScreen(p);
    }

    // ---------------------------------------------------------------- traversal & selectors

    private interface Visitor {
        /** @return false to stop the walk */
        boolean visit(AccessibilityNodeInfo n);
    }

    /** Document-order walk over the visible nodes under root. */
    private static void walk(AccessibilityNodeInfo root, Visitor v) {
        walk(root, v, Long.MAX_VALUE);
    }

    /**
     * The same walk, ending by limit (an uptime) when that comes before its
     * own {@link #CAPTURE_BUDGET_MS}: a loop of reads (read_list) passes its
     * RPC deadline, so no read starts a fresh budget past it. The return value
     * distinguishes a complete search from a stopped or partially hidden one.
     */
    private static boolean walk(AccessibilityNodeInfo root, Visitor v, long limit) {
        if (root == null || isProtectedNode(root)) return false;
        boolean complete = true;
        ArrayDeque<AccessibilityNodeInfo> stack = new ArrayDeque<>();
        stack.push(root);
        int visited = 0;
        long deadline = Math.min(now() + CAPTURE_BUDGET_MS, limit);
        while (!stack.isEmpty() && visited < MAX_VISIT && now() < deadline) {
            AccessibilityNodeInfo n = stack.pop();
            visited++;
            if (!v.visit(n)) return false;
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c == null || isProtectedNode(c)) complete = false;
                else if (c.isVisibleToUser()) stack.push(c);
            }
        }
        return complete && stack.isEmpty();
    }

    /** Text and description a node shows, minus placeholders and passwords. */
    private static String[] shownText(AccessibilityNodeInfo n) {
        String t = isPasswordNode(n) ? "" : realText(n).trim();
        String d = str(n.getContentDescription());
        if (isProtectedText(n, t) || isProtectedText(n, d)) return new String[] {"", ""};
        return new String[] {ownSafe(n, t), ownSafe(n, d)};
    }

    /**
     * The node itself when it is clickable, else the nearest clickable ancestor
     * that is still "the same control": the climb stops at a scrolling container
     * or anything covering most of the screen (a clickable WebView or root), which
     * would turn a click on a label into a click on the page.
     */
    private AccessibilityNodeInfo actionableAncestor(AccessibilityNodeInfo n, boolean longClick) {
        int[] size = screenSize();
        long half = (long) size[0] * size[1] / 2;
        Rect b = new Rect();
        AccessibilityNodeInfo cur = n;
        for (int up = 0; up < 7 && cur != null; up++) {
            if (up > 0) {
                if (cur.isScrollable()) return null;
                cur.getBoundsInScreen(b);
                if ((long) b.width() * b.height() > half) return null;
            }
            if (longClick ? cur.isLongClickable() : cur.isClickable()) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    /**
     * The selector in an action's parameters (text, desc, hint, text_regex,
     * res_id, class, within, index), or null when none of its keys is set.
     * A bad text_regex is invalid_regex; nothing is sent.
     */
    static Selector selectorFrom(JSONObject p) throws BridgeException {
        if (p == null) return null;
        try {
            Selector within = null;
            Object w = p.opt("within");
            // A within that names nothing (blank string or empty/blank object) is
            // refused, not dropped: dropping it would widen the match to the whole screen.
            if (w != null && !JSONObject.NULL.equals(w)) {
                if (w instanceof String) {
                    if (Selector.blank((String) w)) {
                        throw BridgeException.notSent("invalid_args",
                                "within is blank: give a text, #res_id or an object.");
                    }
                    within = Selector.ofString((String) w);
                    if (within == null || within.isEmpty()) {
                        throw BridgeException.notSent("invalid_args",
                                "within needs a key: text, desc, hint, text_regex, res_id or class.");
                    }
                } else if (w instanceof JSONObject) {
                    JSONObject o = (JSONObject) w;
                    within = new Selector(optStr(o, "text"), optStr(o, "desc"), optStr(o, "hint"),
                            optStr(o, "text_regex"), optStr(o, "res_id"), optStr(o, "class"), null, null);
                    if (within.isEmpty()) {
                        throw BridgeException.notSent("invalid_args",
                                "within needs a key: text, desc, hint, text_regex, res_id or class.");
                    }
                } else {
                    throw BridgeException.notSent("invalid_args", "within must be a string or an object.");
                }
            }
            Integer index = optInt(p, "index");
            if (index != null && index < 0) {
                throw BridgeException.notSent("invalid_args", "index must be 0 or more.");
            }
            Selector sel = new Selector(optStr(p, "text"), optStr(p, "desc"), optStr(p, "hint"),
                    optStr(p, "text_regex"), optStr(p, "res_id"), optStr(p, "class"), within, index);
            return sel.isEmpty() ? null : sel;
        } catch (Selector.InvalidRegex e) {
            throw BridgeException.notSent("invalid_regex", e.getMessage());
        }
    }

    /** A node the selector matched, with how well. */
    private static final class Hit {
        final AccessibilityNodeInfo node;
        final int quality;

        Hit(AccessibilityNodeInfo node, int quality) {
            this.node = node;
            this.quality = quality;
        }
    }

    /**
     * Every visible node under root the selector matches, in document order,
     * limited to the inside of the within containers when there are any.
     * Protected nodes are skipped by the walk and protected text never
     * matches (shownText). Returns null when within matches no container.
     */
    private List<Hit> collectMatches(AccessibilityNodeInfo root, Selector sel) throws BridgeException {
        return collectMatches(root, sel, Long.MAX_VALUE);
    }

    private List<Hit> collectMatches(AccessibilityNodeInfo root, Selector sel, final long limit) throws BridgeException {
        List<AccessibilityNodeInfo> scopes = new ArrayList<>();
        List<Hit> containers = null;
        if (sel.within != null) {
            containers = collectMatches(root, sel.within, limit);
            List<Hit> best = bestQuality(containers);
            if (best.isEmpty()) return null;
            for (Hit h : best) scopes.add(h.node);
        } else {
            scopes.add(root);
        }
        List<Hit> hits = matchInside(scopes, sel, sel.within != null, limit);
        if (!hits.isEmpty() || sel.within == null) return hits;
        // A list row rarely labels itself: the label is a sibling of the
        // button inside a plain row container. When nothing matched inside
        // the nodes within named, look inside the rows that hold them.
        List<AccessibilityNodeInfo> rows = new ArrayList<>();
        for (Hit h : bestQuality(containers)) {
            AccessibilityNodeInfo row = rowContainer(h.node);
            if (row != null && !rows.contains(row)) rows.add(row);
        }
        return rows.isEmpty() ? hits : matchInside(rows, sel, true, limit);
    }

    /** Every node under the scopes the selector matches, in document order; skipScope leaves the scopes out. */
    private List<Hit> matchInside(List<AccessibilityNodeInfo> scopes, Selector sel, final boolean skipScope,
            final long limit) throws BridgeException {
        final boolean wantHint = sel.hint != null;
        final Map<AccessibilityNodeInfo, Hit> out = new LinkedHashMap<>();
        try {
            for (final AccessibilityNodeInfo scope : scopes) {
                walk(scope, n -> {
                    if (skipScope && n.equals(scope)) return true;
                    String[] td = shownText(n);
                    String hint = "";
                    if (wantHint) {
                        hint = str(n.getHintText());
                        if (isProtectedText(n, hint)) hint = "";
                        hint = ownSafe(n, hint);
                    }
                    int q = sel.match(td[0], td[1], hint, str(n.getViewIdResourceName()), str(n.getClassName()));
                    if (q != Selector.NONE && !out.containsKey(n)) out.put(n, new Hit(n, q));
                    return true;
                }, limit);
            }
        } catch (Selector.RegexTimeout e) {
            throw BridgeException.notSent("invalid_regex", e.getMessage() + "; simplify the pattern.");
        }
        return new ArrayList<>(out.values());
    }

    /** A list or scrolling container, by what it does or what it is. */
    private static boolean isListLike(AccessibilityNodeInfo n) {
        if (n.isScrollable() || n.getCollectionInfo() != null) return true;
        String cls = str(n.getClassName());
        return cls.endsWith("RecyclerView") || cls.endsWith("ListView") || cls.endsWith("GridView")
                || cls.endsWith("ScrollView");
    }

    /**
     * The row or card a label sits in, for within: climbing from the label
     * to the nearest list (through wrappers of any size), the child of the
     * list on the way, narrowed down past wrappers as tall as the list and
     * past sections that hold other rows with labels of their own. Without
     * a list, the nearest clickable ancestor that is not most of the screen.
     * Never the list, the root or a container covering most of the screen;
     * null when there is no such row or the label is the row itself, so a
     * button in a neighbouring row is never taken for the label's.
     */
    private AccessibilityNodeInfo rowContainer(AccessibilityNodeInfo label) {
        int[] size = screenSize();
        long big = (long) size[0] * size[1] * 3 / 4;
        List<AccessibilityNodeInfo> path = new ArrayList<>();
        path.add(label);
        Rect b = new Rect();
        AccessibilityNodeInfo cur = label.getParent();
        for (int up = 0; up < 16 && cur != null; up++) {
            if (isListLike(cur)) return rowIn(cur, path);
            if (cur.getParent() == null) break;
            path.add(cur);
            cur = cur.getParent();
        }
        for (int i = 1; i < path.size(); i++) {
            path.get(i).getBoundsInScreen(b);
            if ((long) b.width() * b.height() > big) break;
            if (path.get(i).isClickable()) return path.get(i);
        }
        return null;
    }

    /** rowContainer once it found the list: path runs from the label up to the list's child. */
    private static AccessibilityNodeInfo rowIn(AccessibilityNodeInfo listNode, List<AccessibilityNodeInfo> path) {
        Rect list = new Rect();
        listNode.getBoundsInScreen(list);
        Rect b = new Rect();
        int cand = path.size() - 1;
        while (cand >= 1) {
            AccessibilityNodeInfo c = path.get(cand);
            c.getBoundsInScreen(b);
            // ScrollView > LinearLayout > rows: the wrapper is not a row.
            boolean wrapper = visibleChildren(c).size() >= 2
                    && b.height() * 10L >= list.height() * 9L && b.width() * 10L >= list.width() * 9L;
            if (!wrapper && !holdsOtherRows(c, path.get(cand - 1))) break;
            cand--;
        }
        return cand >= 1 ? path.get(cand) : null;
    }

    /**
     * Whether c is a section rather than one row: own is itself a container,
     * and beside own c holds a full-width container stacked above or below it
     * that looks like a sibling row (its own label, a clickable row, or a
     * same-class row container holding controls). When own is a leaf label, c
     * is the tightest container around it.
     */
    private static boolean holdsOtherRows(AccessibilityNodeInfo c, AccessibilityNodeInfo own) {
        if (own.getChildCount() == 0) return false;
        List<AccessibilityNodeInfo> kids = visibleChildren(c);
        if (kids.size() < 2) return false;
        Rect cb = new Rect();
        c.getBoundsInScreen(cb);
        Rect ob = new Rect();
        own.getBoundsInScreen(ob);
        Rect kb = new Rect();
        for (AccessibilityNodeInfo k : kids) {
            if (k.equals(own) || k.getChildCount() == 0) continue;
            k.getBoundsInScreen(kb);
            boolean stacked = kb.top >= ob.bottom || kb.bottom <= ob.top;
            if (!stacked || kb.width() * 10L < cb.width() * 6L) continue;
            if (hasOwnLabel(k, 0) || k.isClickable() || hasInteractive(k, 0)) return true;
        }
        return false;
    }

    /** Whether n holds any interactive control below it (a button-only sibling row). */
    private static boolean hasInteractive(AccessibilityNodeInfo n, int depth) {
        for (AccessibilityNodeInfo k : visibleChildren(n)) {
            if (k.isClickable() || k.isLongClickable() || k.isCheckable() || k.isEditable()) return true;
            if (depth < 4 && hasInteractive(k, depth + 1)) return true;
        }
        return false;
    }

    /** Whether n holds visible text outside any control below it: a row label rather than a button caption. */
    private static boolean hasOwnLabel(AccessibilityNodeInfo n, int depth) {
        for (AccessibilityNodeInfo k : visibleChildren(n)) {
            if (k.isClickable() || k.isLongClickable() || k.isCheckable() || k.isEditable()) continue;
            if (!Selector.norm(shownText(k)[0]).isEmpty()) return true;
            if (depth < 4 && hasOwnLabel(k, depth + 1)) return true;
        }
        return false;
    }

    /** The exact matches when there are any, else the partial ones. */
    private static List<Hit> bestQuality(List<Hit> hits) {
        List<Hit> exact = new ArrayList<>();
        if (hits == null) return exact;
        for (Hit h : hits) if (h.quality == Selector.EXACT) exact.add(h);
        return exact.isEmpty() ? hits : exact;
    }

    /** Sorts nodes into reading order: top to bottom, then a row left to right (Selector.readingOrder). */
    private static void sortReading(List<AccessibilityNodeInfo> nodes) {
        int n = nodes.size();
        int[] left = new int[n];
        int[] top = new int[n];
        Rect r = new Rect();
        for (int k = 0; k < n; k++) {
            nodes.get(k).getBoundsInScreen(r);
            left[k] = r.left;
            top[k] = r.top;
        }
        int[] order = Selector.readingOrder(left, top);
        List<AccessibilityNodeInfo> sorted = new ArrayList<>(n);
        for (int idx : order) sorted.add(nodes.get(idx));
        nodes.clear();
        nodes.addAll(sorted);
    }

    private static BridgeException noMatch(Selector sel, String why) {
        return BridgeException.notSent("no_match", "No visible node matches " + sel.describe()
                + (why == null ? "." : ": " + why + ".")).withScreen();
    }

    /**
     * Resolves a selector to the single target it names. An exact match wins
     * when it is unique; several distinct targets are never guessed between
     * and come back as ambiguous_selector with candidates, unless index picks
     * one of them in reading order. For a click the target is the clickable
     * control a matched label belongs to; for typing (editable) only input
     * fields count.
     */
    private AccessibilityNodeInfo resolveSelector(Selector sel, boolean longClick, boolean editable, JSONObject p)
            throws Exception {
        AccessibilityNodeInfo root = getActiveRoot();
        if (root == null) {
            throw BridgeException.notSent("no_active_window", "No active window to search.").withScreen();
        }
        List<Hit> hits = collectMatches(root, sel);
        if (hits == null) throw noMatch(sel, "no container matches within");
        if (editable) {
            List<Hit> fields = new ArrayList<>();
            for (Hit h : hits) if (h.node.isEditable()) fields.add(h);
            hits = fields;
        }
        List<Hit> pool = bestQuality(hits);
        if (pool.isEmpty()) throw noMatch(sel, editable ? "no input field" : null);

        // target -> matched node, in document order
        Map<AccessibilityNodeInfo, AccessibilityNodeInfo> targetsOf = new LinkedHashMap<>();
        Set<AccessibilityNodeInfo> clickableTargets = new HashSet<>();
        for (Hit h : pool) {
            AccessibilityNodeInfo target = h.node;
            if (!editable) {
                AccessibilityNodeInfo actionable = actionableAncestor(h.node, longClick);
                if (actionable != null) {
                    target = actionable;
                    clickableTargets.add(target);
                }
            }
            if (!targetsOf.containsKey(target)) targetsOf.put(target, h.node);
        }
        // A plain label that merely repeats the text is not a rival to a clickable target.
        List<AccessibilityNodeInfo> targets = new ArrayList<>();
        for (AccessibilityNodeInfo t : targetsOf.keySet()) if (clickableTargets.contains(t)) targets.add(t);
        if (targets.isEmpty()) targets.addAll(targetsOf.keySet());

        if (sel.index != null) {
            sortReading(targets);
            if (sel.index >= targets.size()) {
                throw noMatch(sel, "index " + sel.index + " is out of range, " + targets.size()
                        + (targets.size() == 1 ? " target matches" : " targets match"));
            }
            return targets.get(sel.index);
        }
        if (targets.size() == 1) return targets.get(0);

        sortReading(targets);
        JSONObject screen = captureScreen(p);
        JSONArray candidates = new JSONArray();
        for (AccessibilityNodeInfo t : targets) {
            if (candidates.length() >= 8) break;
            String[] td = shownText(targetsOf.get(t));
            candidates.put(candidateJson(t, !td[0].isEmpty() ? td[0] : td[1]));
        }
        throw BridgeException.notSent("ambiguous_selector",
                        targets.size() + " targets match; refusing to guess. Add index or a narrower key.")
                .put("candidates", candidates)
                .put("screen", screen);
    }

    /**
     * Read-only: every visible node a selector matches, with node_ids from a
     * fresh tree (so a later click can use them). The tree goes through
     * capture, so a protected app answers blocked_app and protected text never
     * matches.
     */
    public JSONObject find(JSONObject p) throws Exception {
        Selector sel = selectorFrom(p);
        if (sel == null) {
            throw BridgeException.failed("invalid_args",
                    "Give a selector: text, desc, hint, text_regex, res_id or class.");
        }
        int max = Math.max(1, Math.min(p.optInt("max", 50), 200));
        steadyScreen();
        JSONObject out = new JSONObject();
        AccessibilityNodeInfo root = getActiveRoot();
        List<AccessibilityWindowInfo> ws = windowsSafe();
        Generation g = reusableGeneration(ws, root);
        // A tree with too few ids left for this answer is not added to: the
        // matches start a fresh one instead of coming back without ids.
        if (g != null && g.free() < max) g = null;
        if (g != null) {
            // The screen is the one the latest tree showed: the matches join
            // that tree, and the ids it (or an earlier find) gave stay valid.
            out.put("package", g.snap.fgPkg);
        } else {
            JSONObject treeParams = new JSONObject().put("format", "json").put("max_nodes", 300);
            Capture cap = capture(treeParams);
            String err = cap.screen.optString("error", "");
            if ("blocked_app".equals(err)) {
                throw BridgeException.blockedApp(cap.screen.optString("blocked_package", ""));
            }
            out.put("package", cap.snap.fgPkg);
            root = getActiveRoot();
            if (root == null || !err.isEmpty()) {
                out.put("count", 0);
                out.put("matches", new JSONArray());
                return out;
            }
            g = current;
        }
        List<Hit> hits = collectMatches(root, sel);
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        if (hits != null) for (Hit h : bestQuality(hits)) nodes.add(h.node);
        sortReading(nodes);
        if (sel.index != null) {
            nodes = sel.index < nodes.size()
                    ? new ArrayList<>(Collections.singletonList(nodes.get(sel.index)))
                    : new ArrayList<>();
        }
        JSONArray matches = new JSONArray();
        for (AccessibilityNodeInfo node : nodes) {
            if (matches.length() >= max) break;
            ScreenTree.N n = ScreenTree.describe(node);
            if (n.hidden) continue;
            JSONObject o = new JSONObject();
            int id = g == null ? -1 : g.idFor(n);
            if (id > 0) o.put("node_id", id);
            o.put("text", clip(n.text, 500));
            o.put("desc", clip(n.desc, 300));
            o.put("hint", clip(n.hint, 120));
            o.put("res_id", n.resId);
            o.put("class", n.cls);
            o.put("bounds", boundsJson(n.b));
            o.put("clickable", n.clickable || actionableAncestor(node, false) != null);
            o.put("editable", n.editable);
            o.put("enabled", n.enabled);
            if (n.password) o.put("password", true);
            matches.put(o);
        }
        out.put("count", nodes.size());
        if (nodes.size() > matches.length()) out.put("truncated", true);
        out.put("matches", matches);
        return out;
    }

    // ---------------------------------------------------------------- gestures

    private enum Gesture { COMPLETED, CANCELLED, REJECTED, TIMEOUT }

    private Gesture runGesture(Path path, long durationMs) {
        boolean strictVirtual = isVirtualDisplayStrictlyEnforced();
        int did = targetDisplayId();
        if (strictVirtual && did <= Display.DEFAULT_DISPLAY) {
            // 已启用虚拟屏模式但无活跃虚拟屏时，绝不向真主屏注入任何触摸
            return Gesture.REJECTED;
        }
        GestureDescription.Builder builder = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs));
        if (isVirtualMode()) {
            if (Build.VERSION.SDK_INT < 30 || did <= Display.DEFAULT_DISPLAY) {
                return Gesture.REJECTED;
            }
            builder.setDisplayId(did);
        }
        GestureDescription gd = builder.build();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Gesture> result = new AtomicReference<>(Gesture.TIMEOUT);
        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                result.set(Gesture.COMPLETED);
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                result.set(Gesture.CANCELLED);
                latch.countDown();
            }
        }, null);
        if (!dispatched) return Gesture.REJECTED;
        try {
            latch.await(durationMs + 2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return result.get();
    }

    /** A cancelled or unconfirmed gesture may have touched the screen partway. */
    private static void requireCompleted(Gesture g) throws BridgeException {
        switch (g) {
            case COMPLETED:
                return;
            case REJECTED:
                throw BridgeException.notSent("gesture_rejected", "The system refused to dispatch the gesture.");
            case CANCELLED:
                throw BridgeException.unknown("gesture_cancelled",
                        "The gesture was cancelled partway and may have partly landed.").withScreen();
            default:
                throw BridgeException.unknown("gesture_timeout",
                        "The gesture was dispatched but never confirmed.").withScreen();
        }
    }

    /** How long a dispatched tap and long press keep the finger down. */
    private static final long TAP_MS = 80;
    private static final long LONG_PRESS_MS = 700;

    private Gesture tap(int x, int y, boolean longPress) {
        if (isVirtualDisplayStrictlyEnforced() && targetDisplayId() <= Display.DEFAULT_DISPLAY) {
            return Gesture.REJECTED;
        }
        if (isVirtualMode() && !longPress) {
            ShellBridge b = ShellManager.get().bridge();
            int did = targetDisplayId();
            if (b != null && did > Display.DEFAULT_DISPLAY) {
                try {
                    if (b.injectTap(did, x, y)) return Gesture.COMPLETED;
                } catch (Throwable ignored) {
                }
            }
        }
        Path p = new Path();
        p.moveTo(x, y);
        return runGesture(p, longPress ? LONG_PRESS_MS : TAP_MS);
    }

    private Gesture swipe(int x1, int y1, int x2, int y2, long durationMs) {
        if (isVirtualDisplayStrictlyEnforced() && targetDisplayId() <= Display.DEFAULT_DISPLAY) {
            return Gesture.REJECTED;
        }
        if (isVirtualMode()) {
            ShellBridge b = ShellManager.get().bridge();
            int did = targetDisplayId();
            if (b != null && did > Display.DEFAULT_DISPLAY) {
                try {
                    int steps = Math.max(4, Math.min(20, (int) (durationMs / 25)));
                    int[] xs = new int[steps + 1];
                    int[] ys = new int[steps + 1];
                    long[] times = new long[steps + 1];
                    for (int i = 0; i <= steps; i++) {
                        float frac = (float) i / steps;
                        xs[i] = Math.round(x1 + (x2 - x1) * frac);
                        ys[i] = Math.round(y1 + (y2 - y1) * frac);
                        times[i] = Math.round(durationMs * frac);
                    }
                    if (b.injectStroke(did, xs, ys, times)) return Gesture.COMPLETED;
                } catch (Throwable ignored) {
                }
            }
        }
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        return runGesture(p, durationMs);
    }

    // ---------------------------------------------------------------- screenshot

    private volatile Screenshot lastScreenshot;
    private volatile int lastScreenshotDisplayId = Display.DEFAULT_DISPLAY;

    /** One screenshot is encoded at a time, off the main thread. */
    private static final Executor SHOT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-screenshot");
        t.setDaemon(true);
        return t;
    });

    public JSONObject takeScreenshotBase64(JSONObject p) throws Exception {
        if (Build.VERSION.SDK_INT < 30) {
            throw BridgeException.failed("unsupported", "takeScreenshot requires Android 11+ (API 30)");
        }
        if (isVirtualMode()) {
            return takeVirtualScreenshotBase64(p);
        }
        if (isVirtualDisplayStrictlyEnforced()) {
            throw BridgeException.failed("virtual_display_not_active",
                    "Virtual display mode is enabled, but no virtual display is currently active. Call phone_open_app first.");
        }
        int[] size = screenSize();
        Screenshot shot = Screenshot.create(size[0], size[1], p, lastScreenshot);
        int quality = p.optInt("quality", 75);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<JSONObject> outRef = new AtomicReference<>();
        AtomicReference<BridgeException> errRef = new AtomicReference<>();

        AgentOverlay ov = overlay;
        if (ov != null) ov.suppressForScreenshot(true);
        try {
            // Copying, scaling and compressing a full-screen bitmap takes long
            // enough to stall the main thread, which also delivers this
            // service's accessibility events; the callback runs elsewhere.
            takeScreenshot(Display.DEFAULT_DISPLAY, SHOT_EXECUTOR, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshot) {
                    HardwareBuffer hb = screenshot.getHardwareBuffer();
                    Bitmap hw = null, soft = null;
                    try {
                        hw = Bitmap.wrapHardwareBuffer(hb, screenshot.getColorSpace());
                        if (hw == null) throw new IllegalStateException("Cannot wrap screenshot");
                        shot.checkSize(hw.getWidth(), hw.getHeight());
                        soft = hw.copy(Bitmap.Config.ARGB_8888, shot.drawOnSource());
                        if (soft == null) throw new IllegalStateException("Cannot copy screenshot");
                        hw.recycle();
                        hw = null;
                        outRef.set(shot.encode(soft, quality));
                    } catch (BridgeException e) {
                        errRef.set(e);
                    } catch (Exception e) {
                        errRef.set(BridgeException.failed("screenshot_failed", "Could not encode the screenshot."));
                    } finally {
                        if (hw != null) hw.recycle();
                        if (soft != null) soft.recycle();
                        hb.close();
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    errRef.set(BridgeException.failed("screenshot_failed", "takeScreenshot failed with errorCode=" + errorCode));
                    latch.countDown();
                }
            });

            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw BridgeException.failed("screenshot_timeout", "takeScreenshot timed out");
            }
        } finally {
            if (ov != null) ov.suppressForScreenshot(false);
        }
        if (errRef.get() != null) {
            throw errRef.get();
        }
        // A callback that arrives after the timeout must not replace the last delivered geometry.
        recheckScreen();
        guardPixels();
        lastScreenshot = shot;
        lastScreenshotDisplayId = Display.DEFAULT_DISPLAY;
        JSONObject out = outRef.get();
        if (out != null) {
            out.put("frame_nanos", System.nanoTime());
            out.put("display_id", Display.DEFAULT_DISPLAY);
        }
        return out;
    }

    private static boolean isBitmapBlank(Bitmap bmp) {
        return bmp == null || FrameMath.isBlack(bmp.getWidth(), bmp.getHeight(), bmp::getPixel);
    }

    private static Bitmap normalizeVirtualBitmapSize(Bitmap bmp, int targetW, int targetH) {
        if (bmp == null || targetW <= 0 || targetH <= 0) return bmp;
        if (bmp.getWidth() == targetW && bmp.getHeight() == targetH) return bmp;
        Bitmap scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true);
        if (scaled != bmp) bmp.recycle();
        return scaled;
    }

    private static final class AxCaptureResult {
        Bitmap bitmap;
        String status = "null";
    }

    private AxCaptureResult captureVirtualByAccessibility(int displayId) {
        AxCaptureResult res = new AxCaptureResult();
        if (Build.VERSION.SDK_INT < 30 || displayId <= Display.DEFAULT_DISPLAY) {
            res.status = "unsupported";
            return res;
        }
        CountDownLatch latch = new CountDownLatch(1);
        try {
            takeScreenshot(displayId, SHOT_EXECUTOR, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshot) {
                    HardwareBuffer hb = screenshot.getHardwareBuffer();
                    Bitmap hw = null;
                    try {
                        hw = Bitmap.wrapHardwareBuffer(hb, screenshot.getColorSpace());
                        if (hw != null) {
                            res.bitmap = hw.copy(Bitmap.Config.ARGB_8888, false);
                            res.status = res.bitmap != null ? "ok" : "copy_null";
                        } else {
                            res.status = "wrap_null";
                        }
                    } catch (Throwable t) {
                        res.status = "err:" + t.getClass().getSimpleName();
                    } finally {
                        if (hw != null) hw.recycle();
                        hb.close();
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    res.status = "error_" + errorCode;
                    latch.countDown();
                }
            });
            if (!latch.await(2500, TimeUnit.MILLISECONDS)) {
                res.status = "timeout";
            }
        } catch (Throwable t) {
            res.status = "err:" + t.getClass().getSimpleName();
        }
        return res;
    }

    private static final class ShellCaptureResult {
        Bitmap bitmap;
        String status = "no_bridge";
    }

    private static ShellCaptureResult captureVirtualByShell(ShellBridge b, int displayId, int targetW, int targetH) {
        ShellCaptureResult res = new ShellCaptureResult();
        if (b == null) return res;
        try {
            byte[] jpg = b.captureDisplayJpeg(displayId, 80);
            if (jpg == null || jpg.length == 0) {
                res.status = "empty";
                return res;
            }
            Bitmap bmp = normalizeVirtualBitmapSize(BitmapFactory.decodeByteArray(jpg, 0, jpg.length), targetW, targetH);
            if (bmp == null) {
                res.status = "decode_failed";
                return res;
            }
            res.bitmap = bmp;
            res.status = "ok";
        } catch (Throwable t) {
            res.status = "err:" + t.getClass().getSimpleName();
        }
        return res;
    }

    private JSONObject takeVirtualScreenshotBase64(JSONObject p) throws Exception {
        VirtualDisplayController vd = VirtualDisplayController.get();
        int did = targetDisplayId();
        long afterFrameNanos = p != null ? p.optLong("after_frame_nanos", 0L) : 0L;
        boolean requireFresh = p != null && p.optBoolean("require_fresh", false);
        if (afterFrameNanos > 0L && vd.lastFrameNanos() <= afterFrameNanos) {
            long freshEnd = now() + (requireFresh ? 900L : 500L);
            while (vd.lastFrameNanos() <= afterFrameNanos && now() < freshEnd) {
                sleep(40);
            }
        }
        Bitmap soft = vd.latestFrameBitmap();
        if (soft == null) {
            long end = now() + 1200L;
            while (soft == null && now() < end) {
                sleep(40);
                soft = vd.latestFrameBitmap();
            }
        }
        String captureMethod = "image_reader";
        long capturedFrameNanos = vd.lastFrameNanos();
        String axStatus = "";
        String shellStatus = "";
        boolean wakeAttempted = false;
        boolean wakeOk = false;
        int[] size = screenSize();
        // 要求新帧但 ImageReader 仍是旧帧时，主动触发一次实时系统采帧，避免把上一页缓存帧当目标页返回
        if (did > Display.DEFAULT_DISPLAY && afterFrameNanos > 0L && capturedFrameNanos <= afterFrameNanos) {
            AxCaptureResult axFresh = captureVirtualByAccessibility(did);
            Bitmap altFresh = normalizeVirtualBitmapSize(axFresh.bitmap, size[0], size[1]);
            axStatus = axFresh.status;
            if (altFresh != null && !isBitmapBlank(altFresh)) {
                if (soft != null) soft.recycle();
                soft = altFresh;
                captureMethod = "accessibility_display";
                capturedFrameNanos = System.nanoTime();
            } else {
                if (altFresh != null) altFresh.recycle();
                ShellCaptureResult shFresh = captureVirtualByShell(ShellManager.get().bridge(), did, size[0], size[1]);
                shellStatus = shFresh.status;
                if (shFresh.bitmap != null && !isBitmapBlank(shFresh.bitmap)) {
                    if (soft != null) soft.recycle();
                    soft = shFresh.bitmap;
                    captureMethod = "shell_screencap";
                    capturedFrameNanos = System.nanoTime();
                } else if (shFresh.bitmap != null) {
                    shFresh.bitmap.recycle();
                }
            }
        }
        if (did > Display.DEFAULT_DISPLAY && (soft == null || isBitmapBlank(soft))) {
            // 先短等一轮，消化刚重建虚拟屏或刚切 App 的首帧黑屏过渡
            long settleEnd = now() + 500L;
            while (now() < settleEnd && (soft == null || isBitmapBlank(soft))) {
                sleep(80);
                Bitmap fresh = vd.latestFrameBitmap();
                if (fresh != null && !isBitmapBlank(fresh)) {
                    if (soft != null) soft.recycle();
                    soft = fresh;
                    break;
                }
                if (fresh != null) fresh.recycle();
            }
        }
        if (did > Display.DEFAULT_DISPLAY && (soft == null || isBitmapBlank(soft))) {
            // 静默通道兜底 1：系统按虚拟屏 displayId 截图
            AxCaptureResult axRes = captureVirtualByAccessibility(did);
            Bitmap alt = normalizeVirtualBitmapSize(axRes.bitmap, size[0], size[1]);
            axStatus = axRes.status;
            if (alt != null && !isBitmapBlank(alt)) {
                if (soft != null) soft.recycle();
                soft = alt;
                captureMethod = "accessibility_display";
            } else {
                if (alt != null) axStatus = "ok_blank";
                if (soft == null) soft = alt;
                else if (alt != null) alt.recycle();

                // 静默通道兜底 2：Shizuku screencap -d
                ShellCaptureResult shRes = captureVirtualByShell(ShellManager.get().bridge(), did, size[0], size[1]);
                shellStatus = shRes.status;
                if (shRes.bitmap != null && !isBitmapBlank(shRes.bitmap)) {
                    if (soft != null) soft.recycle();
                    soft = shRes.bitmap;
                    captureMethod = "shell_screencap";
                } else {
                    if (shRes.bitmap != null) shellStatus = "ok_blank";
                    if (soft == null) {
                        soft = shRes.bitmap;
                        if (soft != null) captureMethod = "shell_screencap";
                    } else if (shRes.bitmap != null) {
                        shRes.bitmap.recycle();
                    }
                }
            }
            // 三条静默路径仍全黑且物理主屏熄灭时，短暂点亮锁屏界面（不解锁），等待最多 2.2s 并重跑三通道
            if (ShellPolicy.shouldWakeScreenForBlankScreenshot(true, isScreenOn(), isBitmapBlank(soft))) {
                wakeAttempted = true;
                ShellBridge wakeBridge = ShellManager.get().bridge();
                if (wakeBridge != null) {
                    try {
                        wakeOk = wakeBridge.wakeMainScreen();
                        if (wakeOk) {
                            long wakeEnd = now() + 2200L;
                            while (now() < wakeEnd) {
                                sleep(100);
                                Bitmap woken = normalizeVirtualBitmapSize(vd.latestFrameBitmap(), size[0], size[1]);
                                if (woken != null && !isBitmapBlank(woken)) {
                                    if (soft != null) soft.recycle();
                                    soft = woken;
                                    captureMethod = "image_reader_woken";
                                    break;
                                }
                                if (woken != null) woken.recycle();
                            }
                            if (isBitmapBlank(soft)) {
                                AxCaptureResult wokenAx = captureVirtualByAccessibility(did);
                                Bitmap wokenAxBmp = normalizeVirtualBitmapSize(wokenAx.bitmap, size[0], size[1]);
                                axStatus = wokenAxBmp != null && isBitmapBlank(wokenAxBmp) ? "ok_blank" : wokenAx.status;
                                if (wokenAxBmp != null && !isBitmapBlank(wokenAxBmp)) {
                                    if (soft != null) soft.recycle();
                                    soft = wokenAxBmp;
                                    captureMethod = "accessibility_display_woken";
                                } else if (wokenAxBmp != null) {
                                    wokenAxBmp.recycle();
                                }
                            }
                            if (isBitmapBlank(soft)) {
                                ShellCaptureResult wokenSh = captureVirtualByShell(wakeBridge, did, size[0], size[1]);
                                shellStatus = wokenSh.bitmap != null && isBitmapBlank(wokenSh.bitmap) ? "ok_blank" : wokenSh.status;
                                if (wokenSh.bitmap != null && !isBitmapBlank(wokenSh.bitmap)) {
                                    if (soft != null) soft.recycle();
                                    soft = wokenSh.bitmap;
                                    captureMethod = "shell_screencap_woken";
                                } else if (wokenSh.bitmap != null) {
                                    wokenSh.bitmap.recycle();
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (soft == null) {
            throw BridgeException.failed("screenshot_failed", "Virtual display has not produced a frame yet.");
        }
        try {
            soft = normalizeVirtualBitmapSize(soft, size[0], size[1]);
            Screenshot shot = Screenshot.create(size[0], size[1], p, lastScreenshot);
            int quality = p.optInt("quality", 75);
            shot.checkSize(soft.getWidth(), soft.getHeight());
            JSONObject out = shot.encode(soft, quality);
            boolean blank = isBitmapBlank(soft);
            recheckScreen();
            guardPixels();
            lastScreenshot = shot;
            lastScreenshotDisplayId = did;
            long finalFrameNanos = ("image_reader".equals(captureMethod) || "image_reader_woken".equals(captureMethod))
                    ? Math.max(capturedFrameNanos, vd.lastFrameNanos())
                    : System.nanoTime();
            out.put("capture_method", captureMethod);
            out.put("display_id", did);
            out.put("frame_nanos", finalFrameNanos);
            if (afterFrameNanos > 0L && finalFrameNanos <= afterFrameNanos) {
                out.put("stale_frame", true);
            }
            if (blank) {
                out.put("blank_frame", true);
                out.put("display_id", did);
                if (!axStatus.isEmpty()) out.put("ax_error", axStatus);
                if (!shellStatus.isEmpty()) out.put("shell_result", shellStatus);
                if (wakeAttempted) {
                    out.put("wake_attempted", true);
                    out.put("wake_ok", wakeOk);
                }
                out.put("hint", "Virtual display produced a blank/black frame (common while the device is locked or on a FLAG_SECURE screen). Use phone_get_tree to read UI text instead.");
            }
            return out;
        } finally {
            soft.recycle();
        }
    }

    // ---------------------------------------------------------------- click

    public JSONObject click(JSONObject p) throws Exception {
        boolean longClick = p.optBoolean("long_click", false);
        Integer nodeId = optInt(p, "node_id");
        Selector sel = nodeId == null ? selectorFrom(p) : null;
        Integer x = optInt(p, "x");
        Integer y = optInt(p, "y");
        boolean byNode = nodeId != null || sel != null;
        if (byNode && !p.isNull("screenshot_id")) {
            throw BridgeException.notSent("invalid_args", "Use screenshot_id with x and y only.");
        }
        if (!byNode && (x == null || y == null)) {
            throw BridgeException.notSent("invalid_args",
                    "Provide node_id, a selector (text, desc, text_regex, res_id, class), or x and y.");
        }
        guardInput(false);

        Snapshot before = snapshot();
        JSONObject out = new JSONObject();

        if (!byNode) {
            int tx = x;
            int ty = y;
            if (p.has("screenshot_id") && !p.isNull("screenshot_id")
                    && !ShellPolicy.isSameDisplayScope(lastScreenshotDisplayId, targetDisplayId())) {
                throw BridgeException.notSent("stale_screenshot",
                        "The last screenshot belongs to display " + lastScreenshotDisplayId + ". Take a new phone_screenshot first.");
            }
            int[] size = screenSize();
            Screenshot shot = Screenshot.forCoordinates(lastScreenshot, p, p, size[0], size[1]);
            if (shot != null) {
                int[] mapped = shot.map(x, y);
                tx = mapped[0];
                ty = mapped[1];
            }
            if (tx < 0 || ty < 0 || tx >= size[0] || ty >= size[1]) {
                throw BridgeException.notSent("out_of_bounds",
                        "(" + tx + "," + ty + ") is outside the " + size[0] + "x" + size[1] + " screen.");
            }
            aimCursor(tx, ty);
            rejectIfCovered(tx, ty, -1, true);
            cursorPress(tx, ty, longClick ? LONG_PRESS_MS : TAP_MS);
            long at = now();
            requireCompleted(tap(tx, ty, longClick));
            out.put("outcome", BridgeException.SENT);
            out.put("method", "gesture_xy");
            out.put("x", tx);
            out.put("y", ty);
            finishAction(out, before, at, p);
            return out;
        }

        boolean[] staleRebound = new boolean[]{false};
        AccessibilityNodeInfo target;
        if (nodeId == null) {
            target = resolveSelector(sel, longClick, false, p);
        } else if (p.optBoolean("_require_original_node", false)) {
            // The agent must recheck the card or conversation before changing targets.
            target = resolveNode(nodeId);
        } else {
            target = resolveNodeForClick(nodeId, longClick, staleRebound);
        }
        if (staleRebound[0]) {
            out.put("stale_node_rebound", true);
        }
        if (!target.isEnabled()) {
            throw BridgeException.notSent("node_disabled", "The target is disabled.").withScreen();
        }

        // Promote to a clickable ancestor only when the target itself is not
        // clickable, and deliver exactly one action.
        // Web DOM nodes (Chrome Custom Tabs, Android WebView, GeckoView) often
        // report ACTION_CLICK=true while only moving focus instead of firing
        // touch/pointer handlers on SPA tabs and custom controls. Deliver a
        // single real touch gesture up front so the click is never sent twice.
        // prefer_gesture=true 时跳过可能空转的 ACTION_CLICK，直接按可视交集中心坐标下发真实手势触摸（适配高德/AJX 等自定义控件）
        boolean explicitGesture = p.optBoolean("prefer_gesture", false);
        boolean isWeb = isWebContentNode(target);
        boolean preferGesture = explicitGesture || isWeb;
        AccessibilityNodeInfo actionable = actionableAncestor(target, longClick);
        // Either way the input lands on the target's centre; bring the cursor there first.
        aimCursorAt(target, false);
        long at = now();
        if (!preferGesture && actionable != null) {
            cursorPressNode(target, longClick);
            boolean ok = actionable.performAction(longClick
                    ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            long took = now() - at;
            if (ok) {
                out.put("outcome", BridgeException.SENT);
                out.put("method", "accessibility_action");
                if (!actionable.equals(target)) out.put("promoted_to_parent", true);
                // 无障碍 ACTION_CLICK 已返回成功时绝不追加坐标兜底点击，防止切页后误点新界面同位置控件（如付款码）
                finishAction(out, before, at, p);
                return out;
            }
            if (took > SLOW_ACTION_MS) {
                // A slow refusal is not proof that nothing happened; tapping as
                // well could click twice.
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the click; it may still have registered.")
                        .withScreen();
            }
        }

        Rect r = new Rect();
        target.getBoundsInScreen(r);
        int[] size = screenSize();
        boolean onScreen = r.intersect(0, 0, size[0], size[1]) && r.width() >= 4 && r.height() >= 4;
        if (onScreen) {
            int cx = r.centerX();
            int cy = r.centerY();
            rejectIfCovered(cx, cy, target.getWindowId(), false);
            cursorPress(cx, cy, longClick ? LONG_PRESS_MS : TAP_MS);
            at = now();
            requireCompleted(tap(cx, cy, longClick));
            out.put("outcome", BridgeException.SENT);
            out.put("method", isWeb ? "gesture_web" : (explicitGesture ? "gesture_direct" : "gesture_bounds_fallback"));
            out.put("x", cx);
            out.put("y", cy);
            finishAction(out, before, at, p);
            return out;
        }
        if (preferGesture && actionable != null) {
            cursorPressNode(target, longClick);
            at = now();
            boolean ok = actionable.performAction(longClick
                    ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            long took = now() - at;
            if (ok) {
                out.put("outcome", BridgeException.SENT);
                out.put("method", "accessibility_action");
                if (!actionable.equals(target)) out.put("promoted_to_parent", true);
                finishAction(out, before, at, p);
                return out;
            }
            if (took > SLOW_ACTION_MS) {
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the click; it may still have registered.")
                        .withScreen();
            }
        }
        throw BridgeException.notSent("not_visible", "The target is off screen.").withScreen();
    }

    /**
     * Whether node is a DOM node inside a WebView / Chrome Custom Tab / browser
     * engine (as opposed to the browser's own native toolbar or an Android view).
     */
    private static boolean isWebContentNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            Bundle extras = node.getExtras();
            if (extras != null && extras.containsKey("AccessibilityNodeInfo.chromeRole")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        AccessibilityNodeInfo cur = node;
        for (int up = 0; up < 48 && cur != null; up++) {
            CharSequence cls = cur.getClassName();
            if (cls != null) {
                String c = cls.toString();
                if ("android.webkit.WebView".equals(c) || c.endsWith(".WebView") || c.endsWith(".GeckoView")) {
                    return up > 0;
                }
            }
            cur = cur.getParent();
        }
        return false;
    }

    // ---------------------------------------------------------------- type

    private static String normalize(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFC);
        return n.replace("\r\n", "\n").replace('\u00a0', ' ').trim();
    }

    // A new identity for every start/restart. Android can return a new wrapper on
    // each getCurrentInputConnection(), even within the same session.
    private volatile ImeEditor currentEditor;

    @Override
    public InputMethod onCreateInputMethod() {
        return new InputMethod(this) {
            @Override public void onStartInput(EditorInfo info, boolean restarting) {
                currentEditor = getCurrentInputStarted() ? ImeEditor.start(info, getCurrentInputConnection()) : null;
            }

            @Override public void onFinishInput() {
                currentEditor = null;
            }
        };
    }

    private ImeEditor editorFor(AccessibilityNodeInfo target, ImeEditor previous, long waitMs) {
        if (Build.VERSION.SDK_INT < 33 || target.getPackageName() == null) return null;
        long end = now() + waitMs;
        while (true) {
            ImeEditor e = currentEditor;
            if (e != null && e != previous && e.pkg != null && !e.pkg.isEmpty()
                    && e.pkg.contentEquals(target.getPackageName())) return e;
            if (now() >= end) return null;
            sleep(25);
        }
    }

    private void guardEditor(ImeEditor e) throws BridgeException {
        if (BridgeService.PACKAGE.equals(e.pkg)) {
            throw BridgeException.guarded("protected_ui", "AgentHand cannot be operated remotely.");
        }
        if (Prefs.sensitiveGuardEnabled(this) && SensitiveApps.isSensitive(e.pkg)) {
            throw BridgeException.blockedApp(e.pkg);
        }
    }

    /** Never use the remembered foreground package as evidence of an input target. */
    private boolean editorWindow(ImeEditor e, int windowId, boolean direct) throws BridgeException {
        guardEditor(e);
        if (e.pkg == null || e.pkg.isEmpty() || windowId < 0 || currentEditor != e) return false;
        if (direct && SYSTEM_UI.equals(e.pkg)) return false;
        List<AccessibilityWindowInfo> windows = windowsSafe();
        if (direct && imeBounds(windows) == null) return false;
        boolean found = false;
        for (AccessibilityWindowInfo w : windows) {
            if (w.getId() == windowId) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !w.isFocused()
                        || !e.pkg.equals(windowPackage(w)) || (direct && !w.isActive())) return false;
                found = true;
            } else if (w.isFocused() || (direct && (w.isActive()
                    || w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION))) {
                return false;
            }
        }
        return found;
    }

    private void checkEditor(ImeEditor e, int windowId, AccessibilityNodeInfo target, long deadline, boolean submitting)
            throws BridgeException {
        guardInput(false);
        recheckScreen();
        if (!editorWindow(e, windowId, target == null) || (target != null
                && (!target.refresh() || !target.isFocused() || !target.isEnabled() || !target.isVisibleToUser()
                || isProtectedNode(target) || (!submitting && isPasswordNode(target))
                || !e.pkg.equals(str(target.getPackageName()))))
                || currentEditor != e || now() >= deadline) {
            throw BridgeException.notSent("ime_changed", "The editor is no longer available.");
        }
    }

    private JSONObject typeDirect(JSONObject p, ImeEditor e, int windowId, String text, boolean append,
            boolean submit, long deadline) throws Exception {
        if (e.password || !e.textEditor) {
            throw BridgeException.notSent(e.password ? "ime_password" : "ime_unsupported",
                    e.password ? "Direct input cannot edit passwords." : "Direct input requires a text editor.");
        }
        Snapshot before = snapshot();
        long at = now();
        ImeEditor.Check check = () -> checkEditor(e, windowId, null, deadline, false);
        boolean matches;
        try {
            matches = e.write(text, append, null, check);
        } catch (BridgeException ex) {
            if (BridgeException.UNKNOWN.equals(ex.outcome)) {
                ex.put("method", "ime_direct").put("value_matches", JSONObject.NULL);
                if (submit) ex.put("submit_sent", false);
            }
            throw ex;
        }
        if (!matches) {
            BridgeException ex = BridgeException.unknown("ime_unverified", "The editor did not show the requested text.")
                    .put("method", "ime_direct").put("value_matches", false);
            if (submit) ex.put("submit_sent", false).put("submit_reason", "value_mismatch");
            throw ex;
        }
        JSONObject out = new JSONObject().put("outcome", BridgeException.SENT)
                .put("method", "ime_direct").put("value_matches", true);
        if (submit) {
            out.put("ime_action", imeActionName(e.action));
            if (e.noEnter) out.put("ime_no_enter_action", true);
            if (!e.canSubmitDirect()) {
                out.put("submit_sent", false).put("submit_reason", "no_ime_action");
            } else {
                try {
                    check.check();
                } catch (BridgeException ex) {
                    // The text was already delivered. Never invite a retry of the whole input.
                    return out.put("error_code", ex.code).put("error", ex.getMessage())
                            .put("submit_sent", false).put("submit_reason", ex.code);
                }
                at = now();
                try {
                    e.submit();
                } catch (BridgeException ex) {
                    throw ex.put("method", "ime_direct").put("value_matches", true)
                            .put("submit_sent", JSONObject.NULL);
                }
                out.put("submit_sent", true).put("submit_method", "editor_action");
                settle(at, SETTLE_QUIET_MS, SETTLE_MAX_MS);
                refreshCache();
                Snapshot after = snapshot();
                out.put("submit_effect", !eq(before.fgPkg, after.fgPkg) ? "app_changed"
                        : !before.sameWindow(after) ? "window_changed"
                        : imeBounds(windowsSafe()) == null ? "ime_hidden" : "none_observed");
            }
        }
        finishAction(out, before, at, p);
        return out;
    }

    private static String imeActionName(int action) {
        switch (action) {
            case EditorInfo.IME_ACTION_GO:
                return "go";
            case EditorInfo.IME_ACTION_SEARCH:
                return "search";
            case EditorInfo.IME_ACTION_SEND:
                return "send";
            case EditorInfo.IME_ACTION_NEXT:
                return "next";
            case EditorInfo.IME_ACTION_DONE:
                return "done";
            case EditorInfo.IME_ACTION_PREVIOUS:
                return "previous";
            case EditorInfo.IME_ACTION_NONE:
                return "none";
            default:
                return "unspecified";
        }
    }

    private static boolean isRealImeAction(int action) {
        return action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_SEARCH
                || action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_NEXT
                || action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_ACTION_PREVIOUS;
    }

    private static boolean hasAction(AccessibilityNodeInfo n, int actionId) {
        for (AccessibilityAction a : n.getActionList()) {
            if (a.getId() == actionId) return true;
        }
        return false;
    }

    private AccessibilityNodeInfo focusedInput() {
        if (isVirtualMode()) {
            // 虚拟屏模式下严禁调用全局 findFocus(FOCUS_INPUT)，防止串取主屏应用焦点
            AccessibilityNodeInfo root = getActiveRoot();
            if (root != null) {
                AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null && f.isEditable() && f.isVisibleToUser() && f.isEnabled()) return f;
            }
            for (AccessibilityWindowInfo w : windowsSafe()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo wr = null;
                try {
                    wr = w.getRoot();
                } catch (Exception ignored) {
                }
                if (wr == null) continue;
                AccessibilityNodeInfo f = wr.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null && f.isEditable() && f.isVisibleToUser() && f.isEnabled()) return f;
            }
            return null;
        }
        AccessibilityNodeInfo f = null;
        try {
            f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        } catch (Exception ignored) {
        }
        if (f == null) {
            AccessibilityNodeInfo root = getActiveRoot();
            if (root != null) f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        }
        return f != null && f.isEditable() && f.isVisibleToUser() ? f : null;
    }

    private boolean focusVirtualTargetForTyping(AccessibilityNodeInfo target) {
        if (target.isFocused()) return true;
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        if (waitFocused(target, 180)) return true;
        Rect r = new Rect();
        target.getBoundsInScreen(r);
        int[] size = screenSize();
        if (r.intersect(0, 0, size[0], size[1]) && r.width() >= 4 && r.height() >= 4) {
            try {
                requireCompleted(tap(r.centerX(), r.centerY(), false));
            } catch (Throwable ignored) {
            }
            if (waitFocused(target, 350)) return true;
        }
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        return waitFocused(target, 250);
    }

    private static boolean waitFocused(AccessibilityNodeInfo n, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            if (n.refresh() && n.isFocused()) return true;
            if (now() >= end) return false;
            sleep(20);
        }
    }

    public JSONObject typeText(JSONObject p, long deadline) throws Exception {
        String text = p.has("text") && !p.isNull("text") ? p.getString("text") : null;
        boolean submit = p.optBoolean("submit", false);
        boolean append = p.optBoolean("append", false);
        Integer nodeId = optInt(p, "node_id");
        if (text == null && !submit) {
            throw BridgeException.notSent("invalid_args", "text is required unless submit is true.");
        }
        Selector targetSel = null;
        Object t = p.opt("target");
        if (nodeId == null && t instanceof JSONObject) {
            targetSel = selectorFrom((JSONObject) t);
        } else if (nodeId == null && t instanceof String && !Selector.blank((String) t)) {
            targetSel = selectorFrom(new JSONObject().put("text", t));
        }
        if (nodeId == null && t != null && t != JSONObject.NULL && targetSel == null) {
            throw BridgeException.notSent("invalid_args",
                    "target needs a key: text, desc, hint, text_regex, res_id or class.");
        }
        guardInput(false);

        AccessibilityNodeInfo target;
        if (targetSel != null) {
            target = resolveSelector(targetSel, false, true, p);
        } else if (nodeId != null) {
            target = resolveNode(nodeId);
            if (!target.isEditable()) {
                throw BridgeException.notSent("not_editable", "node_id " + nodeId + " is not an input field.")
                        .withScreen();
            }
        } else {
            // Typing into whichever field happens to come first would put text
            // in the wrong place without anyone noticing.
            target = focusedInput();
            if (target == null && isVirtualMode()) {
                long focusEnd = now() + 250L;
                while (target == null && now() < focusEnd) {
                    sleep(50);
                    target = focusedInput();
                }
            }
            if (target == null) {
                JSONArray candidates = new JSONArray();
                List<AccessibilityNodeInfo> editables = new ArrayList<>();
                List<AccessibilityNodeInfo> visibleEnabledEditables = new ArrayList<>();
                AccessibilityNodeInfo root = getActiveRoot();
                ImeEditor editor = currentEditor;
                boolean[] passwordVisible = {false};
                boolean complete = walk(root, n -> {
                    if (isPasswordNode(n)) passwordVisible[0] = true;
                    if (n.isEditable()) {
                        editables.add(n);
                        if (n.isVisibleToUser() && n.isEnabled() && !isPasswordNode(n)) {
                            visibleEnabledEditables.add(n);
                        }
                    }
                    return editables.size() < 8;
                }, deadline);
                if (ShellPolicy.shouldAutoSelectSingleEditable(
                        isVirtualMode(), visibleEnabledEditables.size(), passwordVisible[0])) {
                    target = visibleEnabledEditables.get(0);
                } else {
                    if (Build.VERSION.SDK_INT >= 33 && Boolean.TRUE.equals(p.opt("ime_fallback"))
                            && !p.has("node_id") && !p.has("target") && text != null && complete && editables.isEmpty()
                            && !passwordVisible[0] && editor != null && editorWindow(editor, root.getWindowId(), true)
                            && editor.pkg.equals(str(root.getPackageName()))) {
                        return typeDirect(p, editor, root.getWindowId(), text, append, submit, deadline);
                    }
                    JSONObject screen = captureScreen(p);
                    for (AccessibilityNodeInfo e : editables) candidates.put(candidateJson(e, null));
                    String hint = "Tap the intended field and check the keyboard and app before typing.";
                    if (!editables.isEmpty()) {
                        hint = "Use a candidate's node_id only if it is the intended field. Otherwise tap the intended field.";
                    } else if (Build.VERSION.SDK_INT >= 33 && complete && !passwordVisible[0]
                            && screen.optBoolean("ime_visible")) {
                        if (text == null) {
                            hint = "Direct input requires text. To submit an existing draft, check it and tap the app's action button.";
                        } else if (!Boolean.TRUE.equals(p.opt("ime_fallback"))) {
                            hint = "Confirm the intended non-password field and keyboard are active, then try ime_fallback:true with text and no node_id or target.";
                        } else {
                            hint = "No unambiguous editor session. Check the app, dismiss overlapping windows and tap the intended field.";
                        }
                    }
                    throw BridgeException.notSent("no_focused_field", "No input field is focused.")
                            .put("hint", hint).put("candidates", candidates)
                            .put("screen", screen);
                }
            }
        }
        if (!target.isEnabled()) {
            throw BridgeException.notSent("node_disabled", "The field is disabled.").withScreen();
        }

        // Typing has no touch point; the cursor only goes to the field it is about to fill.
        aimCursorAt(target, true);

        Snapshot before = snapshot();
        boolean imeBefore = imeBounds(windowsSafe()) != null;
        if (isProtectedNode(target)) throw BridgeException.blockedApp(str(target.getPackageName()));
        if (BridgeService.PACKAGE.equals(str(target.getPackageName()))) {
            throw BridgeException.guarded("protected_ui", "AgentHand cannot be operated remotely.");
        }
        JSONObject out = new JSONObject();
        long at = now();

        // A focus action can finish before onStartInput arrives for the new field.
        // Never use the previous field's session, even within the same package.
        ImeEditor previous = target.isFocused() ? null : currentEditor;
        if (!target.isFocused()) {
            if (isVirtualMode()) {
                if (text == null || !hasAction(target, AccessibilityAction.ACTION_SET_TEXT.getId())) {
                    focusVirtualTargetForTyping(target);
                } else {
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                    waitFocused(target, 150);
                }
            } else {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                if (!waitFocused(target, 300)) {
                    target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    waitFocused(target, 400);
                }
            }
        }

        ImeEditor fieldEditor = target.isFocused() ? editorFor(target, previous, previous == null ? 0 : 200) : null;
        recheckScreen();
        boolean password = isPasswordNode(target) || (fieldEditor != null && fieldEditor.password);
        String valueBefore = password ? "" : realText(target);
        boolean matches = true;
        if (text != null) {
            if (append && password) {
                throw BridgeException.notSent("append_unsupported",
                        "append is not available on password fields, whose content cannot be read.");
            }
            String finalText = append ? valueBefore + text : text;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
            at = now();
            boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            long took = now() - at;
            String method = "set_text";
            if (!ok) {
                if (took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the text; it may still have been set.")
                            .withScreen();
                }
                if (isVirtualMode() && !target.isFocused()) {
                    focusVirtualTargetForTyping(target);
                    ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                }
            }
            if (!ok) {
                at = now();
                ImeEditor editor = password ? null : editorFor(target, previous, 400);
                if (editor != null && !editor.password && target.isFocused()) {
                    int windowId = target.getWindowId();
                    final AccessibilityNodeInfo checkTarget = target;
                    editor.write(text, append, valueBefore,
                            () -> checkEditor(editor, windowId, checkTarget, deadline, false));
                    ok = true;
                    method = "ime_commit";
                }
            }
            ShellBridge shellBridge = isVirtualMode() ? ShellManager.get().bridge() : null;
            int virtualDid = isVirtualMode() ? targetDisplayId() : Display.DEFAULT_DISPLAY;
            if (!ok && isVirtualMode() && !password && shellBridge != null && virtualDid > Display.DEFAULT_DISPLAY) {
                String targetPkg = str(target.getPackageName());
                if (!append) {
                    try {
                        int taskId = shellBridge.topTaskId(virtualDid);
                        if (shellBridge.injectAsciiText(virtualDid, taskId, targetPkg, finalText) == ShellBridge.TEXT_DISPATCHED) {
                            ok = true;
                            method = "shell_ascii";
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            // 普通注入被拒时，非密码且非空文本自动降级剪贴板粘贴（适配三星笔记等自绘富文本编辑器）
            boolean clipUsedShell = false;
            boolean clipSet = false;
            boolean pasteAttempted = false;
            String pasteStage = null;
            long pasteAt = 0L;
            try {
                if (!ok && !password && !text.isEmpty()) {
                    pasteAttempted = true;
                    if (!target.isFocused()) {
                        if (isVirtualMode()) {
                            focusVirtualTargetForTyping(target);
                        } else {
                            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                            if (!waitFocused(target, 200)) {
                                target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                                waitFocused(target, 250);
                            }
                        }
                    }
                    int[] sel = ShellPolicy.pasteSelectionRange(append, valueBefore.length());
                    if (sel != null) {
                        Bundle selArgs = new Bundle();
                        selArgs.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, sel[0]);
                        selArgs.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, sel[1]);
                        target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs);
                    }
                    if (shellBridge != null) {
                        try {
                            if (shellBridge.setClipText(text) == ShellBridge.CLIP_SET) {
                                clipSet = true;
                                clipUsedShell = true;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!clipSet && setLocalClipText(text)) {
                        clipSet = true;
                        clipUsedShell = false;
                    }
                    if (!clipSet) {
                        pasteStage = "clipboard_write_failed";
                    } else {
                        pasteAt = now();
                        if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                            ok = true;
                            method = clipUsedShell ? "shell_paste" : "clipboard_paste";
                        } else if (isVirtualMode() && shellBridge != null && virtualDid > Display.DEFAULT_DISPLAY) {
                            boolean keySent = false;
                            try {
                                keySent = shellBridge.injectKey(virtualDid, KeyEvent.KEYCODE_PASTE);
                            } catch (Throwable ignored) {
                            }
                            if (keySent) {
                                String expectedPaste = normalize(finalText);
                                String normBefore = normalize(valueBefore);
                                String normDelta = normalize(text);
                                long keyEnd = now() + 400L;
                                boolean verified = false;
                                while (true) {
                                    if (!target.refresh()) break;
                                    String cur = normalize(realText(target));
                                    if (cur.equals(expectedPaste)
                                            || (!normDelta.isEmpty() && !cur.equals(normBefore) && cur.contains(normDelta))) {
                                        verified = true;
                                        break;
                                    }
                                    if (now() >= keyEnd) break;
                                    sleep(25L);
                                }
                                if (verified) {
                                    ok = true;
                                    method = "shell_paste_key";
                                } else {
                                    throw BridgeException.unknown("paste_unverified",
                                            "ACTION_PASTE was rejected; KEYCODE_PASTE was dispatched but the node text did not update. Check with phone_screenshot before retrying.")
                                            .put("paste_attempted", true)
                                            .put("paste_stage", "key_dispatched_unverified")
                                            .withScreen();
                                }
                            } else {
                                pasteStage = "action_paste_rejected";
                            }
                        } else {
                            pasteStage = "action_paste_rejected";
                        }
                    }
                }
                if (!ok) {
                    if (pasteAttempted) {
                        String msg = "clipboard_write_failed".equals(pasteStage)
                                ? "Direct input failed and clipboard fallback could not write the text to the system clipboard."
                                : "Direct input failed and the field rejected clipboard paste (ACTION_PASTE).";
                        throw BridgeException.notSent("paste_failed", msg)
                                .put("paste_attempted", true)
                                .put("paste_stage", pasteStage)
                                .withScreen();
                    }
                    throw BridgeException.notSent("set_text_failed",
                            "The field accepted neither ACTION_SET_TEXT nor an input-connection commit.")
                            .put("paste_attempted", false)
                            .withScreen();
                }
                out.put("method", method);

                // The field updates asynchronously; give it a moment before judging.
                String expected = normalize(finalText);
                String value = null;
                boolean gone = false;
                long end = now() + 500;
                while (true) {
                    if (!target.refresh()) {
                        gone = true;
                        break;
                    }
                    ImeEditor active = editorFor(target, previous, 0);
                    if (password || isPasswordNode(target) || (active != null && active.password)) {
                        password = true;
                        // Preserve the node contract: compare only displayed length. Never
                        // copy, return or query surrounding text for a password.
                        CharSequence shown = target.getText();
                        int displayedLength = shown == null || target.isShowingHintText() ? 0
                                : Character.codePointCount(shown, 0, shown.length());
                        matches = displayedLength == finalText.codePointCount(0, finalText.length());
                    } else {
                        value = realText(target);
                        matches = normalize(value).equals(expected);
                    }
                    if (matches || now() >= end) break;
                    sleep(isVirtualMode() ? 20L : 50L);
                }
                // 粘贴后若文本尚未回显或节点消失，保留短窗口避免抢先清空剪贴板
                if (clipSet && !matches) {
                    long remain = (pasteAt + 250L) - now();
                    if (remain > 0L) sleep(remain);
                }
                if (gone) {
                    matches = false;
                    out.put("value_matches", JSONObject.NULL);
                    out.put("field_gone", true);
                } else {
                    if (password) out.put("value_masked", true).put("value_matches", matches);
                    else out.put("value", clip(value, 500)).put("value_matches", matches);
                }
                if (!password && !valueBefore.trim().isEmpty()) {
                    out.put("value_before", clip(valueBefore, 2000));
                }
                out.put("outcome", BridgeException.SENT);
            } finally {
                if (clipSet) {
                    if (clipUsedShell && shellBridge != null) {
                        try {
                            shellBridge.restoreClip();
                        } catch (Throwable ignored) {
                        }
                    } else {
                        restoreLocalClip();
                    }
                }
            }
        }

        if (submit) {
            String reason = null;
            String method = null;
            ImeEditor ime = null;
            if (text != null && !matches) {
                reason = password ? "value_unverified" : "value_mismatch";
            } else {
                target.refresh();
                boolean imeEnter = Build.VERSION.SDK_INT >= 30
                        && hasAction(target, AccessibilityAction.ACTION_IME_ENTER.getId());
                long editorWaitMs = (isVirtualMode() && imeEnter && !target.isMultiLine()) ? 0L : 500L;
                ime = editorFor(target, previous, editorWaitMs);
                // A multiline field (a chat box) turns "enter" into a newline;
                // only a real editor action counts as submit.
                boolean real = ime != null
                        ? isRealImeAction(ime.action) && !ime.noEnter
                        : imeEnter && !target.isMultiLine();
                if (real) {
                    if (imeEnter) method = "ime_enter";
                    else if (ime != null) method = "editor_action";
                } else if (isVirtualMode() && !target.isMultiLine()
                        && ShellManager.get().bridge() != null && targetDisplayId() > Display.DEFAULT_DISPLAY) {
                    method = "shell_enter";
                } else {
                    reason = "no_ime_action";
                }
            }
            if (ime != null) {
                out.put("ime_action", imeActionName(ime.action));
                if (ime.noEnter) out.put("ime_no_enter_action", true);
            }

            if (method == null) {
                out.put("submit_sent", false);
                out.put("submit_reason", reason);
                if (text == null) {
                    throw BridgeException.notSent("no_ime_action",
                            "This field has no IME submit action.").withScreen();
                }
            } else {
                String valueAtSubmit = password || isPasswordNode(target) || (ime != null && ime.password)
                        ? "" : realText(target);
                at = now();
                boolean ok;
                if ("ime_enter".equals(method)) {
                    ok = target.performAction(AccessibilityAction.ACTION_IME_ENTER.getId());
                } else if ("shell_enter".equals(method)) {
                    ShellBridge b = ShellManager.get().bridge();
                    int did = targetDisplayId();
                    ok = b != null && did > Display.DEFAULT_DISPLAY && b.injectKey(did, KeyEvent.KEYCODE_ENTER);
                } else {
                    try {
                        checkEditor(ime, target.getWindowId(), target, deadline, true);
                    } catch (BridgeException ex) {
                        if (text == null) throw ex;
                        return out.put("error_code", ex.code).put("error", ex.getMessage())
                                .put("submit_sent", false).put("submit_reason", ex.code);
                    }
                    ime.submit();
                    ok = true;
                }
                long took = now() - at;
                if (!ok && took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the submit; it may still have run.")
                            .withScreen();
                }
                out.put("submit_sent", ok);
                if (!ok) {
                    out.put("submit_reason", "ime_action_failed");
                    if (text == null) {
                        throw BridgeException.notSent("ime_action_failed",
                                "The field refused its IME action.").withScreen();
                    }
                } else {
                    out.put("submit_method", method);
                    out.put("outcome", BridgeException.SENT);
                    if (isVirtualMode()) settle(at, 100, 350);
                    else settle(at, SETTLE_QUIET_MS, SETTLE_MAX_MS);
                    refreshCache();
                    Snapshot after = snapshot();
                    String effect;
                    if (!eq(before.fgPkg, after.fgPkg)) effect = "app_changed";
                    else if (!before.sameWindow(after)) effect = "window_changed";
                    else if (!target.refresh() || !target.isVisibleToUser()) effect = "field_gone";
                    else if (!password && !isPasswordNode(target) && !valueAtSubmit.trim().isEmpty()
                            && realText(target).trim().isEmpty()) {
                        effect = "field_cleared";
                    } else if (!target.isFocused()) effect = "focus_moved";
                    else if (imeBefore && imeBounds(windowsSafe()) == null) effect = "ime_hidden";
                    else effect = "none_observed";
                    out.put("submit_effect", effect);
                }
            }
        }

        finishAction(out, before, at, p);
        return out;
    }

    // ---------------------------------------------------------------- scroll

    private static int specificScrollAction(String dir) {
        switch (dir) {
            case "up":
                return android.R.id.accessibilityActionScrollUp;
            case "left":
                return android.R.id.accessibilityActionScrollLeft;
            case "right":
                return android.R.id.accessibilityActionScrollRight;
            default:
                return android.R.id.accessibilityActionScrollDown;
        }
    }

    private static int genericScrollAction(String dir) {
        return ("up".equals(dir) || "left".equals(dir))
                ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    }

    private static boolean hasAnyScrollAction(AccessibilityNodeInfo n) {
        for (AccessibilityAction a : n.getActionList()) {
            int id = a.getId();
            if (id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    || id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    || id == android.R.id.accessibilityActionScrollUp
                    || id == android.R.id.accessibilityActionScrollDown
                    || id == android.R.id.accessibilityActionScrollLeft
                    || id == android.R.id.accessibilityActionScrollRight) {
                return true;
            }
        }
        return false;
    }

    /** TRUE vertical, FALSE horizontal, null when it scrolls both ways. */
    private static Boolean scrollsVertically(AccessibilityNodeInfo n) {
        boolean v = hasAction(n, android.R.id.accessibilityActionScrollDown)
                || hasAction(n, android.R.id.accessibilityActionScrollUp);
        boolean h = hasAction(n, android.R.id.accessibilityActionScrollLeft)
                || hasAction(n, android.R.id.accessibilityActionScrollRight);
        if (v && h) return null;
        if (v) return Boolean.TRUE;
        if (h) return Boolean.FALSE;
        // Lists only offer forward/backward, which a horizontal pager would
        // happily take for "down".
        AccessibilityNodeInfo.CollectionInfo ci = n.getCollectionInfo();
        if (ci != null && ci.getRowCount() <= 1 && ci.getColumnCount() > 1) return Boolean.FALSE;
        String cls = n.getClassName() == null ? "" : n.getClassName().toString();
        if (cls.contains("ViewPager") || cls.contains("HorizontalScrollView")) return Boolean.FALSE;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        if (b.width() > b.height() * 2) return Boolean.FALSE;
        return Boolean.TRUE;
    }

    private static int scrollActionFor(AccessibilityNodeInfo n, String dir) {
        if (hasAction(n, specificScrollAction(dir))) return specificScrollAction(dir);
        if (hasAction(n, genericScrollAction(dir))) return genericScrollAction(dir);
        return 0;
    }

    /**
     * Picks what to scroll when the caller named no node: the largest container
     * that can still move in this direction. Nested scrolling is common (a
     * collapsing header around a list), and the outer container runs out long
     * before the list inside it does.
     */
    private static AccessibilityNodeInfo pickScrollable(AccessibilityNodeInfo root, final String dir) {
        final boolean vertical = dir.equals("down") || dir.equals("up");
        // [0] can scroll this way, [1] offers no scroll actions at all (gesture only), [2] exhausted
        final AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[3];
        final long[] bestArea = new long[3];
        final Rect b = new Rect();
        walk(root, n -> {
            if (!n.isScrollable() || !n.isEnabled()) return true;
            Boolean v = scrollsVertically(n);
            if (v != null && v != vertical) return true;
            int slot = scrollActionFor(n, dir) != 0 ? 0 : hasAnyScrollAction(n) ? 2 : 1;
            n.getBoundsInScreen(b);
            long area = (long) b.width() * b.height();
            // On a tie the inner container wins: it is the one holding the content.
            if (area >= bestArea[slot]) {
                bestArea[slot] = area;
                best[slot] = n;
            }
            return true;
        });
        return best[0] != null ? best[0] : best[1] != null ? best[1] : best[2];
    }

    private static final class Scan {
        AccessibilityNodeInfo match;
        String matched;
        int fingerprint = 17;
    }

    /**
     * One pass that both looks for text and fingerprints what is visible.
     * Editable nodes never match: a search box holding the query is not a result.
     * When exact is false, an exact match still wins over an earlier substring match.
     */
    private static Scan scan(AccessibilityNodeInfo root, String needle, boolean exact) {
        final Scan s = new Scan();
        final String q = needle == null ? null : Selector.norm(needle.trim());
        final Rect r = new Rect();
        final boolean[] exactHit = {false};
        walk(root, n -> {
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            n.getBoundsInScreen(r);
            int h = s.fingerprint;
            h = 31 * h + (t == null ? 0 : t.toString().hashCode());
            h = 31 * h + (d == null ? 0 : d.toString().hashCode());
            h = 31 * h + r.left;
            h = 31 * h + r.top;
            h = 31 * h + r.right;
            h = 31 * h + r.bottom;
            s.fingerprint = h;
            if (q != null && !exactHit[0] && !n.isEditable()) {
                String[] td = shownText(n);
                String tl = Selector.norm(td[0]);
                String dl = Selector.norm(td[1]);
                if (tl.equals(q)) {
                    s.match = n;
                    s.matched = td[0];
                    exactHit[0] = true;
                } else if (dl.equals(q)) {
                    s.match = n;
                    s.matched = td[1];
                    exactHit[0] = true;
                } else if (!exact && s.match == null) {
                    if (tl.contains(q)) {
                        s.match = n;
                        s.matched = td[0];
                    } else if (dl.contains(q)) {
                        s.match = n;
                        s.matched = td[1];
                    }
                }
            }
            return true;
        });
        return s;
    }

    private static final class Step {
        /** False when the list had already run out in this direction and nothing was sent. */
        boolean delivered;
        /** Whether content moved; null when only a tree comparison can tell. */
        Boolean moved;
        String method;
    }

    private Step scrollStep(AccessibilityNodeInfo node, String dir) throws BridgeException {
        Step step = new Step();
        if (node != null) {
            int action = scrollActionFor(node, dir);
            if (action != 0) {
                aimCursorAt(node, false);
                long at = now();
                boolean ok = node.performAction(action);
                long took = now() - at;
                if (ok) cursorNudgeNode(node, dir);
                if (!ok && took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the scroll; it may still have moved.")
                            .withScreen();
                }
                step.delivered = true;
                step.moved = ok;
                step.method = "accessibility_scroll";
                return step;
            }
            if (hasAnyScrollAction(node)) {
                // The view drops the action for a direction it cannot scroll any further.
                step.delivered = false;
                step.moved = false;
                step.method = "accessibility_scroll";
                return step;
            }
        }

        // Gesture fallback, kept inside the scrolling area and off the keyboard:
        // a swipe across Gboard would glide-type.
        List<AccessibilityWindowInfo> ws = windowsSafe();
        int[] size = screenSize();
        Rect area = new Rect();
        int windowId = -1;
        if (node != null) {
            node.getBoundsInScreen(area);
            windowId = node.getWindowId();
        } else {
            AccessibilityNodeInfo root = getActiveRoot();
            if (root != null) {
                root.getBoundsInScreen(area);
                windowId = root.getWindowId();
            } else {
                area.set(0, 0, size[0], size[1]);
            }
        }
        if (!area.intersect(0, 0, size[0], size[1])) area.setEmpty();
        Rect ime = imeBounds(ws);
        if (ime != null && Rect.intersects(area, ime)) {
            if (ime.top > area.top) area.bottom = Math.min(area.bottom, ime.top);
            else area.setEmpty();
        }
        if (area.width() < 200 || area.height() < 240) {
            throw BridgeException.notSent("no_scroll_area",
                    "There is no room to swipe outside the keyboard.").withScreen();
        }
        int x1 = area.centerX(), x2 = area.centerX(), y1 = area.centerY(), y2 = area.centerY();
        int near = 28, far = 72;
        switch (dir) {
            case "up":
                y1 = area.top + area.height() * near / 100;
                y2 = area.top + area.height() * far / 100;
                break;
            case "left":
                x1 = area.left + area.width() * 20 / 100;
                x2 = area.left + area.width() * 80 / 100;
                break;
            case "right":
                x1 = area.left + area.width() * 80 / 100;
                x2 = area.left + area.width() * 20 / 100;
                break;
            default:
                y1 = area.top + area.height() * far / 100;
                y2 = area.top + area.height() * near / 100;
        }
        aimCursor(x1, y1);
        rejectIfCovered(x1, y1, windowId, false);
        rejectIfCovered(x2, y2, windowId, false);
        int dur = isVirtualMode() ? 200 : 350;
        cursorDrag(x1, y1, x2, y2, dur);
        requireCompleted(swipe(x1, y1, x2, y2, dur));
        step.delivered = true;
        step.moved = null;
        step.method = "gesture_swipe";
        return step;
    }

    public JSONObject scroll(JSONObject p, long deadline) throws Exception {
        if (p.has("x1") || p.has("y1") || p.has("x2") || p.has("y2")) return coordinateSwipe(p);
        if (!p.isNull("coord_space") || !p.isNull("screenshot_id")) {
            throw BridgeException.notSent("invalid_args", "Coordinate swipes need x1, y1, x2 and y2.");
        }

        String dir = p.optString("direction", "down").toLowerCase(Locale.ROOT);
        if (!dir.equals("down") && !dir.equals("up") && !dir.equals("left") && !dir.equals("right")) {
            throw BridgeException.notSent("invalid_args", "direction must be down, up, left or right.");
        }
        String untilText = optQuery(p, "until_text", true);
        boolean exact = p.optBoolean("exact", false);
        int maxScrolls = Math.max(1, Math.min(p.optInt("max_scrolls", 8), 25));
        Integer nodeId = optInt(p, "node_id");
        guardInput(false);

        AccessibilityNodeInfo root = getActiveRoot();
        AccessibilityNodeInfo node;
        if (nodeId != null) {
            node = resolveNode(nodeId);
            if (!node.isScrollable()) {
                throw BridgeException.notSent("not_scrollable", "node_id " + nodeId + " is not scrollable.")
                        .withScreen();
            }
        } else {
            node = pickScrollable(root, dir);
        }

        Snapshot before = snapshot();
        JSONObject out = new JSONObject();
        long loopEnd = Math.min(now() + SCROLL_LOOP_BUDGET_MS, deadline - TREE_RESERVE_MS);
        long at = now();
        int scrolls = 0;
        boolean reachedEnd = false;
        boolean budgetExhausted = false;
        String method = null;
        String stoppedBy = null;
        String stoppedMsg = null;

        Scan seen = scan(root, untilText, exact);
        boolean found = untilText != null && seen.match != null;
        int rounds = untilText != null ? maxScrolls : 1;

        while (!found && scrolls < rounds) {
            // One more round costs a glide, the swipe and the settle after it.
            if (scrolls > 0 && now() + 1500 > loopEnd) {
                budgetExhausted = true;
                break;
            }
            if (scrolls > 0) {
                // The screen may have changed under the earlier swipes.
                String stop = stepStop();
                if (stop != null) {
                    stoppedBy = stop;
                    break;
                }
            }
            Step step;
            try {
                step = scrollStep(node, dir);
            } catch (BridgeException e) {
                // A step whose delivery is unknown makes the whole call unknown,
                // however many scrolls went out before it.
                if (failsWholeLoop(scrolls, e)) throw e.put("scrolls", scrolls);
                // Earlier scrolls already moved the screen; report where it stopped.
                stoppedBy = e.code;
                stoppedMsg = e.getMessage();
                break;
            }
            method = step.method;
            if (!step.delivered) {
                reachedEnd = true;
                break;
            }
            scrolls++;
            at = now();
            boolean last = untilText == null;
            if (last && !p.optBoolean("return_tree", true)) {
                if (Boolean.FALSE.equals(step.moved)) reachedEnd = true;
                break;
            }
            if (isVirtualMode()) settle(at, 90, 350);
            else settle(at, 200, 900);
            refreshCache();
            root = getActiveRoot();
            Scan after = scan(root, untilText, exact);
            if (untilText != null && after.match != null) {
                seen = after;
                found = true;
                break;
            }
            if (Boolean.FALSE.equals(step.moved) || after.fingerprint == seen.fingerprint) {
                reachedEnd = true;
                break;
            }
            seen = after;
            if (nodeId == null) node = pickScrollable(root, dir);
            else if (!node.refresh()) node = null;
        }

        if (scrolls == 0 && !found) {
            // Already at the end: no input went out, and saying "sent" would be a lie.
            throw BridgeException.notSent("reached_end",
                            "Nothing scrolled: the content is already at its " + dir + " end.")
                    .put("reached_end", true)
                    .put("scrolls", 0)
                    .withScreen();
        }
        out.put("outcome", BridgeException.SENT);
        out.put("scrolls", scrolls);
        if (method != null) out.put("method", method);
        if (reachedEnd) out.put("reached_end", true);
        if (budgetExhausted) out.put("budget_exhausted", true);
        if (stoppedBy != null) putStop(out, stoppedBy, stoppedMsg);
        if (untilText != null) {
            out.put("found", found);
            if (!found && !reachedEnd && !budgetExhausted && stoppedBy == null) {
                out.put("max_scrolls_reached", true);
            }
        }

        AccessibilityNodeInfo match = found ? seen.match : null;
        String matched = found ? seen.matched : null;
        if (p.optBoolean("return_tree", true)) {
            finishAction(out, before, at, p);
        } else if (match != null) {
            // The match needs an id from a live generation to be clickable.
            captureScreen(p);
        }
        if (match != null && match.refresh()) out.put("match", matchJson(match, matched));
        return out;
    }

    /**
     * Refusals by a protection that a loop of inputs (scroll, read_list) can
     * run into after its first input. Besides stopped_by they are reported as
     * the call's error_code, the way a refusal before any input is, so no
     * client takes the partial result for a clean one.
     */
    static final Set<String> GUARD_STOPS = new HashSet<>(Arrays.asList(
            "blocked_app", "protected_ui", "paused", "server_paused", "device_locked"));

    /**
     * Whether a step that failed after done earlier ones fails the whole
     * call: when nothing went out yet (it is the call's own refusal), and when
     * the step's own delivery is unknown (the call can then only be unknown).
     * Otherwise the loop stops there and reports it.
     */
    static boolean failsWholeLoop(int done, BridgeException e) {
        return done == 0 || BridgeException.UNKNOWN.equals(e.outcome);
    }

    /** Records why a loop stopped; a guard refusal also becomes the call's error_code. */
    static void putStop(JSONObject out, String stoppedBy, String message) throws Exception {
        out.put("stopped_by", stoppedBy);
        if (GUARD_STOPS.contains(stoppedBy)) {
            out.put("error_code", stoppedBy);
            out.put("error", message != null ? message : "Stopped by a protection on the phone: " + stoppedBy + ".");
        }
    }

    // ---------------------------------------------------------------- read_list

    private static final int READ_LIST_MAX_SCROLLS = 30;
    private static final int READ_LIST_MAX_ITEMS = 500;
    /** One more round costs the scroll, its settle and a read. */
    private static final long READ_LIST_ROUND_MS = 1800;
    /** How long read_list waits for a list that showed nothing new to load more. */
    private static final long READ_LIST_RECHECK_MS = 600;

    /** One row of a list as read_list reports it. */
    private static final class Row {
        String text;
        String desc;
        String resId;
        String cls;
        final Rect b = new Rect();
        boolean header;
        String key;
    }

    /** within / group_selector given as a string ("#id" or a text) or an object. */
    private static Selector selectorValue(Object v, String key) throws Exception {
        if (v == null || v == JSONObject.NULL) return null;
        Selector sel;
        if (v instanceof String) {
            if (Selector.blank((String) v)) {
                throw BridgeException.notSent("invalid_args", key + " is blank.");
            }
            try {
                sel = Selector.ofString((String) v);
            } catch (Selector.InvalidRegex e) {
                throw BridgeException.notSent("invalid_regex", e.getMessage());
            }
        } else if (v instanceof JSONObject) {
            JSONObject o = new JSONObject(v.toString());
            o.remove("within");
            o.remove("index");
            sel = selectorFrom(o);
        } else {
            throw BridgeException.notSent("invalid_args", key + " must be a string or an object.");
        }
        if (sel == null || sel.isEmpty()) {
            throw BridgeException.notSent("invalid_args", key + " needs a key: text, desc, text_regex, res_id or class.");
        }
        return sel;
    }

    /**
     * The rows of a list: item_res_id nodes when given, else the list's
     * children. With item_res_id and group_selector both given, the group
     * headers are collected too, in document order between the items, so
     * every item still gets its group; a header inside an item is that
     * item's own text and is not collected again.
     */
    private List<Row> readRows(AccessibilityNodeInfo scope, AccessibilityNodeInfo body, final Selector item,
            final Selector group, final long limit) {
        final List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        if (item != null) {
            final boolean[] first = {true};
            final Rect lastItem = new Rect();
            final Rect b = new Rect();
            walk(scope, n -> {
                if (first[0]) {
                    first[0] = false;
                    if (n.equals(scope)) return true;
                }
                n.getBoundsInScreen(b);
                if (item.resIdMatches(str(n.getViewIdResourceName()))) {
                    nodes.add(n);
                    lastItem.set(b);
                } else if (group != null && !(lastItem.contains(b) && !lastItem.isEmpty())) {
                    String[] td = shownText(n);
                    if (group.match(td[0], td[1], "", str(n.getViewIdResourceName()), str(n.getClassName()))
                            != Selector.NONE) {
                        nodes.add(n);
                    }
                }
                return nodes.size() < 300;
            }, limit);
        } else {
            nodes.addAll(listRows(body, limit));
        }
        List<Row> rows = new ArrayList<>();
        for (AccessibilityNodeInfo node : nodes) {
            if (now() >= limit) break;
            Row r = rowOf(node, group, limit);
            if (r != null) rows.add(r);
        }
        return rows;
    }

    private static List<AccessibilityNodeInfo> visibleChildren(AccessibilityNodeInfo n) {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null && c.isVisibleToUser() && !isProtectedNode(c)) out.add(c);
        }
        return out;
    }

    /** How many wrapper levels read_list opens on its way from the list to its rows. */
    private static final int LIST_WRAPPER_DEPTH = 5;
    private static final int LIST_MAX_ROWS = 300;

    /**
     * The rows of a list when no item_res_id names them. They come from the
     * list itself: a vertical scrolling list inside the container when there
     * is one (Settings: app_bar + content_frame > RecyclerView), not the
     * container's own children. list is that list (listBody), the same node
     * read_list scrolls. On the way down, wrappers are opened: an only child
     * holding the rest (a WebView's document, the LinearLayout of a
     * ScrollView), and a child much taller than the visible list or nearly as
     * tall holding several rows, which is structure rather than a row.
     */
    private List<AccessibilityNodeInfo> listRows(AccessibilityNodeInfo list, long limit) {
        Rect view = new Rect();
        list.getBoundsInScreen(view);
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        expandRows(list, Math.max(1, view.height()), 0, out, limit);
        return out;
    }

    private void expandRows(AccessibilityNodeInfo parent, int viewport, int depth,
            List<AccessibilityNodeInfo> out, long limit) {
        List<AccessibilityNodeInfo> kids = visibleChildren(parent);
        for (AccessibilityNodeInfo kid : kids) {
            if (out.size() >= LIST_MAX_ROWS || now() >= limit) return;
            if (depth < LIST_WRAPPER_DEPTH && isListWrapper(kid, kids.size() == 1, viewport)) {
                expandRows(kid, viewport, depth + 1, out, limit);
            } else {
                out.add(kid);
            }
        }
    }

    private static boolean isListWrapper(AccessibilityNodeInfo n, boolean onlyChild, int viewport) {
        List<AccessibilityNodeInfo> kids = visibleChildren(n);
        if (kids.isEmpty()) return false;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        int h = b.height();
        if (h * 2L > viewport * 3L) return true; // taller than 1.5 screens of the list
        boolean nearlyFull = h * 4L >= viewport * 3L;
        // Children that are rows themselves (most of the width, and they
        // hold views or do something), as opposed to the labels and icons
        // of one row, or an avatar beside a message.
        int rowLike = 0;
        Rect kb = new Rect();
        for (AccessibilityNodeInfo k : kids) {
            k.getBoundsInScreen(kb);
            if (kb.width() * 10L < b.width() * 6L) continue;
            if (k.getChildCount() > 0 || k.isClickable() || k.isCheckable()) rowLike++;
        }
        if (onlyChild) {
            // A single short row that does something is a row, not a wrapper.
            if (n.isClickable() && !nearlyFull) return false;
            // Something that only passes one view through.
            if (kids.size() == 1) return kids.get(0).getChildCount() > 0;
            // Only open when its children look like rows themselves: plain
            // labels (sender, long body, timestamp) belong to one card.
            return rowLike >= 2;
        }
        return nearlyFull && rowLike >= 2 && !n.isClickable();
    }

    /**
     * The list read_list reads rows from: the container, or the vertical
     * scrolling list inside it that covers most of it (down to the innermost
     * such list, a few levels deep).
     */
    private static AccessibilityNodeInfo listBody(AccessibilityNodeInfo container, long limit) {
        AccessibilityNodeInfo cur = container;
        for (int depth = 0; depth < 4; depth++) {
            AccessibilityNodeInfo inner = innerList(cur, limit);
            if (inner == null) break;
            cur = inner;
        }
        return cur;
    }

    private static AccessibilityNodeInfo innerList(final AccessibilityNodeInfo outer, long limit) {
        Rect ob = new Rect();
        outer.getBoundsInScreen(ob);
        final long outerArea = (long) ob.width() * ob.height();
        final AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[1];
        final long[] bestArea = {0};
        final Rect b = new Rect();
        walk(outer, n -> {
            if (n.equals(outer) || !n.isScrollable() || !n.isEnabled()) return true;
            if (Boolean.FALSE.equals(scrollsVertically(n))) return true;
            n.getBoundsInScreen(b);
            long area = (long) b.width() * b.height();
            // At least 40% of the container: a small inner scroller is part of a row.
            if (area * 10 < outerArea * 4) return true;
            if (area > bestArea[0]) {
                bestArea[0] = area;
                best[0] = n;
            }
            return true;
        }, limit);
        return best[0];
    }

    /** A row's labels, joined in reading order; null for a row that shows nothing. */
    private Row rowOf(AccessibilityNodeInfo node, final Selector group, long limit) {
        final List<String> texts = new ArrayList<>();
        final List<String> descs = new ArrayList<>();
        final boolean[] header = {false};
        walk(node, n -> {
            String[] td = shownText(n);
            if (!td[0].isEmpty() && !texts.contains(td[0])) texts.add(td[0]);
            if (!td[1].isEmpty() && !descs.contains(td[1]) && !texts.contains(td[1])) descs.add(td[1]);
            if (group != null && !header[0] && group.match(td[0], td[1], "",
                    str(n.getViewIdResourceName()), str(n.getClassName())) != Selector.NONE) {
                header[0] = true;
            }
            return texts.size() < 40;
        }, limit);
        if (texts.isEmpty() && descs.isEmpty()) return null;
        Row r = new Row();
        r.text = clip(String.join(" | ", texts), 1000);
        r.desc = clip(String.join(" | ", descs), 500);
        r.resId = shortResId(node.getViewIdResourceName());
        r.cls = ScreenTree.shortClass(node.getClassName());
        node.getBoundsInScreen(r.b);
        r.header = header[0];
        r.key = ListMerge.key(r.text, r.desc, r.resId, r.cls);
        return r;
    }

    private static boolean stopMatches(Row r, String stopText, boolean exact, java.util.regex.Pattern stopRe) {
        if (stopText != null) {
            String q = Selector.norm(stopText.trim());
            String t = Selector.norm(r.text);
            String d = Selector.norm(r.desc);
            if (exact) {
                if (t.equals(q) || d.equals(q)) return true;
                for (String part : t.split(" \\| ")) if (part.equals(q)) return true;
                for (String part : d.split(" \\| ")) if (part.equals(q)) return true;
            } else if (t.contains(q) || d.contains(q)) {
                return true;
            }
        }
        return stopRe != null && (Selector.find(stopRe, r.text) || Selector.find(stopRe, r.desc));
    }

    /** Whether node is ancestor itself or sits below it in the view tree. */
    private static boolean isInside(AccessibilityNodeInfo node, AccessibilityNodeInfo ancestor) {
        AccessibilityNodeInfo cur = node;
        for (int up = 0; up < 32 && cur != null; up++) {
            if (cur.equals(ancestor)) return true;
            cur = cur.getParent();
        }
        return false;
    }

    /** The node read_list scrolls: the container itself, a list inside it, or one around it. */
    private static AccessibilityNodeInfo scrollTarget(AccessibilityNodeInfo container, String dir) {
        if (container == null) return null;
        if (container.isScrollable()) return container;
        AccessibilityNodeInfo inner = pickScrollable(container, dir);
        if (inner != null) return inner;
        AccessibilityNodeInfo cur = container.getParent();
        for (int up = 0; up < 8 && cur != null; up++) {
            if (cur.isScrollable()) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    /**
     * Collects the rows of a scrolling list: reads the visible rows, scrolls,
     * and merges each new screen with the last one (ListMerge) until the
     * list ends, a limit or stop condition is reached, or the foreground app
     * changes. It never scrolls or reads another app: the package is checked
     * after every scroll, before anything is read. Pause and the deadline are
     * checked every round.
     */
    public JSONObject readList(JSONObject p, long deadline) throws Exception {
        String dir = p.optString("direction", "down").toLowerCase(Locale.ROOT);
        if (!dir.equals("down") && !dir.equals("up")) {
            throw BridgeException.notSent("invalid_args", "direction must be down or up.");
        }
        int maxScrolls = Math.max(0, Math.min(p.optInt("max_scrolls", 10), READ_LIST_MAX_SCROLLS));
        int maxItems = Math.max(1, Math.min(p.optInt("max_items", 100), READ_LIST_MAX_ITEMS));
        String stopText = optQuery(p, "stop_on_text", true);
        boolean exact = p.optBoolean("exact", false);
        java.util.regex.Pattern stopRe;
        try {
            stopRe = Selector.compile(optStr(p, "stop_regex"));
        } catch (Selector.InvalidRegex e) {
            throw BridgeException.notSent("invalid_regex", e.getMessage().replace("text_regex", "stop_regex"));
        }
        Selector within = selectorValue(p.opt("within"), "within");
        Selector group = selectorValue(p.opt("group_selector"), "group_selector");
        Selector item = null;
        if (p.has("item_res_id") && !p.isNull("item_res_id")) {
            Object rawItem = p.opt("item_res_id");
            if (!(rawItem instanceof String) || Selector.blank((String) rawItem)) {
                throw BridgeException.notSent("invalid_args", "item_res_id is blank.");
            }
            item = new Selector(null, null, null, null, (String) rawItem, null, null, null);
            if (item.isEmpty()) {
                throw BridgeException.notSent("invalid_args", "item_res_id is blank.");
            }
        }
        guardInput(false);

        steadyScreen();
        Snapshot before = snapshot();
        String startPkg = before.fgPkg;
        long loopEnd = deadline - TREE_RESERVE_MS;

        List<Row> all = new ArrayList<>();
        List<String> prevKeys = null;
        // 0: the last scroll brought new rows; 1: it did not, and the list
        // was read again after a pause; 2: one more scroll went out since.
        int stall = 0;
        int items = 0;
        int scrolls = 0;
        boolean reachedEnd = false;
        boolean truncated = false;
        String stoppedBy = null;
        String method = null;
        long at = now();

        String stoppedMsg = null;
        try {
            while (true) {
                if (Prefs.isPaused(this)) {
                    stoppedBy = "paused";
                    break;
                }
                if (scrolls > 0 && now() >= loopEnd) {
                    stoppedBy = "budget";
                    break;
                }
                // Another app came up (the list's row opened something, a call
                // came in): stop before reading or scrolling it.
                String pkg = foregroundPackage();
                if (scrolls > 0 && !eq(pkg, startPkg)) {
                    stoppedBy = "app_changed";
                    break;
                }
                String blocked = sensitiveOnScreen();
                if (blocked != null) {
                    if (scrolls == 0) throw BridgeException.blockedApp(blocked);
                    stoppedBy = "blocked_app";
                    break;
                }

                AccessibilityNodeInfo root = getActiveRoot();
                if (root == null) {
                    if (scrolls == 0) {
                        throw BridgeException.notSent("no_active_window", "No active window to read.").withScreen();
                    }
                    stoppedBy = "no_active_window";
                    break;
                }
                AccessibilityNodeInfo container;
                if (within != null) {
                    List<Hit> c = bestQuality(collectMatches(root, within, loopEnd));
                    container = c.isEmpty() ? null : c.get(0).node;
                    if (container == null) {
                        if (scrolls == 0) throw noMatch(within, "no container matches within");
                        stoppedBy = "list_gone";
                        break;
                    }
                } else {
                    container = pickScrollable(root, dir);
                    if (container == null && item != null) container = root;
                    if (container == null) {
                        if (scrolls == 0) {
                            throw BridgeException.notSent("no_list",
                                    "No scrolling list on screen; give within or item_res_id.").withScreen();
                        }
                        stoppedBy = "list_gone";
                        break;
                    }
                }

                // One list per round, both read and scrolled: pick the inner
                // list first, then the scroller; when the scroller sits inside
                // container (e.g. a small inner list), read from that same
                // list so reading and scrolling never disagree.
                AccessibilityNodeInfo body = listBody(container, loopEnd);
                AccessibilityNodeInfo scroller = scrollTarget(body, dir);
                AccessibilityNodeInfo readScope = container;
                AccessibilityNodeInfo readBody = body;
                if (scroller != null && isInside(scroller, container)) {
                    readBody = scroller;
                    readScope = scroller;
                }
                List<Row> rows = readRows(readScope, readBody, item, group, loopEnd);
                // Merged in scroll order: for "up" the rows nearest the start come last on screen.
                if (dir.equals("up")) Collections.reverse(rows);
                List<String> keys = new ArrayList<>(rows.size());
                for (Row r : rows) keys.add(r.key);
                int from = prevKeys == null ? 0 : ListMerge.merge(prevKeys, keys).fresh;

                boolean stopHit = false;
                for (int i = from; i < rows.size(); i++) {
                    Row r = rows.get(i);
                    if (!r.header) {
                        if (items >= maxItems) {
                            truncated = true;
                            break;
                        }
                        items++;
                        if (stopMatches(r, stopText, exact, stopRe)) stopHit = true;
                    }
                    all.add(r);
                }
                if (truncated) {
                    stoppedBy = "max_items";
                    break;
                }
                if (stopHit) {
                    stoppedBy = stopText != null ? "stop_on_text" : "stop_regex";
                    break;
                }
                boolean retryScroll = false;
                if (prevKeys != null && from >= rows.size()) {
                    // The scroll showed nothing new: the end of the list, a
                    // list still loading (older messages), or a read cut
                    // short. Only a list seen unchanged after a second look
                    // (and one more scroll when there is room) is its end.
                    if (now() >= loopEnd) {
                        stoppedBy = "budget";
                        break;
                    }
                    if (stall == 0) {
                        if (now() + READ_LIST_RECHECK_MS + 100 >= loopEnd) {
                            stoppedBy = "budget";
                            break;
                        }
                        String stop = listStop(startPkg);
                        if (stop != null) {
                            stoppedBy = stop;
                            break;
                        }
                        stall = 1;
                        long until = now() + READ_LIST_RECHECK_MS;
                        while (now() < until) sleep(Math.min(50, until - now()));
                        refreshCache();
                        continue;
                    }
                    if (stall == 1 && scrolls < maxScrolls && now() + READ_LIST_ROUND_MS > loopEnd) {
                        // No time for the one more scroll that would tell.
                        stoppedBy = "budget";
                        break;
                    }
                    if (stall == 1 && scrolls < maxScrolls) {
                        stall = 2;
                        retryScroll = true;
                    } else {
                        if (rows.isEmpty()) {
                            // Nothing readable: no proof the list ended.
                            stoppedBy = "no_progress";
                        } else {
                            reachedEnd = true;
                            stoppedBy = "end";
                        }
                        break;
                    }
                } else {
                    stall = 0;
                    prevKeys = keys;
                }
                if (!retryScroll && scrolls >= maxScrolls) {
                    // The list may well go on: the rows are a part of it.
                    stoppedBy = "max_scrolls";
                    truncated = true;
                    break;
                }
                if (now() + READ_LIST_ROUND_MS > loopEnd) {
                    stoppedBy = "budget";
                    break;
                }
                // Checked again right before the gesture: the read above took
                // time, and the swipe must not land on another app, a
                // protected one, or a phone paused meanwhile.
                String stop = listStop(startPkg);
                if (stop != null) {
                    stoppedBy = stop;
                    break;
                }

                Step step;
                try {
                    step = scrollStep(scroller, dir);
                } catch (BridgeException e) {
                    if (failsWholeLoop(scrolls, e)) throw e.put("scrolls", scrolls);
                    stoppedBy = e.code;
                    stoppedMsg = e.getMessage();
                    break;
                }
                method = step.method;
                if (!step.delivered) {
                    reachedEnd = true;
                    stoppedBy = "end";
                    break;
                }
                scrolls++;
                at = now();
                if (Boolean.FALSE.equals(step.moved)) {
                    reachedEnd = true;
                    stoppedBy = "end";
                    break;
                }
                if (isVirtualMode()) settle(at, 90, 350);
                else settle(at, 200, 900);
                refreshCache();
            }
        } catch (Selector.RegexTimeout e) {
            if (scrolls == 0) throw BridgeException.notSent("invalid_regex", e.getMessage() + "; simplify the pattern.");
            stoppedBy = "invalid_regex";
        }

        // Checked once more before anything read leaves the phone.
        if (Prefs.isPaused(this)) stoppedBy = "paused";
        // The rows were read from the list's own app before any change; what
        // came up after them is never captured (see return_tree below).
        String endStop = "paused".equals(stoppedBy) ? null : listStop(startPkg);
        if (endStop != null && GUARD_STOPS.contains(endStop) && !GUARD_STOPS.contains(stoppedBy)) {
            stoppedBy = endStop;
        }
        JSONObject out = new JSONObject();
        out.put("outcome", scrolls > 0 ? BridgeException.SENT : BridgeException.NOT_SENT);
        out.put("scrolls", scrolls);
        if (method != null) out.put("method", method);
        if ("paused".equals(stoppedBy)) {
            // Nothing read leaves the phone once it is paused.
            out.put("error_code", "paused");
            out.put("error", "AgentHand was paused on the phone while the list was being read.");
            out.put("items", new JSONArray());
            out.put("count", 0);
            return out;
        }
        if (dir.equals("up")) Collections.reverse(all);
        JSONArray arr = new JSONArray();
        String currentGroup = null;
        for (Row r : all) {
            if (r.header) {
                currentGroup = r.text.isEmpty() ? r.desc : r.text;
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("text", r.text);
            if (!r.desc.isEmpty()) o.put("desc", r.desc);
            if (!r.resId.isEmpty()) o.put("res_id", r.resId);
            o.put("class", r.cls);
            o.put("bounds", boundsJson(r.b));
            if (currentGroup != null) o.put("group", currentGroup);
            arr.put(o);
        }
        out.put("items", arr);
        out.put("count", arr.length());
        out.put("reached_end", reachedEnd);
        putStop(out, stoppedBy, stoppedMsg);
        out.put("truncated", truncated);
        out.put("package", startPkg);
        if (p.optBoolean("return_tree", false)) {
            if (endStop != null || "app_changed".equals(stoppedBy) || GUARD_STOPS.contains(stoppedBy)) {
                // Never capture what came up instead of the list: another
                // app, a protected one, or DroidPod's own screen.
                out.put("screen_skipped", endStop != null ? endStop : stoppedBy);
            } else {
                JSONObject tp = new JSONObject(p.toString());
                tp.put("return_tree", true);
                finishAction(out, before, at, tp);
            }
        }
        return out;
    }

    /**
     * Why read_list must not touch or capture the screen now, or null: the
     * phone was paused, another app came up, a protected app or DroidPod's
     * own screen is showing.
     */
    private String listStop(String startPkg) {
        if (Prefs.isPaused(this)) return "paused";
        if (!eq(foregroundPackage(), startPkg)) return "app_changed";
        return stepStop();
    }

    /** Why the next input of a loop must not go out (paused, locked, a protected screen), or null. */
    private String stepStop() {
        if (Prefs.isPaused(this)) return "paused";
        try {
            guardInput(false);
            guardScreen(true);
        } catch (BridgeException e) {
            return e.code;
        }
        return null;
    }

    private JSONObject coordinateSwipe(JSONObject p) throws Exception {
        Integer x1 = optInt(p, "x1"), y1 = optInt(p, "y1"), x2 = optInt(p, "x2"), y2 = optInt(p, "y2");
        if (x1 == null || y1 == null || x2 == null || y2 == null) {
            throw BridgeException.notSent("invalid_args", "A coordinate swipe needs x1, y1, x2 and y2.");
        }
        int duration = Math.max(50, Math.min(p.optInt("duration_ms", 300), 3000));
        guardInput(true);
        if (p.has("screenshot_id") && !p.isNull("screenshot_id")
                && !ShellPolicy.isSameDisplayScope(lastScreenshotDisplayId, targetDisplayId())) {
            throw BridgeException.notSent("stale_screenshot",
                    "The last screenshot belongs to display " + lastScreenshotDisplayId + ". Take a new phone_screenshot first.");
        }
        int[] size = screenSize();
        Screenshot shot = Screenshot.forCoordinates(lastScreenshot, p, p, size[0], size[1]);
        if (shot != null) {
            int[] start = shot.map(x1, y1);
            int[] end = shot.map(x2, y2);
            x1 = start[0];
            y1 = start[1];
            x2 = end[0];
            y2 = end[1];
        }
        for (int[] pt : new int[][] {{x1, y1}, {x2, y2}}) {
            if (pt[0] < 0 || pt[1] < 0 || pt[0] >= size[0] || pt[1] >= size[1]) {
                throw BridgeException.notSent("out_of_bounds", "(" + pt[0] + "," + pt[1]
                        + ") is outside the " + size[0] + "x" + size[1] + " screen.");
            }
        }
        aimCursor(x1, y1);
        rejectIfCovered(x1, y1, -1, false);
        Snapshot before = snapshot();
        cursorDrag(x1, y1, x2, y2, duration);
        long at = now();
        requireCompleted(swipe(x1, y1, x2, y2, duration));
        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("method", "gesture_swipe_xy");
        out.put("duration_ms", duration);
        finishAction(out, before, now(), p);
        return out;
    }

    // ---------------------------------------------------------------- wait

    /**
     * The first visible node (reading order) a wait selector matches, as a
     * Scan; with exact, only exact matches count. Input fields count only
     * when fieldsCount.
     */
    private Scan selectorScan(AccessibilityNodeInfo root, Selector sel, boolean exact, boolean fieldsCount)
            throws BridgeException {
        Scan s = new Scan();
        if (root == null) return s;
        List<Hit> hits = collectMatches(root, sel);
        if (hits == null) return s;
        List<Hit> pool = new ArrayList<>();
        for (Hit h : hits) {
            if (!fieldsCount && h.node.isEditable()) continue;
            if (exact && h.quality != Selector.EXACT) continue;
            pool.add(h);
        }
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        for (Hit h : bestQuality(pool)) nodes.add(h.node);
        if (nodes.isEmpty()) return s;
        sortReading(nodes);
        int i = sel.index == null ? 0 : sel.index;
        if (i >= nodes.size()) return s;
        s.match = nodes.get(i);
        String[] td = shownText(s.match);
        s.matched = !td[0].isEmpty() ? td[0] : td[1];
        return s;
    }

    /** Keys that turn phone_wait's text into a selector condition (see {@link #waitFor}). */
    private static final String[] WAIT_SELECTOR_KEYS = {"desc", "hint", "text_regex", "res_id", "class", "within"};

    public JSONObject waitFor(JSONObject p, long deadline) throws Exception {
        String text = optQuery(p, "text", false);
        String textGone = optQuery(p, "text_gone", false);
        String pkg = optStr(p, "package");
        boolean exact = p.optBoolean("exact", false);
        // With a selector key, text joins the selector (it matches the way
        // phone_click's does); without one, text keeps its plain meaning.
        boolean selectorMode = false;
        for (String k : WAIT_SELECTOR_KEYS) {
            if (p.has(k) && !p.isNull(k)) selectorMode = true;
        }
        Selector sel = selectorMode ? selectorFrom(p) : null;
        if (selectorMode && sel == null) {
            throw BridgeException.failed("invalid_args", "within needs another key: text, desc, hint, text_regex, res_id or class.");
        }
        if (text == null && textGone == null && pkg == null && sel == null) {
            throw BridgeException.failed("invalid_args",
                    "Provide text, text_gone, package or a selector (desc, hint, text_regex, res_id, class, within).");
        }
        // Input fields count only when a key can name one: a search box
        // holding the query is not the result being waited for.
        boolean fieldsCount = sel != null && (sel.hint != null || sel.resId != null || sel.cls != null);
        long timeout = Math.max(0, Math.min(p.optLong("timeout_ms", 5000), WAIT_MAX_MS));
        long start = now();
        long end = Math.min(start + timeout, deadline - TREE_RESERVE_MS);

        boolean matched = false;
        Scan hit = null;
        while (true) {
            refreshCache();
            // A wait can outlast the app it started in; matching text inside a
            // protected app would leak its screen one guess at a time.
            guardScreen(false);
            AccessibilityNodeInfo root = getActiveRoot();
            boolean ok = true;
            Scan s = null;
            if (pkg != null && !pkg.equals(foregroundPackage())) ok = false;
            if (ok && sel != null) {
                s = selectorScan(root, sel, exact, fieldsCount);
                if (s.match == null) ok = false;
            } else if (ok && text != null) {
                s = scan(root, text, exact);
                if (s.match == null) ok = false;
            }
            if (ok && textGone != null && scan(root, textGone, exact).match != null) ok = false;
            if (ok) {
                matched = true;
                hit = s;
                break;
            }
            if (now() >= end) break;
            long step = isVirtualMode() ? 60L : 250L;
            sleep(Math.min(step, Math.max(1, end - now())));
        }

        JSONObject out = new JSONObject();
        out.put("matched", matched);
        if (!matched) out.put("budget_exhausted", true);
        out.put("waited_ms", now() - start);
        if (p.optBoolean("return_tree", true)) {
            steadyScreen();
            out.put("screen", captureScreen(p));
        } else if (hit != null) {
            captureScreen(p);
        }
        if (hit != null && hit.match != null && hit.match.refresh()) {
            out.put("match", matchJson(hit.match, hit.matched));
        }
        return out;
    }

    // ---------------------------------------------------------------- global actions

    public JSONObject performGlobal(JSONObject p) throws Exception {
        String a = p.optString("action", "").toLowerCase(Locale.ROOT);
        JSONObject out = new JSONObject();
        if (isVirtualMode()) {
            int did = targetDisplayId();
            if ("wake".equals(a)) {
                out.put("outcome", BridgeException.SENT);
                out.put("screen_on", true);
                out.put("already_on", true);
                out.put("is_locked", false);
                return out;
            }
            if ("home".equals(a)) {
                VirtualDisplayController.get().finishAndRelease();
                out.put("outcome", BridgeException.SENT);
                out.put("action", a);
                out.put("virtual_display_closed", true);
                return out;
            }
            if ("back".equals(a)) {
                ShellBridge b = ShellManager.get().bridge();
                Snapshot before = snapshot();
                long at = now();
                boolean sent = false;
                if (b != null) {
                    try {
                        sent = b.injectKey(did, KeyEvent.KEYCODE_BACK);
                    } catch (Throwable ignored) {
                    }
                }
                if (!sent) {
                    throw BridgeException.notSent("global_action_failed", "The virtual display refused the " + a + " action.");
                }
                out.put("outcome", BridgeException.SENT);
                out.put("action", a);
                finishAction(out, before, at, p);
                return out;
            }
            throw BridgeException.notSent("unsupported", "Virtual display mode supports back, home, and wake.");
        }
        if ("wake".equals(a)) {
            boolean wasOn = isScreenOn();
            boolean on = wasOn || wakeScreen(this);
            if (!on) {
                throw BridgeException.notSent("wake_failed",
                        "The screen stayed off: this device does not let a background service wake it.")
                        .put("screen_on", false);
            }
            out.put("outcome", BridgeException.SENT);
            out.put("screen_on", true);
            if (wasOn) out.put("already_on", true);
            out.put("is_locked", isLocked());
            return out;
        }
        int code;
        if ("back".equals(a)) code = GLOBAL_ACTION_BACK;
        else if ("home".equals(a)) code = GLOBAL_ACTION_HOME;
        else if ("recents".equals(a)) code = GLOBAL_ACTION_RECENTS;
        else if ("notifications".equals(a)) code = GLOBAL_ACTION_NOTIFICATIONS;
        else throw BridgeException.notSent("invalid_args", "Unsupported global action: " + a);

        if (!isScreenOn()) throw BridgeException.notSent("screen_off", "The screen is off.");
        Snapshot before = snapshot();
        long at = now();
        if (!performGlobalAction(code)) {
            throw BridgeException.notSent("global_action_failed", "The system refused the " + a + " action.");
        }
        out.put("outcome", BridgeException.SENT);
        out.put("action", a);
        finishAction(out, before, at, p);
        return out;
    }

    /**
     * Tries to turn the screen on and reports whether it actually came on.
     * ACQUIRE_CAUSES_WAKEUP is gated by the TURN_SCREEN_ON app-op since Android 13.
     */
    @SuppressWarnings("deprecation")
    public static boolean wakeScreen(Context ctx) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return false;
        if (pm.isInteractive()) return true;
        ShellBridge b = ShellManager.get().bridge();
        if (b != null) {
            try {
                if (b.wakeMainScreen()) {
                    long end = now() + 1200;
                    while (!pm.isInteractive() && now() < end) sleep(40);
                    if (pm.isInteractive()) return true;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "DroidPod:WakeLock");
            wl.acquire(3000);
            long end = now() + 1500;
            while (!pm.isInteractive() && now() < end) sleep(50);
            try {
                wl.release();
            } catch (RuntimeException ignored) {
            }
        } catch (Exception ignored) {
        }
        return pm.isInteractive();
    }
}
