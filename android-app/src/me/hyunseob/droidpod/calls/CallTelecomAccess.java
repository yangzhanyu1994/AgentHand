package me.hyunseob.droidpod.calls;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.provider.Settings;
import android.telecom.TelecomManager;
import me.hyunseob.droidpod.shell.ShellBridge;
import me.hyunseob.droidpod.shell.ShellManager;

/** Only modifies this app's Telecom registration and MANAGE_ONGOING_CALLS; never changes the dialer. */
public final class CallTelecomAccess {
    private static final String PREFS = "droidpod_call_access";
    private static final String PREPARED = "prepared_boot";
    private static final String PREVIOUS_OP = "previous_call_op";
    private static final String COMPANION = "owns_companion";

    private final Context context;
    private final TelecomManager telecom;
    private final String pkg;
    private final int user;
    private volatile boolean currentBootPrepared;
    private volatile boolean sawOldHelper;

    public CallTelecomAccess(Context context) {
        this.context = context.getApplicationContext();
        this.telecom = (TelecomManager) this.context.getSystemService(Context.TELECOM_SERVICE);
        this.pkg = this.context.getPackageName();
        this.user = Process.myUid() / 100_000;
    }

    public boolean supported() {
        return Build.VERSION.SDK_INT >= 31 && user == 0
                && context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY);
    }

    public boolean hasPhonePermissions() {
        return context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
    }

    public boolean ready() {
        if (!supported() || !hasPhonePermissions()) return false;
        String boot = Settings.Global.getString(context.getContentResolver(), Settings.Global.BOOT_COUNT);
        boolean preparedHere = currentBootPrepared
                || boot != null && boot.equals(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PREPARED, null));
        return preparedHere && managePermission();
    }

    private boolean managePermission() {
        if (Build.VERSION.SDK_INT < 31) return false;
        try {
            return telecom != null && telecom.hasManageOngoingCallsPermission();
        } catch (Throwable t) {
            return false;
        }
    }

    public String prepare(ShellBridge shell) {
        if (!supported()) return "电话伴侣模式需要 Android 12 及以上、主用户及运营商通话功能";
        if (!hasPhonePermissions()) return "请在 AgentHand 的系统权限中允许电话权限";
        sawOldHelper = false;
        String original = readOp(shell);
        if (sawOldHelper) return "正在重连新版 Shizuku 助手，请稍后重试";
        if (original == null) return "无法读回电话权限状态";
        String systemDialer;
        try {
            systemDialer = telecom != null ? telecom.getDefaultDialerPackage() : null;
        } catch (Throwable t) {
            systemDialer = null;
        }
        if (systemDialer == null) return "无法读回系统默认拨号器";
        var journal = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String restoreOp = journal.getString(PREVIOUS_OP, null);
        if (!"allow".equals(original)) {
            if (!journal.edit().putString(PREVIOUS_OP, original).commit()) {
                return "无法保存电话权限还原信息";
            }
            if (setAppOp(shell, "allow") != CallTelecomCommandOutcome.OK
                    || !"allow".equals(readOp(shell)) || !managePermission()) {
                if (sawOldHelper) return "正在重连新版 Shizuku 助手，请稍后重试";
                rollback(shell);
                return CallTelecomCommandOutcome.FAILED.appOpsFailureMessage();
            }
        } else if (!managePermission()) {
            return "此系统不允许 AgentHand 管理运营商通话";
        }
        if (!"allow".equals(original) || restoreOp != null || journal.getBoolean(COMPANION, false)) {
            if (!journal.edit().putBoolean(COMPANION, true).commit()) {
                rollback(shell);
                return "无法保存电话伴侣还原信息";
            }
            if (setCompanion(shell, true) != CallTelecomCommandOutcome.OK) {
                if (sawOldHelper) return "正在重连新版 Shizuku 助手，请稍后重试";
                rollback(shell);
                return "此系统未接受电话伴侣注册";
            }
        }
        try {
            if (!systemDialer.equals(telecom != null ? telecom.getDefaultDialerPackage() : null)) {
                rollback(shell);
                return "系统默认拨号器发生变化，已停止配置";
            }
        } catch (Throwable t) {
            rollback(shell);
            return "无法验证系统默认拨号器";
        }
        String boot = Settings.Global.getString(context.getContentResolver(), Settings.Global.BOOT_COUNT);
        if (!journal.edit().putString(PREPARED, boot).commit()) {
            rollback(shell);
            return "无法保存电话伴侣配置";
        }
        currentBootPrepared = true;
        return null;
    }

    public boolean rollback(ShellBridge shell) {
        currentBootPrepared = false;
        var journal = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean disabled = journal.edit().remove(PREPARED).commit();
        if (!journal.getBoolean(COMPANION, false) && !journal.contains(PREVIOUS_OP)) return disabled;
        if (shell == null) return false;
        boolean restored = disabled;
        if (journal.getBoolean(COMPANION, false)) {
            if (setCompanion(shell, false) == CallTelecomCommandOutcome.OK) {
                if (!journal.edit().remove(COMPANION).commit()) restored = false;
            } else restored = false;
        }
        String original = journal.getString(PREVIOUS_OP, null);
        if (original != null) {
            String current = readOp(shell);
            String normalized = "errored".equals(original) ? "deny" : original;
            boolean reverted = current != null && (!"allow".equals(current)
                    || (setAppOp(shell, normalized) == CallTelecomCommandOutcome.OK && original.equals(readOp(shell))));
            if (reverted) {
                if (!journal.edit().remove(PREVIOUS_OP).commit()) restored = false;
            } else restored = false;
        }
        return restored;
    }

    private String readOp(ShellBridge shell) {
        try {
            Bundle b = shell.runCallTelecomOp(ShellBridge.CALL_TELECOM_OP_GET_APPOP, user, pkg, "");
            if (checkOldHelper(b)) return null;
            if (b == null || b.getInt("exitCode", -1) != 0) return null;
            return CallPolicy.previousAppOpMode(b.getString("output", ""));
        } catch (Exception e) {
            return null;
        }
    }

    private CallTelecomCommandOutcome setAppOp(ShellBridge shell, String mode) {
        return runOp(shell, ShellBridge.CALL_TELECOM_OP_SET_APPOP, mode);
    }

    private CallTelecomCommandOutcome setCompanion(ShellBridge shell, boolean enabled) {
        return runOp(shell, ShellBridge.CALL_TELECOM_OP_SET_COMPANION, enabled ? "1" : "0");
    }

    private CallTelecomCommandOutcome runOp(ShellBridge shell, int op, String arg) {
        try {
            Bundle b = shell.runCallTelecomOp(op, user, pkg, arg);
            if (checkOldHelper(b)) return CallTelecomCommandOutcome.FAILED;
            if (b == null) return CallTelecomCommandOutcome.FAILED;
            return CallTelecomCommandOutcome.classify(b.getInt("exitCode", -1), b.getString("output", ""));
        } catch (Exception e) {
            return CallTelecomCommandOutcome.FAILED;
        }
    }

    private boolean checkOldHelper(Bundle b) {
        if (b != null && b.getBoolean("old_helper", false)) {
            sawOldHelper = true;
            ShellManager.get().rebindShizukuUserServiceIfNeeded(context);
            return true;
        }
        return false;
    }
}