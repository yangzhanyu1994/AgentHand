package me.hyunseob.droidpod.skills;

import android.content.Context;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import me.hyunseob.droidpod.SensitiveApps;

/**
 * 限时人工教学状态机（主屏单应用、最多 90 秒 / 12 步、互斥远程屏幕操作）。
 * 仅在教学开关开启时消费必要的无障碍事件，不记录按键正文、坐标、node_id 或截图。
 */
public final class TeachingSession {
    public static final class StepDraft {
        public final String op;
        public final String role;
        public final String resId;
        public final boolean editable;

        public StepDraft(String op, String role, String resId, boolean editable) {
            this.op = op;
            this.role = role;
            this.resId = resId == null ? "" : resId;
            this.editable = editable;
        }
    }

    public static final class Snapshot {
        public final boolean active;
        public final boolean readyForReview;
        public final String clientScope;
        public final String appPackage;
        public final String intent;
        public final String pageKey;
        public final long remainingMs;
        public final String abortReason;
        public final boolean highRiskBlocked;
        public final List<StepDraft> steps;

        Snapshot(boolean active, boolean readyForReview, String clientScope, String appPackage,
                 String intent, String pageKey, long remainingMs, String abortReason,
                 boolean highRiskBlocked, List<StepDraft> steps) {
            this.active = active;
            this.readyForReview = readyForReview;
            this.clientScope = clientScope;
            this.appPackage = appPackage;
            this.intent = intent;
            this.pageKey = pageKey;
            this.remainingMs = remainingMs;
            this.abortReason = abortReason;
            this.highRiskBlocked = highRiskBlocked;
            this.steps = steps;
        }
    }

    private static final TeachingSession INSTANCE = new TeachingSession();

    private final Object lock = new Object();
    private boolean active = false;
    private boolean readyForReview = false;
    private String clientScope = "";
    private String appPackage = "";
    private String intent = SkillPolicy.INTENT_SEARCH_LIST;
    private String pageKey = "search_results";
    private long startedAtMs = 0L;
    private long deadlineAtMs = 0L;
    private String abortReason = "";
    private boolean highRiskBlocked = false;
    private final List<StepDraft> steps = new ArrayList<>();
    private final List<String> anchorResIds = new ArrayList<>();
    private final List<String> anchorRoles = new ArrayList<>();

    public static TeachingSession get() {
        return INSTANCE;
    }

    private TeachingSession() {}

    public boolean isActive() {
        synchronized (lock) {
            if (active && System.currentTimeMillis() > deadlineAtMs) {
                abortLocked("timeout");
            }
            return active;
        }
    }

    /**
     * 启动一次主屏限时人工教学。
     * 前置互斥：不得在锁屏、远程输入占用、虚拟屏活跃、敏感应用或已有教学中启动。
     */
    public String start(String clientScope, String appPackage, String intent, String pageKey,
                        boolean isDeviceLocked, boolean remoteBusy) {
        if (isDeviceLocked) return "device_locked";
        if (remoteBusy) return "busy";
        if (clientScope == null || clientScope.trim().isEmpty()) return "invalid_args";
        if (appPackage == null || appPackage.trim().isEmpty()
                || SkillPolicy.isForbiddenPackage(appPackage) || SensitiveApps.isSensitive(appPackage)) {
            return "protected_app";
        }
        if (!SkillPolicy.isAllowedIntent(intent)) return "invalid_args";

        synchronized (lock) {
            if (active) return "teaching_active";
            this.active = true;
            this.readyForReview = false;
            this.clientScope = clientScope.trim();
            this.appPackage = appPackage.trim();
            this.intent = intent;
            this.pageKey = pageKey == null ? "" : pageKey.trim();
            this.startedAtMs = System.currentTimeMillis();
            this.deadlineAtMs = this.startedAtMs + SkillPolicy.TEACHING_MAX_SECONDS * 1000L;
            this.abortReason = "";
            this.highRiskBlocked = false;
            this.steps.clear();
            this.anchorResIds.clear();
            this.anchorRoles.clear();
            return "";
        }
    }

    /** 供无障碍服务在教学进行中调用；日常未开启教学时 O(1) 返回。 */
    public void onAccessibilityEvent(AccessibilityEvent event, int resolvedDisplayId, boolean isDeviceLocked) {
        if (!isActive() || event == null) return;
        synchronized (lock) {
            if (!active) return;
            if (System.currentTimeMillis() > deadlineAtMs) {
                abortLocked("timeout");
                return;
            }
            if (isDeviceLocked) {
                abortLocked("device_locked");
                return;
            }
            // 仅接受明确主屏事件；事件所属屏幕不明或来自虚拟屏立即中止
            if (resolvedDisplayId != Display.DEFAULT_DISPLAY) {
                abortLocked("display_mismatch");
                return;
            }
            CharSequence pkgCs = event.getPackageName();
            String pkg = pkgCs == null ? "" : pkgCs.toString();
            if (pkg.isEmpty()) return;
            // 正常弹出软键盘时忽略输入法窗口事件，不读取键盘内容
            if (isInputMethodPackage(pkg)) return;
            // 忽略自身教学浮条事件
            if ("me.hyunseob.droidpod".equals(pkg)) return;
            if (SkillPolicy.isForbiddenPackage(pkg) || SensitiveApps.isSensitive(pkg)) {
                abortLocked("sensitive_window");
                return;
            }
            if (!appPackage.equals(pkg)) {
                abortLocked("left_target_app");
                return;
            }

            int type = event.getEventType();
            if (type != AccessibilityEvent.TYPE_VIEW_CLICKED && type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                return;
            }
            AccessibilityNodeInfo src = event.getSource();
            if (src == null) {
                // 缺失来源节点（例如纯自绘像素区）不猜测坐标，跳过并不落脏步骤
                return;
            }
            try {
                if (src.isPassword()) {
                    abortLocked("password_field");
                    return;
                }
                String label = extractLabelForRiskOnly(src);
                if (SkillPolicy.isHighRiskActionLabel(label)) {
                    highRiskBlocked = true;
                    abortLocked("high_risk_action");
                    return;
                }
                String resId = SkillPolicy.sanitizeResId(src.getViewIdResourceName());
                String cls = src.getClassName() == null ? "" : src.getClassName().toString().toLowerCase(Locale.ROOT);
                boolean editable = src.isEditable() || cls.contains("edittext");
                recordDesensitizedStepLocked(type, resId, cls, editable, label);
            } finally {
                try {
                    src.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 供单元测试与无障碍回调共用：记录单个脱敏步骤（不含文本正文、坐标、node_id）。 */
    public String recordSyntheticEvent(String pkg, int displayId, boolean deviceLocked, boolean isPassword,
                                       String eventKind, String rawResId, String className, boolean editable, String riskCheckLabel) {
        synchronized (lock) {
            if (!active) return "not_active";
            if (System.currentTimeMillis() > deadlineAtMs) {
                abortLocked("timeout");
                return "timeout";
            }
            if (deviceLocked) {
                abortLocked("device_locked");
                return "device_locked";
            }
            if (displayId != Display.DEFAULT_DISPLAY) {
                abortLocked("display_mismatch");
                return "display_mismatch";
            }
            if (isInputMethodPackage(pkg)) return "ignored_ime";
            if (SkillPolicy.isForbiddenPackage(pkg) || SensitiveApps.isSensitive(pkg)) {
                abortLocked("sensitive_window");
                return "sensitive_window";
            }
            if (!appPackage.equals(pkg)) {
                abortLocked("left_target_app");
                return "left_target_app";
            }
            if (isPassword) {
                abortLocked("password_field");
                return "password_field";
            }
            if (SkillPolicy.isHighRiskActionLabel(riskCheckLabel)) {
                highRiskBlocked = true;
                abortLocked("high_risk_action");
                return "high_risk_action";
            }
            String resId = SkillPolicy.sanitizeResId(rawResId);
            String cls = className == null ? "" : className.toLowerCase(Locale.ROOT);
            int type = "text".equals(eventKind)
                    ? AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    : AccessibilityEvent.TYPE_VIEW_CLICKED;
            recordDesensitizedStepLocked(type, resId, cls, editable, riskCheckLabel == null ? "" : riskCheckLabel);
            return "ok";
        }
    }

    /** 已验证入口之后的自绘终点，允许机主点「到此截屏」追加 capture_current_view，不再记录点击。 */
    public boolean appendCaptureEndpoint(String anchorResId, String anchorRole) {
        synchronized (lock) {
            if (!active || !SkillPolicy.INTENT_NAV_CAPTURE.equals(intent)) return false;
            if (steps.size() >= SkillPolicy.TEACHING_MAX_STEPS) return false;
            String cleanRes = SkillPolicy.sanitizeResId(anchorResId);
            if (!cleanRes.isEmpty() && SkillPolicy.isAllowedRole(anchorRole)) {
                anchorResIds.add(cleanRes);
                anchorRoles.add(anchorRole);
            }
            if (steps.isEmpty() || !"capture_current_view".equals(steps.get(steps.size() - 1).op)) {
                steps.add(new StepDraft("capture_current_view", "container", "", false));
            }
            active = false;
            readyForReview = true;
            return true;
        }
    }

    public void finishRecordingForReview() {
        synchronized (lock) {
            if (!active) return;
            if (SkillPolicy.INTENT_SEARCH_LIST.equals(intent)) {
                boolean hasRead = false;
                for (StepDraft s : steps) {
                    if ("read_list".equals(s.op)) {
                        hasRead = true;
                        break;
                    }
                }
                if (!hasRead && steps.size() < SkillPolicy.TEACHING_MAX_STEPS) {
                    steps.add(new StepDraft("read_list", "list", "", false));
                }
            } else if (SkillPolicy.INTENT_NAV_CAPTURE.equals(intent)) {
                if (steps.isEmpty() || !"capture_current_view".equals(steps.get(steps.size() - 1).op)) {
                    steps.add(new StepDraft("capture_current_view", "container", "", false));
                }
            }
            active = false;
            readyForReview = !steps.isEmpty() && !highRiskBlocked;
        }
    }

    /** 结束页允许机主删除重复步骤。 */
    public boolean removeDraftStep(int index) {
        synchronized (lock) {
            if (active || !readyForReview || index < 0 || index >= steps.size()) return false;
            steps.remove(index);
            return true;
        }
    }

    /** 取消教学、锁屏、服务解绑、清库或超时时立即清除草稿并释放远控互斥。 */
    public void cancel(String reason) {
        synchronized (lock) {
            abortLocked(reason == null || reason.isEmpty() ? "cancelled" : reason);
        }
    }

    /** 无障碍服务解绑/中断时调用，防止后台录制残留。 */
    public void onAccessibilityDisconnected() {
        cancel("accessibility_disconnected");
    }

    public JSONObject saveReviewed(Context ctx, boolean deriveVirtualCandidate) {
        JSONObject out = new JSONObject();
        try {
            JSONObject tpl;
            String cs;
            String pkg;
            String in;
            String pk;
            synchronized (lock) {
                if (active) {
                    return out.put("ok", false).put("error_code", "teaching_still_active");
                }
                if (highRiskBlocked) {
                    steps.clear();
                    readyForReview = false;
                    return out.put("ok", false).put("error_code", "high_risk_blocked");
                }
                if (!readyForReview || steps.isEmpty()) {
                    return out.put("ok", false).put("error_code", "no_steps");
                }
                tpl = buildTemplateJsonLocked();
                cs = clientScope;
                pkg = appPackage;
                in = intent;
                pk = pageKey;
                steps.clear();
                anchorResIds.clear();
                anchorRoles.clear();
                readyForReview = false;
            }
            return SkillStore.get(ctx).saveTeachingSkill(cs, pkg, SkillPolicy.DISPLAY_MAIN, in, pk, tpl, deriveVirtualCandidate);
        } catch (Exception e) {
            try {
                out.put("ok", false).put("error_code", "internal_error").put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    public Snapshot snapshot() {
        synchronized (lock) {
            if (active && System.currentTimeMillis() > deadlineAtMs) {
                abortLocked("timeout");
            }
            long rem = active ? Math.max(0L, deadlineAtMs - System.currentTimeMillis()) : 0L;
            return new Snapshot(
                    active, readyForReview, clientScope, appPackage, intent, pageKey,
                    rem, abortReason, highRiskBlocked,
                    Collections.unmodifiableList(new ArrayList<>(steps)));
        }
    }

    /** 测试专用：模拟教学超时。 */
    public void expireForTest() {
        synchronized (lock) {
            if (active) {
                deadlineAtMs = System.currentTimeMillis() - 1000L;
                abortLocked("timeout");
            }
        }
    }

    private void abortLocked(String reason) {
        active = false;
        readyForReview = false;
        abortReason = reason;
        steps.clear();
        anchorResIds.clear();
        anchorRoles.clear();
    }

    private void recordDesensitizedStepLocked(int type, String resId, String cls, boolean editable, String label) {
        if (steps.size() >= SkillPolicy.TEACHING_MAX_STEPS) {
            abortLocked("max_steps_exceeded");
            return;
        }
        if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED || editable) {
            // 输入框内容一律抽象为参数变量 keyword，绝不读取或记录输入正文
            if (!steps.isEmpty() && "fill_search".equals(steps.get(steps.size() - 1).op)) {
                steps.set(steps.size() - 1, new StepDraft("fill_search", "search_editor", resId, true));
                return;
            }
            steps.add(new StepDraft("fill_search", "search_editor", resId, true));
            return;
        }
        String lowerLbl = label == null ? "" : label.trim().toLowerCase(Locale.ROOT);
        String lowerRes = resId.toLowerCase(Locale.ROOT);
        String op = "tap_nav";
        String role = "button";
        if (lowerRes.contains("search") && !lowerRes.contains("btn") && !lowerRes.contains("submit")) {
            op = "open_search";
            role = "search_entry";
        } else if (lowerRes.contains("search_btn") || lowerRes.contains("submit")
                || "搜索".equals(lowerLbl) || "search".equals(lowerLbl) || "找一找".equals(lowerLbl)) {
            op = "submit_search";
            role = "button";
        } else if (lowerRes.contains("tab") || cls.contains("tab")) {
            role = "tab";
        } else if (lowerRes.contains("nav") || lowerRes.contains("order") || lowerRes.contains("inbox")) {
            role = "nav_item";
        }
        steps.add(new StepDraft(op, role, resId, false));
    }

    private JSONObject buildTemplateJsonLocked() throws Exception {
        JSONObject tpl = new JSONObject();
        tpl.put("schema_version", SkillPolicy.SCHEMA_VERSION);
        tpl.put("intent", intent);
        tpl.put("app_package", appPackage);
        tpl.put("display_mode", SkillPolicy.DISPLAY_MAIN);
        tpl.put("locale", Locale.getDefault().toLanguageTag());
        if (!pageKey.isEmpty()) tpl.put("page_key", pageKey);

        if (SkillPolicy.INTENT_SEARCH_LIST.equals(intent)) {
            JSONObject inputs = new JSONObject();
            inputs.put("keyword", new JSONObject().put("type", "string").put("required", true).put("max_length", 80));
            inputs.put("limit", new JSONObject().put("type", "integer").put("min", 1).put("max", 20));
            tpl.put("inputs", inputs);
        }
        if (!anchorResIds.isEmpty()) {
            JSONArray anchors = new JSONArray();
            for (int i = 0; i < anchorResIds.size(); i++) {
                anchors.put(new JSONObject().put("res_id", anchorResIds.get(i)).put("role", anchorRoles.get(i)));
            }
            tpl.put("anchors", anchors);
        }

        JSONArray arr = new JSONArray();
        for (StepDraft s : steps) {
            JSONObject st = new JSONObject();
            st.put("op", s.op);
            if ("fill_search".equals(s.op)) {
                st.put("value_from", "keyword");
                st.put("expect", "field_matches_current_keyword");
            } else if ("read_list".equals(s.op)) {
                st.put("limit_from", "limit");
                st.put("expect", "requested_rows_or_confirmed_end");
            } else if ("capture_current_view".equals(s.op)) {
                st.put("expect", "verified_target_viewport");
            }
            if (!"read_list".equals(s.op) && !"capture_current_view".equals(s.op)) {
                JSONObject target = new JSONObject();
                target.put("role", s.role);
                if (!s.resId.isEmpty()) target.put("res_id", s.resId);
                if (s.editable) target.put("editable", true);
                st.put("target", target);
            }
            arr.put(st);
        }
        tpl.put("steps", arr);
        return tpl;
    }

    private static boolean isInputMethodPackage(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase(Locale.ROOT);
        return p.contains("inputmethod") || p.contains("keyboard") || p.contains("gboard")
                || p.contains("sogou") || p.contains("baidu.input") || p.contains("iflytek")
                || p.contains("honeyboard");
    }

    private static String extractLabelForRiskOnly(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        String s = (t != null ? t.toString() : "") + " " + (d != null ? d.toString() : "");
        return s.trim();
    }
}
