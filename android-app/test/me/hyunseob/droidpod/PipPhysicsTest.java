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

        // 居中挖孔：胶囊居中对齐挖孔中心并预留避让间隙
        PipPhysics.IslandLayout centered = PipPhysics.computeIslandLayout(
                1080, 505, 16, 575, 86, 560, 84, 12, 180, 48);
        Check.eq(560, centered.width, "centered island keeps desired width when room allows");
        Check.eq((1080 - 560) / 2, centered.x, "centered island sits horizontally centered");
        Check.eq(94, centered.cutoutGap, "centered cutout gap covers camera width plus padding");
        Check.eq(84, centered.height, "centered island height covers cutout height");
        Check.eq(12, centered.y, "centered island y clamps to minTopPx");

        // 无挖孔：使用紧凑中心间隙与最小顶部间距
        PipPhysics.IslandLayout noCutout = PipPhysics.computeIslandLayout(
                1080, 0, 0, 0, 0, 520, 84, 12, 180, 48);
        Check.eq(24, noCutout.cutoutGap, "no cutout uses compact center gap");
        Check.eq(12, noCutout.y, "no cutout aligns to minTopPx");

        // 侧置非居中挖孔：不当作居中摄像头处理
        PipPhysics.IslandLayout leftHole = PipPhysics.computeIslandLayout(
                1080, 40, 16, 110, 86, 520, 84, 12, 180, 48);
        Check.eq(24, leftHole.cutoutGap, "off-center cutout is not treated as centered hole");

        // 窄屏钳制：避免挡住两侧状态栏时间与电量
        PipPhysics.IslandLayout narrow = PipPhysics.computeIslandLayout(
                640, 290, 14, 350, 74, 620, 80, 10, 160, 44);
        Check.eq(320, narrow.width, "narrow screen clamps width to preserve side status icons");
        Check.that(narrow.cutoutGap <= narrow.width / 3, "cutout gap bounded to one third of island width");

        // 名称清洗与截断
        Check.eq("操作中", PipPhysics.formatDisplayName("  \n\t ", "操作中", 8), "blank name returns fallback");
        Check.eq("盒马鲜生", PipPhysics.formatDisplayName(" 盒马\n鲜生 ", "操作中", 8).replace(" ", ""), "control chars stripped");
        Check.eq("Muse", PipPhysics.formatDisplayName("Muse", "AgentHand", 10), "short name kept intact");
        Check.eq("企业微信办公版…", PipPhysics.formatDisplayName("企业微信办公版客户端", "操作中", 7), "long name truncated with ellipsis");

        // 剥离客户端括号备注
        Check.eq("Muse", PipPhysics.stripCallerDetails("Muse (xiaomei)", "AgentHand", 10), "strips ASCII parentheses suffix");
        Check.eq("Claude", PipPhysics.stripCallerDetails("Claude（桌面端）", "AgentHand", 10), "strips Chinese parentheses suffix");
        Check.eq("AgentHand", PipPhysics.stripCallerDetails(" (备注) ", "AgentHand", 10), "empty before paren falls back");

        // 完成闪烁 3 次强度曲线
        Check.eq(0f, PipPhysics.completionFlashIntensity(-0.1f, 3, 0.4f), "negative elapsed returns 0");
        Check.eq(0f, PipPhysics.completionFlashIntensity(0f, 3, 0.4f), "cycle 1 start at 0");
        Check.that(PipPhysics.completionFlashIntensity(0.2f, 3, 0.4f) > 0.99f, "cycle 1 midpoint peaks near 1");
        Check.that(PipPhysics.completionFlashIntensity(0.4f, 3, 0.4f) < 0.01f, "cycle boundary drops near 0");
        Check.that(PipPhysics.completionFlashIntensity(1.0f, 3, 0.4f) > 0.99f, "cycle 3 midpoint peaks near 1");
        Check.eq(0f, PipPhysics.completionFlashIntensity(1.2f, 3, 0.4f), "after 3 cycles returns 0");

        // 左侧滚动文案拼接
        Check.eq("Muse执行 · 点击「待收货」", PipPhysics.buildIslandTicker("Muse执行", "点击「待收货」"), "ticker joins prefix and step");
        Check.eq("Muse执行", PipPhysics.buildIslandTicker("Muse执行", ""), "empty step returns prefix only");
        Check.eq("Muse执行", PipPhysics.buildIslandTicker("Muse执行", "Muse执行"), "duplicate step omitted");

        // 完成声振反馈模式决策
        Check.eq(PipPhysics.CompletionCue.SOUND_AND_VIBRATE,
                PipPhysics.decideCompletionCue(PipPhysics.RINGER_NORMAL, PipPhysics.DND_ALL),
                "normal ringer plays sound and vibrates");
        Check.eq(PipPhysics.CompletionCue.VIBRATE_ONLY,
                PipPhysics.decideCompletionCue(PipPhysics.RINGER_VIBRATE, PipPhysics.DND_ALL),
                "vibrate mode vibrates only");
        Check.eq(PipPhysics.CompletionCue.NONE,
                PipPhysics.decideCompletionCue(PipPhysics.RINGER_SILENT, PipPhysics.DND_ALL),
                "silent mode suppresses cue");
        Check.eq(PipPhysics.CompletionCue.NONE,
                PipPhysics.decideCompletionCue(PipPhysics.RINGER_NORMAL, PipPhysics.DND_NONE),
                "full DND suppresses sound and vibration");
        Check.eq(PipPhysics.CompletionCue.NONE,
                PipPhysics.decideCompletionCue(PipPhysics.RINGER_NORMAL, PipPhysics.DND_ALARMS),
                "alarms-only DND suppresses sound and vibration");

        // 叮声 PCM 合成校验
        short[] ding = PipPhysics.synthesizeDingPcm16(44100);
        Check.eq(Math.round(44100 * 0.34f), ding.length, "ding PCM sample count matches 340ms");
        Check.eq(0, (int) ding[0], "ding starts at zero to avoid click");
        Check.eq(0, (int) ding[ding.length - 1], "ding ends at zero to avoid click");
        int peak = 0;
        for (short s : ding) {
            int abs = Math.abs((int) s);
            if (abs > peak) peak = abs;
        }
        Check.that(peak > 5000 && peak <= Short.MAX_VALUE, "ding PCM has clean audible peak without clipping");

        // 灵动岛蓝色漩涡展开/收回时间线采样校验
        PipPhysics.IslandMorphFrame enterStart = PipPhysics.sampleIslandEnter(0.20f);
        Check.eq(0f, enterStart.widthFraction, "enter early keeps compact circle at cutout");
        Check.that(enterStart.vortexAlpha > 0.9f, "enter early shows full blue vortex");
        Check.eq(0f, enterStart.contentAlpha, "enter early hides island content");
        Check.that(!enterStart.finished, "enter early is not finished");

        PipPhysics.IslandMorphFrame enterMid = PipPhysics.sampleIslandEnter(0.56f);
        Check.that(enterMid.widthFraction > 0f && enterMid.widthFraction < 1f, "enter mid expands symmetrically");
        Check.eq(1f, enterMid.shellAlpha, "enter mid keeps opaque shell");

        PipPhysics.IslandMorphFrame enterEnd = PipPhysics.sampleIslandEnter(PipPhysics.ISLAND_ENTER_DURATION_SEC);
        Check.eq(1f, enterEnd.widthFraction, "enter end reaches full width");
        Check.eq(1f, enterEnd.contentAlpha, "enter end shows full content");
        Check.eq(0f, enterEnd.vortexAlpha, "enter end fades vortex out");
        Check.that(enterEnd.finished, "enter end marks finished");

        PipPhysics.IslandMorphFrame exitStart = PipPhysics.sampleIslandExit(0.20f);
        Check.that(exitStart.widthFraction > 0f && exitStart.widthFraction < 1f, "exit early shrinks toward cutout");
        Check.that(exitStart.contentAlpha < 0.2f, "exit early fades content out");

        PipPhysics.IslandMorphFrame exitMid = PipPhysics.sampleIslandExit(0.40f);
        Check.eq(0f, exitMid.widthFraction, "exit mid converges to circle at cutout");
        Check.that(exitMid.vortexAlpha > 0.9f, "exit mid lights up blue vortex");

        PipPhysics.IslandMorphFrame exitEnd = PipPhysics.sampleIslandExit(PipPhysics.ISLAND_EXIT_DURATION_SEC);
        Check.eq(0f, exitEnd.widthFraction, "exit end stays converged");
        Check.eq(0f, exitEnd.vortexAlpha, "exit end fades vortex completely");
        Check.eq(0f, exitEnd.shellAlpha, "exit end fades shell completely");
        Check.that(exitEnd.finished, "exit end marks finished");
    }
}
