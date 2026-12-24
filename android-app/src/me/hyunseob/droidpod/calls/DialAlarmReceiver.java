package me.hyunseob.droidpod.calls;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class DialAlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !DialAlarm.ACTION.equals(intent.getAction())) return;
        String id = intent.getStringExtra(DialAlarm.EXTRA_TASK_ID);
        if (id == null || id.isEmpty()) return;
        CallManager.get(context).fireScheduledDial(id);
    }
}