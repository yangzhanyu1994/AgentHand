package me.hyunseob.droidpod.shell;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 纯 Java 策略与状态机工具，供 Shell 助手和主进程共用且支持在纯 JVM 下单元测试：
 * 1. 虚拟屏创建标志位计算与非可信降级判断；
 * 2. 任务期间系统动画缩放临时置 0 与安全还原。
 */
public final class ShellPolicy {

    private ShellPolicy() {
    }

    // DisplayManager.VIRTUAL_DISPLAY_FLAG_* 常量（部分为系统隐藏位）
    public static final int FLAG_PUBLIC = 1 << 0;
    public static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    public static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    public static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    public static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    public static final int FLAG_TRUSTED = 1 << 10;
    public static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    public static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    public static final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    public static final int FLAG_OWN_FOCUS = 1 << 14;
    public static final int FLAG_STEAL_TOP_FOCUS_DISABLED = 1 << 16;

    // Android API 级别常量（避免纯 JVM 单测依赖 android.os.Build）
    public static final int SDK_TIRAMISU = 33;
    public static final int SDK_UPSIDE_DOWN_CAKE = 34;

    // PiP 浮窗空闲自适应隐藏边界（毫秒）
    public static final long PIP_HIDE_MIN_MS = 12_000L;
    public static final long PIP_HIDE_DEFAULT_MS = 15_000L;
    public static final long PIP_HIDE_MAX_MS = 22_000L;

    /**
     * 根据会话内相邻两步最大思考间隔动态计算浮窗兜底空闲隐藏时间：
     * 避免云端模型正常思考耗时内误收起（最小 12 秒，默认 15 秒，封顶 22 秒）。
     */
    public static long adaptivePipHideMs(long recentMaxGapMs) {
        if (recentMaxGapMs <= 0L) return PIP_HIDE_DEFAULT_MS;
        long target = Math.round(recentMaxGapMs * 1.5) + 3_000L;
        return Math.max(PIP_HIDE_MIN_MS, Math.min(PIP_HIDE_MAX_MS, target));
    }

    /**
     * 计算创建后台虚拟屏所需的标志位。
     * 当设备 ROM 不允许 shell 使用 ADD_TRUSTED_DISPLAY 时，传入 {@code trusted = false} 自动降级。
     */
    public static int displayFlags(int sdk, boolean trusted) {
        int flags = FLAG_PUBLIC
                | FLAG_OWN_CONTENT_ONLY
                | FLAG_SUPPORTS_TOUCH
                | FLAG_ROTATES_WITH_CONTENT
                | FLAG_DESTROY_CONTENT_ON_REMOVAL;
        if (sdk >= SDK_TIRAMISU) {
            flags |= FLAG_TOUCH_FEEDBACK_DISABLED;
            if (trusted) {
                flags |= FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED;
            }
        }
        if (sdk >= SDK_UPSIDE_DOWN_CAKE && trusted) {
            // 保持虚拟屏拥有独立输入焦点但不抢走用户主屏的焦点窗口
            flags |= FLAG_OWN_FOCUS | FLAG_STEAL_TOP_FOCUS_DISABLED;
        }
        return flags;
    }

    /**
     * 判断建屏失败是否因缺少可信屏权限所致，仅 SecurityException 触发降级重试。
     */
    public static boolean shouldRetryWithoutTrust(Throwable t) {
        return t instanceof SecurityException;
    }

    /**
     * 仅当虚拟屏已存在，或本次动作会启动新内容（open_app / open_url）时，
     * 才进入或创建虚拟屏；避免 get_tree / screenshot 等只读探针凭空拉起空虚拟屏并弹出黑屏浮窗。
     */
    public static boolean shouldUseVirtualDisplay(String action, boolean alreadyActive) {
        if (alreadyActive) return true;
        return "open_app".equals(action) || "open_url".equals(action);
    }

    /**
     * 判断主屏任务列表中的第 index 项是否处于前台可见态（用于过滤不可见历史后台任务）。
     */
    public static boolean isVisibleMainTask(boolean isVisible, boolean hasVisibilityField, int index) {
        return hasVisibilityField ? isVisible : (index == 0);
    }

    // 虚拟屏后台空闲释放宽限与重建防抖冷却（毫秒）：浮窗隐藏后后台继续保活 3 分钟，重建冷却拉长至 60 秒防止反复拆屏
    public static final long VIRTUAL_DISPLAY_IDLE_RELEASE_GRACE_MS = 180_000L;
    public static final long VIRTUAL_DISPLAY_REBUILD_COOLDOWN_MS = 60_000L;

    // 虚拟屏冻结检测阈值：提高容忍度避免长任务/静态页固定坐标学习误判冻结
    public static final int VIRTUAL_DISPLAY_STUCK_INPUT_THRESHOLD = 5;
    public static final long VIRTUAL_DISPLAY_STALE_FRAME_MS = 45_000L;

    /**
     * 判断虚拟屏是否进入渲染假死/冻结状态：
     * 仅在发生多次有效操控无响应时触发，避免静态页或切页瞬态误杀拆屏。
     */
    public static boolean isVirtualDisplayFrozen(int consecutiveStuckInputs, long lastFrameAgeMs, boolean hasVisibleFrame) {
        if (consecutiveStuckInputs >= VIRTUAL_DISPLAY_STUCK_INPUT_THRESHOLD) return true;
        if (!hasVisibleFrame && consecutiveStuckInputs >= 3) return true;
        return consecutiveStuckInputs >= 3 && lastFrameAgeMs >= VIRTUAL_DISPLAY_STALE_FRAME_MS;
    }

    /**
     * 判断当前是否允许执行破坏性重建虚拟屏，避免短时间连续拆建导致 displayId 递增、应用退回首页。
     */
    public static boolean canRebuildVirtualDisplay(long nowMs, long lastRebuildMs) {
        if (lastRebuildMs <= 0L) return true;
        return nowMs - lastRebuildMs >= VIRTUAL_DISPLAY_REBUILD_COOLDOWN_MS;
    }

    /**
     * 虚拟屏多屏共存下输入焦点可能暂时留在主屏，仅当虚拟屏可见且唯一启用了非密码输入框时，
     * 允许自动选中该唯一输入框，避免直接误报 no_focused_field。
     */
    public static boolean shouldAutoSelectSingleEditable(boolean virtualMode, int visibleEditableCount, boolean hasPasswordField) {
        return virtualMode && visibleEditableCount == 1 && !hasPasswordField;
    }

    /**
     * 目标应用已在目标虚拟屏顶部运行时不重复发送 Launcher Intent，防止把搜索页或详情页重置回首页。
     */
    public static boolean shouldRelaunchOnVirtualDisplay(boolean alreadyTopTaskOnDisplay) {
        return !alreadyTopTaskOnDisplay;
    }

    /**
     * 输入完成后是否允许触发破坏性虚拟屏重建：
     * 只要虚拟屏仍存在有效活跃窗口（hasActiveWindow == true），绝不拆屏重置页面（保护静态页固定坐标学习与长任务）；
     * 仅在活跃窗口消失或画面彻底丢失且判定冻结时才允许触发重建。
     */
    public static boolean shouldRebuildAfterTrackedInput(
            boolean possiblyFrozen, boolean hasActiveWindow, boolean hasVisibleFrame, long lastFrameAgeMs) {
        if (!possiblyFrozen) return false;
        if (hasActiveWindow) return false;
        return !hasVisibleFrame || lastFrameAgeMs >= VIRTUAL_DISPLAY_STALE_FRAME_MS;
    }

    // Tailscale 断连宿主侧看门狗阈值与自愈动作常量
    public static final long TS_OFFLINE_REPUSH_AFTER_MS = 45_000L;
    public static final long TS_OFFLINE_RESTART_AFTER_MS = 120_000L;
    public static final long TS_RESTART_COOLDOWN_MS = 60_000L;
    public static final int TS_ACTION_NONE = 0;
    public static final int TS_ACTION_REPUSH_NETWORK = 1;
    public static final int TS_ACTION_RESTART_PROCESS = 2;

    /**
     * 决定宿主侧对卡死在重连态的 tsfunnel 采取的恢复动作：
     * 仅在手机本身联网且非需重新登录态时介入；45 秒先重推网络快照，满 120 秒强杀重建子进程。
     */
    public static int decideTsReconnectAction(
            boolean hostOnline, boolean tsOffline, boolean needsLogin,
            long offlineElapsedMs, boolean repushedForOutage, long sinceLastRestartMs) {
        if (!hostOnline || !tsOffline || needsLogin) {
            return TS_ACTION_NONE;
        }
        if (offlineElapsedMs >= TS_OFFLINE_RESTART_AFTER_MS && sinceLastRestartMs >= TS_RESTART_COOLDOWN_MS) {
            return TS_ACTION_RESTART_PROCESS;
        }
        if (offlineElapsedMs >= TS_OFFLINE_REPUSH_AFTER_MS && !repushedForOutage) {
            return TS_ACTION_REPUSH_NETWORK;
        }
        return TS_ACTION_NONE;
    }

    /**
     * 锁屏期间是否需要通过 SCREEN_DIM_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP 点亮物理主屏：
     * 仅在非可信降级虚拟屏时启用兜底；可信独立显示组虚拟屏由 wakeUpWithDisplayId 单独唤醒，
     * 不应反复点亮物理主屏造成闪屏与耗电。
     */
    public static boolean shouldWakeMainScreenForVirtualDisplay(
            boolean displayTrusted, boolean interactive, boolean locked) {
        if (displayTrusted) return false;
        return !interactive || locked;
    }

    /**
     * 虚拟屏截图在静默通道全黑时，是否允许按需短暂点亮物理锁屏界面（不解锁）重试抓图。
     * 仅在虚拟屏模式下、主屏熄灭且静默抓图仍为全黑时触发，平时读屏/点击/输入不亮屏。
     */
    public static boolean shouldWakeScreenForBlankScreenshot(
            boolean virtualMode, boolean mainScreenOn, boolean blankFrame) {
        return virtualMode && !mainScreenOn && blankFrame;
    }

    /**
     * 判断是否应尝试通过 Shell 助手自愈无障碍服务：
     * - 服务已绑定时无需处理；
     * - 系统开关仍开着（掉绑定僵尸态）始终尝试重绑；
     * - 系统开关被关掉时，仅在用户主动开启「自动恢复无障碍」opt-in 开关后才自动写回开启。
     */
    public static boolean shouldAttemptAccessibilityHeal(
            boolean serviceBound, boolean settingEnabled, boolean autoHealEnabled) {
        if (serviceBound) return false;
        return settingEnabled || autoHealEnabled;
    }

    /**
     * 判断包名是否为可拉起恢复的用户业务应用（排除系统框架、SystemUI 与自身）。
     */
    public static boolean isRecoverableAppPackage(String pkg, String selfPkg) {
        if (pkg == null) return false;
        String trimmed = pkg.trim();
        if (trimmed.isEmpty()) return false;
        if ("android".equals(trimmed) || "com.android.systemui".equals(trimmed)) return false;
        return selfPkg == null || !selfPkg.equals(trimmed);
    }

    /**
     * 判断目标包名是否属于系统关键组件、自身、Shizuku、默认桌面或输入法，禁止强停。
     */
    public static boolean isProtectedFromForceStop(String pkg, String selfPkg, String launcherPkg) {
        if (pkg == null) return true;
        String trimmed = pkg.trim();
        if (trimmed.isEmpty()) return true;
        if ("android".equals(trimmed)
                || "com.android.systemui".equals(trimmed)
                || "com.android.phone".equals(trimmed)
                || "com.android.settings".equals(trimmed)
                || "com.android.nfc".equals(trimmed)
                || "com.android.bluetooth".equals(trimmed)
                || "com.android.keychain".equals(trimmed)
                || "com.android.shell".equals(trimmed)
                || "moe.shizuku.privileged.api".equals(trimmed)
                || "com.samsung.android.honeyboard".equals(trimmed)) {
            return true;
        }
        if (selfPkg != null && !selfPkg.isEmpty() && selfPkg.equals(trimmed)) return true;
        if (launcherPkg != null && !launcherPkg.isEmpty() && launcherPkg.equals(trimmed)) return true;
        return trimmed.startsWith("com.android.providers.")
                || trimmed.startsWith("com.android.server.")
                || trimmed.startsWith("com.google.android.inputmethod.")
                || trimmed.startsWith("com.samsung.android.honeyboard.");
    }

    /**
     * 判断关闭后台应用时是否应顺带优雅收尾并释放当前后台虚拟屏。
     */
    public static boolean shouldAutoCloseVirtualDisplay(
            boolean virtualActive,
            String activeVirtualPkg,
            Collection<String> closedPackages,
            boolean allOpened,
            Boolean explicitCloseVirtualDisplay) {
        if (!virtualActive) return false;
        if (explicitCloseVirtualDisplay != null) {
            return explicitCloseVirtualDisplay.booleanValue();
        }
        if (allOpened) return true;
        return activeVirtualPkg != null
                && !activeVirtualPkg.isEmpty()
                && closedPackages != null
                && closedPackages.contains(activeVirtualPkg);
    }

    /**
     * 校验上次捕获的节点/截图作用域 displayId 与当前操作目标 displayId 是否一致，防止跨屏误点。
     */
    public static boolean isSameDisplayScope(int capturedDisplayId, int currentDisplayId) {
        return capturedDisplayId == currentDisplayId;
    }

    /**
     * 判断系统 enabled_accessibility_services 字符串（冒号分隔）中是否包含指定无障碍服务，
     * 兼容 "pkg/pkg.Cls" 与 "pkg/.Cls" 两种常见格式。
     */
    public static boolean containsAccessibilityService(String enabledList, String pkg, String fullClassName) {
        if (enabledList == null || enabledList.trim().isEmpty() || pkg == null || fullClassName == null) {
            return false;
        }
        for (String item : enabledList.split(":")) {
            if (matchesAccessibilityComponent(item.trim(), pkg, fullClassName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从冒号分隔的无障碍服务列表中安全摘除指定服务，严格保留其他第三方服务顺序。
     */
    public static String removeAccessibilityService(String enabledList, String pkg, String fullClassName) {
        if (enabledList == null || enabledList.trim().isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String raw : enabledList.split(":")) {
            String item = raw.trim();
            if (item.isEmpty() || matchesAccessibilityComponent(item, pkg, fullClassName)) continue;
            if (sb.length() > 0) sb.append(':');
            sb.append(item);
        }
        return sb.toString();
    }

    /**
     * 将指定无障碍服务组件（pkg/pkg.Cls 或 pkg/.Cls）追加到冒号分隔列表，已存在则去重。
     */
    public static String addAccessibilityService(String enabledList, String componentFlat) {
        if (componentFlat == null || componentFlat.trim().isEmpty()) {
            return enabledList == null ? "" : enabledList.trim();
        }
        String comp = componentFlat.trim();
        String pkg = "";
        String fullClass = "";
        int slash = comp.indexOf('/');
        if (slash > 0 && slash < comp.length() - 1) {
            pkg = comp.substring(0, slash);
            String cls = comp.substring(slash + 1);
            fullClass = cls.startsWith(".") ? pkg + cls : cls;
        }
        String base = (!pkg.isEmpty() && !fullClass.isEmpty())
                ? removeAccessibilityService(enabledList, pkg, fullClass)
                : (enabledList == null ? "" : enabledList.trim());
        return base.isEmpty() ? comp : (base + ":" + comp);
    }

    /**
     * 生成标准 Android settings 命令参数（--user 必须放在 namespace 之前）。
     * {@code user} 为空或 null 时省略 --user 参数以兼容旧版系统。
     */
    public static String[] buildSettingsCommand(String verb, String user, String namespace, String key, String value) {
        boolean hasUser = user != null && !user.trim().isEmpty();
        boolean hasValue = value != null;
        int len = 4 + (hasUser ? 2 : 0) + (hasValue ? 1 : 0);
        String[] cmd = new String[len];
        int i = 0;
        cmd[i++] = "settings";
        cmd[i++] = verb;
        if (hasUser) {
            cmd[i++] = "--user";
            cmd[i++] = user.trim();
        }
        cmd[i++] = namespace;
        cmd[i++] = key;
        if (hasValue) {
            cmd[i] = value;
        }
        return cmd;
    }

    private static boolean matchesAccessibilityComponent(String item, String pkg, String fullClassName) {
        int slash = item.indexOf('/');
        if (slash <= 0 || slash >= item.length() - 1) return false;
        if (!pkg.equals(item.substring(0, slash))) return false;
        String cls = item.substring(slash + 1);
        if (cls.startsWith(".")) cls = pkg + cls;
        return fullClassName.equals(cls);
    }

    /** 读写系统全局设置的端口抽象。 */
    public interface GlobalSettingPort {
        String read(String key);

        boolean write(String key, String value);
    }

    /** 持久化动画原值的存储端口抽象（null 值在备份中以 "" 表示原先未设置）。 */
    public interface BackupStore {
        Map<String, String> load();

        void save(Map<String, String> values);

        void clear();
    }

    /**
     * 在执行任务期间把窗口/过渡/动画师三项缩放设为 0，减少等待动画完成的时间；
     * 结束或异常恢复时按备份还原，且绝不覆盖用户在任务期间手动改过的非 0 设置。
     */
    public static final class AnimationHold {
        public static final String[] KEYS = {
                "window_animation_scale",
                "transition_animation_scale",
                "animator_duration_scale"
        };
        public static final String OFF = "0";

        private final GlobalSettingPort port;
        private final BackupStore store;
        private boolean heldInSession;

        public AnimationHold(GlobalSettingPort port, BackupStore store) {
            this.port = port;
            this.store = store;
        }

        public boolean isHeldInSession() {
            return heldInSession;
        }

        public synchronized boolean hold() {
            if (heldInSession && store.load() != null) return true;
            if (store.load() == null) {
                Map<String, String> original = new LinkedHashMap<>();
                boolean allAlreadyOff = true;
                for (String key : KEYS) {
                    String val = port.read(key);
                    if (!isOff(val)) allAlreadyOff = false;
                    original.put(key, val);
                }
                if (allAlreadyOff) {
                    heldInSession = true;
                    return true;
                }
                store.save(original);
            }
            boolean allOk = true;
            for (String key : KEYS) {
                if (!port.write(key, OFF)) allOk = false;
            }
            if (allOk) heldInSession = true;
            return allOk;
        }

        public synchronized boolean restore() {
            heldInSession = false;
            Map<String, String> saved = store.load();
            if (saved == null || saved.isEmpty()) return true;
            Map<String, String> left = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : saved.entrySet()) {
                String key = entry.getKey();
                String orig = entry.getValue();
                String current = port.read(key);
                // 若当前已不是 0（用户主动改过）则保留用户设置，不强制覆盖
                if (!isOff(current)) continue;
                if (!port.write(key, orig)) {
                    left.put(key, orig);
                }
            }
            if (left.isEmpty()) {
                store.clear();
                return true;
            }
            store.save(left);
            return false;
        }

        public boolean isHolding() {
            return store.load() != null;
        }

        static boolean isOff(String value) {
            if (value == null || value.trim().isEmpty()) return false;
            try {
                return Float.parseFloat(value.trim()) == 0f;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
    }

    /** 虚拟屏键码白名单（数值与 android.view.KeyEvent 一致，便于纯 JVM 单测）。 */
    public static final int KEYCODE_HOME = 3;
    public static final int KEYCODE_BACK = 4;
    public static final int KEYCODE_TAB = 61;
    public static final int KEYCODE_ENTER = 66;
    public static final int KEYCODE_DEL = 67;
    public static final int KEYCODE_ESCAPE = 111;
    public static final int KEYCODE_PASTE = 279;

    /** 是否为允许向虚拟屏注入的安全按键。 */
    public static boolean isAllowedInjectKey(int keyCode) {
        return keyCode == KEYCODE_BACK
                || keyCode == KEYCODE_HOME
                || keyCode == KEYCODE_ENTER
                || keyCode == KEYCODE_DEL
                || keyCode == KEYCODE_TAB
                || keyCode == KEYCODE_ESCAPE
                || keyCode == KEYCODE_PASTE;
    }

    /** 剪贴板临时粘贴归属标记键（用于还原前核对是否仍为本次临时内容，避免覆盖用户新复制的文本或 URI）。 */
    public static final String EXTRA_TEMP_CLIP_TOKEN = "me.hyunseob.droidpod.TEMP_CLIP_TOKEN";

    /**
     * 判断当前剪贴板是否仍属于本次临时粘贴写入，只有完全匹配时才允许还原旧剪贴板。
     * 用户主动清空（hasClip=false）、复制 URI/Intent/HTML、或复制任意不同文本均返回 false。
     */
    public static boolean isOwnedTempClip(boolean hasClip, int itemCount, String actualToken,
                                          String expectedToken, String actualLabel, String expectedLabel,
                                          boolean hasNonTextPayload, String actualText, String expectedText) {
        if (!hasClip || itemCount <= 0 || expectedToken == null || expectedToken.isEmpty()) {
            return false;
        }
        if (actualToken != null) {
            return expectedToken.equals(actualToken);
        }
        // 部分系统/测试桩可能不保留 extras：仅在无非文本载荷、单项文本与标签均严格一致时才视为仍属本次写入
        if (itemCount != 1 || hasNonTextPayload) return false;
        if (expectedLabel != null && !expectedLabel.equals(actualLabel)) return false;
        return expectedText != null && expectedText.equals(actualText);
    }

    /**
     * 计算剪贴板粘贴降级前的选区范围。
     * 无已有文本时无需选区（返回 null）；append=true 时将光标移至末尾；append=false 时全选替换。
     */
    public static int[] pasteSelectionRange(boolean append, int existingLength) {
        if (existingLength <= 0) return null;
        return append
                ? new int[]{existingLength, existingLength}
                : new int[]{0, existingLength};
    }
}
