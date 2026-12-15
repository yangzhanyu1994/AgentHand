package me.hyunseob.droidpod.display;

/**
 * 动作后界面稳定与变化快判状态机（对标 Mika ChangeWait，纯 Java 无 Android 依赖）。
 *
 * 相比传统的「串行 settle + 100ms 循环查树」：
 * - 控件树与画面帧均变化、前后两帧停稳且事件安静 >= SETTLED_QUIET_MS (180ms) 时立即返回；
 * - 若事件安静 >= QUIET_MS (350ms) 且控件树变化，直接返回（兼容视频/动态页面）；
 * - 若只有自绘画面变化（如游戏/WebGL），等帧停稳且安静后返回；
 * - 若到 PROBE_MS (450ms) 仍双无变化且界面安静，自动触发一次备用动作（如无障碍假点击后补坐标点击）并续期窗口。
 */
public final class ChangeWait {

    private ChangeWait() {
    }

    public static final long POLL_MS = 45L;
    public static final long QUIET_MS = 350L;
    public static final long SETTLED_QUIET_MS = 180L;
    public static final long PROBE_MS = 450L;
    public static final long CAP_MS = 1800L;
    private static final long MIN_SLEEP_MS = 10L;

    public interface Clock {
        long nowMs();
    }

    public interface Sleeper {
        void sleepMs(long ms);
    }

    public interface FrameProbe {
        int[] sampleLuma();
    }

    public interface LongSupplier {
        long get();
    }

    public interface BoolSupplier {
        boolean get();
    }

    public static boolean awaitStableChange(
            Clock clock,
            Sleeper sleeper,
            FrameProbe frameProbe,
            LongSupplier quietForMs,
            BoolSupplier treeChanged,
            int[] beforeFrame,
            BoolSupplier fallbackAction) {
        return awaitStableChange(clock, sleeper, frameProbe, quietForMs, treeChanged,
                beforeFrame, fallbackAction, CAP_MS);
    }

    public static boolean awaitStableChange(
            Clock clock,
            Sleeper sleeper,
            FrameProbe frameProbe,
            LongSupplier quietForMs,
            BoolSupplier treeChanged,
            int[] beforeFrame,
            BoolSupplier fallbackAction,
            long capMs) {
        long start = clock.nowMs();
        long effectiveCap = Math.max(200L, capMs);
        long deadline = start + effectiveCap;
        long probeDeadline = start + Math.min(PROBE_MS, effectiveCap);
        boolean probePending = fallbackAction != null;
        int[] prev = frameProbe != null ? frameProbe.sampleLuma() : null;
        long wait = POLL_MS;

        while (true) {
            long wake = probePending ? Math.min(deadline, probeDeadline) : deadline;
            long sleepDur = Math.min(wait, Math.max(0L, wake - clock.nowMs()));
            if (sleepDur > 0) sleeper.sleepMs(sleepDur);

            int[] cur = frameProbe != null ? frameProbe.sampleLuma() : null;
            long quietFor = quietForMs.get();
            boolean quiet = quietFor >= QUIET_MS;
            boolean treeDiff = treeChanged.get();
            if (quiet && treeDiff) return true;

            boolean stable = (prev == null && cur == null)
                    || (prev != null && cur != null && !FrameMath.differs(prev, cur));
            boolean frameChanged = beforeFrame != null && cur != null && FrameMath.differs(beforeFrame, cur);

            // 树变 + 帧变 + 画面停稳：过渡动画已经完成，用更短的安静门槛直接放行
            if (treeDiff && frameChanged && stable && quietFor >= SETTLED_QUIET_MS) return true;
            if (quiet && stable && frameChanged) return true;

            if (treeDiff || frameChanged) probePending = false;
            if (probePending && clock.nowMs() >= probeDeadline) {
                probePending = false;
                if (quiet && stable && fallbackAction.get()) {
                    deadline = clock.nowMs() + effectiveCap;
                    prev = frameProbe != null ? frameProbe.sampleLuma() : null;
                    wait = POLL_MS;
                    continue;
                }
            }

            if (clock.nowMs() >= deadline) return frameChanged || treeDiff;

            long target = (treeDiff && frameChanged && quietFor < SETTLED_QUIET_MS) ? SETTLED_QUIET_MS : QUIET_MS;
            wait = quiet ? POLL_MS : Math.max(MIN_SLEEP_MS, Math.min(POLL_MS, target - quietFor));
            prev = cur;
        }
    }
}
