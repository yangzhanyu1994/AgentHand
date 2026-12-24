package me.hyunseob.droidpod.shell;

import android.annotation.SuppressLint;
import android.app.ActivityOptions;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 运行在 uid 2000（或 Root 降权）常驻助手进程中的核心能力实现：
 * - 创建后台虚拟屏并保持独立唤醒，不抢主屏焦点；
 * - 向虚拟屏启动 App / URL，检测主屏占用并拉回溢出任务；
 * - 直接向指定 displayId 注入触摸、划动、按键与 ASCII 文本；
 * - 任务期间静音应用音频与静默剪贴板，并在退出或崩溃后恢复。
 */
public final class ShellServiceImpl extends ShellBridge.Stub {

    private static final String TAG = "DroidPodShell";
    private static final int USER_CURRENT = -2;
    private static final int MAX_TASKS = 100;
    private static final long TAP_MS = 30L;
    private static final int STROKE_MAX_POINTS = 1024;
    private static final long STROKE_MAX_MS = 10_000L;
    private static final long CMD_TIMEOUT_S = 10L;
    private static final int SH_OUTPUT_MAX = 256 * 1024;
    private static final long AWAKE_PERIOD_MS = 4_000L;
    private static final long WAKE_SETTLE_MS = 450L;
    private static final int EVENT_TOUCH = 2; // PowerManager.USER_ACTIVITY_EVENT_TOUCH
    private static final int WAKE_REASON_APPLICATION = 2;
    private static final int DEFAULT_DISPLAY_GROUP = 0;

    private static final int INJECT_MODE_ASYNC = 0;
    private static final int INJECT_MODE_WAIT_FOR_RESULT = 1;
    private static final int INJECT_MODE_WAIT_FOR_FINISH = 2;
    private static final int IME_POLICY_LOCAL = 0;

    private static final String EXTRA_SUPPRESS_CLIPBOARD_OVERLAY = "com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY";
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

    private final Context context;
    private final DisplayManager displayManager;
    private final Object taskManager;
    private final Field taskIdField;
    private final Field taskDisplayIdField;
    private final Field taskTopActivityField;
    private final Field taskBaseActivityField;
    private final Field taskIsVisibleField;
    private final Field taskUserIdField;
    private final Method startActivityAsUserMethod;
    private final Method getTasksWithDisplayMethod;
    private final Method getTasksThreeArgsMethod;

    private final Map<Integer, VirtualDisplay> displays = new HashMap<>();
    private final Set<Integer> trustedDisplays = new HashSet<>();
    private final Object launchLock = new Object();
    private final Object clipLock = new Object();
    private final Object muteLock = new Object();
    private final File muteLedgerFile;
    private final ShellCallAudio callAudio;
    private final Map<String, String> mutedPackages = new LinkedHashMap<>();

    private ClipboardManager clipboardManager;
    private ClipData savedClip;
    private boolean clipSaved;
    private String ourClipText;
    private String ourClipToken;

    // 虚拟屏独立防休眠（仅当自成 DisplayGroup 时启用，避免影响主屏亮灭）
    private final ScheduledExecutorService awakeExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "droidpod-display-awake");
        t.setDaemon(true);
        return t;
    });
    private final Map<Integer, ScheduledFuture<?>> awakeTasks = new HashMap<>();
    private final Map<Integer, Long> wokenAt = new HashMap<>();
    private volatile boolean awakeUnavailable;

    private Object powerService;
    private Method userActivityMethod;
    private Method wakeWithDisplayMethod;
    private Method wakeUpMethod;
    private boolean powerProbed;

    private Object inputManager;
    private Method setDisplayIdMethod;
    private Method injectInputEventMethod;

    // 主屏到达任务监视（用于拦截从虚拟屏意外溢出到主屏的任务）
    private final List<MainArrival> mainArrivals = new ArrayList<>();
    private final Set<Integer> baselineMainTasks = new HashSet<>();
    private volatile long mainWatchUntilUptime = 0L;

    private static final class MainArrival {
        final int taskId;
        final long uptimeMs;

        MainArrival(int taskId, long uptimeMs) {
            this.taskId = taskId;
            this.uptimeMs = uptimeMs;
        }
    }

    @SuppressLint("PrivateApi")
    public ShellServiceImpl(int allowedUid) {
        super(allowedUid);
        this.context = ShellContext.create();
        try {
            Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            this.displayManager = ctor.newInstance(this.context);
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot instantiate shell DisplayManager", t);
        }
        try {
            Class<?> atm = Class.forName("android.app.ActivityTaskManager");
            this.taskManager = atm.getMethod("getService").invoke(null);
            Class<?> taskInfo = Class.forName("android.app.TaskInfo");
            this.taskIdField = taskInfo.getField("taskId");
            this.taskDisplayIdField = taskInfo.getField("displayId");
            this.taskTopActivityField = taskInfo.getField("topActivity");
            this.taskBaseActivityField = taskInfo.getField("baseActivity");
            Field vis = null;
            try {
                vis = taskInfo.getField("isVisible");
            } catch (NoSuchFieldException ignored) {
            }
            this.taskIsVisibleField = vis;
            Field usr = null;
            try {
                usr = taskInfo.getField("userId");
            } catch (NoSuchFieldException ignored) {
            }
            this.taskUserIdField = usr;
            Method startM = null;
            Method tasksWithDisp = null;
            Method tasksThree = null;
            for (Method m : this.taskManager.getClass().getMethods()) {
                String name = m.getName();
                int argc = m.getParameterTypes().length;
                if ("startActivityAsUser".equals(name) && argc == 12) {
                    startM = m;
                } else if ("getTasks".equals(name)) {
                    if (argc == 4) tasksWithDisp = m;
                    else if (argc == 3) tasksThree = m;
                }
            }
            this.startActivityAsUserMethod = startM;
            this.getTasksWithDisplayMethod = tasksWithDisp;
            this.getTasksThreeArgsMethod = tasksThree;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot bind ActivityTaskManager", t);
        }
        this.muteLedgerFile = new File("/data/local/tmp", "droidpod_audio_mute_" + allowedUid);
        this.callAudio = new ShellCallAudio(this.context);
    }

    public void recoverMuted() {
        synchronized (muteLock) {
            if (!muteLedgerFile.isFile()) return;
            try (BufferedReader br = new BufferedReader(new FileReader(muteLedgerFile))) {
                String line;
                while ((line = br.readLine()) != null) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = line.substring(0, eq).trim();
                    String mode = line.substring(eq + 1).trim();
                    if (isValidPackage(pkg) && isValidAudioMode(mode)) {
                        sh("appops", "set", pkg, "PLAY_AUDIO", mode);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "recoverMuted failed", t);
            }
            muteLedgerFile.delete();
            mutedPackages.clear();
        }
    }

    @Override
    public int ping() {
        return Process.myUid();
    }

    @Override
    public int protocolVersion() {
        return ShellBridge.PROTOCOL_VERSION;
    }

    @Override
    public int createDisplay(Surface surface, int width, int height, int dpi) {
        if (surface == null || width <= 0 || height <= 0 || dpi <= 0) return -1;
        try {
            return createDisplayInternal(surface, width, height, dpi, true);
        } catch (Throwable t) {
            if (ShellPolicy.shouldRetryWithoutTrust(t)) {
                Log.w(TAG, "ADD_TRUSTED_DISPLAY denied, retrying untrusted", t);
                try {
                    return createDisplayInternal(surface, width, height, dpi, false);
                } catch (Throwable t2) {
                    Log.e(TAG, "createDisplay untrusted fallback failed", t2);
                    return -1;
                }
            }
            Log.e(TAG, "createDisplay failed", t);
            return -1;
        }
    }

    private int createDisplayInternal(Surface surface, int width, int height, int dpi, boolean trusted) {
        int flags = ShellPolicy.displayFlags(Build.VERSION.SDK_INT, trusted);
        VirtualDisplay vd = displayManager.createVirtualDisplay("droidpod-agent", width, height, dpi, surface, flags);
        int id = vd.getDisplay().getDisplayId();
        synchronized (displays) {
            displays.put(id, vd);
        }
        setFullscreenWindowingMode(id);
        setImePolicy(id);
        Integer groupId = displayGroup(id);
        boolean ownGroup = (flags & ShellPolicy.FLAG_OWN_DISPLAY_GROUP) != 0
                && (groupId == null || groupId != DEFAULT_DISPLAY_GROUP);
        if (ownGroup) {
            synchronized (displays) {
                trustedDisplays.add(id);
            }
            if (!isMainScreenOn()) {
                ensureVirtualDisplayAwake(id);
            }
            startKeepAwake(id);
        } else if (!isMainScreenOn()) {
            ensureVirtualDisplayAwake(id);
        }
        return id;
    }

    @Override
    public void releaseDisplay(int displayId) {
        stopKeepAwake(displayId);
        VirtualDisplay vd;
        synchronized (displays) {
            trustedDisplays.remove(displayId);
            vd = displays.remove(displayId);
        }
        if (vd != null) {
            try {
                vd.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean ownDisplay(int displayId) {
        synchronized (displays) {
            return displays.containsKey(displayId);
        }
    }

    @Override
    public int startApp(int displayId, String packageName) {
        synchronized (launchLock) {
            if (!ownDisplay(displayId) || packageName == null || packageName.isEmpty()) return START_ERROR;
            Intent launch = context.getPackageManager().getLaunchIntentForPackage(packageName);
            if (launch == null) {
                launch = queryLaunchIntent(packageName);
            }
            if (launch == null) return START_NOT_FOUND;
            try {
                if (inUseOnMainScreen(packageName)) return START_IN_USE_ON_MAIN;
            } catch (Throwable t) {
                Log.e(TAG, "inspect main tasks failed", t);
                return START_ERROR;
            }
            moveBackgroundTaskToDisplay(packageName, displayId);
            if (!ShellPolicy.shouldRelaunchOnVirtualDisplay(isTopTaskPackage(displayId, packageName))) {
                beforeUse(displayId);
                return START_OK;
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            beforeUse(displayId);
            Bundle options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle();
            boolean ok = startActivityDirect(launch, null, options);
            if (!ok) {
                ComponentName cmp = launch.getComponent();
                if (cmp != null) {
                    ok = exec("am", "start", "--display", String.valueOf(displayId),
                            "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER,
                            "-n", cmp.flattenToShortString()) == 0;
                } else {
                    ok = exec("am", "start", "--display", String.valueOf(displayId), "-p", packageName) == 0;
                }
            }
            return ok ? START_OK : START_ERROR;
        }
    }

    @Override
    public int startView(int displayId, String uri, String packageName) {
        synchronized (launchLock) {
            if (!ownDisplay(displayId) || uri == null || uri.isEmpty()) return START_ERROR;
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            if (packageName != null && !packageName.isEmpty()) {
                intent.setPackage(packageName);
            }
            List<ResolveInfo> resolved;
            try {
                resolved = context.getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
            } catch (Throwable t) {
                Log.w(TAG, "queryIntentActivities failed", t);
                resolved = Collections.emptyList();
            }
            if (resolved.isEmpty()) return START_UNRESOLVED;
            try {
                for (ResolveInfo ri : resolved) {
                    if (ri.activityInfo != null && inUseOnMainScreen(ri.activityInfo.packageName)) {
                        return START_IN_USE_ON_MAIN;
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "inspect main tasks failed", t);
                return START_ERROR;
            }
            if (resolved.size() == 1 && resolved.get(0).activityInfo != null) {
                String resolvedPkg = resolved.get(0).activityInfo.packageName;
                intent.setComponent(new ComponentName(resolvedPkg, resolved.get(0).activityInfo.name));
                moveBackgroundTaskToDisplay(resolvedPkg, displayId);
            } else if (packageName != null && !packageName.isEmpty()) {
                moveBackgroundTaskToDisplay(packageName, displayId);
            }
            beforeUse(displayId);
            Bundle options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle();
            boolean ok = startActivityDirect(intent, null, options);
            if (!ok) {
                List<String> cmd = new ArrayList<>();
                Collections.addAll(cmd, "am", "start", "--display", String.valueOf(displayId),
                        "-a", Intent.ACTION_VIEW, "-c", Intent.CATEGORY_BROWSABLE, "-d", uri);
                if (intent.getComponent() != null) {
                    cmd.add("-n");
                    cmd.add(intent.getComponent().flattenToShortString());
                } else if (packageName != null && !packageName.isEmpty()) {
                    cmd.add("-p");
                    cmd.add(packageName);
                }
                ok = exec(cmd.toArray(new String[0])) == 0;
            }
            return ok ? START_OK : START_ERROR;
        }
    }

    private Intent queryLaunchIntent(String packageName) {
        try {
            Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName);
            List<ResolveInfo> list = context.getPackageManager().queryIntentActivities(query, 0);
            if (list.isEmpty() || list.get(0).activityInfo == null) return null;
            return new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(new ComponentName(list.get(0).activityInfo.packageName, list.get(0).activityInfo.name));
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressLint("PrivateApi")
    private boolean startActivityDirect(Intent intent, String resolvedType, Bundle options) {
        if (startActivityAsUserMethod == null) return false;
        try {
            int result = (Integer) startActivityAsUserMethod.invoke(
                    taskManager, null, ShellContext.SHELL_PACKAGE, null,
                    intent, resolvedType, null, null,
                    0, 0, null, options, USER_CURRENT);
            if (result < 0) Log.w(TAG, "startActivityAsUser -> " + result);
            return result >= 0;
        } catch (Throwable t) {
            Log.w(TAG, "startActivityAsUser failed", t);
            return false;
        }
    }

    @Override
    public int topTaskId(int displayId) {
        try {
            List<Object> tasks = tasksOn(displayId);
            if (tasks.isEmpty()) return -1;
            return taskIdField.getInt(tasks.get(0));
        } catch (Throwable t) {
            Log.w(TAG, "topTaskId failed", t);
            return -1;
        }
    }

    @Override
    public boolean moveTask(int taskId, int displayId) {
        if (taskId < 0 || !ownDisplay(displayId)) return false;
        try {
            Method m = taskManager.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class);
            m.invoke(taskManager, taskId, displayId);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "moveRootTaskToDisplay fallback to am", t);
            return exec("am", "display", "move-stack", String.valueOf(taskId), String.valueOf(displayId)) == 0;
        }
    }

    @Override
    public boolean visibleOnMainScreen(String packageName) {
        if (packageName == null || packageName.isEmpty()) return false;
        try {
            return inUseOnMainScreen(packageName);
        } catch (Throwable t) {
            Log.w(TAG, "visibleOnMainScreen failed, conservatively returning true", t);
            return true;
        }
    }

    @Override
    public int watchMainScreen(int windowMs) {
        long now = SystemClock.uptimeMillis();
        long until = now + Math.max(0, Math.min(windowMs, 10_000));
        int topMain = -1;
        try {
            List<Object> tasks = tasksOn(Display.DEFAULT_DISPLAY);
            synchronized (mainArrivals) {
                baselineMainTasks.clear();
                for (int i = 0; i < tasks.size(); i++) {
                    Object t = tasks.get(i);
                    if (!isTaskVisible(t, i)) continue;
                    int id = taskIdField.getInt(t);
                    if (topMain < 0) topMain = id;
                    baselineMainTasks.add(id);
                }
                mainArrivals.clear();
                mainWatchUntilUptime = until;
            }
        } catch (Throwable t) {
            Log.w(TAG, "watchMainScreen failed", t);
        }
        return topMain;
    }

    @Override
    public int[] mainArrivals(long sinceUptimeMs) {
        long now = SystemClock.uptimeMillis();
        try {
            synchronized (mainArrivals) {
                if (now <= mainWatchUntilUptime) {
                    List<Object> tasks = tasksOn(Display.DEFAULT_DISPLAY);
                    for (int i = 0; i < tasks.size(); i++) {
                        Object t = tasks.get(i);
                        int id = taskIdField.getInt(t);
                        if (!baselineMainTasks.contains(id) && isTaskVisible(t, i)) {
                            baselineMainTasks.add(id);
                            mainArrivals.add(new MainArrival(id, now));
                        }
                    }
                }
                List<Integer> out = new ArrayList<>();
                for (MainArrival a : mainArrivals) {
                    if (a.uptimeMs >= sinceUptimeMs) out.add(a.taskId);
                }
                int[] arr = new int[out.size()];
                for (int i = 0; i < out.size(); i++) arr[i] = out.get(i);
                return arr;
            }
        } catch (Throwable t) {
            Log.w(TAG, "mainArrivals failed", t);
            return new int[0];
        }
    }

    private boolean isTaskVisible(Object task, int index) throws IllegalAccessException {
        boolean visible = taskIsVisibleField != null && taskIsVisibleField.getBoolean(task);
        return ShellPolicy.isVisibleMainTask(visible, taskIsVisibleField != null, index);
    }

    /** 启动前把主屏后台同包名的不可见历史任务预先迁入目标虚拟屏，避免系统将其直接拉回主屏前台。 */
    private void moveBackgroundTaskToDisplay(String packageName, int displayId) {
        if (packageName == null || packageName.isEmpty() || !ownDisplay(displayId)) return;
        try {
            List<Object> tasks = tasksOn(Display.DEFAULT_DISPLAY);
            for (int i = 0; i < tasks.size(); i++) {
                Object t = tasks.get(i);
                if (!taskHasPackage(t, packageName)) continue;
                if (isTaskVisible(t, i)) continue;
                int id = taskIdField.getInt(t);
                if (id > 0) {
                    boolean moved = moveTask(id, displayId);
                    Log.i(TAG, "Pre-moved background task " + id + " (" + packageName + ") -> display "
                            + displayId + " ok=" + moved);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "moveBackgroundTaskToDisplay failed", t);
        }
    }

    private boolean inUseOnMainScreen(String packageName) throws Exception {
        List<Object> tasks = tasksOn(Display.DEFAULT_DISPLAY);
        for (int i = 0; i < tasks.size(); i++) {
            Object t = tasks.get(i);
            if (!taskHasPackage(t, packageName)) continue;
            if (isTaskVisible(t, i)) return true;
        }
        return false;
    }

    private boolean isTopTaskPackage(int displayId, String packageName) {
        if (packageName == null || packageName.isEmpty()) return false;
        try {
            List<Object> tasks = tasksOn(displayId);
            return !tasks.isEmpty() && taskHasPackage(tasks.get(0), packageName);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean taskHasPackage(Object task, String pkg) throws IllegalAccessException {
        ComponentName top = (ComponentName) taskTopActivityField.get(task);
        if (top != null && pkg.equals(top.getPackageName())) return true;
        ComponentName base = (ComponentName) taskBaseActivityField.get(task);
        return base != null && pkg.equals(base.getPackageName());
    }

    @SuppressWarnings("unchecked")
    private List<Object> tasksOn(int displayId) throws Exception {
        List<?> raw;
        if (getTasksWithDisplayMethod != null) {
            raw = (List<?>) getTasksWithDisplayMethod.invoke(taskManager, MAX_TASKS, false, false, displayId);
        } else if (getTasksThreeArgsMethod != null) {
            raw = (List<?>) getTasksThreeArgsMethod.invoke(taskManager, MAX_TASKS, false, false);
        } else {
            return Collections.emptyList();
        }
        if (raw == null) return Collections.emptyList();
        List<Object> out = new ArrayList<>();
        for (Object item : raw) {
            if (item != null && taskDisplayIdField.getInt(item) == displayId) {
                out.add(item);
            }
        }
        return out;
    }

    @Override
    public boolean injectTap(int displayId, int x, int y) {
        if (!ownDisplay(displayId)) return false;
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(now, now + TAP_MS, MotionEvent.ACTION_UP, x, y, 0);
        try {
            down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            if (!inject(down, displayId, INJECT_MODE_ASYNC)) {
                return exec("input", "-d", String.valueOf(displayId), "tap",
                        String.valueOf(x), String.valueOf(y)) == 0;
            }
            return inject(up, displayId, INJECT_MODE_ASYNC);
        } finally {
            down.recycle();
            up.recycle();
        }
    }

    @Override
    public boolean injectStroke(int displayId, int[] xs, int[] ys, long[] times) {
        if (!ownDisplay(displayId) || xs == null || ys == null || times == null) return false;
        int n = times.length;
        if (n < 2 || n > STROKE_MAX_POINTS || xs.length != n || ys.length != n
                || times[0] != 0L || times[n - 1] > STROKE_MAX_MS) {
            return false;
        }
        for (int i = 1; i < n; i++) {
            if (times[i] < times[i - 1]) return false;
        }
        long downTime = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = {new MotionEvent.PointerProperties()};
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] coords = {new MotionEvent.PointerCoords()};
        coords[0].pressure = 1f;
        coords[0].size = 1f;

        if (!sendStrokePoint(displayId, downTime, xs[0], ys[0], times[0], MotionEvent.ACTION_DOWN, props, coords)) {
            return false;
        }
        for (int i = 1; i < n - 1; i++) {
            sendStrokePoint(displayId, downTime, xs[i], ys[i], times[i], MotionEvent.ACTION_MOVE, props, coords);
        }
        return sendStrokePoint(displayId, downTime, xs[n - 1], ys[n - 1], times[n - 1],
                MotionEvent.ACTION_UP, props, coords)
                || sendStrokePoint(displayId, downTime, xs[n - 1], ys[n - 1], times[n - 1],
                MotionEvent.ACTION_UP, props, coords);
    }

    private boolean sendStrokePoint(int displayId, long downTime, int x, int y, long relMs, int action,
                                    MotionEvent.PointerProperties[] props, MotionEvent.PointerCoords[] coords) {
        long target = downTime + relMs;
        long wait = target - SystemClock.uptimeMillis();
        if (wait > 0) SystemClock.sleep(wait);
        coords[0].x = x;
        coords[0].y = y;
        MotionEvent ev = MotionEvent.obtain(downTime, downTime + relMs, action, 1, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            return inject(ev, displayId, INJECT_MODE_ASYNC);
        } finally {
            ev.recycle();
        }
    }

    @Override
    public boolean injectKey(int displayId, int keyCode) {
        if (!ownDisplay(displayId) || !isAllowedKey(keyCode)) return false;
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP);
        int mode = keyCode == KeyEvent.KEYCODE_PASTE ? INJECT_MODE_WAIT_FOR_FINISH : INJECT_MODE_WAIT_FOR_RESULT;
        if (!inject(down, displayId, mode)) {
            return exec("input", "-d", String.valueOf(displayId), "keyevent", String.valueOf(keyCode)) == 0;
        }
        return inject(up, displayId, mode)
                || inject(up, displayId, mode);
    }

    @Override
    public int injectAsciiText(int displayId, int taskId, String packageName, String text) {
        if (displayId <= Display.DEFAULT_DISPLAY || !ownDisplay(displayId)
                || text == null || text.isEmpty() || !isPrintableAscii(text)) {
            return TEXT_NOT_SENT;
        }
        KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray());
        if (events == null || events.length == 0) return TEXT_NOT_SENT;

        Integer targetUid = resolveTargetUid(displayId, taskId, packageName);
        for (KeyEvent ev : events) {
            if (!ownDisplay(displayId)) return TEXT_UNCONFIRMED;
            ev.setSource(InputDevice.SOURCE_KEYBOARD);
            boolean sent = targetUid != null
                    ? injectTargeted(ev, displayId, targetUid)
                    : inject(ev, displayId, INJECT_MODE_WAIT_FOR_FINISH);
            if (!sent) return TEXT_UNCONFIRMED;
        }
        return TEXT_DISPATCHED;
    }

    @SuppressLint("PrivateApi")
    private Integer resolveTargetUid(int displayId, int taskId, String packageName) {
        if (Build.VERSION.SDK_INT < 33 || taskId < 0 || packageName == null) return null;
        try {
            List<Object> tasks = tasksOn(displayId);
            if (tasks.isEmpty()) return null;
            Object topTask = tasks.get(0);
            if (taskIdField.getInt(topTask) != taskId) return null;
            ComponentName top = (ComponentName) taskTopActivityField.get(topTask);
            if (top == null || !packageName.equals(top.getPackageName())) return null;
            int userId = taskUserIdField != null ? taskUserIdField.getInt(topTask) : 0;
            PackageManager pm = context.getPackageManager();
            Method m = pm.getClass().getMethod("getPackageUidAsUser", String.class, int.class, int.class);
            int uid = (Integer) m.invoke(pm, packageName, 0, userId);
            return uid >= 0 ? uid : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean injectTouchEvent(int displayId, int action, long downTime, long eventTime,
                                    int[] pointerIds, float[] xs, float[] ys) {
        if (!ownDisplay(displayId) || pointerIds == null || xs == null || ys == null) return false;
        int n = pointerIds.length;
        if (n < 1 || n > 10 || xs.length != n || ys.length != n) return false;
        int masked = action & MotionEvent.ACTION_MASK;
        if (masked != MotionEvent.ACTION_DOWN
                && masked != MotionEvent.ACTION_UP
                && masked != MotionEvent.ACTION_MOVE
                && masked != MotionEvent.ACTION_CANCEL
                && masked != MotionEvent.ACTION_POINTER_DOWN
                && masked != MotionEvent.ACTION_POINTER_UP) {
            return false;
        }
        int actionIndex = (action & MotionEvent.ACTION_POINTER_INDEX_MASK) >>> MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        if (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_UP) {
            if (n != 1 || actionIndex != 0) return false;
        } else if (masked == MotionEvent.ACTION_POINTER_DOWN || masked == MotionEvent.ACTION_POINTER_UP) {
            if (n < 2 || actionIndex >= n) return false;
        } else if (actionIndex != 0) {
            return false;
        }

        long now = SystemClock.uptimeMillis();
        long safeEventTime = eventTime > 0 ? Math.min(eventTime, now) : now;
        long safeDownTime = downTime > 0 ? Math.min(downTime, safeEventTime) : safeEventTime;

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            if (pointerIds[i] < 0 || pointerIds[i] > 31 || Float.isNaN(xs[i]) || Float.isNaN(ys[i])) return false;
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = pointerIds[i];
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = xs[i];
            coords[i].y = ys[i];
            boolean released = masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL
                    || (masked == MotionEvent.ACTION_POINTER_UP && i == actionIndex);
            coords[i].pressure = released ? 0f : 1f;
            coords[i].size = 1f;
        }

        MotionEvent ev = MotionEvent.obtain(safeDownTime, safeEventTime, action, n, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        if (ev == null) return false;
        try {
            return inject(ev, displayId, INJECT_MODE_ASYNC);
        } finally {
            ev.recycle();
        }
    }

    @Override
    public boolean setAudioMuted(String packageName, boolean muted) {
        if (!isValidPackage(packageName)) return false;
        synchronized (muteLock) {
            if (muted) {
                if (!mutedPackages.containsKey(packageName)) {
                    String[] res = sh("appops", "get", packageName, "PLAY_AUDIO");
                    if (res[0].equals("0")) {
                        mutedPackages.put(packageName, parsePlayAudioMode(res[1]));
                        saveMuteLedger();
                    }
                }
                return exec("appops", "set", packageName, "PLAY_AUDIO", "ignore") == 0;
            } else {
                String orig = mutedPackages.remove(packageName);
                saveMuteLedger();
                String targetMode = (orig != null && isValidAudioMode(orig)) ? orig : "allow";
                return exec("appops", "set", packageName, "PLAY_AUDIO", targetMode) == 0;
            }
        }
    }

    @Override
    public String getGlobalSetting(String key) {
        if (!isValidSettingKey(key)) return null;
        try {
            return Settings.Global.getString(context.getContentResolver(), key);
        } catch (Throwable ignored) {
        }
        String[] res = sh("settings", "get", "global", key);
        if (!"0".equals(res[0])) return null;
        String v = res[1].trim();
        return "null".equals(v) ? null : v;
    }

    @Override
    public boolean setGlobalSetting(String key, String value) {
        if (!isValidSettingKey(key)) return false;
        if (value == null) {
            return exec("settings", "delete", "global", key) == 0;
        }
        if (!isValidSettingValue(value)) return false;
        try {
            if (Settings.Global.putString(context.getContentResolver(), key, value)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return exec("settings", "put", "global", key, value) == 0;
    }

    /**
     * 显式以 ShellContext（opPackageName="com.android.shell"）构造 ClipboardManager，
     * 避免通过 systemContext 获取时因 opPackage="android" 与 uid 2000 不匹配被 AppOps 拒绝。
     */
    @SuppressLint("PrivateApi")
    private ClipboardManager clipboardManager() {
        if (clipboardManager != null) return clipboardManager;
        Looper main = Looper.getMainLooper();
        if (main != null) {
            try {
                Constructor<ClipboardManager> ctor =
                        ClipboardManager.class.getDeclaredConstructor(Context.class, Handler.class);
                ctor.setAccessible(true);
                clipboardManager = ctor.newInstance(this.context, new Handler(main));
                return clipboardManager;
            } catch (Throwable t) {
                Log.w(TAG, "Shell ClipboardManager reflection failed, falling back", t);
            }
        }
        clipboardManager = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        return clipboardManager;
    }

    @Override
    public int setClipText(String text) {
        if (text == null) return CLIP_FAILED;
        synchronized (clipLock) {
            try {
                ClipboardManager cm = clipboardManager();
                if (cm == null) return CLIP_FAILED;
                if (!clipSaved) {
                    try {
                        savedClip = cm.getPrimaryClip();
                    } catch (Throwable ignored) {
                        // 后台读取旧剪贴板受限时仅跳过保存，绝不阻断写入新文本
                        savedClip = null;
                    }
                    clipSaved = true;
                }
                String token = java.util.UUID.randomUUID().toString();
                ClipData clip = ClipData.newPlainText("DroidPod", text);
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean(EXTRA_SUPPRESS_CLIPBOARD_OVERLAY, true);
                extras.putString(ShellPolicy.EXTRA_TEMP_CLIP_TOKEN, token);
                if (Build.VERSION.SDK_INT >= 33) {
                    extras.putBoolean(EXTRA_IS_SENSITIVE, true);
                }
                clip.getDescription().setExtras(extras);
                cm.setPrimaryClip(clip);
                ourClipText = text;
                ourClipToken = token;
                return CLIP_SET;
            } catch (Throwable t) {
                Log.w(TAG, "setClipText failed", t);
                return CLIP_FAILED;
            }
        }
    }

    private static boolean isCurrentClipOwned(ClipData current, String expectedToken, String expectedLabel, String expectedText) {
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
                actualLabel, expectedLabel, hasNonText,
                curText != null ? curText.toString() : null, expectedText);
    }

    @Override
    public boolean restoreClip() {
        synchronized (clipLock) {
            if (!clipSaved) return true;
            try {
                ClipboardManager cm = clipboardManager();
                if (cm == null) return false;
                ClipData current = null;
                boolean readOk = false;
                try {
                    current = cm.getPrimaryClip();
                    readOk = true;
                } catch (Throwable ignored) {
                }
                if (!readOk) {
                    // 无法读取当前剪贴板归属时停止覆盖或清空，finally 清理本轮保存状态
                    return false;
                }
                if (!isCurrentClipOwned(current, ourClipToken, "DroidPod", ourClipText)) {
                    // 用户中途复制了新文本/URI 或主动清空了剪贴板，绝不覆盖
                    return true;
                }
                if (savedClip != null) {
                    cm.setPrimaryClip(savedClip);
                } else if (Build.VERSION.SDK_INT >= 28) {
                    cm.clearPrimaryClip();
                }
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "restoreClip failed", t);
                return false;
            } finally {
                savedClip = null;
                clipSaved = false;
                ourClipText = null;
                ourClipToken = null;
            }
        }
    }

    @Override
    public Bundle runCallTelecomOp(int op, int userId, String packageName, String arg) {
        Bundle out = new Bundle();
        String[] argv = me.hyunseob.droidpod.calls.CallPolicy.buildCallTelecomCommand(op, userId, packageName, arg);
        if (argv == null) {
            out.putInt("exitCode", -1);
            out.putString("output", "rejected");
            return out;
        }
        String[] res = sh(argv);
        try {
            out.putInt("exitCode", Integer.parseInt(res[0]));
        } catch (NumberFormatException e) {
            out.putInt("exitCode", -1);
        }
        out.putString("output", res[1] != null ? res[1] : "");
        return out;
    }

    @Override
    public Bundle probeCallAudio(int mode) {
        return callAudio.probe(mode);
    }

    @Override
    public Bundle openCallAudio(int mode, IBinder owner) {
        return callAudio.open(mode, owner);
    }

    @Override
    public void stopCallAudio(IBinder owner) {
        callAudio.stop(owner);
    }

    @Override
    public boolean flushCallAudio(IBinder owner) {
        return callAudio.flush(owner);
    }

    @Override
    public Bundle callAudioStats(IBinder owner) {
        return callAudio.stats(owner);
    }

    @Override
    public void releaseAll() {
        callAudio.stopAll();
        restoreClip();
        List<String> toUnmute;
        synchronized (muteLock) {
            toUnmute = new ArrayList<>(mutedPackages.keySet());
        }
        for (String pkg : toUnmute) {
            setAudioMuted(pkg, false);
        }
        List<Integer> ids;
        synchronized (displays) {
            ids = new ArrayList<>(displays.keySet());
        }
        for (int id : ids) {
            releaseDisplay(id);
        }
    }

    // ------------------------------------------------------------ 隐藏 API 反射与保活

    @SuppressLint("PrivateApi")
    private void setFullscreenWindowingMode(int displayId) {
        try {
            Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            wm.getClass().getMethod("setWindowingMode", int.class, int.class).invoke(wm, displayId, 1);
        } catch (Throwable t) {
            exec("wm", "set-display-windowing-mode", String.valueOf(displayId), "1");
        }
    }

    @SuppressLint("PrivateApi")
    private void setImePolicy(int displayId) {
        try {
            Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(wm, displayId, IME_POLICY_LOCAL);
        } catch (Throwable ignored) {
        }
    }

    @SuppressLint("PrivateApi")
    private Integer displayGroup(int displayId) {
        try {
            Object dmg = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null);
            Object info = dmg.getClass().getMethod("getDisplayInfo", int.class).invoke(dmg, displayId);
            if (info == null) return null;
            return info.getClass().getField("displayGroupId").getInt(info);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressLint("PrivateApi")
    private synchronized void ensurePowerMethods() {
        if (powerProbed) return;
        powerProbed = true;
        try {
            Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "power");
            if (binder == null) return;
            powerService = Class.forName("android.os.IPowerManager$Stub").getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            if (powerService == null) return;
            for (Method m : powerService.getClass().getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if ("userActivity".equals(m.getName()) && p.length == 4
                        && p[0] == int.class && p[1] == long.class && p[2] == int.class && p[3] == int.class) {
                    userActivityMethod = m;
                } else if ("wakeUpWithDisplayId".equals(m.getName()) && p.length == 5
                        && p[0] == long.class && p[1] == int.class && p[2] == String.class
                        && p[3] == String.class && p[4] == int.class) {
                    wakeWithDisplayMethod = m;
                } else if ("wakeUp".equals(m.getName()) && p.length == 4
                        && p[0] == long.class && p[1] == int.class
                        && p[2] == String.class && p[3] == String.class) {
                    wakeUpMethod = m;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "IPowerManager probe failed", t);
        }
    }

    @Override
    public boolean isDisplayTrusted(int displayId) {
        synchronized (displays) {
            return trustedDisplays.contains(displayId);
        }
    }

    /**
     * 通过 Shell screencap 抓取指定后台虚拟屏的 JPEG 字节数组，严格禁止对物理主屏抓图。
     */
    @Override
    public byte[] captureDisplayJpeg(int displayId, int quality) {
        if (displayId <= Display.DEFAULT_DISPLAY || !ownDisplay(displayId)) return null;
        beforeUse(displayId);
        byte[] png = shBytes(3L, 8 * 1024 * 1024, "screencap", "-d", String.valueOf(displayId), "-p");
        if (png == null || png.length < 32) return null;
        Bitmap bmp = null;
        try {
            bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (bmp == null) return null;
            int q = Math.max(40, Math.min(quality, 90));
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, q, baos)) return null;
            byte[] out = baos.toByteArray();
            if (out.length > 512 * 1024 && q > 55) {
                baos.reset();
                if (bmp.compress(Bitmap.CompressFormat.JPEG, 55, baos)) {
                    out = baos.toByteArray();
                }
            }
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "captureDisplayJpeg failed: " + t.getClass().getSimpleName());
            return null;
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }

    @Override
    public boolean rebindAccessibilityService(String componentFlat) {
        if (componentFlat == null || componentFlat.trim().isEmpty()) return false;
        String comp = componentFlat.trim();
        int slash = comp.indexOf('/');
        if (slash <= 0 || slash >= comp.length() - 1) return false;
        String pkg = comp.substring(0, slash);
        String rawCls = comp.substring(slash + 1);
        String fullCls = rawCls.startsWith(".") ? pkg + rawCls : rawCls;
        if (!isValidPackage(pkg) || !isValidPackage(fullCls)) return false;

        String current = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (!ShellPolicy.containsAccessibilityService(current, pkg, fullCls)) {
            return false;
        }
        String without = ShellPolicy.removeAccessibilityService(current, pkg, fullCls);
        String restored = ShellPolicy.addAccessibilityService(without, pkg + "/" + fullCls);
        if (!writeSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, without)) {
            return false;
        }
        SystemClock.sleep(300L);
        boolean ok = writeSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, restored);
        writeSecureSetting(Settings.Secure.ACCESSIBILITY_ENABLED, "1");
        Log.i(TAG, "rebindAccessibilityService comp=" + comp + " ok=" + ok);
        return ok;
    }

    /**
     * 在用户开启「自动恢复无障碍」opt-in 授权后，当开关被系统关闭时安全追加回列表并启用；
     * 若读取现有列表失败则绝不覆写，防止误删其他第三方无障碍服务。
     */
    @Override
    public boolean enableAccessibilityService(String componentFlat) {
        return enableAccessibilityServiceStatus(componentFlat) == ACC_ENABLE_OK;
    }

    @Override
    public int enableAccessibilityServiceStatus(String componentFlat) {
        if (componentFlat == null || componentFlat.trim().isEmpty()) return ACC_ENABLE_BAD_ARG;
        String comp = componentFlat.trim();
        int slash = comp.indexOf('/');
        if (slash <= 0 || slash >= comp.length() - 1) return ACC_ENABLE_BAD_ARG;
        String pkg = comp.substring(0, slash);
        String rawCls = comp.substring(slash + 1);
        String fullCls = rawCls.startsWith(".") ? pkg + rawCls : rawCls;
        if (!isValidPackage(pkg) || !isValidPackage(fullCls)) return ACC_ENABLE_BAD_ARG;

        String current = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (current == null) {
            return ACC_ENABLE_READ_FAILED;
        }
        if (ShellPolicy.containsAccessibilityService(current, pkg, fullCls)) {
            String accOn = readSecureSetting(Settings.Secure.ACCESSIBILITY_ENABLED);
            if (!"1".equals(accOn)) {
                boolean enabledOk = writeSecureSetting(Settings.Secure.ACCESSIBILITY_ENABLED, "1");
                return enabledOk ? ACC_ENABLE_OK : ACC_ENABLE_WRITE_FAILED;
            }
            return rebindAccessibilityService(comp) ? ACC_ENABLE_OK : ACC_ENABLE_REBIND_FAILED;
        }
        String added = ShellPolicy.addAccessibilityService(current, pkg + "/" + fullCls);
        boolean ok = writeSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, added);
        // 回读校验，兼容部分 ROM ContentResolver 返回 true 但未实际落盘的情况
        String verify = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (!ok || !ShellPolicy.containsAccessibilityService(verify, pkg, fullCls)) {
            exec(ShellPolicy.buildSettingsCommand("put", "current", "secure",
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, added));
            verify = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (!ShellPolicy.containsAccessibilityService(verify, pkg, fullCls)) {
                exec(ShellPolicy.buildSettingsCommand("put", "0", "secure",
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, added));
                verify = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            }
            if (!ShellPolicy.containsAccessibilityService(verify, pkg, fullCls)) {
                exec(ShellPolicy.buildSettingsCommand("put", null, "secure",
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, added));
                verify = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            }
            if (!ShellPolicy.containsAccessibilityService(verify, pkg, fullCls)) {
                Log.w(TAG, "enableAccessibilityService verify failed ok=" + ok + " verify=" + verify);
                return ok ? ACC_ENABLE_VERIFY_FAILED : ACC_ENABLE_WRITE_FAILED;
            }
        }
        writeSecureSetting(Settings.Secure.ACCESSIBILITY_ENABLED, "1");
        SystemClock.sleep(150L);
        writeSecureSetting(Settings.Secure.ACCESSIBILITY_ENABLED, "1");
        Log.i(TAG, "enableAccessibilityService comp=" + comp + " ok=true");
        return ACC_ENABLE_OK;
    }

    /**
     * 移除非主屏前台的任务卡片并强停指定业务应用进程，防止后台持续驻留耗电。
     */
    @Override
    @SuppressLint("PrivateApi")
    public int forceStopApp(String packageName) {
        if (!isValidPackage(packageName)) return CLOSE_ERROR;
        if (ShellPolicy.isProtectedFromForceStop(packageName, null, null)) {
            return CLOSE_PROTECTED;
        }
        try {
            if (inUseOnMainScreen(packageName)) {
                return CLOSE_IN_USE_ON_MAIN;
            }
        } catch (Throwable t) {
            Log.w(TAG, "forceStopApp main screen check failed for " + packageName, t);
            return CLOSE_ERROR;
        }
        // 先清理非主屏前台可见的任务卡片（best-effort），再强停进程
        try {
            List<Integer> scanDisplays = new ArrayList<>();
            scanDisplays.add(Display.DEFAULT_DISPLAY);
            synchronized (displays) {
                scanDisplays.addAll(displays.keySet());
            }
            Method removeTask = null;
            try {
                removeTask = taskManager.getClass().getMethod("removeTask", int.class);
            } catch (Throwable ignored) {
            }
            if (removeTask != null) {
                for (int did : scanDisplays) {
                    try {
                        List<Object> tasks = tasksOn(did);
                        for (int i = 0; i < tasks.size(); i++) {
                            Object t = tasks.get(i);
                            if (!taskHasPackage(t, packageName)) continue;
                            if (did == Display.DEFAULT_DISPLAY && isTaskVisible(t, i)) continue;
                            int taskId = taskIdField.getInt(t);
                            if (taskId > 0) {
                                try {
                                    removeTask.invoke(taskManager, taskId);
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            if (am != null) {
                Method stopM = am.getClass().getMethod("forceStopPackage", String.class, int.class);
                stopM.invoke(am, packageName, USER_CURRENT);
                return CLOSE_OK;
            }
        } catch (Throwable t) {
            Log.w(TAG, "forceStopPackage reflection failed, falling back to am force-stop", t);
        }
        boolean stopped = exec("am", "force-stop", "--user", "current", packageName) == 0
                || exec("am", "force-stop", packageName) == 0;
        return stopped ? CLOSE_OK : CLOSE_ERROR;
    }

    private String readSecureSetting(String key) {
        try {
            if (context != null) {
                String v = Settings.Secure.getString(context.getContentResolver(), key);
                if (v != null) return v;
            }
        } catch (Throwable ignored) {
        }
        String[] res = sh(ShellPolicy.buildSettingsCommand("get", "current", "secure", key, null));
        if (!"0".equals(res[0])) {
            res = sh(ShellPolicy.buildSettingsCommand("get", "0", "secure", key, null));
        }
        if (!"0".equals(res[0])) {
            res = sh(ShellPolicy.buildSettingsCommand("get", null, "secure", key, null));
        }
        if (!"0".equals(res[0])) return null;
        String v = res[1].trim();
        return "null".equals(v) ? "" : v;
    }

    private boolean writeSecureSetting(String key, String value) {
        try {
            if (context != null && Settings.Secure.putString(context.getContentResolver(), key, value)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        if (value == null || value.isEmpty()) {
            return exec(ShellPolicy.buildSettingsCommand("delete", "current", "secure", key, null)) == 0
                    || exec(ShellPolicy.buildSettingsCommand("delete", "0", "secure", key, null)) == 0
                    || exec(ShellPolicy.buildSettingsCommand("delete", null, "secure", key, null)) == 0;
        }
        return exec(ShellPolicy.buildSettingsCommand("put", "current", "secure", key, value)) == 0
                || exec(ShellPolicy.buildSettingsCommand("put", "0", "secure", key, value)) == 0
                || exec(ShellPolicy.buildSettingsCommand("put", null, "secure", key, value)) == 0;
    }

    @Override
    public boolean wakeMainScreen() {
        if (isMainScreenOn()) return true;
        ensurePowerMethods();
        if (powerService != null && wakeUpMethod != null) {
            try {
                wakeUpMethod.invoke(powerService, SystemClock.uptimeMillis(),
                        WAKE_REASON_APPLICATION, "droidpod:wake", context.getOpPackageName());
                return true;
            } catch (Throwable ignored) {
            }
        }
        return exec("input", "keyevent", "224") == 0;
    }

    private boolean isMainScreenOn() {
        Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        return d != null && d.getState() == Display.STATE_ON;
    }

    private boolean isDisplayOn(int displayId) {
        Display d = displayManager.getDisplay(displayId);
        return d != null && d.getState() == Display.STATE_ON;
    }

    @Override
    public boolean wakeDisplay(int displayId) {
        if (displayId <= Display.DEFAULT_DISPLAY || !ownDisplay(displayId)) return false;
        return ensureVirtualDisplayAwake(displayId);
    }

    private boolean ensureVirtualDisplayAwake(int displayId) {
        if (isMainScreenOn()) {
            synchronized (awakeTasks) {
                wokenAt.clear();
            }
            pokeDisplay(displayId);
            return true;
        }
        if (wakeOwnDisplay(displayId)) {
            synchronized (awakeTasks) {
                if (awakeTasks.containsKey(displayId)) {
                    wokenAt.putIfAbsent(displayId, SystemClock.uptimeMillis());
                } else {
                    wokenAt.put(displayId, SystemClock.uptimeMillis());
                }
            }
            pokeDisplay(displayId);
            return true;
        }
        if (wakeMainScreen()) {
            long end = SystemClock.uptimeMillis() + 700L;
            while (!isMainScreenOn() && SystemClock.uptimeMillis() < end) {
                SystemClock.sleep(40L);
            }
            pokeDisplay(displayId);
        }
        return isMainScreenOn();
    }

    private boolean pokeDisplay(int displayId) {
        ensurePowerMethods();
        if (powerService == null || userActivityMethod == null) return false;
        try {
            userActivityMethod.invoke(powerService, displayId, SystemClock.uptimeMillis(), EVENT_TOUCH, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean wakeOwnDisplay(int displayId) {
        ensurePowerMethods();
        if (displayId <= Display.DEFAULT_DISPLAY || !ownDisplay(displayId)
                || powerService == null || wakeWithDisplayMethod == null) {
            return false;
        }
        try {
            wakeWithDisplayMethod.invoke(powerService, SystemClock.uptimeMillis(),
                    WAKE_REASON_APPLICATION, "droidpod:wake", context.getOpPackageName(), displayId);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void startKeepAwake(int displayId) {
        if (awakeUnavailable) return;
        ScheduledFuture<?> future = awakeExec.scheduleWithFixedDelay(() -> {
            ensurePowerMethods();
            if (powerService == null || (userActivityMethod == null && wakeWithDisplayMethod == null)) {
                awakeUnavailable = true;
                stopKeepAwake(displayId);
                return;
            }
            if (!isMainScreenOn()) {
                // 夜间息屏后系统电源管理可能随时将独立虚拟屏置睡，每次心跳均核验真实显示状态并按需重唤醒
                if (!isDisplayOn(displayId) || !wokenAt.containsKey(displayId)) {
                    if (wakeOwnDisplay(displayId)) {
                        synchronized (awakeTasks) {
                            if (awakeTasks.containsKey(displayId)) {
                                wokenAt.put(displayId, SystemClock.uptimeMillis());
                            }
                        }
                    }
                }
            } else {
                synchronized (awakeTasks) {
                    wokenAt.clear();
                }
            }
            // 单次 pokeDisplay 偶发失败不再永久关停保活定时任务
            pokeDisplay(displayId);
        }, 0, AWAKE_PERIOD_MS, TimeUnit.MILLISECONDS);
        ScheduledFuture<?> prev;
        synchronized (awakeTasks) {
            prev = awakeTasks.put(displayId, future);
        }
        if (prev != null) prev.cancel(false);
    }

    private void stopKeepAwake(int displayId) {
        ScheduledFuture<?> f;
        synchronized (awakeTasks) {
            wokenAt.remove(displayId);
            f = awakeTasks.remove(displayId);
        }
        if (f != null) f.cancel(false);
    }

    private void beforeUse(int displayId) {
        if (displayId <= Display.DEFAULT_DISPLAY) return;
        if (isMainScreenOn()) {
            synchronized (awakeTasks) {
                wokenAt.clear();
            }
            return;
        }
        ensurePowerMethods();
        if (wakeWithDisplayMethod == null) {
            ensureVirtualDisplayAwake(displayId);
            return;
        }
        synchronized (awakeTasks) {
            if (!awakeTasks.containsKey(displayId)) return;
        }
        long now = SystemClock.uptimeMillis();
        Long t;
        synchronized (awakeTasks) {
            t = wokenAt.get(displayId);
        }
        boolean displayAwake = isDisplayOn(displayId);
        boolean staleWake = t == null || (now - t) >= 8_000L;
        if (!displayAwake || staleWake) {
            boolean woke = wakeOwnDisplay(displayId);
            if (!woke && !displayAwake) {
                ensureVirtualDisplayAwake(displayId);
                return;
            }
            if (woke) {
                t = SystemClock.uptimeMillis();
                synchronized (awakeTasks) {
                    if (awakeTasks.containsKey(displayId)) wokenAt.put(displayId, t);
                }
                if (!displayAwake) {
                    long left = t + WAKE_SETTLE_MS - SystemClock.uptimeMillis();
                    if (left > 0) SystemClock.sleep(left);
                }
            }
        } else if (t != null) {
            long left = t + WAKE_SETTLE_MS - now;
            if (left > 0) SystemClock.sleep(left);
        }
        pokeDisplay(displayId);
    }

    @SuppressLint("PrivateApi")
    private synchronized void ensureInputMethods() {
        if (inputManager != null) return;
        try {
            try {
                inputManager = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null);
            } catch (Throwable ignored) {
                inputManager = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null);
            }
            setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
            injectInputEventMethod = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (Throwable t) {
            Log.w(TAG, "InputManager reflection unavailable", t);
        }
    }

    private boolean inject(InputEvent ev, int displayId, int mode) {
        beforeUse(displayId);
        ensureInputMethods();
        if (inputManager == null || setDisplayIdMethod == null || injectInputEventMethod == null) return false;
        try {
            setDisplayIdMethod.invoke(ev, displayId);
            return Boolean.TRUE.equals(injectInputEventMethod.invoke(inputManager, ev, mode));
        } catch (Throwable t) {
            Log.w(TAG, "injectInputEvent failed", t);
            return false;
        }
    }

    private boolean injectTargeted(InputEvent ev, int displayId, int targetUid) {
        beforeUse(displayId);
        ensureInputMethods();
        if (inputManager == null || setDisplayIdMethod == null) return false;
        try {
            setDisplayIdMethod.invoke(ev, displayId);
            Method m = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class, int.class);
            return Boolean.TRUE.equals(m.invoke(inputManager, ev, INJECT_MODE_WAIT_FOR_FINISH, targetUid));
        } catch (Throwable t) {
            return inject(ev, displayId, INJECT_MODE_WAIT_FOR_FINISH);
        }
    }

    private int exec(String... cmd) {
        return Integer.parseInt(sh(cmd)[0]);
    }

    private byte[] shBytes(long timeoutSec, int maxBytes, String... cmd) {
        java.lang.Process p;
        try {
            p = new ProcessBuilder(cmd).start();
        } catch (Throwable t) {
            return null;
        }
        try {
            p.getOutputStream().close();
        } catch (Throwable ignored) {
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream is = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) >= 0) {
                    int rem = maxBytes - baos.size();
                    if (rem <= 0) break;
                    baos.write(buf, 0, Math.min(n, rem));
                }
            } catch (Throwable ignored) {
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                reader.join(300);
                return null;
            }
            reader.join(300);
            return p.exitValue() == 0 ? baos.toByteArray() : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private String[] sh(String... cmd) {
        java.lang.Process p;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        } catch (Throwable t) {
            return new String[]{"-1", ""};
        }
        try {
            p.getOutputStream().close();
        } catch (Throwable ignored) {
        }
        AtomicReference<String> out = new AtomicReference<>("");
        Thread reader = new Thread(() -> {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (InputStream is = p.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) >= 0) {
                    int rem = SH_OUTPUT_MAX - baos.size();
                    if (rem > 0) baos.write(buf, 0, Math.min(n, rem));
                }
            } catch (Throwable ignored) {
            }
            out.set(new String(baos.toByteArray(), StandardCharsets.UTF_8));
        });
        reader.setDaemon(true);
        reader.start();
        try {
            boolean done = p.waitFor(CMD_TIMEOUT_S, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                reader.join(500);
                return new String[]{"-1", ""};
            }
            reader.join(500);
            return new String[]{String.valueOf(p.exitValue()), out.get()};
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new String[]{"-1", ""};
        }
    }

    private void saveMuteLedger() {
        try {
            if (mutedPackages.isEmpty()) {
                muteLedgerFile.delete();
                return;
            }
            try (FileWriter fw = new FileWriter(muteLedgerFile, false)) {
                for (Map.Entry<String, String> e : mutedPackages.entrySet()) {
                    fw.write(e.getKey() + "=" + e.getValue() + "\n");
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String parsePlayAudioMode(String out) {
        if (out == null) return "default";
        int idx = out.indexOf("PLAY_AUDIO:");
        if (idx < 0) return "default";
        String rest = out.substring(idx + "PLAY_AUDIO:".length()).trim();
        int semi = rest.indexOf(';');
        String mode = (semi >= 0 ? rest.substring(0, semi) : rest).trim();
        return isValidAudioMode(mode) ? mode : "default";
    }

    private static boolean isAllowedKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_PASTE || ShellPolicy.isAllowedInjectKey(keyCode);
    }

    private static boolean isPrintableAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) return false;
        }
        return true;
    }

    private static boolean isValidPackage(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.length() > 160) return false;
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '.' || c == '_')) return false;
        }
        return true;
    }

    private static boolean isValidAudioMode(String mode) {
        if (mode == null || mode.isEmpty() || mode.length() > 24) return false;
        for (int i = 0; i < mode.length(); i++) {
            char c = mode.charAt(i);
            if (!(c >= 'a' && c <= 'z') && c != '_') return false;
        }
        return true;
    }

    private static boolean isValidSettingKey(String key) {
        if (key == null || key.isEmpty() || key.length() > 64) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_')) return false;
        }
        return true;
    }

    private static boolean isValidSettingValue(String val) {
        if (val.isEmpty() || val.length() > 16) return false;
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            if (!(Character.isDigit(c) || c == '.')) return false;
        }
        return true;
    }
}
