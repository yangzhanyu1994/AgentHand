package me.hyunseob.droidpod;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The activity log as tsfunnel reports it (tsfunnel/activity.go), in words for
 * the owner. Records only who called what tool on which app, when, and whether
 * it succeeded or failed (no screen text, typed input, or notification body).
 */
final class ActivityLog {
    private static final ConcurrentHashMap<String, String> APP_LABEL_CACHE = new ConcurrentHashMap<>();

    static final class Entry {
        /** "call" for a tool call, else the access change it stands for. */
        final String kind;
        final String clientId;
        final String clientName;
        final String tool;
        final String app;
        final String script;
        final int steps;
        final String result;
        final String errorCode;
        final String detail;
        /** Unix milliseconds; for a repeated call, the last time. */
        final long lastAt;
        final int count;

        private Entry(JSONObject o) {
            kind = o.optString("kind", "");
            clientId = o.optString("client_id", "");
            clientName = o.optString("client_name", "");
            tool = o.optString("tool", "");
            app = o.optString("app", "");
            script = o.optString("script", "");
            steps = o.optInt("steps", 0);
            result = o.optString("result", "");
            errorCode = o.optString("error_code", "");
            detail = o.optString("detail", "");
            lastAt = o.optLong("last_at", 0L);
            count = o.optInt("count", 1);
        }

        boolean isCall() {
            return "call".equals(kind);
        }

        /** Whether the owner may want to look twice: the call did not do what it was meant to, or nobody knows. */
        boolean isProblem() {
            return "not_sent".equals(result) || "failed".equals(result) || "unknown".equals(result)
                    || "sent_failed".equals(result)
                    || "pairing_failed".equals(kind) || "pairing_locked".equals(kind);
        }
    }

    static List<Entry> parse(JSONObject answer) {
        JSONArray raw = answer.optJSONArray("entries");
        if (raw == null) return Collections.emptyList();
        List<Entry> out = new ArrayList<>(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            JSONObject o = raw.optJSONObject(i);
            if (o != null) out.add(new Entry(o));
        }
        return out;
    }

    /** 将 Android 包名解析为本机语言应用名并缓存；未安装时返回包名末段。 */
    static String appLabel(Context ctx, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return "";
        String p = pkg.trim();
        String cached = APP_LABEL_CACHE.get(p);
        if (cached != null) return cached;
        String label = "";
        if (ctx != null) {
            try {
                PackageManager pm = ctx.getPackageManager();
                ApplicationInfo info = pm.getApplicationInfo(p, 0);
                CharSequence cs = pm.getApplicationLabel(info);
                if (cs != null && cs.length() > 0) label = cs.toString().trim();
            } catch (Throwable ignored) { }
        }
        if (label.isEmpty()) {
            int dot = p.lastIndexOf('.');
            label = (dot >= 0 && dot + 1 < p.length()) ? p.substring(dot + 1) : p;
        }
        APP_LABEL_CACHE.put(p, label);
        return label;
    }

    /** 首页「最近活动」单行摘要：时间 · 客户端 操作「应用」· 成功/失败。 */
    static String formatSummary(Context ctx, BridgeState st, String when) {
        if (st == null || st.activityLastAt <= 0L) {
            return ctx.getString(R.string.activity_desc);
        }
        String who = !st.activityLastClient.isEmpty() ? st.activityLastClient : "Agent";
        String res = resultText(ctx, st.activityLastResult);
        String appName = appLabel(ctx, st.activityLastApp);
        if (!appName.isEmpty()) {
            return ctx.getString(R.string.activity_summary_with_app, when, who, appName,
                    res.isEmpty() ? ctx.getString(R.string.activity_result_ok) : res);
        }
        String toolName = toolName(ctx, st.activityLastTool, "");
        if (!toolName.isEmpty() && !st.activityLastTool.isEmpty()) {
            return ctx.getString(R.string.activity_summary_tool, when, who, toolName,
                    res.isEmpty() ? ctx.getString(R.string.activity_result_ok) : res);
        }
        return ctx.getString(R.string.activity_last, when, who);
    }

    /** What happened, for example "奥智联 · 点击屏幕 ×3". */
    static String title(Context ctx, Entry e) {
        String what = e.isCall() ? toolText(ctx, e) : eventText(ctx, e);
        if (!e.script.isEmpty()) what = ctx.getString(R.string.activity_with_script, what, e.script);
        if (e.isCall() && !e.app.isEmpty()) {
            String appName = appLabel(ctx, e.app);
            if (!appName.isEmpty()) {
                what = ctx.getString(R.string.activity_with_app, appName, what);
            }
        }
        return e.count > 1 ? ctx.getString(R.string.activity_repeated, what, e.count) : what;
    }

    /** 时间 · 客户端 · 成功/失败（中文原因）。 */
    static String meta(Context ctx, Entry e, String when) {
        StringBuilder out = new StringBuilder();
        out.append(when);
        if (!e.clientName.isEmpty()) {
            out.append(" · ").append(e.clientName);
        } else if (!e.clientId.isEmpty()) {
            out.append(" · ").append(e.clientId);
        }
        String result = resultText(ctx, e.result);
        if (!result.isEmpty()) out.append(" · ").append(result);
        if (e.steps > 0) {
            out.append(" · ").append(ctx.getResources().getQuantityString(R.plurals.activity_steps, e.steps, e.steps));
        }
        if (!e.errorCode.isEmpty()) {
            out.append("（").append(errorCodeText(ctx, e.errorCode)).append('）');
        }
        return out.toString();
    }

    private static String toolText(Context ctx, Entry e) {
        return toolName(ctx, e.tool, e.detail);
    }

    private static String toolName(Context ctx, String tool, String detail) {
        if (tool == null) return ctx.getString(R.string.activity_tool_unknown);
        switch (tool) {
            case "phone_status":
                return ctx.getString(R.string.activity_tool_status);
            case "phone_get_tree":
                return ctx.getString(R.string.activity_tool_get_tree);
            case "phone_screenshot":
                return ctx.getString(R.string.activity_tool_screenshot);
            case "phone_wait":
                return ctx.getString(R.string.activity_tool_wait);
            case "phone_list_apps":
                return ctx.getString(R.string.activity_tool_list_apps);
            case "phone_notifications":
                return ctx.getString(R.string.activity_tool_notifications);
            case "phone_click":
                return ctx.getString(R.string.activity_tool_click);
            case "phone_type":
                return ctx.getString(R.string.activity_tool_type);
            case "phone_scroll":
                return ctx.getString(R.string.activity_tool_scroll);
            case "phone_global_action":
                return ctx.getString(R.string.activity_tool_global_action);
            case "phone_open_app":
                return ctx.getString(R.string.activity_tool_open_app);
            case "phone_close_app":
                return ctx.getString(R.string.activity_tool_close_app);
            case "phone_open_url":
                return ctx.getString(R.string.activity_tool_open_url);
            case "phone_reply_notification":
                return ctx.getString(R.string.activity_tool_reply_notification);
            case "phone_read_list":
                return ctx.getString(R.string.activity_tool_read_list);
            case "phone_script":
            case "phone_run_script":
                return ctx.getString(R.string.activity_tool_run_script);
            case "phone_batch":
                return ctx.getString(R.string.activity_tool_batch);
            case "phone_agent":
                return ctx.getString(R.string.activity_tool_agent);
            case "phone_navigate":
                return ctx.getString(R.string.activity_tool_navigate);
            case "phone_set_execution_mode":
                return ctx.getString(R.string.activity_tool_set_execution_mode);
            case "call_status":
                return ctx.getString(R.string.activity_tool_call_status);
            case "call_summaries":
                return ctx.getString(R.string.activity_tool_call_summaries);
            case "call_dial":
                return ctx.getString(R.string.activity_tool_call_dial);
            case "call_answer":
                return ctx.getString(R.string.activity_tool_call_answer);
            case "call_hangup":
                return ctx.getString(R.string.activity_tool_call_hangup);
            case "call_tasks":
                return ctx.getString(R.string.activity_tool_call_tasks);
            case "phone_scripts":
                if ("save".equals(detail)) return ctx.getString(R.string.activity_tool_save_script);
                if ("delete".equals(detail)) return ctx.getString(R.string.activity_tool_delete_script);
                return ctx.getString(R.string.activity_tool_read_scripts);
            default:
                return ctx.getString(R.string.activity_tool_unknown);
        }
    }

    private static String eventText(Context ctx, Entry e) {
        switch (e.kind) {
            case "paired":
                return ctx.getString("read".equals(e.detail)
                        ? R.string.activity_event_paired_read : R.string.activity_event_paired);
            case "pairing_failed":
                return ctx.getString(R.string.activity_event_pairing_failed);
            case "pairing_locked":
                return ctx.getString(R.string.activity_event_pairing_locked);
            case "pairing_unlocked":
                return ctx.getString(R.string.activity_event_pairing_unlocked);
            case "owner_signed_in":
                return ctx.getString(R.string.activity_event_owner_signed_in);
            case "client_revoked":
                return ctx.getString(R.string.activity_event_client_revoked);
            case "all_revoked":
                return ctx.getString(R.string.activity_event_all_revoked);
            case "paused":
                return ctx.getString(R.string.activity_event_paused);
            case "resumed":
                return ctx.getString(R.string.activity_event_resumed);
            case "script_approved":
                return ctx.getString(R.string.activity_event_script_approved);
            case "script_denied":
                return ctx.getString(R.string.activity_event_script_denied);
            case "script_withdrawn":
                return ctx.getString(R.string.activity_event_script_withdrawn);
            case "script_enabled":
                return ctx.getString(R.string.activity_event_script_enabled);
            case "script_disabled":
                return ctx.getString(R.string.activity_event_script_disabled);
            case "script_deleted":
                return ctx.getString(R.string.activity_event_script_deleted);
            case "script_policy_changed":
                return ctx.getString(R.string.activity_event_script_policy, policyText(ctx, e.detail));
            case "execution_mode_changed":
                return ctx.getString(R.string.activity_event_mode_changed, modeText(ctx, e.detail));
            case "high_risk_requested":
                return ctx.getString(R.string.activity_event_high_risk_requested);
            case "high_risk_approved":
                return ctx.getString(R.string.activity_event_high_risk_approved);
            case "high_risk_denied":
                return ctx.getString(R.string.activity_event_high_risk_denied);
            default:
                return ctx.getString(R.string.activity_event_other);
        }
    }

    private static String modeText(Context ctx, String mode) {
        return "virtual_display".equals(mode)
                ? ctx.getString(R.string.activity_mode_virtual)
                : ctx.getString(R.string.activity_mode_main);
    }

    private static String policyText(Context ctx, String policy) {
        switch (policy) {
            case "off":
                return ctx.getString(R.string.script_policy_off);
            case "saved_only":
                return ctx.getString(R.string.script_policy_saved_only);
            case "run_approve_save":
                return ctx.getString(R.string.script_policy_run_approve_save);
            case "temp_full":
                return ctx.getString(R.string.activity_policy_temp_full);
            default:
                return ctx.getString(R.string.script_policy_full);
        }
    }

    private static String resultText(Context ctx, String result) {
        if (result == null) return "";
        switch (result) {
            case "ok":
            case "sent":
                return ctx.getString(R.string.activity_result_ok);
            case "not_sent":
            case "sent_failed":
            case "failed":
                return ctx.getString(R.string.activity_result_failed);
            case "unknown":
                return ctx.getString(R.string.activity_result_unknown);
            default:
                return "";
        }
    }

    private static String errorCodeText(Context ctx, String code) {
        if (code == null || code.isEmpty()) return "";
        switch (code) {
            case "no_active_window":
                return ctx.getString(R.string.activity_err_no_active_window);
            case "stale_node":
            case "stale_screenshot":
                return ctx.getString(R.string.activity_err_stale_node);
            case "action_timeout":
            case "gesture_timeout":
                return ctx.getString(R.string.activity_err_action_timeout);
            case "wait_timeout":
                return ctx.getString(R.string.activity_err_wait_timeout);
            case "busy":
            case "in_flight":
                return ctx.getString(R.string.activity_err_busy);
            case "device_locked":
                return ctx.getString(R.string.activity_err_device_locked);
            case "screen_off":
                return ctx.getString(R.string.activity_err_screen_off);
            case "virtual_display_not_active":
                return ctx.getString(R.string.activity_err_virtual_display_not_active);
            case "virtual_display_unavailable":
                return ctx.getString(R.string.activity_err_virtual_display_unavailable);
            case "blocked_app":
            case "blocked_notification":
            case "blocked_scheme":
                return ctx.getString(R.string.activity_err_blocked_app);
            case "protected_ui":
            case "protected_app":
                return ctx.getString(R.string.activity_err_protected_ui);
            case "paused":
                return ctx.getString(R.string.activity_err_paused);
            case "permission":
            case "insufficient_scope":
                return ctx.getString(R.string.activity_err_permission);
            case "no_match":
            case "not_found":
                return ctx.getString(R.string.activity_err_no_match);
            case "app_not_found":
                return ctx.getString(R.string.activity_err_app_not_found);
            case "app_in_use_on_main":
                return ctx.getString(R.string.activity_err_app_in_use_on_main);
            case "screenshot_failed":
            case "screenshot_timeout":
            case "no_screenshot":
                return ctx.getString(R.string.activity_err_screenshot_failed);
            case "shell_required":
                return ctx.getString(R.string.activity_err_shell_required);
            case "accessibility_disabled":
            case "accessibility_not_bound":
                return ctx.getString(R.string.activity_err_accessibility_disabled);
            case "local_agent_not_configured":
                return ctx.getString(R.string.activity_err_local_agent_not_configured);
            case "local_agent_llm_error":
                return ctx.getString(R.string.activity_err_local_agent_llm_error);
            case "local_agent_bad_response":
                return ctx.getString(R.string.activity_err_local_agent_bad_response);
            case "bridge_timeout":
            case "bridge_unreachable":
            case "bridge_interrupted":
            case "request_cancelled":
                return ctx.getString(R.string.activity_err_network);
            default:
                return ctx.getString(R.string.activity_err_other);
        }
    }

    private ActivityLog() {
    }
}
