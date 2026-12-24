package me.hyunseob.droidpod;

import java.util.HashMap;
import java.util.Map;
import me.hyunseob.droidpod.shell.ShellPolicy;

final class ShellPolicyTest {
    static void run() {
        // 1. displayFlags 按 API 级别与可信模式校验
        int api32 = ShellPolicy.displayFlags(32, true);
        Check.that((api32 & ShellPolicy.FLAG_TRUSTED) == 0, "API 32 has no FLAG_TRUSTED");

        int api33Trusted = ShellPolicy.displayFlags(33, true);
        Check.that((api33Trusted & ShellPolicy.FLAG_TRUSTED) != 0, "API 33 sets FLAG_TRUSTED");
        Check.that((api33Trusted & ShellPolicy.FLAG_OWN_DISPLAY_GROUP) != 0, "API 33 sets OWN_DISPLAY_GROUP");
        Check.that((api33Trusted & ShellPolicy.FLAG_STEAL_TOP_FOCUS_DISABLED) == 0,
                "API 33 does not set API 34 focus flags");

        int api34Trusted = ShellPolicy.displayFlags(34, true);
        Check.that((api34Trusted & ShellPolicy.FLAG_OWN_FOCUS) != 0, "API 34 sets OWN_FOCUS");
        Check.that((api34Trusted & ShellPolicy.FLAG_STEAL_TOP_FOCUS_DISABLED) != 0,
                "API 34 sets STEAL_TOP_FOCUS_DISABLED");

        int api35Untrusted = ShellPolicy.displayFlags(35, false);
        Check.that((api35Untrusted & ShellPolicy.FLAG_TRUSTED) == 0, "untrusted strips FLAG_TRUSTED");
        Check.that((api35Untrusted & ShellPolicy.FLAG_OWN_DISPLAY_GROUP) == 0, "untrusted strips OWN_DISPLAY_GROUP");
        Check.that((api35Untrusted & ShellPolicy.FLAG_TOUCH_FEEDBACK_DISABLED) != 0,
                "untrusted keeps TOUCH_FEEDBACK_DISABLED");

        Check.that(ShellPolicy.shouldRetryWithoutTrust(new SecurityException("denied")),
                "SecurityException triggers untrusted retry");
        Check.that(!ShellPolicy.shouldRetryWithoutTrust(new IllegalStateException("other")),
                "other exceptions do not retry");

        // 2. AnimationHold 保存/压制/还原与用户修改保护
        Map<String, String> settings = new HashMap<>();
        settings.put("window_animation_scale", "1.0");
        settings.put("transition_animation_scale", "0.5");
        settings.put("animator_duration_scale", null); // 原先未设置

        Map<String, String> backup = new HashMap<>();
        boolean[] hasBackup = {false};
        int[] writeCount = {0};

        ShellPolicy.AnimationHold hold = new ShellPolicy.AnimationHold(
                new ShellPolicy.GlobalSettingPort() {
                    @Override
                    public String read(String key) {
                        return settings.get(key);
                    }

                    @Override
                    public boolean write(String key, String value) {
                        writeCount[0]++;
                        if (value == null) settings.remove(key);
                        else settings.put(key, value);
                        return true;
                    }
                },
                new ShellPolicy.BackupStore() {
                    @Override
                    public Map<String, String> load() {
                        return hasBackup[0] ? new HashMap<>(backup) : null;
                    }

                    @Override
                    public void save(Map<String, String> values) {
                        backup.clear();
                        backup.putAll(values);
                        hasBackup[0] = true;
                    }

                    @Override
                    public void clear() {
                        backup.clear();
                        hasBackup[0] = false;
                    }
                });

        Check.that(hold.hold(), "hold succeeds");
        Check.eq(3, writeCount[0], "first hold writes 3 keys");
        Check.eq("0", settings.get("window_animation_scale"), "window animation turned off");
        Check.eq("0", settings.get("transition_animation_scale"), "transition animation turned off");
        Check.eq("0", settings.get("animator_duration_scale"), "animator duration turned off");
        Check.that(hold.isHolding(), "backup recorded");
        Check.that(hold.isHeldInSession(), "session flag recorded");

        // 同一会话内重复调用 hold() 必须幂等零写入
        Check.that(hold.hold(), "second hold succeeds");
        Check.that(hold.hold(), "third hold succeeds");
        Check.eq(3, writeCount[0], "repeated hold within session performs zero extra writes");

        // 模拟用户在任务期间主动把 transition 改回 1.5
        settings.put("transition_animation_scale", "1.5");
        Check.that(hold.restore(), "restore succeeds");
        Check.eq("1.0", settings.get("window_animation_scale"), "window animation restored");
        Check.eq("1.5", settings.get("transition_animation_scale"), "user change is preserved");
        Check.that(!settings.containsKey("animator_duration_scale"), "originally unset key deleted on restore");
        Check.that(!hold.isHolding(), "backup cleared after restore");
        Check.that(!hold.isHeldInSession(), "session flag cleared after restore");

        // 还原后再次 hold() 可以重新压制动画
        int afterRestoreWrites = writeCount[0];
        Check.that(hold.hold(), "re-hold after restore succeeds");
        Check.that(writeCount[0] > afterRestoreWrites, "re-hold after restore writes settings again");

        // 3. adaptivePipHideMs 兜底空闲隐藏时长校验
        Check.eq(15_000L, ShellPolicy.adaptivePipHideMs(0L), "no gap uses default 15s");
        Check.eq(12_000L, ShellPolicy.adaptivePipHideMs(2_000L), "fast model clamps to 12s min");
        Check.eq(15_000L, ShellPolicy.adaptivePipHideMs(8_000L), "8s gap yields 15s");
        Check.eq(18_000L, ShellPolicy.adaptivePipHideMs(10_000L), "10s gap yields 18s");
        Check.eq(22_000L, ShellPolicy.adaptivePipHideMs(20_000L), "slow model clamps to 22s max");

        // 4. shouldUseVirtualDisplay 仅在虚拟屏已存在或启动应用/链接时启用
        Check.that(ShellPolicy.shouldUseVirtualDisplay("open_app", false), "open_app activates virtual display");
        Check.that(ShellPolicy.shouldUseVirtualDisplay("open_url", false), "open_url activates virtual display");
        Check.that(!ShellPolicy.shouldUseVirtualDisplay("get_tree", false), "idle get_tree stays off virtual display");
        Check.that(!ShellPolicy.shouldUseVirtualDisplay("screenshot", false), "idle screenshot stays off virtual display");
        Check.that(!ShellPolicy.shouldUseVirtualDisplay("wait", false), "idle wait stays off virtual display");
        Check.that(!ShellPolicy.shouldUseVirtualDisplay("click", false), "idle click stays off virtual display");
        Check.that(!ShellPolicy.shouldUseVirtualDisplay("type", false), "idle type stays off virtual display");
        Check.that(!ShellPolicy.shouldUseVirtualDisplay("scroll", false), "idle scroll stays off virtual display");
        Check.that(!ShellPolicy.shouldUseVirtualDisplay("read_list", false), "idle read_list stays off virtual display");
        Check.that(!ShellPolicy.shouldUseVirtualDisplay("global_action", false), "idle global_action stays off virtual display");
        Check.that(ShellPolicy.shouldUseVirtualDisplay("get_tree", true), "active get_tree uses virtual display");
        Check.that(ShellPolicy.shouldUseVirtualDisplay("screenshot", true), "active screenshot uses virtual display");
        Check.that(ShellPolicy.shouldUseVirtualDisplay("click", true), "active click uses virtual display");
        Check.that(ShellPolicy.shouldUseVirtualDisplay("open_app", true), "active open_app uses virtual display");

        // 5. isVisibleMainTask 过滤主屏不可见历史后台任务
        Check.that(ShellPolicy.isVisibleMainTask(true, true, 0), "visible task with field is visible");
        Check.that(!ShellPolicy.isVisibleMainTask(false, true, 0),
                "invisible top task with field is treated as background");
        Check.that(ShellPolicy.isVisibleMainTask(false, false, 0), "index 0 without field is fallback visible");
        Check.that(!ShellPolicy.isVisibleMainTask(false, false, 1), "index >0 without field is background");

        // 6. 虚拟屏冻结判定与保活/防抖冷却（防切页瞬态与夜间静态页面误杀）
        Check.that(!ShellPolicy.isVirtualDisplayFrozen(0, 60_000L, true),
                "static reading page without inputs never trips freeze");
        Check.that(!ShellPolicy.isVirtualDisplayFrozen(4, 5_000L, true),
                "4 stuck inputs with fresh frame not frozen yet");
        Check.that(!ShellPolicy.isVirtualDisplayFrozen(2, 500L, false),
                "2 stuck inputs without visible frame does not immediately kill display");
        Check.that(ShellPolicy.isVirtualDisplayFrozen(3, 500L, false),
                "3 consecutive stuck inputs without visible frame triggers freeze");
        Check.that(ShellPolicy.isVirtualDisplayFrozen(5, 1_000L, true),
                "5 consecutive stuck inputs triggers freeze");
        Check.that(ShellPolicy.isVirtualDisplayFrozen(3, 45_000L, true),
                "3 stuck inputs with 45s stale frame triggers freeze");
        Check.that(ShellPolicy.VIRTUAL_DISPLAY_IDLE_RELEASE_GRACE_MS >= 180_000L,
                "virtual display idle grace keeps app alive across multi-turn thinking");
        Check.that(ShellPolicy.canRebuildVirtualDisplay(10_000L, 0L),
                "first virtual display rebuild is always allowed");
        Check.that(!ShellPolicy.canRebuildVirtualDisplay(50_000L, 10_000L),
                "rebuild within 60s cooldown window is blocked");
        Check.that(ShellPolicy.canRebuildVirtualDisplay(70_000L, 10_000L),
                "rebuild once 60s cooldown elapses is allowed");

        // 7. 无障碍服务列表安全解析与摘除/加回（绝不破坏其他无障碍服务）
        String pkg = "me.hyunseob.droidpod";
        String cls = "me.hyunseob.droidpod.PhoneAccessibilityService";
        String flat = pkg + "/" + cls;
        String shortFlat = pkg + "/.PhoneAccessibilityService";
        Check.that(!ShellPolicy.containsAccessibilityService(null, pkg, cls), "null list is false");
        Check.that(!ShellPolicy.containsAccessibilityService("", pkg, cls), "empty list is false");
        Check.that(ShellPolicy.containsAccessibilityService(shortFlat, pkg, cls), "matches short component");
        String mixed = "com.other.pass/.FillService:" + shortFlat + ":com.skip.ad/com.skip.ad.Svc";
        Check.that(ShellPolicy.containsAccessibilityService(mixed, pkg, cls), "matches in middle");
        String removed = ShellPolicy.removeAccessibilityService(mixed, pkg, cls);
        Check.eq("com.other.pass/.FillService:com.skip.ad/com.skip.ad.Svc", removed,
                "remove keeps third-party accessibility services intact");
        String restored = ShellPolicy.addAccessibilityService(removed, flat);
        Check.eq("com.other.pass/.FillService:com.skip.ad/com.skip.ad.Svc:" + flat, restored,
                "add appends cleanly without duplicating");
        Check.eq(flat, ShellPolicy.addAccessibilityService(shortFlat, flat),
                "add deduplicates short-name duplicate");
        Check.eq("", ShellPolicy.removeAccessibilityService(flat, pkg, cls),
                "single service removed yields empty string");

        // 8. 可恢复应用包名与跨屏作用域校验
        Check.that(ShellPolicy.isRecoverableAppPackage("com.wudaokou.hippo", pkg),
                "business app package is recoverable");
        Check.that(!ShellPolicy.isRecoverableAppPackage("", pkg), "empty package not recoverable");
        Check.that(!ShellPolicy.isRecoverableAppPackage("com.android.systemui", pkg), "systemui not recoverable");
        Check.that(!ShellPolicy.isRecoverableAppPackage(pkg, pkg), "self package not recoverable");
        Check.that(ShellPolicy.isSameDisplayScope(100, 100), "same virtual display matches");
        Check.that(!ShellPolicy.isSameDisplayScope(0, 100), "main vs virtual display rejected");

        // 9. 虚拟屏唯一非密码输入框自动选中与顶部任务防重拉策略
        Check.that(ShellPolicy.shouldAutoSelectSingleEditable(true, 1, false),
                "single visible editable in virtual mode is auto-selected");
        Check.that(!ShellPolicy.shouldAutoSelectSingleEditable(false, 1, false),
                "main screen never auto-selects unfocused editable");
        Check.that(!ShellPolicy.shouldAutoSelectSingleEditable(true, 0, false),
                "zero editables cannot be auto-selected");
        Check.that(!ShellPolicy.shouldAutoSelectSingleEditable(true, 2, false),
                "ambiguous multiple editables cannot be auto-selected");
        Check.that(!ShellPolicy.shouldAutoSelectSingleEditable(true, 1, true),
                "password screen never auto-selects editable");
        Check.that(!ShellPolicy.shouldRelaunchOnVirtualDisplay(true),
                "top task already on virtual display is not relaunched to home");
        Check.that(ShellPolicy.shouldRelaunchOnVirtualDisplay(false),
                "missing top task on virtual display allows launch");

        // 10. 输入后虚拟屏重建守卫（只要活跃窗口仍在就绝不因静态页固定坐标操作拆屏）
        Check.that(!ShellPolicy.shouldRebuildAfterTrackedInput(false, false, false, Long.MAX_VALUE),
                "not frozen never triggers input rebuild");
        Check.that(!ShellPolicy.shouldRebuildAfterTrackedInput(true, true, true, 5_000L),
                "active window with fresh visible frame blocks destructive rebuild");
        Check.that(!ShellPolicy.shouldRebuildAfterTrackedInput(true, true, true, 60_000L),
                "active window still blocks destructive rebuild even on static page");
        Check.that(!ShellPolicy.shouldRebuildAfterTrackedInput(true, true, false, Long.MAX_VALUE),
                "active window blocks destructive rebuild on tracked input");
        Check.that(ShellPolicy.shouldRebuildAfterTrackedInput(true, false, false, 1_000L),
                "missing active window and frame allows rebuild when frozen");
        Check.that(ShellPolicy.shouldRebuildAfterTrackedInput(true, false, true, 45_000L),
                "missing active window with stale frame allows rebuild when frozen");

        // 11. Tailscale 断连宿主侧看门狗自愈策略
        Check.eq(ShellPolicy.TS_ACTION_NONE,
                ShellPolicy.decideTsReconnectAction(false, true, false, 180_000L, false, Long.MAX_VALUE),
                "offline device never triggers tsfunnel restart");
        Check.eq(ShellPolicy.TS_ACTION_NONE,
                ShellPolicy.decideTsReconnectAction(true, false, false, 180_000L, false, Long.MAX_VALUE),
                "online Tailscale needs no recovery action");
        Check.eq(ShellPolicy.TS_ACTION_NONE,
                ShellPolicy.decideTsReconnectAction(true, true, true, 180_000L, false, Long.MAX_VALUE),
                "needs_login outage waits for user sign-in instead of restarting");
        Check.eq(ShellPolicy.TS_ACTION_NONE,
                ShellPolicy.decideTsReconnectAction(true, true, false, 30_000L, false, Long.MAX_VALUE),
                "short outage within 45s waits cleanly");
        Check.eq(ShellPolicy.TS_ACTION_REPUSH_NETWORK,
                ShellPolicy.decideTsReconnectAction(true, true, false, 45_000L, false, Long.MAX_VALUE),
                "45s offline triggers one network snapshot repush");
        Check.eq(ShellPolicy.TS_ACTION_NONE,
                ShellPolicy.decideTsReconnectAction(true, true, false, 60_000L, true, Long.MAX_VALUE),
                "already repushed outage waits until restart threshold");
        Check.eq(ShellPolicy.TS_ACTION_RESTART_PROCESS,
                ShellPolicy.decideTsReconnectAction(true, true, false, 120_000L, true, 60_000L),
                "120s offline triggers process restart once cooldown elapsed");
        Check.eq(ShellPolicy.TS_ACTION_NONE,
                ShellPolicy.decideTsReconnectAction(true, true, false, 150_000L, true, 30_000L),
                "restart cooldown blocks thrashing restarts");

        // 12. 锁屏期间主屏唤醒守卫（可信独立虚拟屏不反复点亮物理主屏）
        Check.that(!ShellPolicy.shouldWakeMainScreenForVirtualDisplay(true, false, true),
                "trusted virtual display never wakes physical main screen when locked");
        Check.that(!ShellPolicy.shouldWakeMainScreenForVirtualDisplay(true, false, false),
                "trusted virtual display never wakes physical main screen when screen off");
        Check.that(ShellPolicy.shouldWakeMainScreenForVirtualDisplay(false, false, true),
                "untrusted fallback display keeps main wake lock when locked");
        Check.that(!ShellPolicy.shouldWakeMainScreenForVirtualDisplay(false, true, false),
                "unlocked interactive device does not hold main wake lock");

        // 13. 无障碍自动恢复策略（未授权 opt-in 时绝不自动重开被关闭的开关）
        Check.that(!ShellPolicy.shouldAttemptAccessibilityHeal(true, true, true),
                "bound service never triggers heal");
        Check.that(ShellPolicy.shouldAttemptAccessibilityHeal(false, true, false),
                "unbound zombie toggle heals even without opt-in");
        Check.that(!ShellPolicy.shouldAttemptAccessibilityHeal(false, false, false),
                "disabled toggle does not auto-enable without opt-in");
        Check.that(ShellPolicy.shouldAttemptAccessibilityHeal(false, false, true),
                "disabled toggle auto-enables when opt-in is enabled");

        // 14. Android settings CLI 参数顺序校验（--user 必须位于 namespace 之前）
        String[] getWithUser = ShellPolicy.buildSettingsCommand(
                "get", "current", "secure", "enabled_accessibility_services", null);
        Check.eq("settings get --user current secure enabled_accessibility_services",
                String.join(" ", getWithUser), "settings get places --user before namespace");
        String[] putWithUser = ShellPolicy.buildSettingsCommand(
                "put", "0", "secure", "accessibility_enabled", "1");
        Check.eq("settings put --user 0 secure accessibility_enabled 1",
                String.join(" ", putWithUser), "settings put places --user before namespace");
        String[] delNoUser = ShellPolicy.buildSettingsCommand(
                "delete", null, "secure", "enabled_accessibility_services", null);
        Check.eq("settings delete secure enabled_accessibility_services",
                String.join(" ", delNoUser), "settings delete omits --user when null");

        // 15. 锁屏截图黑帧按需短亮锁屏界面策略
        Check.that(ShellPolicy.shouldWakeScreenForBlankScreenshot(true, false, true),
                "blank virtual screenshot while main screen off triggers brief wake");
        Check.that(!ShellPolicy.shouldWakeScreenForBlankScreenshot(true, true, true),
                "already-on main screen does not re-trigger wake");
        Check.that(!ShellPolicy.shouldWakeScreenForBlankScreenshot(true, false, false),
                "non-blank frame never wakes main screen");
        Check.that(!ShellPolicy.shouldWakeScreenForBlankScreenshot(false, false, true),
                "main screen mode never triggers virtual screenshot wake");

        // 16. 强停后台应用保护名单与虚拟屏联动收尾策略
        Check.that(ShellPolicy.isProtectedFromForceStop(null, pkg, "com.sec.android.app.launcher"),
                "null package is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop("  ", pkg, "com.sec.android.app.launcher"),
                "blank package is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop(pkg, pkg, "com.sec.android.app.launcher"),
                "self package is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop("moe.shizuku.privileged.api", pkg, "com.sec.android.app.launcher"),
                "Shizuku is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop("android", pkg, "com.sec.android.app.launcher"),
                "android framework is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop("com.android.systemui", pkg, "com.sec.android.app.launcher"),
                "SystemUI is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop("com.sec.android.app.launcher", pkg, "com.sec.android.app.launcher"),
                "default launcher is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop("com.android.providers.settings", pkg, "com.sec.android.app.launcher"),
                "system provider is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop("com.google.android.inputmethod.latin", pkg, "com.sec.android.app.launcher"),
                "Gboard IME is protected from force-stop");
        Check.that(ShellPolicy.isProtectedFromForceStop("com.samsung.android.honeyboard", pkg, "com.sec.android.app.launcher"),
                "Samsung IME is protected from force-stop");
        Check.that(!ShellPolicy.isProtectedFromForceStop("com.taobao.idlefish", pkg, "com.sec.android.app.launcher"),
                "idlefish is allowed to be force-stopped");
        Check.that(!ShellPolicy.isProtectedFromForceStop("com.wudaokou.hippo", pkg, "com.sec.android.app.launcher"),
                "hema is allowed to be force-stopped");

        java.util.List<String> closedList = java.util.Arrays.asList("com.taobao.idlefish");
        Check.that(!ShellPolicy.shouldAutoCloseVirtualDisplay(false, "com.taobao.idlefish", closedList, true, Boolean.TRUE),
                "inactive virtual display never triggers close");
        Check.that(ShellPolicy.shouldAutoCloseVirtualDisplay(true, "com.wudaokou.hippo", closedList, false, Boolean.TRUE),
                "explicit true closes virtual display");
        Check.that(!ShellPolicy.shouldAutoCloseVirtualDisplay(true, "com.taobao.idlefish", closedList, true, Boolean.FALSE),
                "explicit false keeps virtual display open");
        Check.that(ShellPolicy.shouldAutoCloseVirtualDisplay(true, "com.wudaokou.hippo", java.util.Collections.emptyList(), true, null),
                "allOpened closes active virtual display by default");
        Check.that(ShellPolicy.shouldAutoCloseVirtualDisplay(true, "com.taobao.idlefish", closedList, false, null),
                "closing active virtual display app closes virtual display");
        Check.that(!ShellPolicy.shouldAutoCloseVirtualDisplay(true, "com.wudaokou.hippo", closedList, false, null),
                "closing a different background app keeps active virtual display");

        // 17. 虚拟屏按键白名单与剪贴板粘贴选区策略
        Check.that(ShellPolicy.isAllowedInjectKey(ShellPolicy.KEYCODE_PASTE),
                "KEYCODE_PASTE (279) is allowed for virtual display paste fallback");
        Check.that(ShellPolicy.isAllowedInjectKey(ShellPolicy.KEYCODE_ENTER),
                "KEYCODE_ENTER remains allowed");
        Check.that(!ShellPolicy.isAllowedInjectKey(26),
                "KEYCODE_POWER (26) is rejected");
        Check.that(ShellPolicy.pasteSelectionRange(false, 0) == null,
                "empty field skips selection before paste");
        Check.that(ShellPolicy.pasteSelectionRange(true, 0) == null,
                "empty field append skips selection before paste");
        int[] replaceRange = ShellPolicy.pasteSelectionRange(false, 12);
        Check.that(replaceRange != null && replaceRange[0] == 0 && replaceRange[1] == 12,
                "replace paste selects full existing range");
        int[] appendRange = ShellPolicy.pasteSelectionRange(true, 12);
        Check.that(appendRange != null && appendRange[0] == 12 && appendRange[1] == 12,
                "append paste moves caret to end");

        // 18. 剪贴板临时内容归属判定（本地与 Shell 路径共用）
        Check.that(ShellPolicy.isOwnedTempClip(true, 1, "tok-1", "tok-1", "AgentHand", "AgentHand", false, "tmp", "tmp"),
                "matching token owns clipboard");
        Check.that(!ShellPolicy.isOwnedTempClip(true, 1, "tok-2", "tok-1", "AgentHand", "AgentHand", false, "tmp", "tmp"),
                "different token does not own clipboard");
        Check.that(!ShellPolicy.isOwnedTempClip(false, 0, null, "tok-1", null, "AgentHand", false, null, "tmp"),
                "cleared clipboard is never overwritten");
        Check.that(!ShellPolicy.isOwnedTempClip(true, 1, null, "tok-1", "user", "AgentHand", true, null, "tmp"),
                "URI or non-text payload is never overwritten");
        Check.that(!ShellPolicy.isOwnedTempClip(true, 1, null, "tok-1", "user", "AgentHand", false, "other", "tmp"),
                "different user text is never overwritten");
        Check.that(ShellPolicy.isOwnedTempClip(true, 1, null, "tok-1", "DroidPod", "DroidPod", false, "tmp", "tmp"),
                "missing extras falls back safely only when label and text strictly match without non-text payload");
    }
}
