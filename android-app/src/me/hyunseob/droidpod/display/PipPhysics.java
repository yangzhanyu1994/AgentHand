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

    /** 拼装灵动岛左侧滚动文本，如 "Muse执行 · 点击「待收货」"。 */
    public static String buildIslandTicker(String callerExecPrefix, String stepText) {
        String prefix = callerExecPrefix == null ? "" : callerExecPrefix.trim();
        String step = stepText == null ? "" : stepText.trim();
        if (step.isEmpty() || step.equals(prefix)) return prefix;
        if (prefix.isEmpty()) return step;
        return prefix + " · " + step;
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
