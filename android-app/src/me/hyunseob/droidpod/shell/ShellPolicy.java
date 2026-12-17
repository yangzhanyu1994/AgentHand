package me.hyunseob.droidpod.shell;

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
    public static final long PIP_HIDE_MIN_MS = 4_500L;
    public static final long PIP_HIDE_DEFAULT_MS = 6_000L;
    public static final long PIP_HIDE_MAX_MS = 12_000L;

    /**
     * 根据会话内相邻两步最大思考间隔动态计算浮窗兜底空闲隐藏时间：
     * 快模型自动收敛到 4.5 秒，慢模型动态放宽至 1.25x + 1.5 秒（封顶 12 秒）。
     */
    public static long adaptivePipHideMs(long recentMaxGapMs) {
        if (recentMaxGapMs <= 0L) return PIP_HIDE_DEFAULT_MS;
        long target = Math.round(recentMaxGapMs * 1.25) + 1_500L;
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
}
