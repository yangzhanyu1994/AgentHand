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
        ScheduledDialStore store = new ScheduledDialStore(context);
        for (ScheduledDialStore.Task t : store.list()) {
            if (id.equals(t.id) && "pending".equals(t.status)) {
                try {
                    org.json.JSONObject res = CallManager.get(context).rpcDial(new org.json.JSONObject()
                            .put("number", t.number)
                            .put("goal", t.goal)
                            .put("opening", t.opening)
                            .put("sim_slot", t.simSlot)
                            .put("scheduled_task_id", t.id));
                    store.updateStatus(id, res != null && res.optBoolean("ok", false) ? "fired" : "failed");
                } catch (Exception e) {
                    store.updateStatus(id, "failed");
                }
                break;
            }
        }
    }
}