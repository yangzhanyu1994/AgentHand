package me.hyunseob.droidpod.skills;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 技能记忆纯 JVM 策略与脱敏校验核心（零 android.* 依赖，供纯 JVM 测试与 Android 端共用）。
 * 负责封闭枚举校验、动态资源 ID 过滤、隐私禁存键拦截、敏感应用/高风险动作阻断及状态机转移。
 */
public final class SkillPolicy {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_TEMPLATE_BYTES = 16 * 1024;
    public static final int MAX_STEPS = 12;
    public static final int MAX_SKILLS_PER_CLIENT = 100;
    public static final int MAX_FAILURE_RECORDS_PER_SKILL = 20;
    public static final long FAILURE_RETENTION_MS = 30L * 24L * 60L * 60L * 1000L;
    public static final int TEACHING_MAX_SECONDS = 90;
    public static final int TEACHING_MAX_STEPS = 12;

    public static final String INTENT_NAV_CAPTURE = "navigate_and_capture";
    public static final String INTENT_OPEN_READONLY = "open_readonly_page";
    public static final String INTENT_SEARCH_LIST = "search_list";

    public static final String DISPLAY_VIRTUAL = "virtual";
    public static final String DISPLAY_MAIN = "main";

    public static final String STATE_CANDIDATE = "candidate";
    public static final String STATE_PENDING_VERIFY = "pending_verify";
    public static final String STATE_READY_TO_ENABLE = "ready_to_enable";
    public static final String STATE_ENABLED = "enabled";
    public static final String STATE_NEEDS_RELEARN = "needs_relearn";
    public static final String STATE_DISABLED = "disabled";
    public static final String STATE_QUARANTINED = "quarantined";

    public static final Set<String> ALLOWED_INTENTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            INTENT_NAV_CAPTURE, INTENT_OPEN_READONLY, INTENT_SEARCH_LIST)));

    public static final Set<String> ALLOWED_OPS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "open_search", "fill_search", "submit_search", "read_list",
            "tap_nav", "wait_ready", "capture_current_view")));

    public static final Set<String> ALLOWED_ROLES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "button", "tab", "search_entry", "search_editor", "list", "header", "nav_item", "container")));

    /** 脱敏导航槽位封闭枚举：仅表示通用界面导航语义，绝不保存用户动态文案。 */
    public static final Set<String> ALLOWED_NAV_SLOTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "mine", "home", "orders", "orders_receiving", "orders_unshipped",
            "orders_unpaid", "orders_review", "orders_after_sale",
            "inbox", "messages", "cart", "search", "all")));

    public static final Set<String> ALLOWED_CAPTURE_PAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "orders_list", "inbox_list")));

    public static final Set<String> ALLOWED_READONLY_PAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "orders_list", "inbox_list", "search_results", "readonly_detail", "catalog_home")));

    public static final Set<String> ALLOWED_DISPLAY_MODES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            DISPLAY_VIRTUAL, DISPLAY_MAIN)));

    public static final Set<String> ALLOWED_RESULT_CODES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "success", "shadow_match", "shadow_mismatch", "fallback", "no_route",
            "target_unverified", "obstructed", "denied", "revoked", "protected",
            "display_mismatch", "blank", "timeout", "capture_failed",
            "ambiguous_target", "version_changed", "structure_mismatch", "risk_blocked")));

    public static final Set<String> NON_QUALITY_FAILURE_CODES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "denied", "revoked", "timeout", "display_mismatch", "protected")));

    public static final Set<String> FORBIDDEN_TEMPLATE_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "coords", "x", "y", "bounds", "node_id", "screenshot", "base64", "image_hash",
            "screenshot_id", "tree", "raw_tree", "goal", "reply", "model_reply",
            "text_value", "keyword_value", "items", "results", "phone", "contact",
            "password", "otp", "token", "caller_id", "client_id", "permission", "permissions",
            "script", "url")));

    private static final Pattern UUID_RE = Pattern.compile(
            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern LONG_HEX_RE = Pattern.compile("(?i)[_-]?[0-9a-f]{10,}$");
    private static final Pattern LONG_NUM_RE = Pattern.compile("[_-]?\\d{4,}$");
    private static final Pattern SAFE_ID_RE = Pattern.compile("^[a-zA-Z0-9._:/-]{1,96}$");
    private static final Pattern JSON_KEY_RE = Pattern.compile("\"([A-Za-z0-9_.-]+)\"\\s*:");

    private static final String[] BLOCKED_PKG_EXACT = {
            "me.hyunseob.droidpod",
            "com.android.settings",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.android.mms",
            "com.samsung.android.messaging",
            "com.android.contacts",
            "com.samsung.android.app.contacts",
            "com.tencent.mm",
            "com.xingin.xhs",
            "com.eg.android.AlipayGphone"
    };

    private static final String[] BLOCKED_PKG_SUBSTRINGS = {
            "tencent.mm", "xingin.xhs", "alipay", "bank", "wallet", "pay",
            "icbc", "chinamworld", "cmbchina", "cmb.pb", "cib.cibmb", "pingan.paces",
            "unionpay", "jd.jrapp", "ecitic", "cgbchina", "psbc", "spdb", "cmbc", "cebbank",
            "inputmethod", "keyboard", "ime", "authenticator", "keychain",
            "sgcc", "gas", "tesla", "byd", "nio", "xpeng", "smarthome", "homekit"
    };

    private static final String[] HIGH_RISK_LABELS = {
            "发送", "发消息", "发私信", "回复", "起草", "拨号", "呼叫", "接听", "挂断",
            "加入购物车", "加购", "去结算", "立即支付", "确认支付", "确认付款", "下单", "转账",
            "删除", "清空", "注销", "退出登录", "切换账号", "允许", "授予权限",
            "解锁车门", "锁车", "启动车辆", "鸣笛", "开灯", "关灯", "解锁门锁",
            "密码", "验证码", "人脸识别", "指纹",
            "send", "reply", "draft", "dial", "call", "add to cart", "checkout", "pay",
            "payment", "transfer", "delete", "remove", "logout", "sign out", "grant permission",
            "unlock car", "lock car", "smart home", "password", "otp", "passcode"
    };

    private SkillPolicy() {}

    /** 过滤动态资源 ID（UUID/长数字/随机哈希），仅保留静态稳定资源 ID。 */
    public static String sanitizeResId(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        int idIdx = s.lastIndexOf(":id/");
        if (idIdx >= 0) {
            s = s.substring(idIdx + 4);
        } else {
            int slash = s.lastIndexOf('/');
            if (slash >= 0) s = s.substring(slash + 1);
        }
        s = s.trim();
        if (s.isEmpty() || !SAFE_ID_RE.matcher(s).matches()) return "";
        if (UUID_RE.matcher(s).find() || LONG_HEX_RE.matcher(s).find() || LONG_NUM_RE.matcher(s).find()) {
            return "";
        }
        return s;
    }

    /** 禁止学习的敏感应用、系统设置、输入法、机手自身、金融/聊天/车控/家居包名判定。 */
    public static boolean isForbiddenPackage(String pkg) {
        if (pkg == null) return true;
        String p = pkg.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty()) return true;
        for (String exact : BLOCKED_PKG_EXACT) {
            if (p.equals(exact.toLowerCase(Locale.ROOT))) return true;
        }
        for (String sub : BLOCKED_PKG_SUBSTRINGS) {
            if (p.contains(sub)) return true;
        }
        return false;
    }

    /** 按动作效果判定控件文案或操作意图是否属于高风险禁止纳入技能库。 */
    public static boolean isHighRiskActionLabel(String label) {
        if (label == null) return false;
        String lower = label.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) return false;
        for (String kw : HIGH_RISK_LABELS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    public static boolean isAllowedIntent(String intent) {
        return intent != null && ALLOWED_INTENTS.contains(intent);
    }

    public static boolean isAllowedOp(String op) {
        return op != null && ALLOWED_OPS.contains(op);
    }

    public static boolean isAllowedRole(String role) {
        return role != null && ALLOWED_ROLES.contains(role);
    }

    public static boolean isAllowedNavSlot(String navSlot) {
        return navSlot != null && ALLOWED_NAV_SLOTS.contains(navSlot);
    }

    public static boolean isAllowedCapturePage(String pageKey) {
        return pageKey != null && ALLOWED_CAPTURE_PAGES.contains(pageKey);
    }

    public static boolean isAllowedReadonlyPage(String pageKey) {
        return pageKey != null && ALLOWED_READONLY_PAGES.contains(pageKey);
    }

    public static boolean isAllowedDisplayMode(String mode) {
        return mode != null && ALLOWED_DISPLAY_MODES.contains(mode);
    }

    public static boolean isAllowedResultCode(String code) {
        return code != null && ALLOWED_RESULT_CODES.contains(code);
    }

    /**
     * 纯 JVM 基础模板防线：校验字节上限、禁止键名、基础 JSON 格式。
     * Android 侧在 SkillStore 中进一步用 JSONObject 逐字段校验封闭枚举与步数。
     */
    public static String validateTemplateRawJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return "template_json is empty";
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_TEMPLATE_BYTES) {
            return "template_json exceeds 16 KiB limit";
        }
        String trimmed = json.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return "template_json must be a JSON object";
        }
        java.util.regex.Matcher m = JSON_KEY_RE.matcher(trimmed);
        while (m.find()) {
            String key = m.group(1).toLowerCase(Locale.ROOT);
            if (FORBIDDEN_TEMPLATE_KEYS.contains(key)) {
                return "forbidden template key: " + key;
            }
        }
        return "";
    }

    /** 计算脱敏结构规范串的 SHA-256 前 16 字节十六进制摘要（与 Go 侧算法对齐）。 */
    public static String sha256Prefix16(String canonical) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((canonical == null ? "" : canonical).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16 && i < digest.length; i++) {
                sb.append(String.format(Locale.ROOT, "%02x", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 技能状态转移纯函数：
     * - risk_blocked 立即隔离 (quarantined)
     * - version_changed / 连续 3 次可归因失败 -> needs_relearn
     * - 人工教学/派生候选 1 次影子匹配 -> ready_to_enable（提示机主一键启用）
     * - 自主学习候选连续 2 次影子匹配且机主允许自动复用 -> enabled
     */
    public static String nextStateAfterRun(
            String currentState,
            String source,
            int consecutiveShadowMatches,
            int consecutiveFailures,
            String resultCode,
            boolean autoReplayAllowed) {
        if ("risk_blocked".equals(resultCode)) {
            return STATE_QUARANTINED;
        }
        if ("version_changed".equals(resultCode)) {
            return STATE_NEEDS_RELEARN;
        }
        if ("shadow_match".equals(resultCode)) {
            boolean isTeaching = "teaching".equals(source) || "teaching_derived".equals(source);
            if (isTeaching && consecutiveShadowMatches >= 1) {
                return STATE_ENABLED.equals(currentState) ? STATE_ENABLED : STATE_READY_TO_ENABLE;
            }
            if ("auto_learn".equals(source) && consecutiveShadowMatches >= 2) {
                return autoReplayAllowed ? STATE_ENABLED : STATE_READY_TO_ENABLE;
            }
            return currentState;
        }
        if ("success".equals(resultCode)) {
            return currentState;
        }
        if (NON_QUALITY_FAILURE_CODES.contains(resultCode)) {
            return currentState;
        }
        if (consecutiveFailures >= 3 && STATE_ENABLED.equals(currentState)) {
            return STATE_NEEDS_RELEARN;
        }
        return currentState;
    }

    /**
     * 校验主屏/虚拟屏执行模式与 on_main_screen 参数是否一致。
     */
    public static boolean displayModeMatchesMainFlag(String displayMode, boolean onMainScreen) {
        if (DISPLAY_MAIN.equals(displayMode)) return onMainScreen;
        if (DISPLAY_VIRTUAL.equals(displayMode)) return !onMainScreen;
        return false;
    }
}
