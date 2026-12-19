package me.hyunseob.droidpod.calls;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure policy for AI answering modes, number normalization, and Volc prompts. */
public final class CallPolicy {
    private CallPolicy() {}

    public static final int TELECOM_OP_GET_APPOP = 1;
    public static final int TELECOM_OP_SET_APPOP = 2;
    public static final int TELECOM_OP_SET_COMPANION = 3;

    public static final int MIN_RING_TIMEOUT_SECONDS = 3;
    public static final int MAX_RING_TIMEOUT_SECONDS = 120;
    public static final int DEFAULT_RING_TIMEOUT_SECONDS = 15;
    public static final int MAX_ALLOWED_NUMBERS = 100;
    public static final int MAX_GREETING_CHARS = 180;
    public static final int MAX_PROMPT_CHARS = 1200;
    public static final long AUTO_ANSWER_WINDOW_MS = 28_000L;

    public enum IncomingAiPlan { IMMEDIATE, AFTER_RING_TIMEOUT, NEVER }

    private static final Pattern DISPLAY_NUMBER = Pattern.compile("[+0-9 ().-]{3,35}");
    private static final Pattern DIAL_NUMBER = Pattern.compile("\\+?[0-9]{7,15}");
    private static final Pattern INCOMING_NUMBER = Pattern.compile("\\+?[0-9]{3,15}");
    private static final Pattern SPACES = Pattern.compile("[ ().-]");
    private static final Pattern MAINLAND_MOBILE = Pattern.compile("(?:(?:\\+|00)86)?(1[3-9][0-9]{9})");
    private static final Pattern MAINLAND_LANDLINE =
            Pattern.compile("(?:0|(?:\\+|00)86)((?:10|2[0-9]|[3-9][0-9]{2})[0-9]{7,8})");
    private static final Pattern SAFE_PACKAGE_NAME = Pattern.compile("[a-zA-Z0-9._]{1,128}");
    private static final Pattern SAFE_APP_OP_SET_MODE = Pattern.compile("allow|ignore|deny|default|foreground");
    private static final Pattern APP_OP_MODE = Pattern.compile(
            "^\\s*(?:Uid mode: )?MANAGE_ONGOING_CALLS:\\s*(allow|ignore|deny|default|foreground|errored)(?:[;\\s].*)?$");

    public static String normalized(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (!DISPLAY_NUMBER.matcher(trimmed).matches()) return null;
        return SPACES.matcher(trimmed).replaceAll("");
    }

    public static String outgoingNumber(String value) {
        String n = normalized(value);
        return n != null && DIAL_NUMBER.matcher(n).matches() ? n : null;
    }

    public static String incomingNumber(String value) {
        String n = normalized(value);
        return n != null && INCOMING_NUMBER.matcher(n).matches() ? n : null;
    }

    /** Country-code equivalence for mainland mobile/landline only. */
    public static String incomingMatchKey(String value) {
        String normalized = incomingNumber(value);
        if (normalized == null) return null;
        Matcher m = MAINLAND_MOBILE.matcher(normalized);
        if (m.matches()) return "+86" + m.group(1);
        m = MAINLAND_LANDLINE.matcher(normalized);
        if (m.matches()) return "+86" + m.group(1);
        return normalized;
    }

    public static boolean numberInSet(String number, Set<String> allowed) {
        String key = incomingMatchKey(number);
        if (key == null) return false;
        for (String entry : allowed) {
            if (key.equals(incomingMatchKey(entry))) return true;
        }
        return false;
    }

    public static int clampRingTimeoutSeconds(int seconds) {
        if (seconds < MIN_RING_TIMEOUT_SECONDS) return MIN_RING_TIMEOUT_SECONDS;
        if (seconds > MAX_RING_TIMEOUT_SECONDS) return MAX_RING_TIMEOUT_SECONDS;
        return seconds;
    }

    public static long ringTimeoutMs(int configuredSeconds) {
        return (long) clampRingTimeoutSeconds(configuredSeconds) * 1000L;
    }

    /**
     * Maps the four user-facing modes to when AI may take a call.
     *
     * ALL: answer every incoming call once credentials/audio are ready.
     * SELECTED_CONTACTS: only numbers in the allowlist (or hidden when allowHidden).
     * TIMEOUT: ring for N seconds, then AI answers if still ringing.
     * OFF: never auto-answer (remote answer/hangup tools may still apply).
     */
    public static IncomingAiPlan incomingAiPlan(
            AnswerMode mode,
            String number,
            boolean credentialsReady,
            boolean audioVerified,
            boolean allowHidden,
            Set<String> selectedNumbers,
            int ringTimeoutSeconds,
            long ringMs,
            ContactLookup contacts
    ) {
        if (mode == AnswerMode.OFF || !credentialsReady || !audioVerified) {
            return IncomingAiPlan.NEVER;
        }
        if (mode == AnswerMode.ALL) {
            if (number == null && !allowHidden) return IncomingAiPlan.NEVER;
            return IncomingAiPlan.IMMEDIATE;
        }
        if (mode == AnswerMode.SELECTED_CONTACTS) {
            if (number == null) return IncomingAiPlan.NEVER;
            if (!selectedNumbers.isEmpty() && numberInSet(number, selectedNumbers)) {
                return IncomingAiPlan.IMMEDIATE;
            }
            return IncomingAiPlan.NEVER;
        }
        if (mode == AnswerMode.TIMEOUT) {
            if (number == null && !allowHidden) return IncomingAiPlan.NEVER;
            long need = ringTimeoutMs(ringTimeoutSeconds);
            if (ringMs >= need && ringMs <= AUTO_ANSWER_WINDOW_MS) {
                return IncomingAiPlan.IMMEDIATE;
            }
            if (ringMs < need) return IncomingAiPlan.AFTER_RING_TIMEOUT;
            return IncomingAiPlan.NEVER;
        }
        return IncomingAiPlan.NEVER;
    }

    public static boolean shouldAnswerNow(IncomingAiPlan plan, long ringMs, int ringTimeoutSeconds) {
        if (plan == IncomingAiPlan.IMMEDIATE) return true;
        if (plan == IncomingAiPlan.AFTER_RING_TIMEOUT) {
            return ringMs >= ringTimeoutMs(ringTimeoutSeconds);
        }
        return false;
    }

    public static String previousAppOpMode(String output) {
        if (output == null) return null;
        String[] lines = output.split("\n");
        String distinct = null;
        for (String line : lines) {
            Matcher m = APP_OP_MODE.matcher(line);
            if (m.matches()) {
                String mode = m.group(1);
                if (distinct != null && !distinct.equals(mode)) return null;
                distinct = mode;
            }
        }
        boolean noOverride = false;
        if (lines.length == 1 && "No operations.".equals(lines[0].trim())) noOverride = true;
        if (lines.length == 2 && "No operations.".equals(lines[0].trim())
                && "Default mode: default".equals(lines[1].trim())) {
            noOverride = true;
        }
        if (distinct != null) return distinct;
        return noOverride ? "default" : null;
    }

    public static String defaultGreeting() {
        return "您好，我是 AgentHand AI 电话助手。请问有什么需要我转告？";
    }

    public static String defaultOutgoingGreeting() {
        return "您好，我是 AgentHand AI 电话助手，受机主委托给您打电话。";
    }

    public static String systemPrompt(String custom, boolean outgoing, String goal) {
        StringBuilder sb = new StringBuilder();
        sb.append("这是实时电话。开场白由应用单独播放，不重复问候或自我介绍。");
        sb.append("不要冒充机主或真人。使用简短自然的中文。");
        if (outgoing && goal != null && !goal.isEmpty()) {
            sb.append("\n本次拨打目标：").append(goal.trim());
        } else if (!outgoing) {
            sb.append("仅代接电话并记下可转告的简短留言。");
        }
        if (custom != null && !custom.trim().isEmpty()) {
            String c = custom.trim();
            if (c.length() > MAX_PROMPT_CHARS) c = c.substring(0, MAX_PROMPT_CHARS);
            sb.append("\n机主说明：\n").append(c);
        }
        sb.append("\n收尾：事项说清后可自然简短结束；对方明确要求挂断时答‘好的，再见’。");
        return sb.toString();
    }

    /** 构造受严格白名单约束的电话伴侣权限命令参数数组，彻底替代 sh -c 执行。 */
    public static String[] buildCallTelecomCommand(int op, int userId, String packageName, String arg) {
        if (userId < 0 || packageName == null || !SAFE_PACKAGE_NAME.matcher(packageName).matches()) {
            return null;
        }
        String user = String.valueOf(userId);
        switch (op) {
            case TELECOM_OP_GET_APPOP:
                return new String[]{"cmd", "appops", "get", "--user", user, packageName, "MANAGE_ONGOING_CALLS"};
            case TELECOM_OP_SET_APPOP:
                if (arg == null || !SAFE_APP_OP_SET_MODE.matcher(arg).matches()) return null;
                return new String[]{"cmd", "appops", "set", "--user", user, packageName, "MANAGE_ONGOING_CALLS", arg};
            case TELECOM_OP_SET_COMPANION:
                if (!"0".equals(arg) && !"1".equals(arg)) return null;
                return new String[]{"cmd", "telecom", "add-or-remove-call-companion-app", packageName, arg};
            default:
                return null;
        }
    }
}