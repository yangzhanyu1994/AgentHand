package me.hyunseob.droidpod.display;

/**
 * 画中画浮窗的拖拽惯性投射、四角吸附与临界阻尼弹簧物理计算（纯 Java，无 Android 依赖）。
 */
public final class PipPhysics {

    private PipPhysics() {
    }

    public enum Corner {
        TOP_START, TOP_END, BOTTOM_START, BOTTOM_END
    }

    public static final class Bounds {
        public final float width;
        public final float height;
        public final float pipWidth;
        public final float pipHeight;
        public final float margin;
        public final float topInset;
        public final float bottomInset;

        public Bounds(float width, float height, float pipWidth, float pipHeight,
                      float margin, float topInset, float bottomInset) {
            this.width = width;
            this.height = height;
            this.pipWidth = pipWidth;
            this.pipHeight = pipHeight;
            this.margin = margin;
            this.topInset = topInset;
            this.bottomInset = bottomInset;
        }

        public float x(Corner c) {
            float left = margin;
            float right = Math.max(left, width - pipWidth - margin);
            return (c == Corner.TOP_START || c == Corner.BOTTOM_START) ? left : right;
        }

        public float y(Corner c) {
            float upper = topInset + margin;
            float lower = Math.max(upper, height - pipHeight - bottomInset - margin);
            return (c == Corner.TOP_START || c == Corner.TOP_END) ? upper : lower;
        }
    }

    private static final float DECELERATION = 0.998f;
    private static final float MAX_DT = 0.032f;
    private static final float REST_DISTANCE = 0.5f;
    private static final float REST_VELOCITY = 5f;

    /** 根据松手瞬时速度（像素/秒）投射惯性滑行距离。 */
    public static float project(float velocityPxPerSec) {
        return (velocityPxPerSec / 1000f) * DECELERATION / (1f - DECELERATION);
    }

    /** 计算松手后应当吸附到的最近屏幕角落。 */
    public static Corner snapCorner(float x, float y, float vx, float vy, Bounds bounds) {
        float px = x + project(vx);
        float py = y + project(vy);
        Corner best = Corner.BOTTOM_END;
        double bestDist = Double.MAX_VALUE;
        for (Corner c : Corner.values()) {
            float cx = bounds.x(c);
            float cy = bounds.y(c);
            double dist = Math.hypot(cx - px, cy - py);
            if (dist < bestDist) {
                bestDist = dist;
                best = c;
            }
        }
        return best;
    }

    public static final class Motion {
        public float position;
        public float velocity;

        public Motion(float position, float velocity) {
            this.position = position;
            this.velocity = velocity;
        }
    }

    /** 临界阻尼弹簧（无过冲回弹），可随时以当前速度衔接打断。 */
    public static final class Spring {
        private final float stiffness;
        private final float damping;

        public Spring(float responseSec, float dampingRatio) {
            double omega = 2.0 * Math.PI / responseSec;
            this.stiffness = (float) (omega * omega);
            this.damping = (float) (2.0 * dampingRatio * omega);
        }

        public Spring() {
            this(0.36f, 1.0f);
        }

        public void step(Motion m, float target, float dtSec) {
            float t = Math.max(0f, Math.min(dtSec, MAX_DT));
            float accel = -stiffness * (m.position - target) - damping * m.velocity;
            m.velocity += accel * t;
            m.position += m.velocity * t;
        }

        public boolean settled(Motion m, float target) {
            return Math.abs(m.position - target) < REST_DISTANCE && Math.abs(m.velocity) < REST_VELOCITY;
        }
    }

    /** 顶部居中灵动岛胶囊的像素几何参数。 */
    public static final class IslandLayout {
        public final int x;
        public final int y;
        public final int width;
        public final int height;
        public final int cutoutGap;

        public IslandLayout(int x, int y, int width, int height, int cutoutGap) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.cutoutGap = cutoutGap;
        }
    }

    /**
     * 计算顶部居中灵动岛胶囊的位置、宽高与居中前摄避让间距：
     * - 当顶部存在居中挖孔时，胶囊纵向对齐挖孔中心并在左右之间预留透明/纯黑避让空隙；
     * - 左右至少保留 {@code sideReservePx} 避免遮挡状态栏时间与信号电池。
     */
    public static IslandLayout computeIslandLayout(
            int screenWidth,
            int cutoutLeft, int cutoutTop, int cutoutRight, int cutoutBottom,
            int desiredWidth, int minHeight, int minTopPx, int sideReservePx, int minGapPx) {
        int safeScreenW = Math.max(1, screenWidth);
        int safeMinGap = Math.max(4, minGapPx);
        int safeMinHeight = Math.max(1, minHeight);
        int safeMinTop = Math.max(0, minTopPx);
        int safeSideReserve = Math.max(0, sideReservePx);

        int maxWidth = Math.max(safeMinGap + 40, safeScreenW - safeSideReserve * 2);
        int width = Math.min(Math.max(desiredWidth, safeMinGap + 40), maxWidth);
        width = Math.min(width, safeScreenW);

        boolean hasCutout = cutoutRight > cutoutLeft && cutoutBottom > cutoutTop;
        int cutoutCenterX = (cutoutLeft + cutoutRight) / 2;
        boolean centeredCutout = hasCutout
                && Math.abs(cutoutCenterX - safeScreenW / 2) <= Math.max(24, safeScreenW / 8);

        int cutoutGap;
        int height;
        int y;
        if (centeredCutout) {
            int rawGap = (cutoutRight - cutoutLeft) + safeMinGap / 2;
            cutoutGap = Math.min(width / 3, Math.max(safeMinGap, rawGap));
            height = Math.max(safeMinHeight, (cutoutBottom - cutoutTop) + 8);
            int cutoutCenterY = (cutoutTop + cutoutBottom) / 2;
            y = Math.max(safeMinTop, cutoutCenterY - height / 2);
        } else {
            cutoutGap = Math.max(8, safeMinGap / 2);
            height = safeMinHeight;
            y = safeMinTop;
        }
        int x = Math.max(0, (safeScreenW - width) / 2);
        return new IslandLayout(x, y, width, height, cutoutGap);
    }

    /** 清洗并截断灵动岛展示的客户端/应用名称，空值时返回 fallback。 */
    public static String formatDisplayName(String raw, String fallback, int maxChars) {
        String clean = sanitizeWhitespace(raw);
        if (clean.isEmpty()) return fallback;
        if (maxChars <= 0 || clean.length() <= maxChars) return clean;
        return clean.substring(0, maxChars) + "…";
    }

    /** 剥离客户端名称中的括号备注（如 "Muse (xiaomei)" -> "Muse"），空值返回 fallback。 */
    public static String stripCallerDetails(String raw, String fallback, int maxChars) {
        String clean = sanitizeWhitespace(raw);
        if (clean.isEmpty()) return fallback;
        int parenEn = clean.indexOf('(');
        int parenZh = clean.indexOf('（');
        int cut = -1;
        if (parenEn >= 0 && parenZh >= 0) cut = Math.min(parenEn, parenZh);
        else if (parenEn >= 0) cut = parenEn;
        else if (parenZh >= 0) cut = parenZh;
        if (cut >= 0) {
            clean = clean.substring(0, cut).trim();
        }
        return formatDisplayName(clean, fallback, maxChars);
    }

    /** 计算任务完成提示外圈闪烁的归一化强度（0..1，共 flashCount 次完整脉冲，超时后归零）。 */
    public static float completionFlashIntensity(float elapsedSec, int flashCount, float cycleSec) {
        if (elapsedSec < 0f || flashCount <= 0 || cycleSec <= 0f) return 0f;
        float total = flashCount * cycleSec;
        if (elapsedSec >= total) return 0f;
        float phaseInCycle = (elapsedSec % cycleSec) / cycleSec;
        float val = (float) Math.sin(Math.PI * phaseInCycle);
        return Math.max(0f, Math.min(1f, val));
    }

    public static final float ISLAND_ENTER_DURATION_SEC = 0.78f;
    public static final float ISLAND_EXIT_DURATION_SEC = 0.72f;

    /** 灵动岛展开/收回动画某一时刻的归一化几何与透明度采样帧。 */
    public static final class IslandMorphFrame {
        public final float widthFraction;
        public final float contentAlpha;
        public final float shellAlpha;
        public final float borderAlpha;
        public final float vortexAlpha;
        public final float vortexScale;
        public final boolean finished;

        public IslandMorphFrame(
                float widthFraction,
                float contentAlpha,
                float shellAlpha,
                float borderAlpha,
                float vortexAlpha,
                float vortexScale,
                boolean finished) {
            this.widthFraction = widthFraction;
            this.contentAlpha = contentAlpha;
            this.shellAlpha = shellAlpha;
            this.borderAlpha = borderAlpha;
            this.vortexAlpha = vortexAlpha;
            this.vortexScale = vortexScale;
            this.finished = finished;
        }
    }

    /** 采样灵动岛启动展开帧：前 0.34s 摄像头中心蓝色漩涡聚能，后 0.44s 向左右对称展开并淡入内容。 */
    public static IslandMorphFrame sampleIslandEnter(float elapsedSec) {
        if (elapsedSec <= 0f) {
            return new IslandMorphFrame(0f, 0f, 0f, 0f, 0f, 0.45f, false);
        }
        if (elapsedSec >= ISLAND_ENTER_DURATION_SEC) {
            return new IslandMorphFrame(1f, 1f, 1f, 1f, 0f, 1.25f, true);
        }
        if (elapsedSec < 0.34f) {
            float u = elapsedSec / 0.34f;
            float shellAlpha = clamp01(elapsedSec / 0.12f);
            float vortexAlpha = clamp01(elapsedSec / 0.14f);
            float vortexScale = 0.45f + 0.55f * easeOutCubic(u);
            return new IslandMorphFrame(0f, 0f, shellAlpha, 0f, vortexAlpha, vortexScale, false);
        }
        float p = (elapsedSec - 0.34f) / 0.44f;
        float widthFraction = easeOutCubic(p);
        float vortexAlpha = 1f - clamp01(p / 0.65f);
        float vortexScale = 1.0f + 0.25f * p;
        float borderAlpha = clamp01((p - 0.22f) / 0.60f);
        float contentAlpha = clamp01((p - 0.35f) / 0.65f);
        return new IslandMorphFrame(widthFraction, contentAlpha, 1f, borderAlpha, vortexAlpha, vortexScale, false);
    }

    /** 采样灵动岛退场收回帧：前 0.38s 左右收拢至摄像头正圆并显出蓝色漩涡，后 0.34s 漩涡收缩消散。 */
    public static IslandMorphFrame sampleIslandExit(float elapsedSec) {
        if (elapsedSec <= 0f) {
            return new IslandMorphFrame(1f, 1f, 1f, 1f, 0f, 1.15f, false);
        }
        if (elapsedSec >= ISLAND_EXIT_DURATION_SEC) {
            return new IslandMorphFrame(0f, 0f, 0f, 0f, 0f, 0.28f, true);
        }
        if (elapsedSec < 0.38f) {
            float p = elapsedSec / 0.38f;
            float widthFraction = 1f - easeInOutCubic(p);
            float contentAlpha = 1f - clamp01(p / 0.42f);
            float borderAlpha = 1f - clamp01(p / 0.70f);
            float vortexAlpha = clamp01((p - 0.22f) / 0.65f);
            float vortexScale = 1.15f - 0.15f * clamp01((p - 0.22f) / 0.78f);
            return new IslandMorphFrame(widthFraction, contentAlpha, 1f, borderAlpha, vortexAlpha, vortexScale, false);
        }
        float q = (elapsedSec - 0.38f) / 0.34f;
        float vortexScale = 1.0f - 0.72f * easeInCubic(q);
        float vortexAlpha = 1f - q * q;
        float shellAlpha = q < 0.35f ? 1f : clamp01(1f - (q - 0.35f) / 0.65f);
        return new IslandMorphFrame(0f, 0f, shellAlpha, 0f, vortexAlpha, vortexScale, false);
    }

    private static float clamp01(float v) {
        return v <= 0f ? 0f : (v >= 1f ? 1f : v);
    }

    private static float easeOutCubic(float t) {
        float c = clamp01(t);
        float inv = 1f - c;
        return 1f - inv * inv * inv;
    }

    private static float easeInCubic(float t) {
        float c = clamp01(t);
        return c * c * c;
    }

    private static float easeInOutCubic(float t) {
        float c = clamp01(t);
        if (c < 0.5f) return 4f * c * c * c;
        float f = -2f * c + 2f;
        return 1f - (f * f * f) / 2f;
    }

    /** 拼装灵动岛左侧滚动文本，如 "Muse执行 · 点击「待收货」"。 */
    public static String buildIslandTicker(String callerExecPrefix, String stepText) {
        String prefix = callerExecPrefix == null ? "" : callerExecPrefix.trim();
        String step = stepText == null ? "" : stepText.trim();
        if (step.isEmpty() || step.equals(prefix)) return prefix;
        if (prefix.isEmpty()) return step;
        return prefix + " · " + step;
    }

    // 与 Android AudioManager / NotificationManager 对齐的系统铃声与勿扰常量（供纯 Java 单测）
    public static final int RINGER_SILENT = 0;
    public static final int RINGER_VIBRATE = 1;
    public static final int RINGER_NORMAL = 2;

    public static final int DND_ALL = 1;
    public static final int DND_PRIORITY = 2;
    public static final int DND_NONE = 3;
    public static final int DND_ALARMS = 4;

    public enum CompletionCue {
        NONE,
        VIBRATE_ONLY,
        SOUND_AND_VIBRATE
    }

    /**
     * 根据系统响铃模式与勿扰状态决定任务完成时的声振反馈：
     * 响铃模式放「叮」声 + 轻震一下；震动模式仅轻震一下；静音或完全/仅闹钟勿扰时静默。
     */
    public static CompletionCue decideCompletionCue(int ringerMode, int dndFilter) {
        if (dndFilter == DND_NONE || dndFilter == DND_ALARMS) {
            return CompletionCue.NONE;
        }
        if (ringerMode == RINGER_NORMAL) {
            return CompletionCue.SOUND_AND_VIBRATE;
        }
        if (ringerMode == RINGER_VIBRATE) {
            return CompletionCue.VIBRATE_ONLY;
        }
        return CompletionCue.NONE;
    }

    /**
     * 合成 340ms 类苹果清脆玻璃风铃「叮」声（16-bit 单声道 PCM）：
     * B6 (1975.53 Hz) 主音叠加上八度泛音与 E6 起音过渡，首尾归零防爆音。
     */
    public static short[] synthesizeDingPcm16(int sampleRate) {
        int rate = sampleRate > 0 ? sampleRate : 44100;
        int total = Math.max(1, Math.round(rate * 0.34f));
        short[] pcm = new short[total];
        int fadeIn = Math.max(1, Math.round(rate * 0.004f));
        int fadeOut = Math.max(1, Math.round(rate * 0.020f));
        double scale = (0.62 * Short.MAX_VALUE) / 1.40;
        for (int i = 0; i < total; i++) {
            double t = (double) i / rate;
            double inGain = i < fadeIn ? (double) i / fadeIn : 1.0;
            int tail = total - 1 - i;
            double outGain = tail < fadeOut ? (double) tail / fadeOut : 1.0;
            double decay = Math.exp(-t / 0.11);
            double pre = (t < 0.06)
                    ? 0.16 * Math.exp(-t / 0.020) * Math.sin(2.0 * Math.PI * 1318.51 * t)
                    : 0.0;
            double body = Math.sin(2.0 * Math.PI * 1975.53 * t)
                    + 0.24 * Math.exp(-t / 0.055) * Math.sin(2.0 * Math.PI * 3951.06 * t);
            long sample = Math.round((body + pre) * decay * inGain * outGain * scale);
            if (sample > Short.MAX_VALUE) sample = Short.MAX_VALUE;
            else if (sample < Short.MIN_VALUE) sample = Short.MIN_VALUE;
            pcm[i] = (short) sample;
        }
        return pcm;
    }

    private static String sanitizeWhitespace(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            sb.append((c < 0x20 || c == 0x7F) ? ' ' : c);
        }
        return sb.toString().trim().replaceAll("\\s+", " ");
    }
}
