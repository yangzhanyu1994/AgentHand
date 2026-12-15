package me.hyunseob.droidpod;

import me.hyunseob.droidpod.display.PipPhysics;

final class PipPhysicsTest {
    static void run() {
        PipPhysics.Bounds bounds = new PipPhysics.Bounds(1080f, 2400f, 200f, 400f, 24f, 80f, 90f);

        Check.eq(24f, bounds.x(PipPhysics.Corner.TOP_START), "top-start x");
        Check.eq(104f, bounds.y(PipPhysics.Corner.TOP_START), "top-start y respects topInset");
        Check.eq(856f, bounds.x(PipPhysics.Corner.BOTTOM_END), "bottom-end x");
        Check.eq(1886f, bounds.y(PipPhysics.Corner.BOTTOM_END), "bottom-end y respects bottomInset");

        // 高速向左上甩出应吸附到 TOP_START
        PipPhysics.Corner c = PipPhysics.snapCorner(700f, 1500f, -2500f, -3500f, bounds);
        Check.eq(PipPhysics.Corner.TOP_START, c, "fast fling top-left snaps to TOP_START");

        // 低速贴近右下角应吸附到 BOTTOM_END
        PipPhysics.Corner c2 = PipPhysics.snapCorner(750f, 1750f, 20f, 10f, bounds);
        Check.eq(PipPhysics.Corner.BOTTOM_END, c2, "slow release near bottom-end snaps to BOTTOM_END");

        // 窄屏/软键盘弹出时位置不越过 topInset
        PipPhysics.Bounds tight = new PipPhysics.Bounds(220f, 500f, 200f, 400f, 24f, 120f, 250f);
        Check.that(tight.y(PipPhysics.Corner.BOTTOM_END) >= 144f, "tight bounds never go above topInset+margin");

        // 临界阻尼弹簧应单调稳定收敛
        PipPhysics.Spring spring = new PipPhysics.Spring(0.36f, 1.0f);
        PipPhysics.Motion m = new PipPhysics.Motion(100f, 0f);
        for (int i = 0; i < 60; i++) {
            spring.step(m, 856f, 0.016f);
            Check.that(m.position <= 858f, "critically damped spring does not overshoot significantly");
        }
        Check.that(spring.settled(m, 856f), "spring settles within 1s");
    }
}
