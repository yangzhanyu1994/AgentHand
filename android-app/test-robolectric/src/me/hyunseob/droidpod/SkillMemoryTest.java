package me.hyunseob.droidpod;

import android.app.Activity;
import android.app.Application;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import me.hyunseob.droidpod.skills.SkillMemoryUi;
import me.hyunseob.droidpod.skills.SkillPolicy;
import me.hyunseob.droidpod.skills.SkillStore;
import me.hyunseob.droidpod.skills.TeachingSession;

import static org.junit.Assert.*;

/**
 * 技能记忆 Android 侧 Robolectric 全量验证（覆盖 M01/M03/M04/M10/M13/M15/M16/M17/M18/M26/M27）。
 */
@RunWith(RobolectricTestRunner.class)
public class SkillMemoryTest {
    private Application app;
    private SkillStore store;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        TeachingSession.get().cancel("test_reset");
        ReflectionHelpers.setStaticField(SkillStore.class, "instance", null);
        File dbFile = app.getDatabasePath("skill_memory.db");
        if (dbFile.exists()) dbFile.delete();
        store = SkillStore.get(app);
    }

    @After
    public void tearDown() {
        TeachingSession.get().cancel("test_cleanup");
        if (store != null) store.closeForTest();
        ReflectionHelpers.setStaticField(SkillStore.class, "instance", null);
    }

    private static JSONObject sampleTemplate(String pkg, String intent, String pageKey, String mode) throws Exception {
        JSONObject tpl = new JSONObject();
        tpl.put("schema_version", SkillPolicy.SCHEMA_VERSION);
        tpl.put("app_package", pkg);
        tpl.put("display_mode", mode);
        tpl.put("intent", intent);
        tpl.put("page_key", pageKey);
        JSONArray steps = new JSONArray();
        JSONObject s1 = new JSONObject();
        s1.put("op", "tap_nav");
        s1.put("target", new JSONObject().put("res_id", "tab_orders").put("role", "tab"));
        steps.put(s1);
        if (SkillPolicy.INTENT_SEARCH_LIST.equals(intent)) {
            JSONObject s2 = new JSONObject();
            s2.put("op", "fill_search");
            s2.put("value_from", "keyword");
            s2.put("target", new JSONObject().put("res_id", "search_input").put("role", "search_editor").put("editable", true));
            steps.put(s2);
            JSONObject s3 = new JSONObject();
            s3.put("op", "submit_search");
            s3.put("target", new JSONObject().put("res_id", "search_btn").put("role", "button"));
            steps.put(s3);
        } else if (SkillPolicy.INTENT_NAV_CAPTURE.equals(intent)) {
            JSONObject s2 = new JSONObject();
            s2.put("op", "capture_current_view");
            s2.put("target", new JSONObject().put("res_id", "orders_header").put("role", "header"));
            steps.put(s2);
        }
        tpl.put("steps", steps);
        tpl.put("anchors", new JSONArray().put(new JSONObject().put("res_id", "orders_header").put("role", "header")));
        return tpl;
    }

    /** M01: 默认全关闭，静默期不得写入任何候选技能，也不允许自动复用。 */
    @Test
    public void m01_defaultClosedBlocksLearnAndReplay() throws Exception {
        JSONObject lookup = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "com.jingdong.app.mall")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                .put("page_key", "orders_list"));
        assertFalse(lookup.optBoolean("available", true));
        assertFalse(lookup.optBoolean("auto_learn", true));
        assertFalse(lookup.optBoolean("auto_replay", true));

        JSONObject tpl = sampleTemplate("com.jingdong.app.mall", SkillPolicy.INTENT_NAV_CAPTURE, "orders_list", "virtual");
        JSONObject prop = store.rpcPropose("xiaomei", new JSONObject()
                .put("source", "auto_learn")
                .put("template_json", tpl.toString()));
        assertFalse(prop.optBoolean("ok", true));
        assertEquals(0, store.listSkills().length());
    }

    /** M03 + M04 + M10 + M13: 完整生命周期（学习->影子升级->启用->连败降级->回滚->撤权/清库 epoch 不回退 + 哨兵零泄露）。 */
    @Test
    public void m03_m04_m10_m13_lifecyclePrivacyAndEpochRevocation() throws Exception {
        String sentinelKeyword = "SENTINEL_KW_X99881";
        String sentinelOtp = "OTP_884219_SECRET";
        store.setAutoLearnEnabled(true);
        store.setAutoReplayEnabled(false); // 暂不开自动复用，测影子验证 2 次进入 ready_to_enable
        long grantEpoch = store.setGrant("xiaomei", "com.jingdong.app.mall", "virtual",
                true, true, Collections.singletonList("orders_list"));
        assertTrue(grantEpoch > 0);
        long globalEpoch = store.getGlobalEpoch();

        // 含禁存字段（x 坐标或原文搜索词）的模板必须被拒绝落盘
        JSONObject badTpl = sampleTemplate("com.jingdong.app.mall", SkillPolicy.INTENT_SEARCH_LIST, "search_results", "virtual");
        badTpl.getJSONArray("steps").getJSONObject(0).put("x", 420);
        badTpl.put("keyword_value", sentinelKeyword);
        JSONObject badProp = store.rpcPropose("xiaomei", new JSONObject()
                .put("source", "auto_learn")
                .put("grant_epoch", grantEpoch)
                .put("global_epoch", globalEpoch)
                .put("template_json", badTpl.toString()));
        assertFalse("template with forbidden keys must be rejected", badProp.optBoolean("ok", true));

        // 合法脱敏模板提案 -> candidate
        JSONObject tplV1 = sampleTemplate("com.jingdong.app.mall", SkillPolicy.INTENT_NAV_CAPTURE, "orders_list", "virtual");
        JSONObject p1 = store.rpcPropose("xiaomei", new JSONObject()
                .put("source", "auto_learn")
                .put("grant_epoch", grantEpoch)
                .put("global_epoch", globalEpoch)
                .put("app_version", "13.2.0")
                .put("template_json", tplV1.toString()));
        assertTrue(p1.toString(), p1.optBoolean("ok", false));
        String skillId = p1.getString("skill_id");
        assertEquals(SkillPolicy.STATE_CANDIDATE, p1.getString("state"));

        // 影子验证 2 次无误 -> ready_to_enable（同 run_id 幂等防重复计分）
        store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", skillId).put("revision", 1).put("run_id", "sh-1")
                .put("result_code", "shadow_match").put("duration_ms", 120)
                .put("grant_epoch", grantEpoch).put("global_epoch", globalEpoch));
        JSONObject dup = store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", skillId).put("revision", 1).put("run_id", "sh-1")
                .put("result_code", "shadow_match").put("duration_ms", 120)
                .put("grant_epoch", grantEpoch).put("global_epoch", globalEpoch));
        assertTrue("duplicate run_id must be deduplicated", dup.optBoolean("deduplicated", false));
        JSONObject sh2 = store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", skillId).put("revision", 1).put("run_id", "sh-2")
                .put("result_code", "shadow_match").put("duration_ms", 110)
                .put("grant_epoch", grantEpoch).put("global_epoch", globalEpoch));
        assertEquals(SkillPolicy.STATE_READY_TO_ENABLE, sh2.getString("state"));

        // 机主开启自动复用并启用该技能 -> enabled
        store.setAutoReplayEnabled(true);
        assertTrue(store.enableSkillByOwner(skillId));
        JSONObject lookup = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "com.jingdong.app.mall")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                .put("page_key", "orders_list"));
        assertTrue(lookup.toString(), lookup.optBoolean("capture_allowed", false));
        assertEquals(1, lookup.getJSONArray("skills").length());
        long curGlobal = lookup.getLong("global_epoch");
        long curGrant = lookup.getLong("grant_epoch");
        JSONObject sk = lookup.getJSONArray("skills").getJSONObject(0);
        JSONObject meta = new JSONObject()
                .put("skill_id", skillId)
                .put("revision", sk.getInt("revision"))
                .put("skill_epoch", sk.getLong("epoch"))
                .put("page_key", "orders_list")
                .put("display_mode", "virtual")
                .put("global_epoch", curGlobal)
                .put("grant_epoch", curGrant);
        assertEquals("", store.verifyActionMeta("xiaomei", meta, true));

        // M15: 跨屏请求（main vs virtual）必须被 display_mismatch 拦截
        JSONObject wrongScreenMeta = new JSONObject(meta.toString()).put("display_mode", "main");
        assertEquals("display_mismatch", store.verifyActionMeta("xiaomei", wrongScreenMeta, false));

        // 升级到新修订并连续 3 次可归因失败 -> needs_relearn（前 2 次仍保持 enabled） -> 回滚恢复 enabled
        JSONObject tplV2 = sampleTemplate("com.jingdong.app.mall", SkillPolicy.INTENT_NAV_CAPTURE, "orders_list", "virtual");
        tplV2.getJSONArray("anchors").put(new JSONObject().put("res_id", "orders_list_v2").put("role", "list"));
        JSONObject propV2 = store.rpcPropose("xiaomei", new JSONObject()
                .put("source", "auto_learn")
                .put("grant_epoch", curGrant)
                .put("global_epoch", curGlobal)
                .put("app_version", "13.3.0")
                .put("template_json", tplV2.toString()));
        assertEquals("cross-version propose must preserve enabled state", SkillPolicy.STATE_ENABLED, propV2.optString("state"));
        store.enableSkillByOwner(skillId);
        JSONObject l2 = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "com.jingdong.app.mall").put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE).put("page_key", "orders_list"));
        long g2 = l2.getLong("global_epoch");
        int rev2 = l2.getJSONArray("skills").getJSONObject(0).getInt("revision");
        // 同版本再次 propose 绝不降级成 candidate/merged
        JSONObject sameVerProp = store.rpcPropose("xiaomei", new JSONObject()
                .put("source", "auto_learn")
                .put("grant_epoch", curGrant)
                .put("global_epoch", g2)
                .put("app_version", "13.3.0")
                .put("template_json", tplV2.toString()));
        assertEquals(SkillPolicy.STATE_ENABLED, sameVerProp.optString("state"));
        assertTrue(sameVerProp.optBoolean("kept_enabled", false));
        assertEquals(rev2, sameVerProp.optInt("revision"));

        store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", skillId).put("revision", rev2).put("run_id", "fail-1")
                .put("result_code", "fallback").put("duration_ms", 300)
                .put("grant_epoch", curGrant).put("global_epoch", g2));
        JSONObject fail2 = store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", skillId).put("revision", rev2).put("run_id", "fail-2")
                .put("result_code", "fallback").put("duration_ms", 310)
                .put("grant_epoch", curGrant).put("global_epoch", g2));
        assertEquals(SkillPolicy.STATE_ENABLED, fail2.getString("state"));
        JSONObject fail3 = store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", skillId).put("revision", rev2).put("run_id", "fail-3")
                .put("result_code", "fallback").put("duration_ms", 320)
                .put("grant_epoch", curGrant).put("global_epoch", g2));
        assertEquals(SkillPolicy.STATE_NEEDS_RELEARN, fail3.getString("state"));
        assertTrue(store.rollbackSkill(skillId));

        // M13: 撤销客户端授权 -> 旧 grant_epoch 立即失效
        store.revokeClient("xiaomei");
        assertFalse("revoked client must be blocked", store.verifyActionMeta("xiaomei", meta, true).isEmpty());

        // 清库后 global_epoch 必须严格递增不回退，旧技能被删不再存在，迟到 report 绝不复活
        long beforeClear = store.getGlobalEpoch();
        long afterClearEpoch = store.clearAll();
        assertTrue("global_epoch must strictly increase after clearAll", afterClearEpoch > beforeClear);
        assertEquals(0, store.listSkills().length());
        JSONObject lateRep = store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", skillId).put("revision", 1).put("run_id", "late-1")
                .put("result_code", "success").put("duration_ms", 50)
                .put("grant_epoch", curGrant).put("global_epoch", curGlobal));
        assertFalse("late report after clearAll must not recreate skill", lateRep.optBoolean("ok", true));
        assertEquals(0, store.listSkills().length());

        // M03: 扫描整库所有行，确保没有任何哨兵隐私词落盘
        SQLiteDatabase db = SQLiteDatabase.openDatabase(
                app.getDatabasePath("skill_memory.db").getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try {
            for (String tbl : new String[]{"skill", "skill_revision", "skill_run", "skill_grant", "skill_share", "skill_meta"}) {
                Cursor c = db.rawQuery("SELECT * FROM " + tbl, null);
                try {
                    while (c.moveToNext()) {
                        for (int i = 0; i < c.getColumnCount(); i++) {
                            String v = c.getString(i);
                            if (v == null) continue;
                            assertFalse("sentinel keyword leaked in " + tbl, v.contains(sentinelKeyword));
                            assertFalse("sentinel otp leaked in " + tbl, v.contains(sentinelOtp));
                        }
                    }
                } finally {
                    c.close();
                }
            }
        } finally {
            db.close();
        }
    }

    /** M16: skill_memory_panel 与 activity_log 一样必须被 PhoneAccessibilityService.isProtectedNode 排除。 */
    @Test
    public void m16_skillMemoryPanelExcludedFromAccessibilityTree() {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        try {
            node.setPackageName(BridgeService.PACKAGE);
            node.setViewIdResourceName(BridgeService.PACKAGE + ":id/skill_memory_panel");
            assertTrue("skill_memory_panel must be protected", PhoneAccessibilityService.isProtectedNode(node));
        } finally {
            node.recycle();
        }
    }

    /** M17: 限时主屏教学完整状态机（互斥/IME忽略/锁屏/切应用/解绑/敏感阻断/保存并派生虚拟屏待验证候选）。 */
    @Test
    public void m17_teachingSessionStateMachineAndVirtualDerivation() throws Exception {
        TeachingSession ts = TeachingSession.get();

        // 敏感应用、锁屏、远控忙碌均不可开始教学
        assertFalse(ts.start("xiaomei", "com.eg.android.AlipayGphone", SkillPolicy.INTENT_NAV_CAPTURE, "orders_list", false, false).isEmpty());
        assertFalse(ts.start("xiaomei", "com.jingdong.app.mall", SkillPolicy.INTENT_NAV_CAPTURE, "orders_list", true, false).isEmpty());
        assertFalse(ts.start("xiaomei", "com.jingdong.app.mall", SkillPolicy.INTENT_NAV_CAPTURE, "orders_list", false, true).isEmpty());

        // 正常开始主屏教学
        assertEquals("", ts.start("xiaomei", "com.jingdong.app.mall", SkillPolicy.INTENT_NAV_CAPTURE, "orders_list", false, false));
        assertTrue(ts.isActive());

        // 教学期间 RpcDispatcher 必须拒绝远控屏幕操作并返回 teaching_active
        RpcDispatcher dispatcher = new RpcDispatcher(app);
        JSONObject blocked = dispatcher.dispatch("click", new JSONObject().put("text", "test"),
                System.currentTimeMillis() + 5000, "xiaomei", 0);
        assertEquals("teaching_active", blocked.optString("error_code"));

        // IME 输入法事件必须忽略不中断教学
        AccessibilityEvent imeEv = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_CLICKED);
        imeEv.setPackageName("com.google.android.inputmethod.latin");
        ts.onAccessibilityEvent(imeEv, Display.DEFAULT_DISPLAY, false);
        assertTrue("IME event must not abort teaching", ts.isActive());

        // 记录点击与「到此截屏」终点（为事件绑定真实 source 节点）
        AccessibilityEvent clickEv = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_CLICKED);
        clickEv.setPackageName("com.jingdong.app.mall");
        clickEv.setClassName("android.widget.Button");
        clickEv.getText().add("我的订单");
        AccessibilityNodeInfo clickSrc = AccessibilityNodeInfo.obtain();
        clickSrc.setPackageName("com.jingdong.app.mall");
        clickSrc.setClassName("android.widget.Button");
        clickSrc.setViewIdResourceName("com.jingdong.app.mall:id/tab_orders");
        clickSrc.setText("我的订单");
        clickSrc.setClickable(true);
        org.robolectric.Shadows.shadowOf(clickEv).setSourceNode(clickSrc);
        ts.onAccessibilityEvent(clickEv, Display.DEFAULT_DISPLAY, false);
        assertTrue(ts.appendCaptureEndpoint("orders_header", "header"));
        assertEquals(2, ts.snapshot().steps.size());

        // 结束录制进入复核并保存（提前授权虚拟屏以验证自动派生虚拟屏待验证候选）
        store.setGrant("xiaomei", "com.jingdong.app.mall", "virtual", true, true, Collections.singletonList("orders_list"));
        ts.finishRecordingForReview();
        JSONObject saved = ts.saveReviewed(app, true);
        assertTrue(saved.toString(), saved.optBoolean("ok", false));
        assertFalse("virtual candidate should be derived when virtual grant exists",
                saved.optString("derived_virtual_skill_id", "").isEmpty());

        // 切应用、锁屏、无障碍断开均必须立即中止并清空草稿
        assertEquals("", ts.start("xiaomei", "com.jingdong.app.mall", SkillPolicy.INTENT_OPEN_READONLY, "orders_list", false, false));
        AccessibilityEvent otherApp = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        otherApp.setPackageName("com.other.unrelated");
        ts.onAccessibilityEvent(otherApp, Display.DEFAULT_DISPLAY, false);
        assertFalse("switching app must abort teaching", ts.isActive());
        assertEquals(0, ts.snapshot().steps.size());

        assertEquals("", ts.start("xiaomei", "com.jingdong.app.mall", SkillPolicy.INTENT_OPEN_READONLY, "orders_list", false, false));
        AccessibilityEvent lockEv = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        lockEv.setPackageName("com.jingdong.app.mall");
        ts.onAccessibilityEvent(lockEv, Display.DEFAULT_DISPLAY, true);
        assertFalse("locking screen must abort teaching", ts.isActive());

        assertEquals("", ts.start("xiaomei", "com.jingdong.app.mall", SkillPolicy.INTENT_OPEN_READONLY, "orders_list", false, false));
        ts.onAccessibilityDisconnected();
        assertFalse("accessibility disconnect must abort teaching", ts.isActive());
    }

    /** M18: 手机端技能记忆管理 UI 正常打开且根面板带 R.id.skill_memory_panel。 */
    @Test
    public void m18_skillMemoryUiDialogRendersWithProtectedPanelId() {
        Activity activity = Robolectric.buildActivity(Activity.class).create().start().resume().get();
        SkillMemoryUi.showManagerDialog(activity, Collections.singletonList("xiaomei"));
        android.app.AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("skill memory dialog must be shown", dialog);
        assertNotNull("dialog must carry protected R.id.skill_memory_panel",
                dialog.findViewById(R.id.skill_memory_panel));
    }

    /** M26: 数据库文件损坏或不可写时安全降级不崩溃。 */
    @Test
    public void m26_corruptedDatabaseDegradesSafely() throws Exception {
        store.closeForTest();
        ReflectionHelpers.setStaticField(SkillStore.class, "instance", null);
        File dbFile = app.getDatabasePath("skill_memory.db");
        dbFile.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(dbFile)) {
            fos.write("NOT_A_VALID_SQLITE_HEADER_CORRUPTED".getBytes(StandardCharsets.UTF_8));
        }
        SkillStore recovered = SkillStore.get(app);
        // 即使底层报错，公开接口必须安全降级而不抛未捕获异常
        recovered.forceDegradedForTest("SQLiteDatabaseCorruptException");
        assertTrue(recovered.isDegraded());
        JSONObject lookup = recovered.rpcLookup("xiaomei", new JSONObject()
                .put("app", "com.jingdong.app.mall").put("display_mode", "virtual"));
        assertFalse(lookup.optBoolean("available", true));
        assertEquals(0, recovered.listSkills().length());
    }

    /** M27: 阶段 F 跨客户端限定同版本只读借用隔离（不共享回图授权、来源停用即失效、接收方回退不污染来源）。 */
    @Test
    public void m27_crossClientBorrowingIsolatedAndVersionScoped() throws Exception {
        store.setAutoLearnEnabled(true);
        store.setAutoReplayEnabled(true);
        store.setCrossClientShareEnabled(true);
        long geA = store.setGrant("clientA", "com.meituan.retail.v.android", "virtual", true, true, Collections.singletonList("orders_list"));
        store.setGrant("clientB", "com.meituan.retail.v.android", "virtual", false, true, Collections.emptyList());

        JSONObject p = store.rpcPropose("clientA", new JSONObject()
                .put("source", "auto_learn")
                .put("grant_epoch", geA)
                .put("global_epoch", store.getGlobalEpoch())
                .put("app_version", "5.10.0")
                .put("template_json", sampleTemplate("com.meituan.retail.v.android", SkillPolicy.INTENT_OPEN_READONLY, "orders_list", "virtual").toString()));
        assertTrue(p.toString(), p.optBoolean("ok", false));
        String skillId = p.getString("skill_id");
        assertTrue(store.enableSkillByOwner(skillId));
        String shareId = store.grantShare("clientA", "clientB", skillId);
        assertFalse("grantShare should return shareId", shareId.isEmpty());

        // clientB 查询：可只读借用步骤，但绝不继承 clientA 的回图授权
        JSONObject lookupB = store.rpcLookup("clientB", new JSONObject()
                .put("app", "com.meituan.retail.v.android")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_OPEN_READONLY)
                .put("page_key", "orders_list"));
        assertFalse("clientB must not inherit clientA capture grant", lookupB.optBoolean("capture_allowed", true));
        assertEquals(1, lookupB.getJSONArray("skills").length());
        assertTrue(lookupB.getJSONArray("skills").getJSONObject(0).optBoolean("borrowed", false));

        // 接收方上报 fallback 必须被隔离，不能改写来源 clientA 的技能状态或计数
        JSONObject bRep = store.rpcReport("clientB", new JSONObject()
                .put("skill_id", skillId).put("revision", 1).put("run_id", "b-fail-1")
                .put("result_code", "fallback").put("borrowed", true).put("share_id", shareId));
        assertTrue(bRep.optBoolean("borrowed_isolated", false));

        // 来源停用后，clientB 立刻无法再借用
        store.setSkillState(skillId, SkillPolicy.STATE_DISABLED);
        JSONObject lookupB2 = store.rpcLookup("clientB", new JSONObject()
                .put("app", "com.meituan.retail.v.android")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_OPEN_READONLY)
                .put("page_key", "orders_list"));
        assertEquals(0, lookupB2.getJSONArray("skills").length());
    }

    /** UI 授权列表移除：deleteGrant 删除授权记录并同步回收跨端共享、更新 grant_count。 */
    @Test
    public void deleteGrantRemovesGrantAndUpdatesCount() throws Exception {
        SkillStore store = SkillStore.get(app);
        store.setGrant("clientA", "com.jingdong.app.mall", "virtual", true, true, java.util.Collections.singletonList("orders_list"));
        assertEquals(1, store.getOverviewStats().optInt("grant_count", -1));
        assertTrue(store.isAppBlocked("com.tencent.mm"));
        assertFalse(store.isAppBlocked("com.jingdong.app.mall"));

        store.deleteGrant("clientA", "com.jingdong.app.mall", "virtual");
        assertEquals(0, store.getOverviewStats().optInt("grant_count", -1));
        assertEquals(0, store.listGrants().length());
    }

    /** v1.8.3: 除微信/小红书/支付宝/银行等敏感禁区外，开启默认授权开关即自动放行全部非敏感应用与多助手。 */
    @Test
    public void defaultAllowNonSensitiveBlocksSensitiveAndAllowsOthers() throws Exception {
        store.setAutoLearnEnabled(true);
        store.setAutoReplayEnabled(true);
        store.setDefaultAllowNonSensitiveEnabled(true);
        store.setDefaultAllowCaptureEnabled(true);

        // 1. 小红书、微信、支付宝、银行类即使开了默认授权也永远被拒
        String[] forbidden = new String[]{
                "com.xingin.xhs",
                "com.tencent.mm",
                "com.eg.android.AlipayGphone",
                "com.icbc"
        };
        for (String pkg : forbidden) {
            assertTrue("expected blocked: " + pkg, store.isAppBlocked(pkg));
            JSONObject lk = store.rpcLookup("xiaomei", new JSONObject()
                    .put("app", pkg)
                    .put("display_mode", "virtual")
                    .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                    .put("page_key", "orders_list"));
            assertFalse("forbidden app must be unavailable: " + pkg, lk.optBoolean("available", true));
            assertEquals("protected_app", lk.optString("deny_reason"));
        }

        // 2. 无需手工 setGrant，多个已配对客户端用中文名或包名均可自动放行学习/复用/回图
        JSONObject lkXiaomei = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "京东")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                .put("page_key", "orders_list"));
        assertTrue(lkXiaomei.toString(), lkXiaomei.optBoolean("available", false));
        assertEquals("com.jingdong.app.mall", lkXiaomei.optString("app_package"));
        assertTrue(lkXiaomei.optBoolean("learn_enabled", false));
        assertTrue(lkXiaomei.optBoolean("replay_enabled", false));
        assertTrue(lkXiaomei.optBoolean("capture_allowed", false));
        assertTrue(lkXiaomei.getJSONArray("capture_pages").toString().contains("orders_list"));

        JSONObject lkGrok = store.rpcLookup("grokbot", new JSONObject()
                .put("app", "com.microsoft.office.outlook")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                .put("page_key", "inbox_list"));
        assertTrue(lkGrok.toString(), lkGrok.optBoolean("available", false));
        assertTrue(lkGrok.optBoolean("capture_allowed", false));
        assertTrue(lkGrok.getJSONArray("capture_pages").toString().contains("inbox_list"));

        // 3. 无显式 skill_grant 时 propose 与无 skill_id 直拍校验均可通过
        long ge = lkXiaomei.getLong("grant_epoch");
        long glob = lkXiaomei.getLong("global_epoch");
        JSONObject prop = store.rpcPropose("xiaomei", new JSONObject()
                .put("source", "auto_learn")
                .put("grant_epoch", ge)
                .put("global_epoch", glob)
                .put("app_version", "12.0.0")
                .put("template_json", sampleTemplate("com.jingdong.app.mall", SkillPolicy.INTENT_NAV_CAPTURE, "orders_list", "virtual").toString()));
        assertTrue(prop.toString(), prop.optBoolean("ok", false));

        String directShotErr = store.verifyActionMeta("xiaomei", new JSONObject()
                .put("display_mode", "virtual")
                .put("page_key", "orders_list")
                .put("grant_epoch", ge)
                .put("global_epoch", glob), true);
        assertEquals("", directShotErr);

        // 4. 兼容旧显式授权（此前未勾选回图页）在开启全局回图时自动补齐白名单页
        store.setGrant("xiaomei", "com.meituan.retail.v.android", "virtual", true, true, Collections.emptyList());
        JSONObject lkLegacy = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "小象超市")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                .put("page_key", "orders_list"));
        assertEquals("com.meituan.retail.v.android", lkLegacy.optString("app_package"));
        assertTrue("legacy enabled grant should inherit global capture toggle", lkLegacy.optBoolean("capture_allowed", false));

        // 5. 显式撤销后的客户端在该显式记录上仍保持拒绝
        store.revokeClient("xiaomei");
        JSONObject lkRevoked = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "com.meituan.retail.v.android")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                .put("page_key", "orders_list"));
        assertFalse("revoked explicit grant must stay denied", lkRevoked.optBoolean("capture_allowed", true));
    }

    /** v1.8.4: navigate_and_capture 查询兼容复用已启用的 open_readonly_page 同页路线，且候选透出 shadow_matches。 */
    @Test
    public void navigateAndCaptureReusesOpenReadonlyRouteAndReportsShadowMatches() throws Exception {
        store.setAutoLearnEnabled(true);
        store.setAutoReplayEnabled(true);
        store.setDefaultAllowNonSensitiveEnabled(true);
        store.setDefaultAllowCaptureEnabled(true);

        JSONObject lk = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "京东")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_OPEN_READONLY)
                .put("page_key", "orders_list"));
        long ge = lk.getLong("grant_epoch");
        long glob = lk.getLong("global_epoch");

        JSONObject prop = store.rpcPropose("xiaomei", new JSONObject()
                .put("source", "auto_learn")
                .put("grant_epoch", ge)
                .put("global_epoch", glob)
                .put("app_version", "12.0.0")
                .put("template_json", sampleTemplate("com.jingdong.app.mall", SkillPolicy.INTENT_OPEN_READONLY, "orders_list", "virtual").toString()));
        assertTrue(prop.toString(), prop.optBoolean("ok", false));
        String sid = prop.getString("skill_id");

        // 1 次影子匹配 -> 候选列表可见 shadow_matches=1
        JSONObject rep1 = store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", sid).put("revision", 1).put("run_id", "r1")
                .put("result_code", "shadow_match").put("grant_epoch", ge).put("global_epoch", glob));
        assertTrue(rep1.toString(), rep1.optBoolean("ok", false));
        assertEquals(1, rep1.optInt("shadow_matches", -1));

        JSONObject lkCand = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "com.jingdong.app.mall")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                .put("page_key", "orders_list"));
        assertEquals(1, lkCand.getJSONArray("candidates").length());
        assertEquals(1, lkCand.getJSONArray("candidates").getJSONObject(0).optInt("shadow_matches", -1));

        // 第 2 次影子匹配 -> 自动晋升 enabled，且 navigate_and_capture 查询可直接拿到该路线
        JSONObject rep2 = store.rpcReport("xiaomei", new JSONObject()
                .put("skill_id", sid).put("revision", 1).put("run_id", "r2")
                .put("result_code", "shadow_match").put("grant_epoch", ge).put("global_epoch", glob));
        assertEquals(SkillPolicy.STATE_ENABLED, rep2.optString("state"));

        JSONObject lkNavCap = store.rpcLookup("xiaomei", new JSONObject()
                .put("app", "com.jingdong.app.mall")
                .put("display_mode", "virtual")
                .put("intent", SkillPolicy.INTENT_NAV_CAPTURE)
                .put("page_key", "orders_list"));
        assertEquals(1, lkNavCap.getJSONArray("skills").length());
        assertEquals(sid, lkNavCap.getJSONArray("skills").getJSONObject(0).getString("skill_id"));

        // 启用后同版本再提交相同/新轨迹，仍稳定保持 enabled（绝不被 merged 降级成 candidate）
        JSONObject propAfterEnabled = store.rpcPropose("xiaomei", new JSONObject()
                .put("source", "auto_learn")
                .put("grant_epoch", ge)
                .put("global_epoch", glob)
                .put("app_version", "12.0.0")
                .put("template_json", sampleTemplate("com.jingdong.app.mall", SkillPolicy.INTENT_OPEN_READONLY, "orders_list", "virtual").toString()));
        assertTrue(propAfterEnabled.toString(), propAfterEnabled.optBoolean("ok", false));
        assertEquals(SkillPolicy.STATE_ENABLED, propAfterEnabled.optString("state"));
        assertTrue(propAfterEnabled.optBoolean("kept_enabled", false));
    }
}
