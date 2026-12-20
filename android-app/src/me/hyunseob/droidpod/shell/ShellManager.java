package me.hyunseob.droidpod.shell;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import java.io.File;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.hyunseob.droidpod.PhoneAccessibilityService;
import me.hyunseob.droidpod.display.VirtualDisplayController;
import org.json.JSONObject;

/**
 * 统一管理 DroidPod 常驻 Shell 助手（Shizuku / Root / ADB）与任务期动画压制。
 * 所有网络与界面层只通过该类感知助手是否就绪，不关心底层是通过哪条通道拉起的。
 */
public final class ShellManager {

    private static final String TAG = "DroidPodShellMgr";
    private static final String PREFS_NAME = "droidpod_prefs";
    private static final String KEY_NONCE = "shell_adb_nonce";
    private static final String KEY_ANIM_BACKUP = "animation_scale_backup";
    private static final String KEY_AUTO_ROOT = "shell_auto_root";
    private static final String KEY_EVER_CONNECTED = "shell_ever_connected";
    private static final long ACCESSIBILITY_HEAL_COOLDOWN_MS = 15_000L;

    public enum Mode {
        NONE("none"),
        SHIZUKU("shizuku"),
        ROOT("root"),
        ADB("adb");

        public final String wireName;

        Mode(String wireName) {
            this.wireName = wireName;
        }
    }

    public interface StateListener {
        void onShellStateChanged();
    }

    private static final ShellManager INSTANCE = new ShellManager();

    public static ShellManager get() {
        return INSTANCE;
    }

    private final ShizukuClient shizuku = new ShizukuClient();
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-shell-mgr");
        t.setDaemon(true);
        return t;
    });

    private final Object readyWaitLock = new Object();
    private final Object bindLock = new Object();
    private final Object accessibilityHealLock = new Object();
    private volatile long lastAccessibilityHealUptimeMs;
    private volatile String lastHealError = "";

    private volatile Context appContext;
    private volatile ShellBridge bridge;
    private volatile Mode activeMode = Mode.NONE;
    private volatile int helperProtocolVersion = 0;
    private volatile StateListener stateListener;
    private volatile StateListener serviceListener;
    private volatile boolean shizukuBindRequested;
    private volatile long lastBindAttemptMs;
    private volatile boolean everConnected;
    private volatile String lastError = "";
    private ShellPolicy.AnimationHold animationHold;

    private ShellManager() {
        shizuku.setListener(new ShizukuClient.Listener() {
            @Override
            public void onShizukuStateChanged() {
                Context ctx = appContext;
                if (ctx != null && shizuku.isRunning() && shizuku.isPermissionGranted() && !isReady()) {
                    bindShizuku(ctx);
                }
                notifyChanged();
            }

            @Override
            public void onUserServiceConnected(IBinder serviceBinder) {
                attachBridge(serviceBinder, Mode.SHIZUKU);
            }

            @Override
            public void onUserServiceDied() {
                if (activeMode == Mode.SHIZUKU) {
                    clearBridge();
                }
            }
        });
    }

    public synchronized void init(Context ctx) {
        if (ctx == null) return;
        appContext = ctx.getApplicationContext();
        if (animationHold == null) {
            animationHold = new ShellPolicy.AnimationHold(
                    new AndroidGlobalSettings(appContext),
                    new PrefsAnimStore(appContext));
        }
        // 若上次异常退出遗留了动画压制且当前未在执行任务，先尝试还原
        if (animationHold.isHolding() && isReady()) {
            bgExec.execute(() -> animationHold.restore());
        }
        if (shizuku.isRunning() && shizuku.isPermissionGranted() && !isReady()) {
            bindShizuku(appContext);
        } else if (!isReady() && isAutoRootEnabled(appContext)) {
            startWithRootAsync(appContext);
        }
    }

    public void setStateListener(StateListener listener) {
        this.stateListener = listener;
    }

    public void setServiceListener(StateListener listener) {
        this.serviceListener = listener;
    }

    public boolean wasEverConnected() {
        return everConnected;
    }

    /** 记录设备是否开启并曾经成功使用过虚拟屏助手，防止断连后静默抢占主屏。 */
    public boolean hasEverBeenConfigured(Context ctx) {
        if (everConnected) return true;
        Context target = ctx != null ? ctx : appContext;
        if (target == null) return false;
        return target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_EVER_CONNECTED, false);
    }

    /** 页面回到前台时复检 Shizuku 授权并在已授权时立即自动绑定 UserService。 */
    public void refreshOnResume(Context ctx) {
        if (ctx == null) return;
        appContext = ctx.getApplicationContext();
        if (!isReady() && shizuku.isRunning() && shizuku.isPermissionGranted()) {
            bindShizuku(appContext);
        }
        notifyChanged();
    }

    public boolean isReady() {
        ShellBridge b = bridge;
        return b != null && b.asBinder().pingBinder();
    }

    public ShellBridge bridge() {
        ShellBridge b = bridge;
        return (b != null && b.asBinder().pingBinder()) ? b : null;
    }

    public Mode getMode() {
        return isReady() ? activeMode : Mode.NONE;
    }

    /** 返回当前已连接助手的协议版本号（未连接时返回 0）。 */
    public int getHelperProtocolVersion() {
        return isReady() ? helperProtocolVersion : 0;
    }

    /** 已连接助手协议版本低于主 App 预期时返回 true。 */
    public boolean isHelperOutdated() {
        return isReady() && helperProtocolVersion < ShellBridge.PROTOCOL_VERSION;
    }

    public String getLastError() {
        return lastError;
    }

    public boolean isShizukuInstalled(Context ctx) {
        return shizuku.isInstalled(ctx);
    }

    public boolean isShizukuRunning() {
        return shizuku.isRunning();
    }

    public boolean isShizukuPermissionGranted() {
        return shizuku.isPermissionGranted();
    }

    public static boolean isSuAvailable() {
        String[] paths = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su"};
        for (String p : paths) {
            if (new File(p).exists()) return true;
        }
        return false;
    }

    public static boolean isAutoRootEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_ROOT, false);
    }

    public static void setAutoRootEnabled(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_ROOT, enabled).apply();
    }

    public void connectShizukuOrRequest(Context ctx) {
        appContext = ctx.getApplicationContext();
        if (!shizuku.isRunning()) {
            shizuku.openShizukuApp(ctx);
            return;
        }
        if (!shizuku.isPermissionGranted()) {
            shizuku.requestPermission(2001);
            return;
        }
        bindShizuku(ctx);
    }

    private void bindShizuku(Context ctx) {
        if (isReady()) return;
        synchronized (bindLock) {
            long now = SystemClock.uptimeMillis();
            if (shizukuBindRequested && now - lastBindAttemptMs < 2500L) return;
            shizukuBindRequested = true;
            lastBindAttemptMs = now;
        }
        bgExec.execute(() -> {
            boolean ok = shizuku.bindUserService(ctx);
            if (!ok) {
                shizukuBindRequested = false;
                lastError = "shizuku_bind_failed";
                synchronized (readyWaitLock) {
                    readyWaitLock.notifyAll();
                }
                notifyChanged();
            }
        });
    }

    /** 若当前未就绪且具备自动重连条件（Shizuku 运行中或启用了自动 Root），在后台触发重连。 */
    public void tryReconnectAsync(Context ctx) {
        if (ctx != null) appContext = ctx.getApplicationContext();
        if (isReady()) return;
        Context targetCtx = appContext;
        if (targetCtx == null) return;
        if (shizuku.isRunning() && shizuku.isPermissionGranted()) {
            bindShizuku(targetCtx);
        } else if (isAutoRootEnabled(targetCtx)) {
            startWithRootAsync(targetCtx);
        }
    }

    /** 确认助手就绪；若已断连但后台可自动拉回，触发重连并在有限时间内等待恢复。 */
    public boolean ensureReady(Context ctx, long maxWaitMs) {
        if (isReady()) return true;
        if (ctx != null) appContext = ctx.getApplicationContext();
        Context targetCtx = appContext;
        boolean canRecover = (shizuku.isRunning() && shizuku.isPermissionGranted())
                || (targetCtx != null && isAutoRootEnabled(targetCtx));
        if (!canRecover) return false;
        tryReconnectAsync(targetCtx);
        if (maxWaitMs <= 0L) return isReady();
        long deadline = SystemClock.uptimeMillis() + maxWaitMs;
        synchronized (readyWaitLock) {
            while (!isReady()) {
                long remain = deadline - SystemClock.uptimeMillis();
                if (remain <= 0L) break;
                try {
                    readyWaitLock.wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return isReady();
    }

    public void startWithRootAsync(Context ctx) {
        appContext = ctx.getApplicationContext();
        bgExec.execute(() -> {
            lastError = "";
            String apk = ctx.getApplicationInfo().sourceDir;
            String pkg = ctx.getPackageName();
            int uid = Process.myUid();
            String nonce = getOrCreateNonce(ctx);
            String cmd = "CLASSPATH=" + shellQuote(apk)
                    + " nohup app_process / " + ShellHelperMain.class.getName()
                    + " " + shellQuote(pkg) + " " + uid + " " + shellQuote(nonce)
                    + " >/dev/null 2>&1 &";
            try {
                java.lang.Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
                int code = p.waitFor();
                if (code != 0) {
                    lastError = "su_exit_" + code;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Root launch failed", t);
                lastError = "su_failed";
            }
            notifyChanged();
        });
    }

    public String adbLaunchCommand(Context ctx) {
        String apk = ctx.getApplicationInfo().sourceDir;
        String pkg = ctx.getPackageName();
        int uid = Process.myUid();
        String nonce = getOrCreateNonce(ctx);
        return "adb shell \"CLASSPATH=" + apk
                + " nohup app_process / " + ShellHelperMain.class.getName()
                + " " + pkg + " " + uid + " " + nonce
                + " >/dev/null 2>&1 &\"";
    }

    public static String getOrCreateNonce(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        synchronized (ShellManager.class) {
            String n = sp.getString(KEY_NONCE, "");
            if (n.length() >= 24) return n;
            byte[] buf = new byte[16];
            new SecureRandom().nextBytes(buf);
            StringBuilder sb = new StringBuilder(32);
            for (byte b : buf) sb.append(String.format("%02x", b & 0xff));
            n = sb.toString();
            sp.edit().putString(KEY_NONCE, n).apply();
            return n;
        }
    }

    void onShizukuServerBinder(Context ctx, IBinder binder) {
        appContext = ctx.getApplicationContext();
        shizuku.onBinderReceived(binder, appContext);
    }

    boolean onHelperHandoff(Context ctx, String nonce, IBinder binder, int callerUid) {
        appContext = ctx.getApplicationContext();
        String expected = getOrCreateNonce(appContext);
        if (nonce == null || !constantTimeEquals(expected, nonce)) {
            Log.w(TAG, "Rejected shell helper handoff: bad nonce");
            return false;
        }
        Mode m = callerUid == 0 ? Mode.ROOT : Mode.ADB;
        attachBridge(binder, m);
        return true;
    }

    private synchronized void attachBridge(IBinder binder, Mode mode) {
        if (binder == null || !binder.pingBinder()) return;
        ShellBridge candidate = ShellBridge.asInterface(binder);
        int protoVer = 1;
        try {
            int remoteUid = candidate.ping();
            try {
                protoVer = Math.max(1, candidate.protocolVersion());
            } catch (Throwable ignored) {
                protoVer = 1;
            }
            Log.i(TAG, "Shell helper attached: mode=" + mode.wireName
                    + " remoteUid=" + remoteUid + " proto=" + protoVer);
        } catch (Throwable t) {
            Log.w(TAG, "Shell helper ping failed", t);
            return;
        }
        // 先清掉旧连接残留的本地死屏与远端孤儿屏，再发布新 bridge，避免异步反杀刚建好的新屏
        VirtualDisplayController.get().detachDeadDisplay();
        try {
            candidate.releaseAll();
        } catch (Throwable ignored) {
        }
        try {
            binder.linkToDeath(() -> {
                Log.w(TAG, "Shell helper binder died (" + mode.wireName + ")");
                clearBridge();
            }, 0);
        } catch (Throwable ignored) {
        }
        this.bridge = candidate;
        this.activeMode = mode;
        this.helperProtocolVersion = protoVer;
        this.everConnected = true;
        if (appContext != null) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_EVER_CONNECTED, true).apply();
        }
        this.lastError = "";
        synchronized (readyWaitLock) {
            readyWaitLock.notifyAll();
        }
        notifyChanged();
        if (animationHold != null && animationHold.isHolding()) {
            bgExec.execute(() -> animationHold.restore());
        }
    }

    private void clearBridge() {
        boolean wasShizuku;
        synchronized (this) {
            wasShizuku = this.activeMode == Mode.SHIZUKU;
            this.bridge = null;
            this.activeMode = Mode.NONE;
            this.helperProtocolVersion = 0;
            this.shizukuBindRequested = false;
        }
        notifyChanged();
        bgExec.execute(() -> {
            VirtualDisplayController.get().detachDeadDisplay();
            Context ctx = appContext;
            if (wasShizuku && ctx != null && shizuku.isRunning() && shizuku.isPermissionGranted() && !isReady()) {
                bindShizuku(ctx);
            }
        });
    }

    public void holdAnimations() {
        ShellPolicy.AnimationHold hold = animationHold;
        if (hold == null || hold.isHeldInSession()) return;
        bgExec.execute(hold::hold);
    }

    public void restoreAnimations() {
        ShellPolicy.AnimationHold hold = animationHold;
        if (hold != null) hold.restore();
    }

    public void restoreAnimationsAsync() {
        ShellPolicy.AnimationHold hold = animationHold;
        if (hold == null) return;
        if (!hold.isHolding() && !hold.isHeldInSession()) return;
        bgExec.execute(hold::restore);
    }

    public void releaseAllAndShutdown() {
        restoreAnimations();
        ShellBridge b = bridge();
        if (b != null) {
            try {
                b.releaseAll();
            } catch (Throwable ignored) {
            }
        }
        Context ctx = appContext;
        if (ctx != null && activeMode == Mode.SHIZUKU) {
            try {
                shizuku.unbindUserService(ctx, false);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 返回 AgentHand 无障碍服务的标准展平组件名（pkg/fullClassName）。 */
    public static String accessibilityComponentFlat(Context ctx) {
        return ctx.getPackageName() + "/" + PhoneAccessibilityService.class.getName();
    }

    /** 检查系统设置中是否已经开启了 AgentHand 无障碍开关（无需特权即可只读 Settings.Secure）。 */
    public static boolean isAccessibilitySettingEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            int enabled = Settings.Secure.getInt(ctx.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (enabled != 1) return false;
            String list = Settings.Secure.getString(
                    ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return ShellPolicy.containsAccessibilityService(
                    list, ctx.getPackageName(), PhoneAccessibilityService.class.getName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 当系统无障碍开关开着但服务处于未绑定僵尸态时，通过 Shizuku/Root/ADB 助手
     * 摘除并写回 AgentHand 单项配置以触发系统重绑（15 秒内冷却防抖）。
     */
    public PhoneAccessibilityService tryHealAccessibility(Context ctx, long maxWaitMs) {
        return tryHealAccessibility(ctx, maxWaitMs, false);
    }

    /**
     * 尝试通过 Shizuku/Root/ADB 助手自愈无障碍服务：
     * - 开关开着但掉绑定（僵尸态）时摘除并写回重绑；
     * - 当 {@code allowEnable} 为 true 且开关被系统关闭时，安全追加回列表并开启。
     */
    /** 返回最近一次无障碍自动恢复失败原因（成功或未触发时为空串）。 */
    public String getLastAccessibilityHealError() {
        return lastHealError;
    }

    public PhoneAccessibilityService tryHealAccessibility(Context ctx, long maxWaitMs, boolean allowEnable) {
        PhoneAccessibilityService cur = PhoneAccessibilityService.instance;
        if (cur != null) {
            lastHealError = "";
            return cur;
        }
        if (ctx == null) return null;
        Context targetCtx = ctx.getApplicationContext();
        boolean settingEnabled = isAccessibilitySettingEnabled(targetCtx);
        if (!ShellPolicy.shouldAttemptAccessibilityHeal(false, settingEnabled, allowEnable)) return null;

        boolean shouldHeal = false;
        synchronized (accessibilityHealLock) {
            cur = PhoneAccessibilityService.instance;
            if (cur != null) {
                lastHealError = "";
                return cur;
            }
            long now = SystemClock.uptimeMillis();
            if (now - lastAccessibilityHealUptimeMs >= ACCESSIBILITY_HEAL_COOLDOWN_MS) {
                lastAccessibilityHealUptimeMs = now;
                shouldHeal = true;
            }
        }
        if (!shouldHeal) {
            return PhoneAccessibilityService.waitForBound(Math.min(maxWaitMs, 400L));
        }
        if (!ensureReady(targetCtx, 1500L)) {
            lastHealError = "shell_not_ready";
            return null;
        }
        ShellBridge b = bridge();
        if (b == null) {
            lastHealError = "bridge_null";
            return null;
        }
        try {
            String comp = accessibilityComponentFlat(targetCtx);
            boolean ok;
            if (settingEnabled) {
                ok = b.rebindAccessibilityService(comp);
                if (!ok) lastHealError = "rebind_returned_false";
            } else {
                int status = b.enableAccessibilityServiceStatus(comp);
                ok = status == ShellBridge.ACC_ENABLE_OK;
                if (!ok) {
                    lastHealError = enableStatusName(status);
                }
            }
            Log.i(TAG, "tryHealAccessibility settingEnabled=" + settingEnabled
                    + " allowEnable=" + allowEnable + " ok=" + ok + " err=" + lastHealError);
            if (!ok) {
                if (!settingEnabled && allowEnable && activeMode == Mode.SHIZUKU) {
                    // 兼容升级后 Shizuku 进程残留旧版 UserService：强解绑以便下轮重绑新版
                    forceRebindShizukuUserService(targetCtx);
                }
                return PhoneAccessibilityService.instance;
            }
        } catch (Throwable t) {
            lastHealError = "rpc_error:" + t.getClass().getSimpleName();
            Log.w(TAG, "tryHealAccessibility RPC failed", t);
            if (!settingEnabled && allowEnable && activeMode == Mode.SHIZUKU) {
                forceRebindShizukuUserService(targetCtx);
            }
            return PhoneAccessibilityService.instance;
        }
        PhoneAccessibilityService bound = PhoneAccessibilityService.waitForBound(maxWaitMs);
        lastHealError = bound != null ? "" : "service_bind_timeout";
        return bound;
    }

    private static String enableStatusName(int status) {
        switch (status) {
            case ShellBridge.ACC_ENABLE_BAD_ARG: return "enable_bad_arg";
            case ShellBridge.ACC_ENABLE_READ_FAILED: return "enable_read_failed";
            case ShellBridge.ACC_ENABLE_WRITE_FAILED: return "enable_write_failed";
            case ShellBridge.ACC_ENABLE_VERIFY_FAILED: return "enable_verify_failed";
            case ShellBridge.ACC_ENABLE_REBIND_FAILED: return "enable_rebind_failed";
            default: return "enable_unknown_or_old_helper";
        }
    }

    /** 遇到旧版 Shizuku UserService 不识别新事务号时强制解绑，供后续重连拉起新版助手。 */
    public void rebindShizukuUserServiceIfNeeded(Context ctx) {
        if (activeMode == Mode.SHIZUKU) {
            forceRebindShizukuUserService(ctx != null ? ctx.getApplicationContext() : appContext);
        }
    }

    /** 强制解绑并重拉 Shizuku UserService，用于将内存中的旧版助手升级至新版。 */
    public void restartShizukuUserService(Context ctx) {
        Context targetCtx = ctx != null ? ctx.getApplicationContext() : appContext;
        if (targetCtx == null) return;
        bgExec.execute(() -> {
            forceRebindShizukuUserService(targetCtx);
            try {
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (shizuku.isRunning() && shizuku.isPermissionGranted() && !isReady()) {
                bindShizuku(targetCtx);
            }
        });
    }

    private void forceRebindShizukuUserService(Context ctx) {
        try {
            shizuku.unbindUserService(ctx, true);
        } catch (Throwable ignored) {
        }
        bridge = null;
        activeMode = Mode.NONE;
        helperProtocolVersion = 0;
        shizukuBindRequested = false;
        notifyChanged();
    }

    /** 在后台独立线程非阻塞触发无障碍自愈（避免与 bindShizuku 争抢单线程 bgExec 导致死锁）。 */
    public void tryHealAccessibilityAsync(Context ctx) {
        tryHealAccessibilityAsync(ctx, false);
    }

    public void tryHealAccessibilityAsync(Context ctx, boolean allowEnable) {
        if (ctx == null || PhoneAccessibilityService.instance != null) return;
        Context targetCtx = ctx.getApplicationContext();
        boolean settingEnabled = isAccessibilitySettingEnabled(targetCtx);
        if (!ShellPolicy.shouldAttemptAccessibilityHeal(false, settingEnabled, allowEnable)) return;
        Thread t = new Thread(() -> tryHealAccessibility(targetCtx, 3000L, allowEnable), "droidpod-acc-heal");
        t.setDaemon(true);
        t.start();
    }

    private void notifyChanged() {
        StateListener l = stateListener;
        if (l != null) l.onShellStateChanged();
        StateListener sl = serviceListener;
        if (sl != null) sl.onShellStateChanged();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }

    private final class AndroidGlobalSettings implements ShellPolicy.GlobalSettingPort {
        private final Context ctx;

        AndroidGlobalSettings(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public String read(String key) {
            try {
                String v = Settings.Global.getString(ctx.getContentResolver(), key);
                if (v != null) return v;
            } catch (Throwable ignored) {
            }
            ShellBridge b = bridge();
            if (b == null) return null;
            try {
                return b.getGlobalSetting(key);
            } catch (Throwable ignored) {
                return null;
            }
        }

        @Override
        public boolean write(String key, String value) {
            ShellBridge b = bridge();
            if (b == null) return false;
            try {
                return b.setGlobalSetting(key, value);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static final class PrefsAnimStore implements ShellPolicy.BackupStore {
        private final SharedPreferences sp;

        PrefsAnimStore(Context ctx) {
            this.sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }

        @Override
        public Map<String, String> load() {
            String raw = sp.getString(KEY_ANIM_BACKUP, "");
            if (raw.isEmpty()) return null;
            try {
                JSONObject obj = new JSONObject(raw);
                Map<String, String> map = new LinkedHashMap<>();
                for (String key : ShellPolicy.AnimationHold.KEYS) {
                    if (obj.has(key)) {
                        map.put(key, obj.isNull(key) ? null : obj.optString(key, null));
                    }
                }
                return map.isEmpty() ? null : map;
            } catch (Throwable ignored) {
                return null;
            }
        }

        @Override
        public void save(Map<String, String> values) {
            try {
                JSONObject obj = new JSONObject();
                for (Map.Entry<String, String> e : values.entrySet()) {
                    obj.put(e.getKey(), e.getValue() == null ? JSONObject.NULL : e.getValue());
                }
                sp.edit().putString(KEY_ANIM_BACKUP, obj.toString()).commit();
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void clear() {
            sp.edit().remove(KEY_ANIM_BACKUP).commit();
        }
    }
}
