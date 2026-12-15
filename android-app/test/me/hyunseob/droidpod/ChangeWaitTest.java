package me.hyunseob.droidpod;

import me.hyunseob.droidpod.display.ChangeWait;

final class ChangeWaitTest {
    static void run() {
        // 1. 树变 + 帧变 + 画面停稳：只需约 SETTLED_QUIET_MS (100ms) 即极速返回
        {
            long[] clock = {1000L};
            int[] stableFrame = new int[64];
            int[] changedFrame = new int[64];
            for (int i = 0; i < 64; i++) changedFrame[i] = 120;

            boolean changed = ChangeWait.awaitStableChange(
                    () -> clock[0],
                    ms -> clock[0] += ms,
                    () -> changedFrame,
                    () -> clock[0] - 1000L,
                    () -> true,
                    stableFrame,
                    null);
            Check.that(changed, "tree+frame settled returns true");
            Check.that(clock[0] - 1000L <= 160L, "tree+frame settled exits fast (~100ms), took " + (clock[0] - 1000L));
        }

        // 2. 仅树变（视频/直播画面持续抖动）：等到 QUIET_MS (200ms) 返回 true
        {
            long[] clock = {2000L};
            int[] tick = {0};
            int[] before = new int[64];
            boolean changed = ChangeWait.awaitStableChange(
                    () -> clock[0],
                    ms -> clock[0] += ms,
                    () -> {
                        int[] f = new int[64];
                        int v = (tick[0]++ % 2) * 80;
                        for (int i = 0; i < 64; i++) f[i] = v;
                        return f;
                    },
                    () -> clock[0] - 2000L,
                    () -> true,
                    before,
                    null);
            Check.that(changed, "tree change alone returns true after quiet threshold");
            Check.that(clock[0] - 2000L <= 270L, "tree change exits near QUIET_MS");
        }

        // 3. 假点击（双无变化）：到达 PROBE_MS (350ms) 时触发 fallback 补点并续期，随后界面变化成功返回
        {
            long[] clock = {3000L};
            boolean[] fallbackCalled = {false};
            int[] before = new int[64];
            int[] after = new int[64];
            for (int i = 0; i < 64; i++) after[i] = 150;

            boolean changed = ChangeWait.awaitStableChange(
                    () -> clock[0],
                    ms -> clock[0] += ms,
                    () -> fallbackCalled[0] ? after : before,
                    () -> clock[0] - 3000L,
                    () -> fallbackCalled[0],
                    before,
                    () -> {
                        fallbackCalled[0] = true;
                        return true;
                    });
            Check.that(fallbackCalled[0], "stale no-change triggers fallback tap at PROBE_MS");
            Check.that(changed, "fallback tap makes awaitStableChange succeed");
        }

        // 4. 完全无变化直到 CAP_MS：有界返回 false，不无限卡死
        {
            long[] clock = {4000L};
            int[] before = new int[64];
            boolean changed = ChangeWait.awaitStableChange(
                    () -> clock[0],
                    ms -> clock[0] += ms,
                    () -> before,
                    () -> clock[0] - 4000L,
                    () -> false,
                    before,
                    null,
                    900L);
            Check.that(!changed, "unchanged screen returns false at cap");
            Check.eq(4900L, clock[0], "stops cleanly at capMs");
        }
    }
}
