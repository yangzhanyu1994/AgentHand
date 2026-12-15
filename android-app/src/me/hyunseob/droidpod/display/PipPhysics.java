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
}
