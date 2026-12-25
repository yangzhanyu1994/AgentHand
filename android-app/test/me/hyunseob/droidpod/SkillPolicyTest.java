package me.hyunseob.droidpod;

import me.hyunseob.droidpod.skills.SkillPolicy;

/** 纯 JVM 技能策略与脱敏核心测试（无 android.* 依赖，由 android-app/test.sh 运行）。 */
final class SkillPolicyTest {
    static void run() {
        // 1. 封闭枚举校验
        Check.that(SkillPolicy.isAllowedIntent(SkillPolicy.INTENT_SEARCH_LIST), "search_list allowed");
        Check.that(SkillPolicy.isAllowedIntent(SkillPolicy.INTENT_OPEN_READONLY), "open_readonly_page allowed");
        Check.that(SkillPolicy.isAllowedIntent(SkillPolicy.INTENT_NAV_CAPTURE), "navigate_and_capture allowed");
        Check.that(!SkillPolicy.isAllowedIntent("pay_order"), "arbitrary intent rejected");
        Check.that(SkillPolicy.isAllowedOp("tap_nav"), "tap_nav allowed");
        Check.that(SkillPolicy.isAllowedOp("fill_search"), "fill_search allowed");
        Check.that(SkillPolicy.isAllowedOp("capture_current_view"), "capture_current_view allowed");
        Check.that(!SkillPolicy.isAllowedOp("tap_xy"), "coordinate op rejected");
        Check.that(SkillPolicy.isAllowedRole("search_editor"), "search_editor role allowed");
        Check.that(!SkillPolicy.isAllowedRole("password_box"), "unknown role rejected");
        Check.that(SkillPolicy.isAllowedCapturePage("orders_list"), "orders_list capture allowed");
        Check.that(SkillPolicy.isAllowedCapturePage("inbox_list"), "inbox_list capture allowed");
        Check.that(!SkillPolicy.isAllowedCapturePage("payment_page"), "payment_page capture rejected");
        Check.that(SkillPolicy.isAllowedReadonlyPage("search_results"), "search_results readonly allowed");
        Check.that(SkillPolicy.isAllowedDisplayMode(SkillPolicy.DISPLAY_MAIN), "main allowed");
        Check.that(SkillPolicy.isAllowedDisplayMode(SkillPolicy.DISPLAY_VIRTUAL), "virtual allowed");
        Check.that(!SkillPolicy.isAllowedDisplayMode("both"), "unknown display mode rejected");

        // 2. 动态 res_id 过滤（UUID、超长数字、随机 hex 后缀应丢弃，静态 ID 保留纯净 ID 名）
        Check.eq("search_box",
                SkillPolicy.sanitizeResId("com.jingdong.app.mall:id/search_box"),
                "stable res_id preserved");
        Check.eq("",
                SkillPolicy.sanitizeResId("com.app:id/item_1234567890"),
                "long numeric res_id dropped");
        Check.eq("",
                SkillPolicy.sanitizeResId("com.app:id/550e8400-e29b-41d4-a716-446655440000"),
                "uuid res_id dropped");
        Check.eq("",
                SkillPolicy.sanitizeResId("com.app:id/card_a1b2c3d4e5f6"),
                "random hex res_id dropped");

        // 3. 禁止学习的敏感/金融/聊天/输入法/系统包名与高风险文案拦截
        Check.that(SkillPolicy.isForbiddenPackage("com.eg.android.AlipayGphone"), "alipay blocked");
        Check.that(SkillPolicy.isForbiddenPackage("com.tencent.mm"), "wechat blocked");
        Check.that(SkillPolicy.isForbiddenPackage("me.hyunseob.droidpod"), "self package blocked");
        Check.that(SkillPolicy.isForbiddenPackage("com.google.android.inputmethod.latin"), "ime blocked");
        Check.that(!SkillPolicy.isForbiddenPackage("com.jingdong.app.mall"), "jd mall allowed");
        Check.that(!SkillPolicy.isForbiddenPackage("com.meituan.retail.v.android"), "xiaoxiang allowed");
        Check.that(!SkillPolicy.isForbiddenPackage("com.microsoft.office.outlook"), "outlook allowed");

        Check.that(SkillPolicy.isHighRiskActionLabel("确认支付 ¥299"), "payment label blocked");
        Check.that(SkillPolicy.isHighRiskActionLabel("删除全部订单"), "delete label blocked");
        Check.that(SkillPolicy.isHighRiskActionLabel("Send message"), "send label blocked");
        Check.that(!SkillPolicy.isHighRiskActionLabel("我的订单"), "readonly orders label allowed");
        Check.that(!SkillPolicy.isHighRiskActionLabel("收件箱"), "readonly inbox label allowed");

        // 4. 原始模板 JSON 禁存键拦截与大小上限
        Check.eq("",
                SkillPolicy.validateTemplateRawJson("{\"schema_version\":1,\"intent\":\"open_readonly_page\",\"steps\":[]}"),
                "clean template json accepted");
        Check.that(!SkillPolicy.validateTemplateRawJson("{\"x\":420,\"y\":800}").isEmpty(),
                "coords rejected");
        Check.that(!SkillPolicy.validateTemplateRawJson("{\"node_id\":12}").isEmpty(),
                "node_id rejected");
        Check.that(!SkillPolicy.validateTemplateRawJson("{\"base64\":\"abc\"}").isEmpty(),
                "screenshot base64 rejected");
        Check.that(!SkillPolicy.validateTemplateRawJson("{\"keyword_value\":\"secret\"}").isEmpty(),
                "raw keyword_value rejected");
        Check.that(!SkillPolicy.validateTemplateRawJson("{\"password\":\"123\"}").isEmpty(),
                "password rejected");

        // 5. 状态转移纯函数：影子验证升级、风险立即隔离、版本变化/连败降级、非质量失败不误伤
        Check.eq(SkillPolicy.STATE_ENABLED,
                SkillPolicy.nextStateAfterRun(SkillPolicy.STATE_CANDIDATE, "auto_learn", 2, 0, "shadow_match", true),
                "2 auto_learn shadow matches enable when autoReplayAllowed");
        Check.eq(SkillPolicy.STATE_READY_TO_ENABLE,
                SkillPolicy.nextStateAfterRun(SkillPolicy.STATE_CANDIDATE, "auto_learn", 2, 0, "shadow_match", false),
                "2 auto_learn shadow matches become ready_to_enable when autoReplay off");
        Check.eq(SkillPolicy.STATE_READY_TO_ENABLE,
                SkillPolicy.nextStateAfterRun(SkillPolicy.STATE_PENDING_VERIFY, "teaching_derived", 1, 0, "shadow_match", true),
                "teaching_derived becomes ready_to_enable after 1 shadow match");
        Check.eq(SkillPolicy.STATE_QUARANTINED,
                SkillPolicy.nextStateAfterRun(SkillPolicy.STATE_ENABLED, "auto_learn", 2, 0, "risk_blocked", true),
                "risk_blocked quarantines immediately");
        Check.eq(SkillPolicy.STATE_NEEDS_RELEARN,
                SkillPolicy.nextStateAfterRun(SkillPolicy.STATE_ENABLED, "auto_learn", 2, 0, "version_changed", true),
                "version_changed moves to needs_relearn");
        Check.eq(SkillPolicy.STATE_ENABLED,
                SkillPolicy.nextStateAfterRun(SkillPolicy.STATE_ENABLED, "auto_learn", 2, 2, "fallback", true),
                "2 consecutive quality failures keep enabled skill");
        Check.eq(SkillPolicy.STATE_NEEDS_RELEARN,
                SkillPolicy.nextStateAfterRun(SkillPolicy.STATE_ENABLED, "auto_learn", 2, 3, "fallback", true),
                "3 consecutive quality failures downgrade enabled skill");
        Check.that(SkillPolicy.isAllowedNavSlot("mine"), "mine nav_slot allowed");
        Check.that(SkillPolicy.isAllowedNavSlot("orders_receiving"), "orders_receiving nav_slot allowed");
        Check.that(!SkillPolicy.isAllowedNavSlot("自定义商品标题"), "dynamic text nav_slot rejected");
        Check.eq(SkillPolicy.STATE_ENABLED,
                SkillPolicy.nextStateAfterRun(SkillPolicy.STATE_ENABLED, "auto_learn", 2, 5, "timeout", true),
                "non-quality failure does not downgrade");

        // 6. 执行模式与 on_main_screen 一致性 & SHA-256 摘要
        Check.that(SkillPolicy.displayModeMatchesMainFlag(SkillPolicy.DISPLAY_MAIN, true), "main matches true");
        Check.that(SkillPolicy.displayModeMatchesMainFlag(SkillPolicy.DISPLAY_VIRTUAL, false), "virtual matches false");
        Check.that(!SkillPolicy.displayModeMatchesMainFlag(SkillPolicy.DISPLAY_VIRTUAL, true), "virtual conflicts with true");
        Check.eq(32, SkillPolicy.sha256Prefix16("v=1|i=search_list").length(), "sha256Prefix16 produces 32 hex chars");
    }
}
