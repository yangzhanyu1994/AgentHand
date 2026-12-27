package me.hyunseob.droidpod;

import android.Manifest;
import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import me.hyunseob.droidpod.display.PipPhysics;
import me.hyunseob.droidpod.display.VirtualDisplayController;
import me.hyunseob.droidpod.shell.ShellBridge;
import me.hyunseob.droidpod.shell.ShellManager;
import me.hyunseob.droidpod.shell.ShellPolicy;
import me.hyunseob.droidpod.skills.SkillStore;
import me.hyunseob.droidpod.skills.TeachingSession;
import org.json.JSONArray;
import org.json.JSONObject;

/** Runs the actions tsfunnel asks for over the local RPC link, one input at a time. */
public final class RpcDispatcher {
    private static final String TAG = "DroidPod";
    private final Context ctx;

    RpcDispatcher(Context ctx) {
        this.ctx = ctx;
    }

    /** Where the RPC handler puts the calling client's id among an action's parameters. */
    static final String PARAM_CALLER_ID = "_caller_id";
    private static final Set<String> MUTATING = new HashSet<>(Arrays.asList(
            "click", "type", "scroll", "global_action", "open_app", "close_app", "open_url", "reply_notification", "read_list",
            "call_dial", "call_answer", "call_hangup", "call_tasks"));
    private static final Set<String> OVERLAY_ACTIONS = new HashSet<>(Arrays.asList(
            "get_tree", "screenshot", "wait", "click", "type", "scroll", "global_action", "open_app", "open_url",
            "read_list"));

    /** Actions that capture or touch whatever is on screen right now. */
    private static final Set<String> SCREEN_INPUTS = new HashSet<>(Arrays.asList(
            "screenshot", "click", "type", "scroll", "read_list"));
    // The condition can clear before the input returns; the original refusal still ends the hold.
    private static final Set<String> HOLD_CANCELLATIONS = new HashSet<>(Arrays.asList(
            "paused", "screen_off", "device_locked", "blocked_app", "protected_ui", "blocked_notification"));
    private static final Set<String> BLOCKED_SCHEMES = new HashSet<>(Arrays.asList(
            "intent", "android-app", "file", "content", "javascript", "data", "about", "blob"));
    private static final int JOURNAL_SIZE = 5;

    /**
     * One input at a time. A second caller is turned away at once instead of
     * queueing, because two agents driving the same screen would each act on a
     * tree the other has already changed.
     */
    private static final ReentrantLock inputLock = new ReentrantLock();
    private static volatile String busyWith = "";

    /** 供手机端教学会话判断当前是否有远程输入正在执行，防止远控与人工教学并发争抢。 */
    public static boolean isRemoteInputBusy() {
        return inputLock.isLocked();
    }

    private static final class JournalEntry {
        String tool;
        long ts;
        String outcome = "in_flight";
        String summary;
        String errorCode;
        long tookMs = -1;
    }

    /** The last few inputs, so a client that got "unknown" can see what really happened. */
    private static final ArrayDeque<JournalEntry> journal = new ArrayDeque<>();

    /**
     * 无副作用起点探测：只被动读取当前目标屏幕状态与只读界面树，绝不自动新建虚拟屏或拉起应用。
     */
    private JSONObject probeSkillScreen(JSONObject p) {
        JSONObject out = new JSONObject();
        try {
            String displayMode = p != null ? p.optString("display_mode", "virtual") : "virtual";
            boolean wantVirtual = !"main".equalsIgnoreCase(displayMode);
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (ax == null) {
                out.put("ok", false);
                out.put("screen_available", false);
                out.put("accessibility_enabled", false);
                out.put("display_mode", wantVirtual ? "virtual" : "main");
                out.put("virtual_display_active", VirtualDisplayController.get().isActive());
                return out;
            }
            return ax.probeScreenPassive(wantVirtual);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("screen_available", false);
                out.put("error", String.valueOf(t));
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    /**
     * Runs one RPC and always answers with a result object: failures are
     * structured (outcome / error_code) rather than thrown, so the MCP client
     * can tell "nothing happened" from "something may have happened".
     */
    JSONObject dispatch(String action, JSONObject p, long deadline, String callerName, long leaseTtlMs) {
        if (Prefs.isPaused(ctx) && !"pairing_code".equals(action)) {
            return BridgeException.guarded("paused", "AgentHand is paused on the phone.").toJson(true);
        }
        // 本地代理灵动岛进度推送：无锁极速直通，不占输入队列也不触发虚拟屏重建
        if ("agent_progress".equals(action)) {
            PhoneAccessibilityService axInst = PhoneAccessibilityService.instance;
            if (axInst != null) {
                axInst.updatePipAgentProgress(
                        callerName,
                        p != null ? p.optString("step_text", "") : "",
                        p != null && p.optBoolean("needs_attention", false));
            }
            JSONObject ok = new JSONObject();
            try {
                ok.put("ok", true);
            } catch (Exception ignored) {
            }
            return ok;
        }
        // 内部技能记忆纯本地 RPC：不占输入锁、不建虚拟屏、不拉浮层
        if ("skill_lookup".equals(action) || "skill_propose".equals(action) || "skill_report".equals(action)) {
            String callerId = p != null ? p.optString(PARAM_CALLER_ID, "") : "";
            try {
                if ("skill_lookup".equals(action)) return SkillStore.get(ctx).rpcLookup(callerId, p);
                if ("skill_propose".equals(action)) return SkillStore.get(ctx).rpcPropose(callerId, p);
                return SkillStore.get(ctx).rpcReport(callerId, p);
            } catch (Throwable t) {
                Log.e(TAG, "Skill RPC " + action + " failed", t);
                return BridgeException.failed("internal_error", String.valueOf(t)).toJson(false);
            }
        }
        if ("skill_probe".equals(action)) {
            return probeSkillScreen(p);
        }
        boolean mutating = MUTATING.contains(action);
        boolean showOverlay = OVERLAY_ACTIONS.contains(action);
        // 人工教学进行中互斥远控屏幕操作，防止教学与远控争抢屏幕
        if ((mutating || showOverlay) && TeachingSession.get().isActive()) {
            return BridgeException.notSent("teaching_active",
                    "Owner is currently teaching a skill on the phone.").toJson(mutating);
        }
        // 技能回放步骤与回图动作执行前实时复核授权代次、技能状态与回图权限
        if (p != null && p.has("_skill_meta")) {
            JSONObject meta = p.optJSONObject("_skill_meta");
            String callerId = p.optString(PARAM_CALLER_ID, "");
            String metaErr = SkillStore.get(ctx).verifyActionMeta(callerId, meta, "screenshot".equals(action));
            if (!metaErr.isEmpty()) {
                return BridgeException.notSent(metaErr,
                        "Skill action refused by phone policy: " + metaErr).toJson(mutating);
            }
        }
        // Refuse self-navigation before attempting any accessibility recovery.
        if ("open_url".equals(action) && p != null
                && SafeUrls.isOwnHost(p.optString("url", ""), BridgeState.get().mcpUrl)) {
            return BridgeException.guarded("protected_ui",
                    "AgentHand's own pages cannot be opened on the phone by an agent.").toJson(mutating);
        }
        PhoneAccessibilityService ax = showOverlay ? PhoneAccessibilityService.instance : null;
        if (showOverlay && ax == null) {
            boolean settingEnabled = ShellManager.isAccessibilitySettingEnabled(ctx);
            boolean autoHeal = Prefs.autoHealAccessibilityEnabled(ctx);
            if (ShellPolicy.shouldAttemptAccessibilityHeal(false, settingEnabled, autoHeal)) {
                // 开关开着掉绑定，或已授权自动恢复无障碍但被系统关闭时，先原地通过 Shizuku/Shell 尝试拉活
                ax = ShellManager.get().tryHealAccessibility(ctx, 1500L, autoHeal);
            }
            if (ax == null) {
                // 无障碍未开启或掉绑定时立即快速失败，绝不建虚拟屏或持锁阻塞
                BridgeException err = ShellManager.isAccessibilitySettingEnabled(ctx)
                        ? BridgeException.notSent("accessibility_not_bound",
                                "AgentHand's accessibility toggle is ON in Android Settings, but Android did not bind the service (auto-rebind did not recover). Toggle AgentHand OFF and back ON under Settings > Accessibility.")
                        : BridgeException.notSent("accessibility_disabled",
                                "The AgentHand accessibility service is not enabled on the phone.");
                return err.toJson(mutating);
            }
        }
        // A read can carry the previous control's full TTL. Never renew from the read path.
        ControlScreenHold hold = ax == null || !mutating || leaseTtlMs <= 0
                || ("global_action".equals(action) && "wake".equalsIgnoreCase(p.optString("action")))
                ? null : ax.screenHold;
        // Capture before checking pause so a quick pause/resume also invalidates this request.
        long ticket = hold == null ? 0 : hold.generation();
        if (!mutating) {
            boolean mainOverride = isMainScreenOverride(p);
            BridgeException guardErr = ensureVirtualSessionOrReject(action, p, ax, callerName);
            if (guardErr != null) {
                return guardErr.toJson(false);
            }
            boolean usingVirtual = prepareVirtualForAction(action, false, ax, callerName, p);
            boolean overlayStarted = !usingVirtual && startOverlay(ax, callerName, action);
            VirtualDisplayController vd = VirtualDisplayController.get();
            JSONObject result;
            if (mainOverride && ax != null) ax.beginMainScreenOverride();
            try {
                result = executeWithVirtualFreezeRecovery(
                        action, p, deadline, false, usingVirtual, vd, ax, callerName);
            } catch (BridgeException e) {
                result = failure(e, p, false);
            } catch (Throwable t) {
                Log.e(TAG, "RPC " + action + " failed", t);
                result = BridgeException.failed("internal_error", String.valueOf(t)).toJson(false);
            } finally {
                if (mainOverride && ax != null) ax.endMainScreenOverride();
                if (usingVirtual) vd.endAction();
            }
            if (overlayStarted) finishOverlay(ax, result, leaseTtlMs);
            return result;
        }

        if (!inputLock.tryLock()) {
            return BridgeException.notSent("busy",
                    "Another input (phone_" + busyWith + ") is still running on the phone.").toJson(true);
        }
        JournalEntry entry = journalBegin(action, p);
        JSONObject result = null;
        boolean overlayStarted = false;
        boolean usingVirtual = false;
        boolean wasVirtualActive = false;
        boolean provisional = false;
        boolean finishNow = false;
        try {
            busyWith = action;
            if (VirtualDisplayController.get().isManualTakeover() && OVERLAY_ACTIONS.contains(action)) {
                result = BridgeException.notSent("manual_takeover",
                        "User is manually controlling the virtual display right now.").toJson(true);
            } else {
                // Node ids from before this input are no longer added to by a find.
                PhoneAccessibilityService service = PhoneAccessibilityService.instance;
                if (service != null) service.noteInput();
                VirtualDisplayController vd = VirtualDisplayController.get();
                boolean mainOverride = isMainScreenOverride(p);
                BridgeException guardErr = ensureVirtualSessionOrReject(action, p, ax, callerName);
                if (guardErr != null) {
                    result = guardErr.toJson(true);
                } else {
                    wasVirtualActive = vd.isActive();
                    usingVirtual = prepareVirtualForAction(action, true, ax, callerName, p);
                    overlayStarted = !usingVirtual && startOverlay(ax, callerName, action);
                    if (hold != null && overlayStarted) provisional = hold.begin(ticket, leaseTtlMs);
                    long beforeFrameTs = usingVirtual ? vd.lastFrameNanos() : 0L;
                    if (mainOverride && ax != null) ax.beginMainScreenOverride();
                    try {
                        result = executeWithVirtualFreezeRecovery(
                                action, p, deadline, true, usingVirtual, vd, ax, callerName);
                    } catch (BridgeException e) {
                        result = failure(e, p, true);
                    } catch (Throwable t) {
                        // An unexpected failure mid-action says nothing about delivery.
                        Log.e(TAG, "RPC " + action + " failed", t);
                        result = BridgeException.unknown("internal_error", String.valueOf(t)).toJson(true);
                    } finally {
                        if (mainOverride && ax != null) ax.endMainScreenOverride();
                    }
                    boolean allowFinish = !"open_app".equals(action) && !"open_url".equals(action);
                    if (usingVirtual && allowFinish && p.optBoolean("finish", false)
                            && result != null && BridgeException.SENT.equals(result.optString("outcome"))
                            && !result.has("error_code")
                            && vd.isActive()) {
                        finishNow = true;
                        try {
                            result.put("virtual_display_closed", true);
                        } catch (Throwable ignored) {
                        }
                        vd.finishAndRelease();
                    } else if (usingVirtual && "type".equals(action)
                            && result != null && BridgeException.SENT.equals(result.optString("outcome"))
                            && !result.has("error_code")) {
                        // 成功输入后绝不触发拆屏，并清零此前点击积累的连续停滞计数
                        vd.resetStuckCounter();
                    } else if (usingVirtual && result != null && !result.optBoolean("virtual_display_rebuilt", false)
                            && isFreezeTrackedInput(action)
                            && BridgeException.SENT.equals(result.optString("outcome"))
                            && !result.has("error_code")) {
                        boolean changed = didVirtualScreenChange(result, vd, beforeFrameTs);
                        vd.recordInputOutcome(changed);
                        boolean hasActiveWin = ax != null && ax.hasActiveVirtualWindow();
                        if (ShellPolicy.shouldRebuildAfterTrackedInput(
                                vd.isPossiblyFrozen(), hasActiveWin, vd.hasVisibleFrame(), vd.lastFrameAgeMs())
                                && hasRecoverablePackage(vd) && vd.canRebuildNow()) {
                            // 仅在失去活跃窗口或长时间无新鲜帧且超过防抖冷却时才重建，严禁对已送达操作重放点击
                            if (rebuildVirtualDisplayAndRelaunch(vd, ax, callerName, true, "frozen_input")) {
                                try {
                                    result.put("virtual_display_rebuilt", true);
                                    result.put("virtual_display_rebuild_reason", "frozen_input");
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                    if (!finishNow && usingVirtual
                            && (result == null || !BridgeException.SENT.equals(result.optString("outcome")))
                            && !wasVirtualActive) {
                        vd.release();
                    } else if (!finishNow && usingVirtual && ax != null && ax.isScreenOn() && !ax.isLocked()
                            && !ax.isPipShown()) {
                        ax.showPipOverlay();
                        if (vd.hasVisibleFrame()) {
                            vd.pushCachedPreview();
                        }
                    }
                }
            }
        } finally {
            if (hold != null && overlayStarted) {
                if (result != null && BridgeException.SENT.equals(result.optString("outcome"))) {
                    hold.sent(ticket, leaseTtlMs);
                } else if (provisional || result == null || HOLD_CANCELLATIONS.contains(result.optString("error_code"))) {
                    hold.cancel();
                } else {
                    // Keep only the previous timeout, and only while the display is still eligible.
                    hold.checkWindow(null);
                }
            }
            busyWith = "";
            inputLock.unlock();
            if (usingVirtual && !finishNow) VirtualDisplayController.get().endAction();
        }
        if (overlayStarted) finishOverlay(ax, result, leaseTtlMs);
        journalEnd(entry, result);
        return result;
    }

    private boolean prepareVirtualForAction(String action, boolean mutating, PhoneAccessibilityService ax,
                                            String callerName, JSONObject p) {
        if (isMainScreenOverride(p)) return false;
        if (Build.VERSION.SDK_INT < 30 || !OVERLAY_ACTIONS.contains(action)) return false;
        if (!Prefs.virtualDisplayEnabled(ctx)) return false;
        if (!ShellManager.get().ensureReady(ctx, 2000L)) return false;
        if ("global_action".equals(action) && !mutating) return false;
        VirtualDisplayController vd = VirtualDisplayController.get();
        if (!ShellPolicy.shouldUseVirtualDisplay(action, vd.isActive())) return false;
        if (callerName != null && !callerName.trim().isEmpty()) {
            vd.setActiveCallerName(callerName.trim());
        }
        String overrideStep = p != null ? p.optString("_agent_step", "").trim() : "";
        String stepText = !overrideStep.isEmpty()
                ? overrideStep
                : describeStep(action, p, vd.getActivePackage());
        if (!stepText.isEmpty()) {
            vd.setActiveStepText(stepText);
        }
        boolean pipAllowed = ax != null && ax.isScreenOn() && !ax.isLocked();
        if (pipAllowed) {
            vd.setPipAllowed(true);
        }
        if (!vd.ensureDisplay(ctx)) return false;
        vd.beginAction();
        if (Prefs.fastModeEnabled(ctx)) {
            ShellManager.get().holdAnimations();
        }
        if (ax != null) {
            ax.hideOverlay();
            ax.screenHold.cancel();
            if (pipAllowed) {
                vd.setPipAllowed(true);
                ax.showPipOverlay();
                if (vd.hasVisibleFrame()) {
                    vd.pushCachedPreview();
                }
            }
            if (mutating) ax.beginVirtualStep();
        }
        return true;
    }

    /** 将当前动作实时转换为简短安全的灵动岛状态文案（输入正文严格脱敏）。 */
    private String describeStep(String action, JSONObject p, String activePkg) {
        switch (action) {
            case "open_app": {
                String raw = p != null ? p.optString("app", "").trim() : "";
                String label = raw.contains(".") ? resolveAppLabelQuick(raw) : "";
                String appName = PipPhysics.formatDisplayName(label.isEmpty() ? raw : label, "", 8);
                return appName.isEmpty()
                        ? ctx.getString(R.string.pip_step_working)
                        : ctx.getString(R.string.pip_step_open_app, appName);
            }
            case "open_url":
                return ctx.getString(R.string.pip_step_open_url);
            case "click": {
                boolean longClick = p != null && p.optBoolean("long_click", false);
                String target = "";
                if (p != null) {
                    target = PipPhysics.formatDisplayName(p.optString("text", ""), "", 10);
                    if (target.isEmpty()) {
                        target = PipPhysics.formatDisplayName(p.optString("desc", ""), "", 10);
                    }
                }
                if (!target.isEmpty()) {
                    return ctx.getString(
                            longClick ? R.string.pip_step_long_click_target : R.string.pip_step_click_target,
                            target);
                }
                return ctx.getString(longClick ? R.string.pip_step_long_click : R.string.pip_step_click);
            }
            case "type":
                return ctx.getString(p != null && p.optBoolean("submit", false)
                        ? R.string.pip_step_type_submit
                        : R.string.pip_step_type);
            case "scroll": {
                String until = p != null ? PipPhysics.formatDisplayName(p.optString("until_text", ""), "", 10) : "";
                if (!until.isEmpty()) {
                    return ctx.getString(R.string.pip_step_find_target, until);
                }
                String dir = p != null ? p.optString("direction", "down").toLowerCase() : "down";
                if ("up".equals(dir)) return ctx.getString(R.string.pip_step_scroll_up);
                if ("left".equals(dir)) return ctx.getString(R.string.pip_step_scroll_left);
                if ("right".equals(dir)) return ctx.getString(R.string.pip_step_scroll_right);
                return ctx.getString(R.string.pip_step_scroll_down);
            }
            case "read_list":
                return ctx.getString(R.string.pip_step_read_list);
            case "wait":
                return ctx.getString(R.string.pip_step_wait);
            case "get_tree":
            case "find":
            case "screenshot": {
                String appName = resolveAppLabelQuick(activePkg);
                return appName.isEmpty()
                        ? ctx.getString(R.string.pip_step_view)
                        : ctx.getString(R.string.pip_step_view_app, appName);
            }
            case "global_action": {
                String act = p != null ? p.optString("action", "").toLowerCase() : "";
                if ("back".equals(act)) return ctx.getString(R.string.pip_step_back);
                if ("home".equals(act)) return ctx.getString(R.string.pip_step_done);
                if ("wake".equals(act)) return ctx.getString(R.string.pip_step_wake);
                return ctx.getString(R.string.pip_step_working);
            }
            default:
                return ctx.getString(R.string.pip_step_working);
        }
    }

    private String resolveAppLabelQuick(String pkg) {
        if (pkg == null || pkg.isEmpty()
                || "android".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || ctx.getPackageName().equals(pkg)) {
            return "";
        }
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(ai);
            if (cs != null) {
                return PipPhysics.formatDisplayName(cs.toString(), "", 8);
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * Shows the control indicator for an action, unless a protected app is on
     * screen. In that case an indicator still up from an earlier action comes
     * down at once rather than lingering over the protected app until its
     * lease runs out.
     */
    private static boolean startOverlay(PhoneAccessibilityService ax, String callerName, String action) {
        if (ax == null) return false;
        if (ax.sensitiveOnScreen() != null) {
            ax.screenHold.cancel();
            ax.hideOverlay();
            return false;
        }
        ax.overlayActionStart(callerName, action);
        return true;
    }

    private void finishOverlay(PhoneAccessibilityService ax, JSONObject result, long leaseTtlMs) {
        String code = result != null ? result.optString("error_code", "") : "";
        if ("blocked_app".equals(code) || "paused".equals(code) || ax.sensitiveOnScreen() != null) {
            ax.screenHold.cancel();
            ax.hideOverlay();
            return;
        }
        ax.overlayActionEnd(leaseTtlMs);
    }

    private JSONObject failure(BridgeException e, JSONObject p, boolean mutating) {
        JSONObject out = e.toJson(mutating);
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (!p.optBoolean("return_tree", true)) {
            out.remove("screen");
        } else if (e.attachScreen && ax != null && !out.has("screen")) {
            try {
                out.put("screen", ax.captureAfterFailure(p));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static JournalEntry journalBegin(String action, JSONObject p) {
        JournalEntry e = new JournalEntry();
        e.tool = "phone_" + action;
        e.ts = System.currentTimeMillis();
        e.summary = summarize(action, p);
        synchronized (journal) {
            journal.addLast(e);
            while (journal.size() > JOURNAL_SIZE) journal.removeFirst();
        }
        return e;
    }

    private static void journalEnd(JournalEntry e, JSONObject result) {
        synchronized (journal) {
            e.outcome = result.optString("outcome", BridgeException.UNKNOWN);
            e.errorCode = result.has("error_code") ? result.optString("error_code") : null;
            e.tookMs = System.currentTimeMillis() - e.ts;
            String pkg = result.optString("package", "");
            if (!pkg.isEmpty() && !e.summary.contains(pkg)) e.summary += " -> " + pkg;
        }
    }

    private static JSONArray journalJson() throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (journal) {
            for (JournalEntry e : journal) {
                JSONObject o = new JSONObject();
                o.put("tool", e.tool);
                o.put("ts", e.ts);
                o.put("outcome", e.outcome);
                o.put("summary", e.summary);
                if (e.errorCode != null) o.put("error_code", e.errorCode);
                if (e.tookMs >= 0) o.put("took_ms", e.tookMs);
                arr.put(o);
            }
        }
        return arr;
    }

    private static String shorten(String s) {
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    /** What the input was, without its payload: typed text and reply bodies stay out of the journal. */
    private static String summarize(String action, JSONObject p) {
        switch (action) {
            case "click": {
                String how;
                if (p.has("node_id")) how = "node_id=" + p.optInt("node_id");
                else if (p.has("text")) how = "text=\"" + shorten(p.optString("text")) + "\"";
                else if (p.has("res_id")) how = "res_id=" + p.optString("res_id");
                else if (p.has("desc")) how = "desc=\"" + shorten(p.optString("desc")) + "\"";
                else if (p.has("text_regex")) how = "text_regex";
                else if (p.has("class")) how = "class=" + shorten(p.optString("class"));
                else how = "(" + p.optInt("x") + "," + p.optInt("y") + ")"
                        + ("screenshot".equals(p.optString("coord_space")) ? " screenshot px" : " screen px");
                if (p.has("text") && p.has("res_id")) how += " res_id=" + p.optString("res_id");
                if (p.has("within")) how += " within";
                if (p.has("index")) how += " index=" + p.optInt("index");
                return (p.optBoolean("long_click") ? "long-click " : "click ") + how;
            }
            case "type": {
                String s = p.has("text") && !p.isNull("text")
                        ? (p.optBoolean("append") ? "append " : "set ") + p.optString("text").length() + " chars"
                        : "no text";
                if (p.has("node_id")) s += " node_id=" + p.optInt("node_id");
                else if (p.has("target")) s += " target";
                if (p.optBoolean("submit")) s += " +submit";
                return s;
            }
            case "scroll":
                if (p.has("x1")) {
                    return "swipe (" + p.optInt("x1") + "," + p.optInt("y1") + ")->("
                            + p.optInt("x2") + "," + p.optInt("y2") + ")"
                            + ("screenshot".equals(p.optString("coord_space")) ? " screenshot px" : " screen px");
                }
                return p.optString("direction", "down")
                        + (p.has("until_text") ? " until \"" + shorten(p.optString("until_text")) + "\"" : "");
            case "read_list":
                return p.optString("direction", "down")
                        + " max_scrolls=" + p.optInt("max_scrolls", 10)
                        + (p.has("item_res_id") ? " item_res_id=" + shorten(p.optString("item_res_id")) : "");
            case "global_action":
                return p.optString("action");
            case "open_app":
                return p.optString("app");
            case "close_app": {
                String single = p.optString("app", "").trim();
                if (!single.isEmpty()) return single;
                JSONArray apps = p.optJSONArray("apps");
                if (apps != null && apps.length() > 0) return apps.length() + " apps";
                return "all_opened";
            }
            case "open_url": {
                Uri u = Uri.parse(p.optString("url"));
                return String.valueOf(u.getScheme()) + "://" + (u.getHost() == null ? "" : u.getHost());
            }
            case "reply_notification":
                return p.optString("message").length() + " chars"
                        + (p.has("operation_id") ? " op=" + shorten(p.optString("operation_id")) : "");
            default:
                return action;
        }
    }

    /** 单次显式主屏前台覆盖：允许在全局启用后台虚拟屏时，将本次调用（如上车打开导航）直接运行在手机主屏前台。 */
    private static boolean isMainScreenOverride(JSONObject p) {
        return p != null && p.optBoolean("on_main_screen", false);
    }

    private void startActivityOnMainDisplay(Intent intent) {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                Bundle opts = ActivityOptions.makeBasic()
                        .setLaunchDisplayId(Display.DEFAULT_DISPLAY)
                        .toBundle();
                ctx.startActivity(intent, opts);
                return;
            } catch (Throwable ignored) {
                // 部分旧版/定制 ROM 若拒绝 launchDisplayId，回退普通主屏启动
            }
        }
        ctx.startActivity(intent);
    }

    private void releaseVirtualIfConflictingWithMain(VirtualDisplayController vd, String targetPkg) {
        if (vd == null || !vd.isActive()) return;
        String activePkg = vd.getActivePackage();
        // 目标应用（如 singleTask 的高德地图）正挂在虚拟屏里时，先释放虚拟屏防止 Android 把新 Intent 复用回后台虚拟屏
        if (targetPkg == null || targetPkg.isEmpty() || targetPkg.equals(activePkg)) {
            vd.finishAndRelease();
        }
    }

    private JSONObject dispatchInner(String action, JSONObject p, long deadline) throws Exception {
        // Only tsfunnel's consent handler asks for this; it is not an MCP tool.
        if ("pairing_code".equals(action)) {
            return new JSONObject().put("code", Prefs.getPairingCode(ctx));
        }

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;

        if ("status".equals(action)) {
            // 状态查询与无障碍/Shell 阻塞彻底解耦，保证 2 秒内只读返回；异常状态仅异步唤醒恢复
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            BridgeService.refreshPowerAndDataState(ctx);
            boolean accessibilityEnabled = ax != null;
            boolean accessibilitySettingEnabled = ShellManager.isAccessibilitySettingEnabled(ctx);
            boolean shellReady = ShellManager.get().isReady();
            boolean vEnabled = Build.VERSION.SDK_INT >= 30 && Prefs.virtualDisplayEnabled(ctx);
            boolean autoHeal = Prefs.autoHealAccessibilityEnabled(ctx);
            if (!shellReady && vEnabled) {
                ShellManager.get().tryReconnectAsync(ctx);
            } else if (!accessibilityEnabled && (accessibilitySettingEnabled || autoHeal) && shellReady) {
                ShellManager.get().tryHealAccessibilityAsync(ctx, autoHeal);
            }
            boolean notifListenerEnabled = NotificationBridgeService.instance != null;
            boolean batteryOptIgnored = pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            boolean postNotifsGranted = postNotificationsGranted();

            BridgeState st = BridgeState.get();
            JSONObject out = new JSONObject();
            out.put("standalone_on_phone", true);
            out.put("funnel_ready", st.funnelReady);
            out.put("tailscale_online", st.tsOnline);
            out.put("tailscale_key_expired", st.tsKeyExpired);
            if (st.tsKeyExpiryAt > 0L) out.put("tailscale_key_expiry_at", st.tsKeyExpiryAt);
            if (st.tsKeyExpiringSoon) out.put("tailscale_key_expiring_soon", true);
            out.put("network_mode", Prefs.networkMode(ctx));
            out.put("mcp_url", st.mcpUrl);
            out.put("accessibility_enabled", accessibilityEnabled);
            out.put("accessibility_setting_enabled", accessibilitySettingEnabled);
            out.put("accessibility_auto_heal", autoHeal);
            if (!accessibilityEnabled) {
                String healErr = ShellManager.get().getLastAccessibilityHealError();
                if (!healErr.isEmpty()) out.put("accessibility_heal_error", healErr);
            }
            out.put("notification_listener_enabled", notifListenerEnabled);
            out.put("battery_optimization_ignored", batteryOptIgnored);
            out.put("power_save_mode", st.powerSaveMode);
            out.put("background_data_restricted", st.backgroundDataRestricted);
            out.put("post_notifications_granted", postNotifsGranted);
            boolean mainScreenOn = pm != null && pm.isInteractive();
            boolean mainIsLocked = km != null && km.isKeyguardLocked();
            boolean vReady = vEnabled && shellReady;
            boolean vActive = VirtualDisplayController.get().isActive();
            // 真屏与虚拟屏状态彻底拆清：screen_on / is_locked 严格反映物理主屏状态，不再被虚拟屏覆盖
            out.put("screen_on", mainScreenOn);
            out.put("is_locked", mainIsLocked);
            out.put("main_screen_on", mainScreenOn);
            out.put("main_is_locked", mainIsLocked);
            out.put("virtual_display_enabled", vEnabled);
            out.put("virtual_display_ready", vReady);
            out.put("virtual_display_active", vActive);
            out.put("can_operate_while_locked", vReady || vActive);
            if (ax != null) {
                ax.fillStatus(out);
            } else {
                String mainFg = PhoneAccessibilityService.lastPackage;
                String virtualFg = vActive ? VirtualDisplayController.get().getActivePackage() : "";
                out.put("main_foreground_package", mainFg);
                out.put("virtual_foreground_package", virtualFg);
                out.put("foreground_package", (vReady || vActive || vEnabled) ? virtualFg : mainFg);
            }
            boolean guard = Prefs.sensitiveGuardEnabled(ctx);
            out.put("sensitive_guard", guard);
            // Says only that a protected app is up, never what it shows.
            out.put("sensitive_app_active", ax != null
                    ? ax.sensitiveOnScreen() != null
                    : guard && SensitiveApps.isSensitive(PhoneAccessibilityService.lastPackage));
            if (inputLock.isLocked()) out.put("busy_with", "phone_" + busyWith);
            if (vReady || vActive) {
                out.put("execution_mode", "virtual_display");
                out.put("virtual_display_id", vActive ? VirtualDisplayController.get().getDisplayId() : -1);
                if (vActive) {
                    VirtualDisplayController statusVd = VirtualDisplayController.get();
                    out.put("virtual_display_trusted", statusVd.isDisplayTrusted());
                    int stuck = statusVd.getConsecutiveStuckInputs();
                    if (stuck > 0) out.put("virtual_display_stuck_inputs", stuck);
                    int rebuilds = statusVd.getRebuildCount();
                    if (rebuilds > 0) {
                        out.put("virtual_display_rebuild_count", rebuilds);
                        String lastReason = statusVd.getLastRebuildReason();
                        if (!lastReason.isEmpty()) out.put("virtual_display_last_rebuild_reason", lastReason);
                    }
                }
                out.put("shell_helper", ShellManager.get().getMode().wireName);
                out.put("shell_protocol_version", ShellManager.get().getHelperProtocolVersion());
                out.put("shell_helper_outdated", ShellManager.get().isHelperOutdated());
                out.put("fast_mode", Prefs.fastModeEnabled(ctx));
            } else if (vEnabled) {
                ShellManager mgr = ShellManager.get();
                out.put("execution_mode", "main_screen_fallback");
                out.put("shizuku_running", mgr.isShizukuRunning());
                out.put("shizuku_granted", mgr.isShizukuPermissionGranted());
                String err = mgr.getLastError();
                if (err != null && !err.isEmpty()) out.put("shell_last_error", err);
            } else {
                out.put("execution_mode", "main_screen");
            }

            boolean virtualDisplayUnavailable = vEnabled && !shellReady;
            JSONArray issues = collectStatusIssues(
                    accessibilityEnabled, accessibilitySettingEnabled,
                    notifListenerEnabled, batteryOptIgnored, postNotifsGranted, virtualDisplayUnavailable);
            if (issues.length() > 0) out.put("issues", issues);

            out.put("last_actions", journalJson());
            out.put("model", Build.MODEL);
            out.put("android", Build.VERSION.RELEASE);
            out.put("sdk", Build.VERSION.SDK_INT);
            return out;
        }

        if ("list_apps".equals(action)) {
            return listApps(p.optString("query", ""));
        }

        if ("set_execution_mode".equals(action)) {
            return setExecutionMode(p.optString("mode", ""));
        }

        if ("call_status".equals(action)) {
            return me.hyunseob.droidpod.calls.CallManager.get(ctx).rpcStatus();
        }
        if ("call_summaries".equals(action)) {
            return me.hyunseob.droidpod.calls.CallManager.get(ctx).rpcSummaries(p);
        }
        if ("call_dial".equals(action)) {
            return me.hyunseob.droidpod.calls.CallManager.get(ctx).rpcDial(p);
        }
        if ("call_answer".equals(action)) {
            return me.hyunseob.droidpod.calls.CallManager.get(ctx).rpcAnswer(p);
        }
        if ("call_hangup".equals(action)) {
            return me.hyunseob.droidpod.calls.CallManager.get(ctx).rpcHangup(p);
        }
        if ("call_tasks".equals(action)) {
            return me.hyunseob.droidpod.calls.CallManager.get(ctx).rpcTasks(p);
        }

        if ("open_app".equals(action)) {
            return openApp(p);
        }

        if ("close_app".equals(action)) {
            return closeApp(p);
        }

        if ("open_url".equals(action)) {
            return openUrl(p);
        }

        if ("get_notifications".equals(action) || "reply_notification".equals(action)) {
            boolean reply = "reply_notification".equals(action);
            NotificationBridgeService ns = NotificationBridgeService.instance;
            if (ns == null) {
                String msg = "Notification access is not enabled for AgentHand on the phone.";
                throw reply ? BridgeException.notSent("notification_listener_disabled", msg)
                        : BridgeException.failed("notification_listener_disabled", msg);
            }
            if (reply) return ns.reply(p, p.optString(PARAM_CALLER_ID, ""));
            return ns.getNotifications(
                    p.optString("package_filter", ""),
                    p.optInt("limit", 30),
                    p.optBoolean("only_replyable", false));
        }

        if (ax == null) {
            if (ShellManager.isAccessibilitySettingEnabled(ctx)) {
                throw BridgeException.notSent("accessibility_not_bound",
                        "AgentHand's accessibility toggle is ON in Android Settings, but Android did not bind the service (auto-rebind did not recover). Toggle AgentHand OFF and back ON under Settings > Accessibility.");
            }
            throw BridgeException.notSent("accessibility_disabled",
                    "The AgentHand accessibility service is not enabled on the phone.");
        }

        // Reading the tree of DroidPod's own screen is allowed (the pairing code
        // is redacted); capturing its pixels or operating it is not.
        boolean readsTree = "get_tree".equals(action) || "wait".equals(action) || "find".equals(action);
        if (readsTree || SCREEN_INPUTS.contains(action)) {
            ax.guardScreen(!readsTree);
        }

        if ("get_tree".equals(action)) {
            return ax.getTree(p);
        }
        if ("find".equals(action)) {
            return ax.find(p);
        }
        if ("screenshot".equals(action)) {
            ax.guardPixels();
            return ax.takeScreenshotBase64(p);
        }
        if ("wait".equals(action)) {
            return ax.waitFor(p, deadline);
        }
        if ("click".equals(action)) {
            return ax.click(p);
        }
        if ("type".equals(action)) {
            return ax.typeText(p, deadline);
        }
        if ("scroll".equals(action)) {
            return ax.scroll(p, deadline);
        }
        if ("global_action".equals(action)) {
            return ax.performGlobal(p);
        }
        if ("read_list".equals(action)) {
            return ax.readList(p, deadline);
        }

        throw BridgeException.notSent("unknown_action", "Unknown action: " + action);
    }

    private JSONObject listApps(String query) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(mainIntent, 0);
        String q = query == null ? "" : query.trim().toLowerCase();
        JSONArray arr = new JSONArray();
        for (ResolveInfo ri : apps) {
            String label = ri.loadLabel(pm).toString();
            String pkg = ri.activityInfo.packageName;
            if (!q.isEmpty() && !label.toLowerCase().contains(q) && !pkg.toLowerCase().contains(q)) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("name", label);
            item.put("package", pkg);
            arr.put(item);
        }
        JSONObject out = new JSONObject();
        out.put("count", arr.length());
        out.put("apps", arr);
        return out;
    }

    /** Launching into a dark or locked screen does nothing an agent could use. */
    private void requireUsableScreen() throws BridgeException {
        if (!PhoneAccessibilityService.wakeScreen(ctx)) {
            throw BridgeException.notSent("wake_failed",
                    "The screen is off and this device does not let a background service wake it.");
        }
        KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            throw BridgeException.notSent("device_locked", "The phone is locked.");
        }
    }

    /** Resolves a package name or display name to one launchable package, never guessing between several. */
    private String resolveApp(String appQuery) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        String query = appQuery.trim();
        if (pm.getLaunchIntentForPackage(query) != null) return query;

        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        String q = query.toLowerCase();
        Map<String, String> exact = new LinkedHashMap<>();
        Map<String, String> partial = new LinkedHashMap<>();
        for (ResolveInfo ri : pm.queryIntentActivities(mainIntent, 0)) {
            String label = ri.loadLabel(pm).toString();
            String pkg = ri.activityInfo.packageName;
            String l = label.toLowerCase();
            String k = pkg.toLowerCase();
            if (l.equals(q) || k.equals(q)) exact.put(pkg, label);
            else if (l.contains(q) || k.contains(q)) partial.put(pkg, label);
        }
        Map<String, String> pool = !exact.isEmpty() ? exact : partial;
        if (pool.isEmpty()) {
            throw BridgeException.notSent("app_not_found", "No launchable app matches \"" + appQuery + "\".");
        }
        if (pool.size() > 1) {
            JSONArray candidates = new JSONArray();
            for (Map.Entry<String, String> e : pool.entrySet()) {
                if (candidates.length() >= 8) break;
                candidates.put(new JSONObject().put("name", e.getValue()).put("package", e.getKey()));
            }
            throw BridgeException.notSent("ambiguous_app", pool.size() + " apps match \"" + appQuery + "\".")
                    .put("candidates", candidates);
        }
        return pool.keySet().iterator().next();
    }

    private JSONObject openApp(JSONObject p) throws Exception {
        String appQuery = p.optString("app", "");
        if (appQuery.trim().isEmpty()) throw BridgeException.notSent("invalid_args", "app is required.");
        boolean guard = Prefs.sensitiveGuardEnabled(ctx);
        // Checked on the request as well, so a protected package is refused
        // the same way whether or not it is installed.
        if (guard && SensitiveApps.isSensitive(appQuery.trim())) {
            throw BridgeException.blockedApp(appQuery.trim());
        }
        String targetPkg = resolveApp(appQuery);
        if (guard && SensitiveApps.isSensitive(targetPkg)) {
            throw BridgeException.blockedApp(targetPkg);
        }
        Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(targetPkg);
        if (launch == null) {
            throw BridgeException.notSent("app_not_found", "No launchable app matches \"" + appQuery + "\".");
        }

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        VirtualDisplayController vd = VirtualDisplayController.get();
        boolean mainOverride = isMainScreenOverride(p);
        if (!mainOverride && vd.isActive()) {
            return openAppOnVirtualDisplay(p, targetPkg, ax, vd);
        }

        if (mainOverride) {
            releaseVirtualIfConflictingWithMain(vd, targetPkg);
        } else {
            requireMainScreenFallbackAllowed();
        }
        requireUsableScreen();
        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            if (mainOverride) {
                startActivityOnMainDisplay(launch);
            } else {
                ctx.startActivity(launch);
            }
        } catch (RuntimeException e) {
            throw BridgeException.notSent("launch_failed", String.valueOf(e.getMessage()));
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("package", targetPkg);
        if (mainOverride) {
            out.put("display", "main_screen");
        }
        if (ax != null) {
            // startActivity only queues the launch; say whether the app really came up.
            out.put("launched", ax.waitForForeground(targetPkg, 4000));
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p);
        }
        return out;
    }

    @FunctionalInterface
    private interface VirtualLaunchCall {
        int launch(ShellBridge bridge, int displayId) throws Exception;
    }

    /** 在虚拟屏启动应用或链接时，若遇助手重连导致的无效旧屏错误，自动重建虚拟屏并重试一次。 */
    private int launchInVirtualWithRetry(VirtualDisplayController vd, PhoneAccessibilityService ax,
                                         VirtualLaunchCall call) {
        ShellBridge bridge = ShellManager.get().bridge();
        int displayId = vd.getDisplayId();
        int code = ShellBridge.START_ERROR;
        if (bridge != null && displayId > 0) {
            try {
                bridge.watchMainScreen(2500);
                code = call.launch(bridge, displayId);
            } catch (Throwable ignored) {
                code = ShellBridge.START_ERROR;
            }
        }
        if (code != ShellBridge.START_ERROR) return code;

        vd.release();
        if (!vd.ensureDisplay(ctx)) return ShellBridge.START_ERROR;
        vd.beginAction();
        if (ax != null && ax.isScreenOn() && !ax.isLocked()) {
            vd.setPipAllowed(true);
        }
        bridge = ShellManager.get().bridge();
        displayId = vd.getDisplayId();
        if (bridge == null || displayId <= 0) return ShellBridge.START_ERROR;
        try {
            bridge.watchMainScreen(2500);
            return call.launch(bridge, displayId);
        } catch (Throwable ignored) {
            return ShellBridge.START_ERROR;
        }
    }

    private JSONObject openAppOnVirtualDisplay(JSONObject p, String targetPkg,
                                               PhoneAccessibilityService ax, VirtualDisplayController vd) throws Exception {
        if (ShellManager.get().bridge() == null || vd.getDisplayId() <= 0) {
            throw BridgeException.notSent("launch_failed", "Virtual display shell helper is unavailable.");
        }
        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        long watchSince = SystemClock.uptimeMillis();
        int code = launchInVirtualWithRetry(vd, ax, (bridge, did) -> bridge.startApp(did, targetPkg));
        if (code == ShellBridge.START_IN_USE_ON_MAIN) {
            throw BridgeException.notSent("app_in_use_on_main",
                    targetPkg + " is currently open on your main screen.");
        }
        if (code == ShellBridge.START_NOT_FOUND) {
            throw BridgeException.notSent("app_not_found", "No launchable app matches \"" + targetPkg + "\".");
        }
        if (code != ShellBridge.START_OK) {
            throw BridgeException.notSent("launch_failed", "Shell helper could not start " + targetPkg + ".");
        }
        ShellBridge bridge = ShellManager.get().bridge();
        int displayId = vd.getDisplayId();
        vd.setActivePackage(targetPkg);
        String appName = resolveAppLabelQuick(targetPkg);
        if (!appName.isEmpty()) {
            vd.setActiveStepText(ctx.getString(R.string.pip_step_open_app, appName));
        }
        if (ax != null) ax.refreshPipOverlay();
        vd.muteForAgentIfAllowed(targetPkg);
        if (bridge != null && displayId > 0) {
            pullBackMainArrivals(bridge, displayId, watchSince);
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("package", targetPkg);
        if (ax != null) {
            boolean ok = ax.waitForForeground(targetPkg, 3500);
            if (bridge != null && displayId > 0) pullBackMainArrivals(bridge, displayId, watchSince);
            boolean launched = ok || ax.waitForVirtualWindowReady(targetPkg, 1500L);
            out.put("launched", launched);
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p, launched ? 300L : 600L);
        }
        return out;
    }

    private static void pullBackMainArrivals(ShellBridge bridge, int displayId, long sinceUptimeMs) {
        try {
            int[] arrivals = bridge.mainArrivals(sinceUptimeMs);
            if (arrivals == null) return;
            for (int taskId : arrivals) {
                if (taskId > 0) bridge.moveTask(taskId, displayId);
            }
        } catch (Throwable ignored) {
        }
    }

    private JSONObject openUrl(JSONObject p) throws Exception {
        String url = p.optString("url", "").trim();
        if (url.isEmpty()) throw BridgeException.notSent("invalid_args", "url is required.");
        // Uri.parse, never Intent.parseUri: an intent: URL could name any
        // component and carry arbitrary extras.
        Uri uri = Uri.parse(url).normalizeScheme();
        String scheme = uri.getScheme();
        if (scheme == null || scheme.isEmpty()) {
            throw BridgeException.notSent("invalid_url", "The URL needs a scheme, such as https://.");
        }
        if (BLOCKED_SCHEMES.contains(scheme)) {
            throw BridgeException.notSent("blocked_scheme", "The " + scheme + ": scheme is never opened.");
        }
        boolean web = "http".equals(scheme) || "https".equals(scheme);
        if (web && (uri.getHost() == null || uri.getHost().isEmpty())) {
            throw BridgeException.notSent("invalid_url", "The URL has no host.");
        }
        if (!web && !p.optBoolean("allow_deep_link", false)) {
            throw BridgeException.notSent("deep_link_not_allowed",
                    "Only http and https open by default; " + scheme + ": needs allow_deep_link.");
        }
        // DroidPod's own pages act for the phone's owner; an agent never opens
        // them on the phone itself (see SafeUrls.isOwnHost). tsfunnel refuses
        // these too; this is the second layer.
        String ownUrl = BridgeState.get().mcpUrl;
        if (SafeUrls.isOwnHost(url, ownUrl)
                || (uri.getHost() != null && SafeUrls.isOwnHost("https://" + uri.getHost(), ownUrl))) {
            throw BridgeException.guarded("protected_ui",
                    "AgentHand's own pages cannot be opened on the phone by an agent.");
        }
        Intent view = new Intent(Intent.ACTION_VIEW, uri);
        view.addCategory(Intent.CATEGORY_BROWSABLE);
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ResolveInfo handler = ctx.getPackageManager().resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY);
        // 部分地图等 App 深链（如 androidamap://keywordNavi）未声明 CATEGORY_BROWSABLE，仅对 allow_deep_link=true 非 http(s) 回退匹配 DEFAULT
        if (!web && handler == null) {
            view.removeCategory(Intent.CATEGORY_BROWSABLE);
            handler = ctx.getPackageManager().resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY);
        }
        if (Prefs.sensitiveGuardEnabled(ctx)) {
            // A link can be a side door into a protected app.
            if (handler != null && handler.activityInfo != null
                    && SensitiveApps.isSensitive(handler.activityInfo.packageName)) {
                throw BridgeException.blockedApp(handler.activityInfo.packageName);
            }
        }
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        VirtualDisplayController vd = VirtualDisplayController.get();
        boolean mainOverride = isMainScreenOverride(p);
        if (!mainOverride && vd.isActive()) {
            if (ShellManager.get().bridge() == null || vd.getDisplayId() <= 0) {
                throw BridgeException.notSent("launch_failed", "Virtual display shell helper is unavailable.");
            }
            PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
            long watchSince = SystemClock.uptimeMillis();
            final String targetUri = uri.toString();
            int code = launchInVirtualWithRetry(vd, ax, (bridge, did) -> bridge.startView(did, targetUri, null));
            if (code == ShellBridge.START_IN_USE_ON_MAIN) {
                throw BridgeException.notSent("app_in_use_on_main",
                        "The handler app is currently open on your main screen.");
            }
            if (code == ShellBridge.START_UNRESOLVED) {
                throw BridgeException.notSent("no_handler", "No app on the phone opens " + scheme + ": links.");
            }
            if (code != ShellBridge.START_OK) {
                throw BridgeException.notSent("launch_failed", "Shell helper could not open URL.");
            }
            ShellBridge bridge = ShellManager.get().bridge();
            int displayId = vd.getDisplayId();
            if (bridge != null && displayId > 0) {
                pullBackMainArrivals(bridge, displayId, watchSince);
            }
            JSONObject out = new JSONObject();
            out.put("outcome", BridgeException.SENT);
            if (ax != null) {
                boolean changed = ax.waitForChange(before, 2500);
                if (bridge != null && displayId > 0) pullBackMainArrivals(bridge, displayId, watchSince);
                String fg = ax.foregroundPackage();
                if (!fg.isEmpty()) {
                    vd.recordSessionOpenedPackage(fg);
                    vd.muteForAgentIfAllowed(fg);
                }
                ax.finishAction(out, before, SystemClock.uptimeMillis(), p, changed ? 300L : 600L);
            }
            return out;
        }

        if (mainOverride) {
            String handlerPkg = (handler != null && handler.activityInfo != null) ? handler.activityInfo.packageName : "";
            releaseVirtualIfConflictingWithMain(vd, handlerPkg);
        } else {
            requireMainScreenFallbackAllowed();
        }
        requireUsableScreen();

        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        try {
            if (mainOverride) {
                startActivityOnMainDisplay(view);
            } else {
                ctx.startActivity(view);
            }
        } catch (ActivityNotFoundException e) {
            throw BridgeException.notSent("no_handler", "No app on the phone opens " + scheme + ": links.");
        } catch (RuntimeException e) {
            throw BridgeException.notSent("launch_failed", String.valueOf(e.getMessage()));
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        if (mainOverride) {
            out.put("display", "main_screen");
        }
        if (ax != null) {
            ax.waitForChange(before, 2500);
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p);
        }
        return out;
    }

    private String resolveDefaultLauncherPackage() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = ctx.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null && ri.activityInfo.packageName != null) {
                return ri.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private boolean isPersistentSystemApp(String pkg) {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return (ai.flags & ApplicationInfo.FLAG_PERSISTENT) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String resolveCloseTarget(String appQuery) throws Exception {
        String query = appQuery.trim();
        if (query.contains(".")) {
            try {
                ctx.getPackageManager().getApplicationInfo(query, 0);
                return query;
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        return resolveApp(query);
    }

    private boolean isInUseOnMainForClose(ShellBridge bridge, PhoneAccessibilityService ax, String pkg) {
        try {
            if (bridge != null && bridge.visibleOnMainScreen(pkg)) return true;
        } catch (Throwable ignored) {
        }
        if (ax != null && ax.isScreenOn()) {
            String mainFg = ax.mainForegroundPackage();
            if (pkg.equals(mainFg)) return true;
        }
        return false;
    }

    private int forceStopWithRetry(String pkg) {
        ShellBridge bridge = ShellManager.get().bridge();
        if (bridge == null) return ShellBridge.CLOSE_ERROR;
        int code;
        try {
            code = bridge.forceStopApp(pkg);
        } catch (Throwable t) {
            Log.w(TAG, "forceStopApp RPC failed for " + pkg, t);
            return ShellBridge.CLOSE_ERROR;
        }
        if (code == ShellBridge.CLOSE_UNKNOWN_OR_OLD_HELPER) {
            // 升级后旧版 Shizuku UserService 不认识新事务号，自动强解绑重连并重试一次
            ShellManager.get().rebindShizukuUserServiceIfNeeded(ctx);
            if (!ShellManager.get().ensureReady(ctx, 2500L)) {
                return ShellBridge.CLOSE_ERROR;
            }
            ShellBridge rebound = ShellManager.get().bridge();
            if (rebound == null) return ShellBridge.CLOSE_ERROR;
            try {
                code = rebound.forceStopApp(pkg);
            } catch (Throwable t) {
                Log.w(TAG, "forceStopApp retry failed for " + pkg, t);
                return ShellBridge.CLOSE_ERROR;
            }
        }
        return code;
    }

    private JSONObject closeApp(JSONObject p) throws Exception {
        String singleApp = p.optString("app", "").trim();
        JSONArray appsArr = p.optJSONArray("apps");
        if (appsArr != null && appsArr.length() > 20) {
            throw BridgeException.notSent("invalid_args", "apps supports at most 20 items.");
        }
        boolean explicitAllOpened = p.optBoolean("all_opened", false);
        Boolean explicitCloseVd = (p.has("close_virtual_display") && !p.isNull("close_virtual_display"))
                ? Boolean.valueOf(p.optBoolean("close_virtual_display"))
                : null;
        boolean hasAppsList = appsArr != null && appsArr.length() > 0;
        boolean useAllOpened = explicitAllOpened || (singleApp.isEmpty() && !hasAppsList);
        boolean singleStrictMode = !singleApp.isEmpty() && !hasAppsList && !explicitAllOpened;

        if (!ShellManager.get().ensureReady(ctx, 2000L) || ShellManager.get().bridge() == null) {
            throw BridgeException.notSent("shell_required",
                    "Closing background apps requires the Shizuku/Shell helper to be connected.");
        }
        ShellBridge bridge = ShellManager.get().bridge();
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        VirtualDisplayController vd = VirtualDisplayController.get();
        String selfPkg = ctx.getPackageName();
        String launcherPkg = resolveDefaultLauncherPackage();
        boolean guard = Prefs.sensitiveGuardEnabled(ctx);

        Set<String> targets = new LinkedHashSet<>();
        JSONArray skipped = new JSONArray();

        if (singleStrictMode) {
            if (guard && SensitiveApps.isSensitive(singleApp)) {
                throw BridgeException.blockedApp(singleApp);
            }
            String targetPkg = resolveCloseTarget(singleApp);
            if (guard && SensitiveApps.isSensitive(targetPkg)) {
                throw BridgeException.blockedApp(targetPkg);
            }
            if (ShellPolicy.isProtectedFromForceStop(targetPkg, selfPkg, launcherPkg)
                    || isPersistentSystemApp(targetPkg)) {
                throw BridgeException.notSent("protected_app",
                        targetPkg + " is a protected system, launcher, or AgentHand app and cannot be force-stopped.");
            }
            if (isInUseOnMainForClose(bridge, ax, targetPkg)) {
                throw BridgeException.notSent("app_in_use_on_main",
                        targetPkg + " is currently open on your main screen.");
            }
            targets.add(targetPkg);
        } else {
            List<String> queries = new ArrayList<>();
            if (!singleApp.isEmpty()) queries.add(singleApp);
            if (hasAppsList) {
                for (int i = 0; i < appsArr.length(); i++) {
                    String q = appsArr.optString(i, "").trim();
                    if (!q.isEmpty()) queries.add(q);
                }
            }
            for (String q : queries) {
                if (guard && SensitiveApps.isSensitive(q)) {
                    skipped.put(new JSONObject().put("package", q).put("reason", "blocked_app"));
                    continue;
                }
                String resolved;
                try {
                    resolved = resolveCloseTarget(q);
                } catch (BridgeException e) {
                    skipped.put(new JSONObject().put("package", q).put("reason", e.code));
                    continue;
                }
                if (guard && SensitiveApps.isSensitive(resolved)) {
                    skipped.put(new JSONObject().put("package", resolved).put("reason", "blocked_app"));
                    continue;
                }
                if (ShellPolicy.isProtectedFromForceStop(resolved, selfPkg, launcherPkg)
                        || isPersistentSystemApp(resolved)) {
                    skipped.put(new JSONObject().put("package", resolved).put("reason", "protected_app"));
                    continue;
                }
                if (isInUseOnMainForClose(bridge, ax, resolved)) {
                    skipped.put(new JSONObject().put("package", resolved).put("reason", "app_in_use_on_main"));
                    continue;
                }
                targets.add(resolved);
            }
            if (useAllOpened) {
                Set<String> opened = new LinkedHashSet<>(vd.getRecentSessionOpenedPackages());
                if (vd.isActive()) {
                    String activePkg = vd.getActivePackage();
                    if (activePkg != null && !activePkg.trim().isEmpty()) {
                        opened.add(activePkg.trim());
                    }
                }
                for (String pkg : opened) {
                    if (targets.contains(pkg)) continue;
                    if (guard && SensitiveApps.isSensitive(pkg)) {
                        skipped.put(new JSONObject().put("package", pkg).put("reason", "blocked_app"));
                        continue;
                    }
                    if (ShellPolicy.isProtectedFromForceStop(pkg, selfPkg, launcherPkg)
                            || isPersistentSystemApp(pkg)) {
                        skipped.put(new JSONObject().put("package", pkg).put("reason", "protected_app"));
                        continue;
                    }
                    if (isInUseOnMainForClose(bridge, ax, pkg)) {
                        skipped.put(new JSONObject().put("package", pkg).put("reason", "app_in_use_on_main"));
                        continue;
                    }
                    targets.add(pkg);
                }
            }
        }

        boolean wasVdActive = vd.isActive();
        String activeVdPkg = vd.getActivePackage();
        if (targets.isEmpty() && useAllOpened) {
            boolean closeVd = ShellPolicy.shouldAutoCloseVirtualDisplay(
                    wasVdActive, activeVdPkg, targets, true, explicitCloseVd);
            if (closeVd) {
                vd.finishAndRelease();
            }
            JSONObject out = new JSONObject();
            out.put("outcome", BridgeException.SENT);
            out.put("closed", new JSONArray());
            out.put("count", 0);
            if (skipped.length() > 0) out.put("skipped", skipped);
            if (closeVd) out.put("virtual_display_closed", true);
            out.put("note", "No eligible background apps to close.");
            return out;
        }

        boolean closeVd = ShellPolicy.shouldAutoCloseVirtualDisplay(
                wasVdActive, activeVdPkg, targets, useAllOpened, explicitCloseVd);
        if (closeVd) {
            vd.finishAndRelease();
        }

        JSONArray closed = new JSONArray();
        for (String pkg : targets) {
            int code = forceStopWithRetry(pkg);
            if (code == ShellBridge.CLOSE_OK) {
                closed.put(pkg);
                vd.markPackageClosed(pkg);
            } else if (singleStrictMode) {
                if (code == ShellBridge.CLOSE_IN_USE_ON_MAIN) {
                    throw BridgeException.notSent("app_in_use_on_main",
                            pkg + " is currently open on your main screen.");
                }
                if (code == ShellBridge.CLOSE_PROTECTED) {
                    throw BridgeException.notSent("protected_app",
                            pkg + " is protected and cannot be force-stopped.");
                }
                throw BridgeException.notSent("close_failed", "Shell helper could not force-stop " + pkg + ".");
            } else {
                String reason = code == ShellBridge.CLOSE_IN_USE_ON_MAIN ? "app_in_use_on_main"
                        : code == ShellBridge.CLOSE_PROTECTED ? "protected_app"
                        : "close_failed";
                skipped.put(new JSONObject().put("package", pkg).put("reason", reason));
            }
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("closed", closed);
        out.put("count", closed.length());
        if (singleStrictMode && closed.length() == 1) {
            out.put("package", closed.getString(0));
        }
        if (skipped.length() > 0) {
            out.put("skipped", skipped);
        }
        if (closeVd) {
            out.put("virtual_display_closed", true);
        }
        return out;
    }

    private void requireMainScreenFallbackAllowed() throws BridgeException {
        if (Build.VERSION.SDK_INT >= 30
                && Prefs.virtualDisplayEnabled(ctx)
                && ShellManager.get().hasEverBeenConfigured(ctx)) {
            throw BridgeException.notSent("virtual_display_unavailable",
                    "Background virtual display is enabled, but the shell helper is not connected. "
                            + "Open AgentHand to reconnect Shizuku, or turn off Background Virtual Display in Settings.");
        }
    }

    private boolean postNotificationsGranted() {
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private JSONObject setExecutionMode(String rawMode) throws Exception {
        String mode = rawMode == null ? "" : rawMode.trim();
        if (!"virtual_display".equals(mode) && !"main_screen".equals(mode)) {
            throw BridgeException.notSent("invalid_args", "mode must be \"virtual_display\" or \"main_screen\".");
        }
        if ("virtual_display".equals(mode) && Build.VERSION.SDK_INT < 30) {
            throw BridgeException.notSent("unsupported", "Background virtual display requires Android 11+ (SDK 30+).");
        }
        boolean enableVirtual = "virtual_display".equals(mode);
        Prefs.setVirtualDisplayEnabled(ctx, enableVirtual);
        if (!enableVirtual) {
            VirtualDisplayController.get().release();
            return new JSONObject()
                    .put("outcome", BridgeException.SENT)
                    .put("execution_mode", "main_screen")
                    .put("virtual_display_enabled", false)
                    .put("virtual_display_ready", false);
        }
        boolean ready = ShellManager.get().ensureReady(ctx, 1500L);
        return new JSONObject()
                .put("outcome", BridgeException.SENT)
                .put("execution_mode", ready ? "virtual_display" : "main_screen_fallback")
                .put("virtual_display_enabled", true)
                .put("virtual_display_ready", ready);
    }

    private static JSONArray collectStatusIssues(
            boolean accessibilityEnabled,
            boolean accessibilitySettingEnabled,
            boolean notifListenerEnabled,
            boolean batteryOptIgnored,
            boolean postNotifsGranted,
            boolean virtualDisplayUnavailable) throws Exception {
        JSONArray issues = new JSONArray();
        for (StatusIssues.Issue issue : StatusIssues.collect(
                BridgeState.get(), accessibilityEnabled, accessibilitySettingEnabled,
                notifListenerEnabled, batteryOptIgnored, postNotifsGranted, virtualDisplayUnavailable,
                System.currentTimeMillis() / 1000L)) {
            issues.put(new JSONObject().put("code", issue.code).put("user_action", issue.userAction));
        }
        return issues;
    }

    private boolean isFreezeTrackedInput(String action) {
        return "click".equals(action) || "scroll".equals(action);
    }

    private boolean hasRecoverablePackage(VirtualDisplayController vd) {
        return vd != null && !vd.getRecoverablePackage().isEmpty();
    }

    /**
     * 虚拟屏强隔离守卫：当用户已配置启用后台虚拟屏且动作需要操作现有界面时（非 open_app/open_url），
     * 若虚拟屏尚未建立或刚掉线，先尝试基于记忆自动重建恢复；绝不允许静默滑落到真主屏操作/截屏抖音小红书。
     */
    private BridgeException ensureVirtualSessionOrReject(
            String action, JSONObject p, PhoneAccessibilityService ax, String callerName) {
        if (isMainScreenOverride(p)) return null;
        if (Build.VERSION.SDK_INT < 30 || !OVERLAY_ACTIONS.contains(action)) return null;
        if ("open_app".equals(action) || "open_url".equals(action)) return null;
        if ("global_action".equals(action)) {
            String ga = p != null ? p.optString("action", "").toLowerCase() : "";
            if ("home".equals(ga) || "wake".equals(ga)) return null;
        }
        if (!Prefs.virtualDisplayEnabled(ctx) || !ShellManager.get().hasEverBeenConfigured(ctx)) {
            return null;
        }
        VirtualDisplayController vd = VirtualDisplayController.get();
        if (vd.isActive()) return null;
        if (!ShellManager.get().ensureReady(ctx, 1500L)) {
            return BridgeException.notSent("virtual_display_unavailable",
                    "Background virtual display is enabled, but the shell helper is disconnected. "
                            + "Open Shizuku/AgentHand to reconnect, or switch execution mode to main_screen.");
        }
        if (hasRecoverablePackage(vd) && rebuildVirtualDisplayAndRelaunch(vd, ax, callerName, false, "session_inactive") && vd.isActive()) {
            return null;
        }
        return BridgeException.notSent("virtual_display_not_active",
                "Virtual display mode is enabled, but no virtual display session is active. "
                        + "Call phone_open_app to start an app on the virtual display, or switch execution mode to main_screen.");
    }

    private boolean didVirtualScreenChange(JSONObject result, VirtualDisplayController vd, long beforeFrameTs) {
        if (result != null) {
            if (result.optBoolean("window_changed", false)
                    || result.optBoolean("app_changed", false)
                    || result.optBoolean("value_matches", false)
                    || result.optBoolean("submit_sent", false)) {
                return true;
            }
            JSONObject screen = result.optJSONObject("screen");
            if (screen != null && !screen.optBoolean("unchanged", false)) {
                return true;
            }
        }
        // SurfaceFlinger 已向虚拟屏推送全新非黑帧即证明渲染管线活着，不再因 8x8 稀疏采样漏掉局部变化而误判冻结
        return vd.lastFrameNanos() != beforeFrameTs && vd.hasVisibleFrame();
    }

    /**
     * 在虚拟屏场景遇到 no_active_window / screenshot_failed / 渲染冻结时，
     * 优先在现有 displayId 原地等待并尝试唤醒恢复（保留应用页面状态），仅在确实冻结且冷却已过时才重建虚拟屏。
     */
    private JSONObject executeWithVirtualFreezeRecovery(
            String action, JSONObject p, long deadline, boolean mutating,
            boolean usingVirtual, VirtualDisplayController vd,
            PhoneAccessibilityService ax, String callerName) throws Exception {
        if (!usingVirtual) {
            return dispatchInner(action, p, deadline);
        }
        boolean allowRetry = !mutating || "read_list".equals(action);
        String pkg = vd.getRecoverablePackage();
        try {
            JSONObject res = dispatchInner(action, p, deadline);
            if (shouldRebuildAfterResult(action, res, vd)) {
                if (isNoActiveWindowResult(action, res) && tryRecoverInPlaceOnVirtualDisplay(vd, ax, pkg)) {
                    return dispatchInner(action, p, deadline);
                }
                String reason = "screenshot".equals(action) ? "screenshot_frozen" : "no_active_window_result";
                if (hasRecoverablePackage(vd) && vd.canRebuildNow()
                        && rebuildVirtualDisplayAndRelaunch(vd, ax, callerName, true, reason)) {
                    JSONObject retried = dispatchInner(action, p, deadline);
                    if (retried != null) {
                        retried.put("virtual_display_rebuilt", true);
                        retried.put("virtual_display_rebuild_reason", reason);
                    }
                    return retried;
                }
            }
            return res;
        } catch (BridgeException e) {
            boolean recoverable = "no_active_window".equals(e.code)
                    || "screenshot_failed".equals(e.code);
            boolean safeNotSent = allowRetry
                    || BridgeException.NOT_SENT.equals(e.outcome);
            if (recoverable && safeNotSent) {
                if ("no_active_window".equals(e.code) && tryRecoverInPlaceOnVirtualDisplay(vd, ax, pkg)) {
                    return dispatchInner(action, p, deadline);
                }
                String reason = "bridge_error:" + e.code;
                if (hasRecoverablePackage(vd) && vd.canRebuildNow()
                        && rebuildVirtualDisplayAndRelaunch(vd, ax, callerName, true, reason)) {
                    JSONObject retried = dispatchInner(action, p, deadline);
                    if (retried != null) {
                        retried.put("virtual_display_rebuilt", true);
                        retried.put("virtual_display_rebuild_reason", reason);
                    }
                    return retried;
                }
            }
            throw e;
        }
    }

    private static boolean isNoActiveWindowResult(String action, JSONObject res) {
        if (res == null || !"get_tree".equals(action)) return false;
        JSONObject screen = res.optJSONObject("screen");
        return screen != null && "no_active_window".equals(screen.optString("error"));
    }

    /**
     * 先在原虚拟屏原地唤醒并等待窗口稳定，若仍为空窗再尝试在原 displayId 上拉起目标应用，
     * 尽量保持 displayId 与应用页面堆栈不被销毁。
     */
    private boolean tryRecoverInPlaceOnVirtualDisplay(VirtualDisplayController vd,
                                                      PhoneAccessibilityService ax,
                                                      String pkg) {
        int existingDid = vd.getDisplayId();
        ShellBridge bridge = ShellManager.get().bridge();
        if (existingDid > 0 && bridge != null) {
            try {
                bridge.wakeDisplay(existingDid);
            } catch (Throwable ignored) { }
        }
        if (ax != null && ax.waitForVirtualWindowReady(pkg, 2200L)) {
            return true;
        }
        if (existingDid <= 0 || !ShellPolicy.isRecoverableAppPackage(pkg, ctx.getPackageName())) {
            return false;
        }
        if (bridge == null) return false;
        try {
            long watchSince = SystemClock.uptimeMillis();
            bridge.watchMainScreen(2000);
            int code = bridge.startApp(existingDid, pkg);
            if (code == ShellBridge.START_OK) {
                vd.setActivePackage(pkg);
                pullBackMainArrivals(bridge, existingDid, watchSince);
                if (ax != null && ax.waitForVirtualWindowReady(pkg, 2500L)) {
                    ax.refreshPipOverlay();
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "In-place virtual display recovery failed on display " + existingDid, t);
        }
        return false;
    }

    private boolean shouldRebuildAfterResult(String action, JSONObject res, VirtualDisplayController vd) {
        return isNoActiveWindowResult(action, res);
    }

    /**
     * 释放并重建虚拟屏，恢复目标应用到前台并拉回误落入主屏的任务。
     * @param keepActionRef true 表示外层已持有或接管 beginAction 计数；false 表示仅建屏等待后续 prepareVirtualForAction 计数。
     */
    private boolean rebuildVirtualDisplayAndRelaunch(VirtualDisplayController vd,
                                                     PhoneAccessibilityService ax,
                                                     String callerName,
                                                     boolean keepActionRef,
                                                     String reason) {
        vd.markRebuiltNow(reason);
        String pkg = vd.getRecoverablePackage();
        Log.w(TAG, "Rebuilding frozen virtual display (" + reason + ") and relaunching pkg=" + pkg);
        vd.release();
        if (callerName != null && !callerName.trim().isEmpty()) {
            vd.setActiveCallerName(callerName.trim());
        }
        boolean pipAllowed = ax != null && ax.isScreenOn() && !ax.isLocked();
        if (pipAllowed) vd.setPipAllowed(true);
        if (!vd.ensureDisplay(ctx)) return false;
        if (keepActionRef) {
            vd.beginAction();
        }
        if (Prefs.fastModeEnabled(ctx)) {
            ShellManager.get().holdAnimations();
        }
        if (pipAllowed && ax != null) {
            vd.setPipAllowed(true);
            ax.showPipOverlay();
        }
        if (ShellPolicy.isRecoverableAppPackage(pkg, ctx.getPackageName())) {
            ShellBridge bridge = ShellManager.get().bridge();
            int newDid = vd.getDisplayId();
            if (bridge != null && newDid > 0) {
                try {
                    long watchSince = SystemClock.uptimeMillis();
                    bridge.watchMainScreen(2500);
                    int code = bridge.startApp(newDid, pkg);
                    if (code == ShellBridge.START_OK) {
                        vd.setActivePackage(pkg);
                        vd.muteForAgentIfAllowed(pkg);
                        pullBackMainArrivals(bridge, newDid, watchSince);
                        if (ax != null) {
                            ax.waitForVirtualWindowReady(pkg, 4000L);
                            ax.refreshPipOverlay();
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Relaunch after virtual display rebuild failed", t);
                }
            }
        }
        return true;
    }
}
