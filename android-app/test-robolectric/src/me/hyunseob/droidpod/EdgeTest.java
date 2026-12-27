package me.hyunseob.droidpod;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import org.robolectric.annotation.*;
import android.net.Uri;
import android.telecom.Call;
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
public class EdgeTest {
    Application app;
    CallManager manager;
    String number = "+12025550123";
    @Before public void setup(){
        app=RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(android.Manifest.permission.CALL_PHONE);
        ReflectionHelpers.setStaticField(CallManager.class,"instance",null);
        manager = CallManager.get(app);
    }
    @Test public void unknownNumberThenDifferentNumber() throws Exception {
        assertTrue(manager.rpcDial(new JSONObject().put("number",number).put("goal","for A only")).getBoolean("ok"));
        Call c=org.robolectric.shadow.api.Shadow.newInstanceOf(Call.class);
        shadowOf(c).setState(Call.STATE_DIALING);
        Call.Details d=org.robolectric.shadow.api.Shadow.newInstanceOf(Call.Details.class);
        ReflectionHelpers.setField(d,"mCallDirection",Call.Details.DIRECTION_OUTGOING);
        shadowOf(c).setDetails(d);
        manager.onCallAdded(null,c);
        ReflectionHelpers.setField(d,"mHandle",Uri.fromParts("tel","+12025550124",null));
        shadowOf(c).setDetails(d);
        manager.onCallChanged(null,c);
        java.util.Map<?,?> tracked=ReflectionHelpers.getField(manager,"tracked");
        Object t=tracked.get(c);
        java.util.concurrent.ExecutorService io=ReflectionHelpers.getField(manager,"io");
        java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
        io.submit(()->{latch.await(); return null;});
        try {
            shadowOf(c).setState(Call.STATE_ACTIVE);
            manager.onCallChanged(null,c);
            boolean starting=ReflectionHelpers.getField(manager,"aiStarting");
            String goal=ReflectionHelpers.getField(t,"goal");
            assertFalse("actual="+c.getDetails().getHandle().getSchemeSpecificPart()+" goal="+goal+" aiStarting="+starting,starting||goal!=null);
        } finally {latch.countDown();io.submit(()->{}).get(5,java.util.concurrent.TimeUnit.SECONDS);}
    }
    @Test public void staleEditorMustNotRecreateDeletedTask() throws Exception {
        long at=System.currentTimeMillis()+3600000L;
        String id=manager.rpcTasks(new JSONObject().put("action","create_dial").put("number",number).put("at_ms",at)).getString("task_id");
        manager.rpcTasks(new JSONObject().put("action","delete_dial").put("task_id",id));
        ScheduledDialStore store=new ScheduledDialStore(app);
        assertNull(store.get(id));
        String result=manager.saveScheduledDial(id,number,"A","new goal","",at,0);
        ScheduledDialStore.Task t=store.get(id);
        assertTrue("error="+result+" status="+(t==null?"absent":t.status),t==null && result!=null);
    }
    @Test public void explicitNullTimeMustNotCall() throws Exception {
        JSONObject r=manager.rpcDial(new JSONObject().put("number",number).put("schedule_at",JSONObject.NULL));
        assertEquals(r.toString(),0,shadowOf(app.getSystemService(TelecomManager.class)).getAllOutgoingCalls().size());
    }
    @Test public void selectorTextAlsoMatchesDescription() throws Exception {
        Selector s=new Selector("Send to Alex",null,null,null,null,null,null,null);
        assertEquals(Selector.EXACT,s.match("","Send to Alex","","com.example:id/dm_send_btn","ImageButton"));
    }
    @Test public void changingNumberShouldNotRetainOldName() throws Exception {
        long at=System.currentTimeMillis()+3600000L;
        assertNull(manager.saveScheduledDial(null,number,"Alice","goal","",at,0));
        ScheduledDialStore store=new ScheduledDialStore(app);
        String id=store.list().get(0).id;
        JSONObject r=manager.rpcTasks(new JSONObject().put("action","update_dial").put("task_id",id).put("number","+12025550124"));
        ScheduledDialStore.Task t=store.get(id);
        assertFalse(r+" stored="+t.name+" / "+t.number,"Alice".equals(t.name)&&!t.number.equals(number));
    }

    @Implements(ClipboardManager.class)
    public static class ClipReadFailure {
        static boolean fail;
        static ClipData data;
        @Implementation protected ClipData getPrimaryClip() {
            if(fail)throw new SecurityException("simulated read failure");
            return data;
        }
        @Implementation protected void setPrimaryClip(ClipData c){data=c;}
        @Implementation protected void clearPrimaryClip(){data=null;}
    }
    @Test @Config(shadows={ClipReadFailure.class})
    public void failedReadMustNotOverwrite() throws Exception {
        A11y a=new A11y();
        ClipboardManager cm=a.service.getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("user","old"));
        boolean ok=ReflectionHelpers.callInstanceMethod(a.service,"setLocalClipText",ReflectionHelpers.ClassParameter.from(String.class,"temporary"));
        assertTrue(ok);
        assertEquals("temporary",cm.getPrimaryClip().getItemAt(0).getText().toString());
        cm.setPrimaryClip(ClipData.newPlainText("user","new"));
        ClipReadFailure.fail=true;
        try { ReflectionHelpers.callInstanceMethod(a.service,"restoreLocalClip"); }
        finally { ClipReadFailure.fail=false; }
        assertEquals("new",cm.getPrimaryClip().getItemAt(0).getText().toString());
        assertFalse((Boolean) ReflectionHelpers.getField(a.service, "localClipSaved"));
        assertNull(ReflectionHelpers.getField(a.service, "savedLocalClip"));
        assertNull(ReflectionHelpers.getField(a.service, "ourLocalClipToken"));
    }

    @Test public void unknownNumberThenMatchingNumberBindsAndStartsAi() throws Exception {
        assertTrue(manager.rpcDial(new JSONObject().put("number", number).put("goal", "for A only")).getBoolean("ok"));
        Call c = org.robolectric.shadow.api.Shadow.newInstanceOf(Call.class);
        shadowOf(c).setState(Call.STATE_DIALING);
        Call.Details d = org.robolectric.shadow.api.Shadow.newInstanceOf(Call.Details.class);
        ReflectionHelpers.setField(d, "mCallDirection", Call.Details.DIRECTION_OUTGOING);
        shadowOf(c).setDetails(d);
        manager.onCallAdded(null, c);
        // 缺号阶段不应提前消费 pendingOutgoing
        assertNotNull(ReflectionHelpers.getField(manager, "pendingOutgoing"));
        ReflectionHelpers.setField(d, "mHandle", Uri.fromParts("tel", number, null));
        shadowOf(c).setDetails(d);
        manager.onCallChanged(null, c);
        assertNull(ReflectionHelpers.getField(manager, "pendingOutgoing"));
        java.util.Map<?, ?> tracked = ReflectionHelpers.getField(manager, "tracked");
        Object t = tracked.get(c);
        assertEquals("for A only", ReflectionHelpers.getField(t, "goal"));
        java.util.concurrent.ExecutorService io = ReflectionHelpers.getField(manager, "io");
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        io.submit(() -> { latch.await(); return null; });
        try {
            shadowOf(c).setState(Call.STATE_ACTIVE);
            manager.onCallChanged(null, c);
            assertTrue((Boolean) ReflectionHelpers.getField(manager, "aiStarting"));
        } finally {
            latch.countDown();
            io.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test public void permanentlyUnknownNumberNeverBindsOrStartsAi() throws Exception {
        assertTrue(manager.rpcDial(new JSONObject().put("number", number).put("goal", "for A only")).getBoolean("ok"));
        Call c = org.robolectric.shadow.api.Shadow.newInstanceOf(Call.class);
        shadowOf(c).setState(Call.STATE_DIALING);
        Call.Details d = org.robolectric.shadow.api.Shadow.newInstanceOf(Call.Details.class);
        ReflectionHelpers.setField(d, "mCallDirection", Call.Details.DIRECTION_OUTGOING);
        shadowOf(c).setDetails(d);
        manager.onCallAdded(null, c);
        java.util.concurrent.ExecutorService io = ReflectionHelpers.getField(manager, "io");
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        io.submit(() -> { latch.await(); return null; });
        try {
            shadowOf(c).setState(Call.STATE_ACTIVE);
            manager.onCallChanged(null, c);
            java.util.Map<?, ?> tracked = ReflectionHelpers.getField(manager, "tracked");
            Object t = tracked.get(c);
            assertFalse((Boolean) ReflectionHelpers.getField(manager, "aiStarting"));
            assertNull(ReflectionHelpers.getField(t, "goal"));
        } finally {
            latch.countDown();
            io.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test public void boundOutgoingNumberChangedBeforeActiveStripsGoal() throws Exception {
        assertTrue(manager.rpcDial(new JSONObject().put("number", number).put("goal", "for A only").put("opening", "hi A")).getBoolean("ok"));
        Call c = org.robolectric.shadow.api.Shadow.newInstanceOf(Call.class);
        shadowOf(c).setState(Call.STATE_DIALING);
        Call.Details d = org.robolectric.shadow.api.Shadow.newInstanceOf(Call.Details.class);
        ReflectionHelpers.setField(d, "mCallDirection", Call.Details.DIRECTION_OUTGOING);
        ReflectionHelpers.setField(d, "mHandle", Uri.fromParts("tel", number, null));
        shadowOf(c).setDetails(d);
        manager.onCallAdded(null, c);
        // 接通前号码变更为 B
        ReflectionHelpers.setField(d, "mHandle", Uri.fromParts("tel", "+12025550199", null));
        shadowOf(c).setDetails(d);
        manager.onCallChanged(null, c);
        java.util.concurrent.ExecutorService io = ReflectionHelpers.getField(manager, "io");
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        io.submit(() -> { latch.await(); return null; });
        try {
            shadowOf(c).setState(Call.STATE_ACTIVE);
            manager.onCallChanged(null, c);
            java.util.Map<?, ?> tracked = ReflectionHelpers.getField(manager, "tracked");
            Object t = tracked.get(c);
            assertFalse((Boolean) ReflectionHelpers.getField(manager, "aiStarting"));
            assertNull(ReflectionHelpers.getField(t, "goal"));
            assertNull(ReflectionHelpers.getField(t, "customOpening"));
        } finally {
            latch.countDown();
            io.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test public void pendingOutgoingTimeoutDoesNotBindLateCall() throws Exception {
        assertTrue(manager.rpcDial(new JSONObject().put("number", number).put("goal", "for A only")).getBoolean("ok"));
        Call c = org.robolectric.shadow.api.Shadow.newInstanceOf(Call.class);
        shadowOf(c).setState(Call.STATE_DIALING);
        Call.Details d = org.robolectric.shadow.api.Shadow.newInstanceOf(Call.Details.class);
        ReflectionHelpers.setField(d, "mCallDirection", Call.Details.DIRECTION_OUTGOING);
        shadowOf(c).setDetails(d);
        manager.onCallAdded(null, c);
        // 模拟超过 30 秒超时后号码才出现
        ReflectionHelpers.setField(manager, "pendingOutgoingAt", android.os.SystemClock.elapsedRealtime() - 31_000L);
        ReflectionHelpers.setField(d, "mHandle", Uri.fromParts("tel", number, null));
        shadowOf(c).setDetails(d);
        manager.onCallChanged(null, c);
        java.util.Map<?, ?> tracked = ReflectionHelpers.getField(manager, "tracked");
        Object t = tracked.get(c);
        assertNull(ReflectionHelpers.getField(t, "goal"));
        assertFalse((Boolean) ReflectionHelpers.getField(t, "outgoing"));
    }

    @Test public void saveScheduledDialStatesCancelledFiredPaused() throws Exception {
        long at = System.currentTimeMillis() + 3600000L;
        ScheduledDialStore store = new ScheduledDialStore(app);

        String cancelledId = manager.rpcTasks(new JSONObject().put("action", "create_dial").put("number", number).put("at_ms", at)).getString("task_id");
        manager.cancelScheduledDial(cancelledId);
        assertEquals("invalid_action", manager.saveScheduledDial(cancelledId, number, "A", "edited", "", at + 60_000L, 0));
        assertEquals("cancelled", store.get(cancelledId).status);

        String firedId = manager.rpcTasks(new JSONObject().put("action", "create_dial").put("number", number).put("at_ms", at)).getString("task_id");
        store.updateStatus(firedId, "fired");
        assertEquals("invalid_action", manager.saveScheduledDial(firedId, number, "A", "edited", "", at + 60_000L, 0));
        assertEquals("fired", store.get(firedId).status);

        String pausedId = manager.rpcTasks(new JSONObject().put("action", "create_dial").put("number", number).put("at_ms", at)).getString("task_id");
        assertTrue(manager.toggleScheduledDialPaused(pausedId));
        assertEquals("paused", store.get(pausedId).status);
        assertNull(manager.saveScheduledDial(pausedId, number, "A", "edited paused", "", at + 60_000L, 0));
        assertEquals("paused", store.get(pausedId).status);
        assertEquals("edited paused", store.get(pausedId).goal);
    }

    @Test public void explicitNullAtMsAndUpdateDialAndNormalImmediateDial() throws Exception {
        TelecomManager tm = app.getSystemService(TelecomManager.class);
        JSONObject rNullAt = manager.rpcDial(new JSONObject().put("number", number).put("at_ms", JSONObject.NULL));
        assertFalse(rNullAt.getBoolean("ok"));
        assertEquals("invalid_args", rNullAt.getString("error_code"));
        assertEquals(0, shadowOf(tm).getAllOutgoingCalls().size());

        long at = System.currentTimeMillis() + 3600000L;
        String id = manager.rpcTasks(new JSONObject().put("action", "create_dial").put("number", number).put("at_ms", at)).getString("task_id");
        JSONObject rUpdNullWhen = manager.rpcTasks(new JSONObject().put("action", "update_dial").put("task_id", id).put("schedule_at", JSONObject.NULL));
        assertFalse(rUpdNullWhen.getBoolean("ok"));
        assertEquals("invalid_args", rUpdNullWhen.getString("error_code"));
        JSONObject rUpdNullAt = manager.rpcTasks(new JSONObject().put("action", "update_dial").put("task_id", id).put("at_ms", JSONObject.NULL));
        assertFalse(rUpdNullAt.getBoolean("ok"));
        assertEquals("invalid_args", rUpdNullAt.getString("error_code"));

        // 省略两个时间字段时应正常发起立即外呼
        JSONObject rImmediate = manager.rpcDial(new JSONObject().put("number", number).put("goal", "call now"));
        assertTrue(rImmediate.toString(), rImmediate.getBoolean("ok"));
        assertEquals(1, shadowOf(tm).getAllOutgoingCalls().size());
    }

    @Test public void changingNumberUpdatesManualDialAndIncomingTaskName() throws Exception {
        long at = System.currentTimeMillis() + 3600000L;
        assertNull(manager.saveScheduledDial(null, number, "Alice", "goal", "", at, 0));
        ScheduledDialStore dialStore = new ScheduledDialStore(app);
        String dialId = dialStore.list().get(0).id;
        // 模拟界面手动改号但仍携带旧姓名
        assertNull(manager.saveScheduledDial(dialId, "+12025550199", "Alice", "goal", "", at, 0));
        ScheduledDialStore.Task dialAfter = dialStore.get(dialId);
        assertEquals("+12025550199", dialAfter.number);
        assertFalse("Alice".equals(dialAfter.name));

        String inId = manager.saveIncomingTask(null, "Courier", number, "Alice",
                CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE, "ask", "", true, true);
        JSONObject upd = manager.rpcTasks(new JSONObject().put("action", "update_incoming").put("task_id", inId).put("number", "+12025550188"));
        assertTrue(upd.toString(), upd.getBoolean("ok"));
        IncomingTaskStore inStore = new IncomingTaskStore(app);
        CallPolicy.IncomingTaskRule inAfter = inStore.get(inId);
        assertEquals("+12025550188", inAfter.number);
        assertFalse("Alice".equals(inAfter.contactName));

        // 模拟界面编辑来电任务手动改号
        manager.saveIncomingTask(inId, "Courier", "+12025550177", inAfter.contactName,
                CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE, "ask", "", true, true);
        CallPolicy.IncomingTaskRule inManual = inStore.get(inId);
        assertEquals("+12025550177", inManual.number);
        assertFalse("Alice".equals(inManual.contactName));
    }

    @Test @Config(shadows={ClipReadFailure.class})
    public void clipRestoreHandlesUserClearedAndNormalSuccessAndShellReadFailure() throws Exception {
        A11y a = new A11y();
        ClipboardManager cm = a.service.getSystemService(ClipboardManager.class);

        // 1. 用户中途清空剪贴板时不得恢复旧内容
        cm.setPrimaryClip(ClipData.newPlainText("user", "old"));
        assertTrue((Boolean) ReflectionHelpers.callInstanceMethod(a.service, "setLocalClipText", ReflectionHelpers.ClassParameter.from(String.class, "temp1")));
        cm.clearPrimaryClip();
        ReflectionHelpers.callInstanceMethod(a.service, "restoreLocalClip");
        assertNull(cm.getPrimaryClip());
        assertFalse((Boolean) ReflectionHelpers.getField(a.service, "localClipSaved"));

        // 2. 正常场景：剪贴板仍归属本应用临时令牌时成功恢复旧内容并清理状态
        cm.setPrimaryClip(ClipData.newPlainText("user", "old2"));
        assertTrue((Boolean) ReflectionHelpers.callInstanceMethod(a.service, "setLocalClipText", ReflectionHelpers.ClassParameter.from(String.class, "temp2")));
        ReflectionHelpers.callInstanceMethod(a.service, "restoreLocalClip");
        assertNotNull(cm.getPrimaryClip());
        assertEquals("old2", cm.getPrimaryClip().getItemAt(0).getText().toString());
        assertFalse((Boolean) ReflectionHelpers.getField(a.service, "localClipSaved"));

        // 3. ShellServiceImpl 路径：读取失败不覆盖用户新内容且清理本轮保存状态
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field uf = unsafeCls.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        Object unsafe = uf.get(null);
        me.hyunseob.droidpod.shell.ShellServiceImpl shell =
                (me.hyunseob.droidpod.shell.ShellServiceImpl) unsafeCls.getMethod("allocateInstance", Class.class)
                        .invoke(unsafe, me.hyunseob.droidpod.shell.ShellServiceImpl.class);
        ReflectionHelpers.setField(shell, "clipLock", new Object());
        ReflectionHelpers.setField(shell, "clipboardManager", cm);
        cm.setPrimaryClip(ClipData.newPlainText("user", "shell-old"));
        assertEquals(me.hyunseob.droidpod.shell.ShellBridge.CLIP_SET, shell.setClipText("shell-temp"));
        cm.setPrimaryClip(ClipData.newPlainText("user", "shell-new"));
        ClipReadFailure.fail = true;
        boolean restored;
        try {
            restored = shell.restoreClip();
        } finally {
            ClipReadFailure.fail = false;
        }
        assertFalse(restored);
        assertEquals("shell-new", cm.getPrimaryClip().getItemAt(0).getText().toString());
        assertFalse((Boolean) ReflectionHelpers.getField(shell, "clipSaved"));
        assertNull(ReflectionHelpers.getField(shell, "savedClip"));
        assertNull(ReflectionHelpers.getField(shell, "ourClipToken"));
    }

    /** v1.8.5: click(node_id) 遇到同窗口瞬态刷新导致的 stale_node 时，唯一同名活节点自动重定位；歧义时绝不盲点。 */
    @Test
    public void staleNodeClickRebindsUniqueNodeAndRejectsAmbiguous() throws Exception {
        A11y a = new A11y();
        Node oldBtn = Node.of("com.car.app", "android.widget.Button", 20, 100, 300, 180)
                .text("一键热车").id("com.car.app:id/btn_heat").click();
        Node root1 = Node.of("com.car.app", "android.widget.FrameLayout", 0, 0, 320, 470).add(oldBtn);
        android.view.accessibility.AccessibilityWindowInfo win = a.app("Car", root1);

        JSONObject sc = a.service.captureScreen(new JSONObject().put("format", "json").put("only_interactive", true));
        assertEquals("一键热车", sc.getJSONArray("nodes").getJSONObject(0).optString("text"));
        int btnId = sc.getJSONArray("nodes").getJSONObject(0).getInt("id");
        android.view.accessibility.AccessibilityNodeInfo held1 = ReflectionHelpers.callInstanceMethod(
                a.service, "resolveNode", ReflectionHelpers.ClassParameter.from(int.class, btnId));

        // 模拟视图瞬态重建：旧节点 refresh()=false（the node is gone），同窗口换上新活节点（同文案）
        shadowOf(held1).setRefreshReturnValue(false);
        Node freshBtn = Node.of("com.car.app", "android.widget.Button", 20, 100, 300, 180)
                .text("一键热车").id("com.car.app:id/btn_heat").click();
        Node root2 = Node.of("com.car.app", "android.widget.FrameLayout", 0, 0, 320, 470).add(freshBtn);
        shadowOf(win).setRoot(root2.info);
        root2.into(win);
        shadowOf(a.service).setRootInActiveWindow(root2.info);

        try {
            a.service.click(new JSONObject().put("node_id", btnId)
                    .put("_require_original_node", true).put("return_tree", false));
            fail("Agent clicks must not silently switch to a different node");
        } catch (BridgeException expected) {
            assertEquals("stale_node", expected.code);
            assertEquals(BridgeException.NOT_SENT, expected.outcome);
        }

        JSONObject clickRes = a.service.click(new JSONObject().put("node_id", btnId).put("return_tree", false));
        assertEquals(BridgeException.SENT, clickRes.optString("outcome"));
        assertTrue("expected stale_node_rebound=true, got: " + clickRes, clickRes.optBoolean("stale_node_rebound", false));

        // 歧义场景：同窗口存在 2 个同名按钮 -> 必须照常抛 stale_node，绝不盲点
        JSONObject sc2 = a.service.captureScreen(new JSONObject().put("format", "json").put("only_interactive", true));
        int btnId2 = sc2.getJSONArray("nodes").getJSONObject(0).getInt("id");
        android.view.accessibility.AccessibilityNodeInfo held2 = ReflectionHelpers.callInstanceMethod(
                a.service, "resolveNode", ReflectionHelpers.ClassParameter.from(int.class, btnId2));
        shadowOf(held2).setRefreshReturnValue(false);
        Node dup1 = Node.of("com.car.app", "android.widget.Button", 20, 100, 300, 180).text("一键热车").click();
        Node dup2 = Node.of("com.car.app", "android.widget.Button", 20, 200, 300, 280).text("一键热车").click();
        Node root3 = Node.of("com.car.app", "android.widget.FrameLayout", 0, 0, 320, 470).add(dup1, dup2);
        shadowOf(win).setRoot(root3.info);
        root3.into(win);
        shadowOf(a.service).setRootInActiveWindow(root3.info);

        try {
            a.service.click(new JSONObject().put("node_id", btnId2).put("return_tree", false));
            fail("ambiguous stale_node must not rebound blindly");
        } catch (BridgeException expected) {
            assertEquals("stale_node", expected.code);
        }
    }
}
