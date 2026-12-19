package me.hyunseob.droidpod.calls;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public final class DialAlarm {
    public static final String ACTION = "me.hyunseob.droidpod.CALL_DIAL_ALARM";
    public static final String EXTRA_TASK_ID = "task_id";

    private DialAlarm() {}

    /** 返回 true 表示已注册精确闹钟，false 表示因无权限或系统拒绝降级为非精确闹钟。 */
    public static boolean schedule(Context ctx, String taskId, long atMs) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return false;
        PendingIntent pi = pending(ctx, taskId);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (am.canScheduleExactAlarms()) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
                    return true;
                } catch (SecurityException ignored) {
                    // 精确闹钟权限被撤销时安全降级，避免进程崩溃
                }
            }
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
            return true;
        }
        am.setExact(AlarmManager.RTC_WAKEUP, atMs, pi);
        return true;
    }

    /** 取消指定预约外呼任务已注册的系统闹钟。 */
    public static void cancel(Context ctx, String taskId) {
        if (taskId == null || taskId.isEmpty()) return;
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = pending(ctx, taskId);
        if (am != null) am.cancel(pi);
        pi.cancel();
    }

    public static PendingIntent pending(Context ctx, String taskId) {
        Intent i = new Intent(ctx, DialAlarmReceiver.class);
        i.setAction(ACTION);
        i.putExtra(EXTRA_TASK_ID, taskId);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx, taskId.hashCode(), i, flags);
    }
}