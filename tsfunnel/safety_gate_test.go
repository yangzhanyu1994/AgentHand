package main

import (
	"context"
	"net/url"
	"testing"
)

func TestHighRiskKeywordDetection(t *testing.T) {
	cases := []struct {
		tool string
		args map[string]any
		req  bool
		want bool
		cat  string
	}{
		{"phone_click", map[string]any{"text": "立即支付 ¥103.91"}, false, true, "payment"},
		{"phone_click", map[string]any{"desc": "Delete Account"}, false, true, "delete"},
		{"phone_click", map[string]any{"text": "发送消息"}, false, true, "send_message"},
		{"phone_click", map[string]any{"text": "搜索"}, false, false, ""},
		{"phone_click", map[string]any{"text": "确认"}, false, false, ""},
		{"phone_type", map[string]any{"text": "鸡蛋", "submit": true}, false, false, ""},
		{"phone_click", map[string]any{"text": "普通按钮"}, true, true, "explicit"},
		{"phone_batch", map[string]any{"steps": []any{
			map[string]any{"action": "click", "text": "购物车"},
			map[string]any{"action": "click", "text": "去结算"},
		}}, false, true, "payment"},
	}
	for _, tc := range cases {
		cat, _, got := detectHighRiskAction(tc.tool, tc.args, tc.req)
		if got != tc.want || (tc.want && cat != tc.cat) {
			t.Errorf("detectHighRiskAction(%s, %+v, %v) = (%q, %v), want (%q, %v)",
				tc.tool, tc.args, tc.req, cat, got, tc.cat, tc.want)
		}
	}
}

func TestSalesPaymentCopyDoesNotTriggerHighRiskGate(t *testing.T) {
	// 淘宝商品卡销量信息（400+人付款）与模型 reason 里复述「不要结算付款」绝不可误拦
	taobaoCardTree := `[12] LinearLayout "Aqara C200隐藏款电动窗帘电机 3米内直轨含安装 680.00元 400+人付款" click [0,200,1080,520]`
	act := agentAction{
		Action: "click",
		NodeID: 12,
		HasNodeID: true,
		Reason: "点进官旗商品详情页加购，不要结算付款",
	}
	if cat, kw, risky := checkAgentActionRisk(act, taobaoCardTree); risky {
		t.Fatalf("taobao product card with 400+人付款 must NOT be blocked, got cat=%q kw=%q", cat, kw)
	}
	for _, benign := range []string{
		"1万+人付款",
		"200人已付款",
		"付款人数排序",
		"先用后付 0元下单",
	} {
		if cat, kw, hit := matchRiskKeywords(benign); hit {
			t.Fatalf("benign copy %q triggered risk gate: cat=%q kw=%q", benign, cat, kw)
		}
	}
	// 真正的支付动作按钮必须稳稳拦截
	for _, riskyBtn := range []string{
		"付款",
		"付款，按钮",
		"立即付款",
		"去付款",
		"确认付款",
		"去支付",
		"立即购买",
		"去结算",
	} {
		if cat, _, hit := matchRiskKeywords(riskyBtn); !hit || cat != "payment" {
			t.Fatalf("payment button %q must be blocked, got hit=%v cat=%q", riskyBtn, hit, cat)
		}
	}
}

func TestHighRiskConfirmationGateAndReplayProtection(t *testing.T) {
	bridgeCalls := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		bridgeCalls++
		return map[string]any{"outcome": outcomeSent}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "muse", ClientName: "Muse", Scope: scopeFull})

	// 1. 首次触发高风险操作直接被网关拦截，桥调用次数必须为 0
	text, isErr := callTool(t, app, ctx, "phone_click", map[string]any{"text": "确认支付"})
	if !isErr {
		t.Fatalf("expected confirmation_required, got ok: %s", text)
	}
	m := decode(t, text)
	if m["outcome"] != outcomeNotSent || m["error_code"] != "confirmation_required" || m["risk_category"] != "payment" {
		t.Fatalf("unexpected confirmation gate payload: %+v", m)
	}
	if bridgeCalls != 0 {
		t.Fatalf("high-risk click reached bridge before owner confirmation: calls=%d", bridgeCalls)
	}
	approvalID, _ := m["approval_id"].(string)
	if approvalID == "" {
		t.Fatalf("missing approval_id: %+v", m)
	}

	// 2. 未审批带同 approval_id 重试应返回 approval_pending
	textPend, isErrPend := callTool(t, app, ctx, "phone_click", map[string]any{
		"text":        "确认支付",
		"approval_id": approvalID,
	})
	if !isErrPend || decode(t, textPend)["error_code"] != "approval_pending" || bridgeCalls != 0 {
		t.Fatalf("expected approval_pending, got err=%v calls=%d text=%s", isErrPend, bridgeCalls, textPend)
	}

	// 3. 所有者在手机确认（even when scriptPolicy=off!），通过相同 approval_id 重试成功放行
	if _, err := app.setScriptPolicy(scriptPolicyOff, false); err != nil {
		t.Fatalf("setScriptPolicy failed: %v", err)
	}
	if _, ok := app.decideApproval(approvalID, approvalApprovedOnce); !ok {
		t.Fatalf("decideApproval failed for %s", approvalID)
	}

	// 参数篡改（换了个按钮或换了目标）不允许使用之前的 approval_id
	textTamper, isErrTamper := callTool(t, app, ctx, "phone_click", map[string]any{
		"text":        "立即转账",
		"approval_id": approvalID,
	})
	if !isErrTamper || bridgeCalls != 0 {
		t.Fatalf("tampered payload reused approval_id: err=%v calls=%d text=%s", isErrTamper, bridgeCalls, textTamper)
	}

	// 原参数放行执行一次
	textOK, isErrOK := callTool(t, app, ctx, "phone_click", map[string]any{
		"text":        "确认支付",
		"approval_id": approvalID,
	})
	if isErrOK || decode(t, textOK)["outcome"] != outcomeSent || bridgeCalls != 1 {
		t.Fatalf("approved high-risk click failed: err=%v calls=%d text=%s", isErrOK, bridgeCalls, textOK)
	}

	// 第二次重放同一 approval_id 必须再次拦截
	textReplay, isErrReplay := callTool(t, app, ctx, "phone_click", map[string]any{
		"text":        "确认支付",
		"approval_id": approvalID,
	})
	if !isErrReplay || decode(t, textReplay)["error_code"] != "confirmation_required" || bridgeCalls != 1 {
		t.Fatalf("replayed approval_id should be blocked: err=%v calls=%d text=%s", isErrReplay, bridgeCalls, textReplay)
	}
}

func TestBatchHighRiskInterceptedBeforeStepZero(t *testing.T) {
	bridgeCalls := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		bridgeCalls++
		return map[string]any{"outcome": outcomeSent}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "muse", ClientName: "Muse", Scope: scopeFull})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"steps": []any{
			map[string]any{"action": "open_app", "app": "淘宝"},
			map[string]any{"action": "click", "text": "立即购买"},
		},
	})
	if !isErr || decode(t, text)["error_code"] != "confirmation_required" || bridgeCalls != 0 {
		t.Fatalf("expected batch with high-risk step 2 to block before step 0, err=%v calls=%d text=%s",
			isErr, bridgeCalls, text)
	}
}

func TestRemoteSetExecutionModeWithApprovalAndAuditLog(t *testing.T) {
	var seenReq bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		seenReq = req
		return map[string]any{
			"outcome":               outcomeSent,
			"execution_mode":        "main_screen",
			"virtual_display_ready": false,
		}
	})
	// 即使脚本总开关设为 off，远程切执行模式仍允许经用户确认后执行
	_, _ = app.setScriptPolicy(scriptPolicyOff, false)
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "muse", ClientName: "Muse", Scope: scopeFull})

	text1, isErr1 := callTool(t, app, ctx, "phone_set_execution_mode", map[string]any{"mode": "main_screen"})
	if !isErr1 {
		t.Fatalf("expected approval_required, got: %s", text1)
	}
	m1 := decode(t, text1)
	if m1["error_code"] != "approval_required" {
		t.Fatalf("unexpected error_code: %+v", m1)
	}
	approvalID := m1["approval_id"].(string)

	// 验证 owner web 的 decide 动作允许 approvalSwitchMode
	reqObj, ok := app.approval(approvalID)
	if !ok {
		t.Fatalf("approval missing")
	}
	_, errMsg := app.decide(pickCatalog("zh-cn"), reqObj, url.Values{"action": {"allow_once"}})
	if errMsg != "" {
		t.Fatalf("owner decide allow_once failed: %s", errMsg)
	}

	text2, isErr2 := callTool(t, app, ctx, "phone_set_execution_mode", map[string]any{
		"mode":        "main_screen",
		"approval_id": approvalID,
	})
	if isErr2 {
		t.Fatalf("approved mode switch failed: %s", text2)
	}
	if seenReq.Action != "set_execution_mode" || seenReq.Params["mode"] != "main_screen" {
		t.Fatalf("unexpected bridge RPC for mode switch: %+v", seenReq)
	}

	entries := app.activity.list()
	foundAudit := false
	for _, e := range entries {
		if e.Kind == activityModeChanged && e.Detail == "main_screen" {
			foundAudit = true
			break
		}
	}
	if !foundAudit {
		t.Fatalf("expected execution_mode_changed audit event in %+v", entries)
	}
}
