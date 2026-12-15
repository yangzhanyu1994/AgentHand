package me.hyunseob.droidpod;

import me.hyunseob.droidpod.display.FrameMath;

final class FrameMathTest {
    static void run() {
        Check.that(FrameMath.lumaGrid(0, 100, (x, y) -> 0) == null, "invalid width returns null");
        Check.that(FrameMath.lumaGrid(100, 1, (x, y) -> 0) == null, "invalid height returns null");

        int[] dark = FrameMath.lumaGrid(100, 200, (x, y) -> 0xFF101010);
        int[] slightlyShifted = FrameMath.lumaGrid(100, 200, (x, y) -> 0xFF151515);
        Check.eq(FrameMath.GRID_SIZE * FrameMath.GRID_SIZE, dark.length, "luma grid size");
        Check.that(!FrameMath.differs(dark, slightlyShifted), "tiny noise should not trigger frame diff");

        int[] halfChanged = FrameMath.lumaGrid(100, 200, (x, y) -> y < 100 ? 0xFF101010 : 0xFFE0E0E0);
        Check.that(FrameMath.differs(dark, halfChanged), "obvious frame change triggers diff");

        Check.that(FrameMath.isBlack(100, 200, (x, y) -> 0xFF050505), "near-black screen detected");
        Check.that(!FrameMath.isBlack(100, 200, (x, y) -> y < 50 ? 0xFF808080 : 0xFF000000),
                "bright top bar is not black");
    }
}
