package me.hyunseob.droidpod.calls;

import java.util.regex.Pattern;

/** Classifies shell outcomes for telecom app-op commands without retaining raw output. */
public enum CallTelecomCommandOutcome {
    OK,
    FAILED,
    SHELL_APP_OPS_DENIED;

    public String appOpsFailureMessage() {
        switch (this) {
            case SHELL_APP_OPS_DENIED:
                return "系统限制 ADB 修改通话管理权限（缺少 MANAGE_APP_OPS_MODES），无法启用电话伴侣";
            default:
                return "系统未授予管理通话权限";
        }
    }

    private static final Pattern SHELL_APP_OPS_DENIED_RE = Pattern.compile(
            "(?im)^\\h*(?:java\\.lang\\.)?SecurityException:\\h*uid\\h+2000\\h+does not have\\h+android\\.permission\\.MANAGE_APP_OPS_MODES\\b");
    private static final Pattern COMMAND_ERROR = Pattern.compile(
            "(?im)^\\s*(unknown command|error[: ]|command\\[.*]\\s*:\\s*error|exception|permission denial|securityexception)");

    public static CallTelecomCommandOutcome classify(int exitCode, String output) {
        if (output == null) output = "";
        if (SHELL_APP_OPS_DENIED_RE.matcher(output).find()) return SHELL_APP_OPS_DENIED;
        if (exitCode != 0 || COMMAND_ERROR.matcher(output).find()) return FAILED;
        return OK;
    }
}