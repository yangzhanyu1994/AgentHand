package me.hyunseob.droidpod.display;

/**
 * 画面亮度网格采样与帧差对比（纯 Java，无 Android 依赖）。
 * 用于快速判断虚拟屏内容是否变化或停稳，避免每次都做全图编码对比。
 */
public final class FrameMath {

    private FrameMath() {
    }

    public static final int GRID_SIZE = 8;
    private static final int NOISE_THRESHOLD = 10;
    private static final int MIN_CHANGED_CELLS = 2;
    private static final int BLACK_SAMPLES = 8;
    private static final int BLACK_LEVEL = 12;

    @FunctionalInterface
    public interface PixelSource {
        int pixelAt(int x, int y);
    }

    /** 将画面均匀采样为 8x8 的亮度数组（0..255）。宽高无效时返回 null。 */
    public static int[] lumaGrid(int width, int height, PixelSource source) {
        if (width <= 1 || height <= 1 || source == null) return null;
        int[] grid = new int[GRID_SIZE * GRID_SIZE];
        for (int gy = 0; gy < GRID_SIZE; gy++) {
            int y = gy * (height - 1) / (GRID_SIZE - 1);
            for (int gx = 0; gx < GRID_SIZE; gx++) {
                int x = gx * (width - 1) / (GRID_SIZE - 1);
                grid[gy * GRID_SIZE + gx] = luma(source.pixelAt(x, y));
            }
        }
        return grid;
    }

    /** 对比两帧亮度网格是否发生有效画面变化。 */
    public static boolean differs(int[] a, int[] b) {
        if (a == null || b == null || a.length != b.length) return a != b;
        int changed = 0;
        for (int i = 0; i < a.length; i++) {
            if (Math.abs(a[i] - b[i]) > NOISE_THRESHOLD) {
                changed++;
                if (changed >= MIN_CHANGED_CELLS) return true;
            }
        }
        return false;
    }

    /** 均匀采样点中至少 99.5% 像素各通道均 <= 12 时判定为全黑（防截屏/未出图）。 */
    public static boolean isBlack(int width, int height, PixelSource source) {
        if (width <= 1 || height <= 1 || source == null) return false;
        int dark = 0;
        int total = BLACK_SAMPLES * BLACK_SAMPLES;
        for (int gy = 0; gy < BLACK_SAMPLES; gy++) {
            int y = gy * (height - 1) / (BLACK_SAMPLES - 1);
            for (int gx = 0; gx < BLACK_SAMPLES; gx++) {
                int x = gx * (width - 1) / (BLACK_SAMPLES - 1);
                int p = source.pixelAt(x, y);
                int r = (p >>> 16) & 0xff;
                int g = (p >>> 8) & 0xff;
                int b = p & 0xff;
                if (r <= BLACK_LEVEL && g <= BLACK_LEVEL && b <= BLACK_LEVEL) {
                    dark++;
                }
            }
        }
        return dark * 1000 >= total * 995;
    }

    private static int luma(int argb) {
        int r = (argb >>> 16) & 0xff;
        int g = (argb >>> 8) & 0xff;
        int b = argb & 0xff;
        return (r * 3 + g * 6 + b) / 10;
    }
}
