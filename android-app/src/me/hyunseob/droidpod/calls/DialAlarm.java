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

    public static void schedule(Context ctx, String taskId, long atMs) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = pending(ctx, taskId);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
        } else {
            am.setExact(AlarmManager.RTC_WAKEUP, atMs, pi);
        }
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