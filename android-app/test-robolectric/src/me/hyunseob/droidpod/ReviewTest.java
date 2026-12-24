package me.hyunseob.droidpod;
import android.app.Application;
import android.content.*;
import android.net.Uri;
import android.telecom.TelecomManager;
import me.hyunseob.droidpod.calls.*;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
public class ReviewTest {
    Application app;
    CallManager manager;
    final String number = "+12025550123";
    @Before public void setUp(){
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(android.Manifest.permission.CALL_PHONE);
        ReflectionHelpers.setStaticField(CallManager.class,"instance",null);
        manager = CallManager.get(app);
    }
    @Test public void invalidScheduleShouldNotDial() throws Exception {
        TelecomManager tm=app.getSystemService(TelecomManager.class);
        JSONObject r=manager.rpcDial(new JSONObject().put("number",number).put("schedule_at","25:61"));
        assertEquals(r.toString(),0,shadowOf(tm).getAllOutgoingCalls().size());
        assertFalse(r.toString(),r.optBoolean("ok"));
        assertTrue(new ScheduledDialStore(app).list().isEmpty());
    }
    @Test public void unresolvedNameShouldNotMatchStranger() throws Exception {
        JSONObject r=manager.rpcTasks(new JSONObject().put("action","create_incoming").put("contact_name","Missing Contact").put("instruction","test"));
        assertNull(r.toString(),CallPolicy.matchIncomingTask(new IncomingTaskStore(app).list(),number));
        assertFalse(r.toString(),r.optBoolean("ok"));
    }
    private String create() throws Exception {
        return manager.rpcTasks(new JSONObject().put("action","create_dial").put("number",number)
              .put("at_ms",System.currentTimeMillis()+3600000L)).getString("task_id");
    }
    @Test public void updateShouldPreservePause() throws Exception {
        String id=create();
        manager.rpcTasks(new JSONObject().put("action","toggle_dial").put("enabled",false).put("task_id",id));
        assertEquals("paused",new ScheduledDialStore(app).get(id).status);
        JSONObject r=manager.rpcTasks(new JSONObject().put("action","update_dial").put("task_id",id).put("goal","changed"));
        assertEquals(r.toString(),"paused",new ScheduledDialStore(app).get(id).status);
    }
    @Test public void unresolvedUpdateShouldFail() throws Exception {
        String id=create();
        ScheduledDialStore.Task before=new ScheduledDialStore(app).get(id);
        JSONObject r=manager.rpcTasks(new JSONObject().put("action","update_dial").put("task_id",id).put("contact_name","Unknown Name"));
        ScheduledDialStore.Task t=new ScheduledDialStore(app).get(id);
        assertFalse(t.name+" / "+t.number+" "+r,r.optBoolean("ok"));
        assertEquals(before.number,t.number);
        assertEquals(before.name,t.name);
        assertEquals(before.atMs,t.atMs);
        assertEquals(before.status,t.status);
    }
    @Test public void preserveUserClip() throws Exception {
        A11y a=new A11y();
        ClipboardManager cm=a.service.getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("user","old"));
        boolean ok=ReflectionHelpers.callInstanceMethod(a.service,"setLocalClipText",ReflectionHelpers.ClassParameter.from(String.class,"temporary"));
        assertTrue(ok);
        cm.setPrimaryClip(ClipData.newRawUri("user", Uri.parse("content://example/image")));
        ReflectionHelpers.callInstanceMethod(a.service,"restoreLocalClip");
        assertNotNull(cm.getPrimaryClip());
        assertEquals(Uri.parse("content://example/image"),cm.getPrimaryClip().getItemAt(0).getUri());
    }

    @Test public void timeoutMustNotWriteAfterReturn() throws Exception {
        A11y a=new A11y();
        ClipboardManager cm=a.service.getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("user","old"));
        java.util.concurrent.FutureTask<Boolean> job=new java.util.concurrent.FutureTask<>(() ->
              ReflectionHelpers.callInstanceMethod(a.service,"setLocalClipText",ReflectionHelpers.ClassParameter.from(String.class,"temporary")));
        new Thread(job).start();
        assertFalse(job.get(3,java.util.concurrent.TimeUnit.SECONDS));
        shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("old",cm.getPrimaryClip().getItemAt(0).getText().toString());
    }
    @Test public void firstDialMustNotUseSecondGoal() throws Exception {
        assertTrue(manager.rpcDial(new JSONObject().put("number",number).put("goal","first goal")).getBoolean("ok"));
        JSONObject second=manager.rpcDial(new JSONObject().put("number","+12025550124").put("goal","second goal"));
        if (!second.optBoolean("ok")) {
            assertEquals(1,shadowOf(app.getSystemService(TelecomManager.class)).getAllOutgoingCalls().size());
        }
        android.telecom.Call call=org.robolectric.shadow.api.Shadow.newInstanceOf(android.telecom.Call.class);
        shadowOf(call).setState(android.telecom.Call.STATE_DIALING);
        android.telecom.Call.Details details=org.robolectric.shadow.api.Shadow.newInstanceOf(android.telecom.Call.Details.class);
        ReflectionHelpers.setField(details,"mHandle",Uri.fromParts("tel",number,null));
        ReflectionHelpers.setField(details,"mCallDirection",android.telecom.Call.Details.DIRECTION_OUTGOING);
        shadowOf(call).setDetails(details);
        manager.onCallAdded(null,call);
        java.util.Map<?,?> tracked=ReflectionHelpers.getField(manager,"tracked");
        Object t=tracked.get(call);
        assertEquals(number,ReflectionHelpers.getField(t,"number"));
        assertEquals("first goal",ReflectionHelpers.getField(t,"goal"));
    }

    @Test public void detailChangeAfterTakeoverMustNotRestart() throws Exception {
        android.telecom.Call call=org.robolectric.shadow.api.Shadow.newInstanceOf(android.telecom.Call.class);
        shadowOf(call).setState(android.telecom.Call.STATE_ACTIVE);
        manager.onCallAdded(null,call);
        java.util.Map<?,?> tracked=ReflectionHelpers.getField(manager,"tracked");
        Object t=tracked.get(call);
        ReflectionHelpers.setField(t,"answeredByAi",true);
        ReflectionHelpers.setField(t,"takeover",true);
        ReflectionHelpers.setField(t,"endReason","user_takeover");
        java.util.concurrent.ExecutorService io=ReflectionHelpers.getField(manager,"io");
        java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
        io.submit(()->{latch.await(); return null;});
        try {
            manager.onCallChanged(null,call);
            boolean starting=ReflectionHelpers.getField(manager,"aiStarting");
            assertFalse("startAi queued after user_takeover",starting);
        } finally {
            latch.countDown();
            io.submit(()->{}).get(5,java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test public void scheduleEdgeCasesImmediatePastAndInvalidUpdate() throws Exception {
        TelecomManager tm = app.getSystemService(TelecomManager.class);
        // 省略时间字段允许立即拨号
        JSONObject imm = manager.rpcDial(new JSONObject().put("number", number).put("goal", "now"));
        assertTrue(imm.toString(), imm.optBoolean("ok"));
        assertEquals(1, shadowOf(tm).getAllOutgoingCalls().size());

        // 过期时间与非法 at_ms 均拒拨且不入库
        JSONObject past = manager.rpcDial(new JSONObject().put("number", number).put("at_ms", System.currentTimeMillis() - 10_000L));
        assertFalse(past.toString(), past.optBoolean("ok"));
        assertEquals(1, shadowOf(tm).getAllOutgoingCalls().size());
        assertTrue(new ScheduledDialStore(app).list().isEmpty());

        // 合法未来预约不立即拨号并入库
        long futureMs = System.currentTimeMillis() + 3600_000L;
        JSONObject sched = manager.rpcDial(new JSONObject().put("number", number).put("at_ms", futureMs));
        assertTrue(sched.toString(), sched.optBoolean("ok"));
        assertTrue(sched.optBoolean("scheduled"));
        assertEquals(1, shadowOf(tm).getAllOutgoingCalls().size());
        String id = sched.getString("task_id");

        // update_dial 显式传入无效时间不得静默沿用旧时间
        JSONObject badUpd = manager.rpcTasks(new JSONObject().put("action", "update_dial").put("task_id", id).put("schedule_at", "25:61"));
        assertFalse(badUpd.toString(), badUpd.optBoolean("ok"));
        assertEquals(futureMs, new ScheduledDialStore(app).get(id).atMs);

        // 暂停后编辑不得恢复 pending，且模拟闹钟触发不得拨号
        manager.rpcTasks(new JSONObject().put("action", "toggle_dial").put("task_id", id).put("enabled", false));
        JSONObject upd = manager.rpcTasks(new JSONObject().put("action", "update_dial").put("task_id", id).put("goal", "paused-edit"));
        assertTrue(upd.toString(), upd.optBoolean("ok"));
        assertEquals("paused", new ScheduledDialStore(app).get(id).status);
        new DialAlarmReceiver().onReceive(app, new Intent(DialAlarm.ACTION).putExtra(DialAlarm.EXTRA_TASK_ID, id));
        assertEquals(1, shadowOf(tm).getAllOutgoingCalls().size());

        // 已取消任务拒绝编辑
        manager.rpcTasks(new JSONObject().put("action", "cancel_dial").put("task_id", id));
        JSONObject cancelledUpd = manager.rpcTasks(new JSONObject().put("action", "update_dial").put("task_id", id).put("goal", "after-cancel"));
        assertFalse(cancelledUpd.toString(), cancelledUpd.optBoolean("ok"));
        assertEquals("cancelled", new ScheduledDialStore(app).get(id).status);
    }

    @Test public void incomingTaskWildcardAndUnresolvedUpdateAndUnrelatedOutgoing() throws Exception {
        // 明确不指定号码和姓名的通用规则可匹配任意来电
        JSONObject wc = manager.rpcTasks(new JSONObject().put("action", "create_incoming").put("instruction", "通用代接"));
        assertTrue(wc.toString(), wc.optBoolean("ok"));
        assertNotNull(CallPolicy.matchIncomingTask(new IncomingTaskStore(app).list(), "+12025559999"));

        // update_incoming 传入无法解析的新姓名必须失败并保留原号码
        JSONObject named = manager.rpcTasks(new JSONObject().put("action", "create_incoming")
                .put("number", number).put("instruction", "定向"));
        assertTrue(named.toString(), named.optBoolean("ok"));
        String inId = named.getString("task_id");
        JSONObject badInUpd = manager.rpcTasks(new JSONObject().put("action", "update_incoming")
                .put("task_id", inId).put("contact_name", "No Such Person"));
        assertFalse(badInUpd.toString(), badInUpd.optBoolean("ok"));
        assertEquals(CallPolicy.incomingNumber(number), new IncomingTaskStore(app).get(inId).number);

        // 发起外呼后收到不同号码的手动外呼，绝不能把 pendingOutgoing 串绑给无关外呼
        assertTrue(manager.rpcDial(new JSONObject().put("number", number).put("goal", "target goal")).getBoolean("ok"));
        android.telecom.Call unrelated = org.robolectric.shadow.api.Shadow.newInstanceOf(android.telecom.Call.class);
        shadowOf(unrelated).setState(android.telecom.Call.STATE_DIALING);
        android.telecom.Call.Details dOther = org.robolectric.shadow.api.Shadow.newInstanceOf(android.telecom.Call.Details.class);
        ReflectionHelpers.setField(dOther, "mHandle", Uri.fromParts("tel", "+12025558888", null));
        ReflectionHelpers.setField(dOther, "mCallDirection", android.telecom.Call.Details.DIRECTION_OUTGOING);
        shadowOf(unrelated).setDetails(dOther);
        manager.onCallAdded(null, unrelated);
        java.util.Map<?, ?> tracked = ReflectionHelpers.getField(manager, "tracked");
        Object otherTracked = tracked.get(unrelated);
        assertNull("unrelated outgoing call must not inherit goal", ReflectionHelpers.getField(otherTracked, "goal"));
    }

    @Test public void localClipClearAndNewTextPreserved() throws Exception {
        A11y a = new A11y();
        ClipboardManager cm = a.service.getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("user", "old"));
        assertTrue((Boolean) ReflectionHelpers.callInstanceMethod(a.service, "setLocalClipText",
                ReflectionHelpers.ClassParameter.from(String.class, "temp1")));
        // 正常还原
        ReflectionHelpers.callInstanceMethod(a.service, "restoreLocalClip");
        assertEquals("old", cm.getPrimaryClip().getItemAt(0).getText().toString());

        // 用户中途主动清空剪贴板，还原不得把旧文本写回
        assertTrue((Boolean) ReflectionHelpers.callInstanceMethod(a.service, "setLocalClipText",
                ReflectionHelpers.ClassParameter.from(String.class, "temp2")));
        cm.clearPrimaryClip();
        ReflectionHelpers.callInstanceMethod(a.service, "restoreLocalClip");
        assertFalse(cm.hasPrimaryClip());

        // 用户中途复制新文本，还原不得覆盖
        cm.setPrimaryClip(ClipData.newPlainText("user", "old2"));
        assertTrue((Boolean) ReflectionHelpers.callInstanceMethod(a.service, "setLocalClipText",
                ReflectionHelpers.ClassParameter.from(String.class, "temp3")));
        cm.setPrimaryClip(ClipData.newPlainText("user", "fresh-user-text"));
        ReflectionHelpers.callInstanceMethod(a.service, "restoreLocalClip");
        assertEquals("fresh-user-text", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }
}
