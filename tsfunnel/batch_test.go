package main

import (
	"context"
	"strings"
	"testing"
)

func TestPhoneBatchMultiStepSkipsIntermediateTrees(t *testing.T) {
	var seen []bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		out := map[string]any{"outcome": outcomeSent}
		if req.Params["return_tree"] == true {
			out["screen"] = screenFixture("compact")
		}
		return out
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"steps": []any{
			map[string]any{"action": "open_app", "app": "盒马"},
			map[string]any{"action": "phone_click", "text": "搜索"},
			map[string]any{"action": "sleep", "ms": 5},
			map[string]any{"action": "type", "text": "鸡蛋", "submit": true},
		},
	})
	if isErr {
		t.Fatalf("phone_batch failed unexpectedly: %s", text)
	}
	if len(seen) != 3 {
		t.Fatalf("got %d bridge calls, want 3", len(seen))
	}
	if seen[0].Params["return_tree"] != false || seen[1].Params["return_tree"] != false {
		t.Errorf("intermediate steps did not force return_tree=false: %+v", seen[:2])
	}
	if seen[2].Params["return_tree"] != true {
		t.Errorf("final step should default return_tree=true: %+v", seen[2])
	}
	firstLine := strings.SplitN(text, "\n", 2)[0]
	res := decode(t, firstLine)
	if res["ok"] != true || res["outcome"] != outcomeSent || res["steps_completed"] != float64(4) {
		t.Errorf("unexpected batch summary: %+v", res)
	}
	if !strings.Contains(text, "[7001] LinearLayout") {
		t.Errorf("final screen missing from batch result:\n%s", text)
	}
}

func TestPhoneBatchStopOnErrorAndContinue(t *testing.T) {
	var actions []string
	app := newBridgeApp(t, func(req bridgeRequest) any {
		actions = append(actions, req.Action)
		if req.Action == "click" && req.Params["text"] == "跳过弹窗" {
			return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "no popup"}
		}
		out := map[string]any{"outcome": outcomeSent}
		if req.Params["return_tree"] == true {
			out["screen"] = screenFixture("compact")
		}
		return out
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	// 默认 stop_on_error=true：第 1 步失败后即停
	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"steps": []any{
			map[string]any{"action": "click", "text": "跳过弹窗"},
			map[string]any{"action": "click", "text": "搜索"},
		},
	})
	if !isErr {
		t.Fatalf("expected stop_on_error=true failure, got:\n%s", text)
	}
	if len(actions) != 2 || actions[0] != "click" || actions[1] != "get_tree" {
		t.Errorf("expected click then fallback get_tree, got %v", actions)
	}

	// stop_on_error=false：跳过普通 no_match 继续跑后续步骤
	actions = nil
	text2, isErr2 := callTool(t, app, ctx, "phone_batch", map[string]any{
		"stop_on_error": false,
		"steps": []any{
			map[string]any{"action": "click", "text": "跳过弹窗"},
			map[string]any{"action": "click", "text": "搜索"},
		},
	})
	if isErr2 {
		t.Fatalf("stop_on_error=false should succeed, got:\n%s", text2)
	}
	if len(actions) != 2 || actions[0] != "click" || actions[1] != "click" {
		t.Errorf("expected 2 click calls, got %v", actions)
	}
}

func TestPhoneBatchReadOnlyScopeAndValidation(t *testing.T) {
	calls := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		calls++
		return map[string]any{"screen": screenFixture("compact")}
	})
	reader := withCaller(context.Background(), rpcCaller{ClientID: "r1", ClientName: "Reader", Scope: scopeRead})

	// 只读 token 带控制步骤直接拒绝
	text, isErr := callTool(t, app, reader, "phone_batch", map[string]any{
		"steps": []any{
			map[string]any{"action": "wait", "text": "Ready"},
			map[string]any{"action": "click", "text": "Go"},
		},
	})
	if !isErr || decode(t, text)["error_code"] != "insufficient_scope" || calls != 0 {
		t.Fatalf("expected insufficient_scope before bridge calls, got err=%v calls=%d text=%s", isErr, calls, text)
	}

	// 只读 token 纯读/等待步骤放行
	_, isErr2 := callTool(t, app, reader, "phone_batch", map[string]any{
		"steps": []any{
			map[string]any{"action": "wait", "text": "Ready"},
			map[string]any{"action": "get_tree"},
		},
	})
	if isErr2 || calls != 2 {
		t.Fatalf("read-only batch should succeed with 2 calls, err=%v calls=%d", isErr2, calls)
	}

	// 空 steps 参数校验
	text3, isErr3 := callTool(t, app, reader, "phone_batch", map[string]any{"steps": []any{}})
	if !isErr3 || decode(t, text3)["error_code"] != "invalid_args" {
		t.Errorf("empty steps should return invalid_args: %s", text3)
	}
}

func TestPhoneBatchForwardsFinishToLastStep(t *testing.T) {
	var seen []bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		out := map[string]any{"outcome": outcomeSent}
		if req.Params["return_tree"] == true {
			out["screen"] = screenFixture("compact")
		}
		return out
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"finish": true,
		"steps": []any{
			map[string]any{"action": "open_app", "app": "淘宝"},
			map[string]any{"action": "click", "text": "待收货"},
			map[string]any{"action": "sleep", "ms": 5},
		},
	})
	if isErr {
		t.Fatalf("phone_batch finish failed unexpectedly: %s", text)
	}
	if len(seen) != 2 {
		t.Fatalf("got %d bridge calls, want 2", len(seen))
	}
	if seen[0].Params["finish"] != nil {
		t.Errorf("intermediate step must not receive finish: %+v", seen[0].Params)
	}
	if seen[1].Params["finish"] != true {
		t.Errorf("last non-sleep step should receive finish=true: %+v", seen[1].Params)
	}
}

func TestPhoneBatchWaitForRetryAndFullTreeMode(t *testing.T) {
	clickAttempts := 0
	var seen []bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		if req.Action == "click" && req.Params["text"] == "加载后出现" {
			clickAttempts++
			if clickAttempts == 1 {
				return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "not ready"}
			}
			return map[string]any{"outcome": outcomeSent, "screen": screenFixture("compact")}
		}
		if req.Action == "wait" {
			return map[string]any{"matched": true}
		}
		return map[string]any{"outcome": outcomeSent}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	// 第一次点击建立 screenDiff 基线，随后验证 tree_mode="full" 不会被折成 diff
	_, _ = callTool(t, app, ctx, "phone_get_tree", map[string]any{})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"tree_mode": "full",
		"steps": []any{
			map[string]any{"action": "wait_for", "text": "完成", "timeout": 1200},
			map[string]any{"action": "click", "text": "加载后出现", "retries": 1, "retry_delay_ms": 1},
		},
	})
	if isErr {
		t.Fatalf("phone_batch retry unexpectedly failed: %s", text)
	}
	if clickAttempts != 2 {
		t.Fatalf("expected click to retry once (2 attempts), got %d", clickAttempts)
	}
	if seen[1].Action != "wait" || seen[1].Params["timeout_ms"] != float64(1200) {
		t.Errorf("wait_for did not map cleanly to wait/timeout_ms: %+v", seen[1])
	}
	if !strings.Contains(text, "\nscreen: ") || strings.Contains(text, "\nscreen_diff: ") {
		t.Errorf("tree_mode=full should force full screen instead of screen_diff:\n%s", text)
	}
	firstLine := strings.SplitN(text, "\n", 2)[0]
	res := decode(t, firstLine)
	step1 := res["results"].([]any)[1].(map[string]any)
	if step1["attempts"] != float64(2) {
		t.Errorf("expected attempts=2 in retried step summary: %+v", step1)
	}
}

func TestPhoneBatchNeverRetriesUnknownOutcome(t *testing.T) {
	attempts := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			attempts++
			return map[string]any{"outcome": outcomeUnknown, "error_code": "busy", "error": "uncertain"}
		}
		return map[string]any{}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"default_retries": 2,
		"steps": []any{
			map[string]any{"action": "click", "text": "确认"},
		},
	})
	if !isErr {
		t.Fatalf("expected unknown outcome error, got: %s", text)
	}
	if attempts != 1 {
		t.Fatalf("outcome=unknown must NEVER be retried, got %d attempts", attempts)
	}
}

func TestPhoneBatchAutoRetriesTransientNoActiveWindowAndSelectorStale(t *testing.T) {
	clickAttempts := 0
	treeAttempts := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "click":
			clickAttempts++
			if clickAttempts == 1 {
				return map[string]any{"outcome": outcomeNotSent, "error_code": "stale_node", "error": "transient stale"}
			}
			return map[string]any{"outcome": outcomeSent}
		case "get_tree":
			treeAttempts++
			if treeAttempts == 1 {
				return map[string]any{
					"outcome": outcomeSent,
					"screen": map[string]any{
						"format":     "compact",
						"package":    "com.wudaokou.hippo",
						"node_count": 0,
						"error":      "no_active_window",
						"tree":       "",
					},
				}
			}
			return map[string]any{"outcome": outcomeSent, "screen": screenFixture("compact")}
		}
		return map[string]any{"outcome": outcomeSent}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"steps": []any{
			map[string]any{"action": "click", "text": "加入购物车"},
			map[string]any{"action": "get_tree"},
		},
	})
	if isErr {
		t.Fatalf("expected auto-retry recovery without explicit retries, got: %s", text)
	}
	if clickAttempts != 2 || treeAttempts != 2 {
		t.Fatalf("expected 2 click attempts and 2 get_tree attempts, got click=%d tree=%d", clickAttempts, treeAttempts)
	}
}

func TestPhoneBatchDoesNotRetryExplicitNodeIDStaleNode(t *testing.T) {
	attempts := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			attempts++
			return map[string]any{
				"outcome":    outcomeNotSent,
				"error_code": "stale_node",
				"error":      "node_id belongs to display 173 while current display is 174",
				"screen":     screenFixture("compact"),
			}
		}
		return map[string]any{}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"default_retries": 2,
		"steps": []any{
			map[string]any{"action": "click", "node_id": 42, "retry_delay_ms": 10},
		},
	})
	if !isErr {
		t.Fatalf("expected explicit node_id stale_node error, got: %s", text)
	}
	if attempts != 1 {
		t.Fatalf("explicit node_id stale_node must not retry blindly, got %d attempts", attempts)
	}
}

func TestPhoneBatchAutoRetriesTransientNoFocusedField(t *testing.T) {
	typeAttempts := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "type" {
			typeAttempts++
			if typeAttempts == 1 {
				return map[string]any{
					"outcome":    outcomeNotSent,
					"error_code": "no_focused_field",
					"error":      "No input field is focused.",
				}
			}
			return map[string]any{"outcome": outcomeSent, "value": "苹果汁", "value_matches": true}
		}
		return map[string]any{"outcome": outcomeSent}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"steps": []any{
			map[string]any{"action": "click", "text": "搜索"},
			map[string]any{"action": "type", "text": "苹果汁", "submit": true},
		},
	})
	if isErr {
		t.Fatalf("expected auto-retry on transient no_focused_field, got: %s", text)
	}
	if typeAttempts != 2 {
		t.Fatalf("expected 2 type attempts after transient no_focused_field, got %d", typeAttempts)
	}
}

func TestPhoneBatchIncludesCloseAppStep(t *testing.T) {
	var seen []bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		if req.Action == "close_app" {
			return map[string]any{"outcome": outcomeSent, "closed": []string{"com.taobao.idlefish"}, "count": 1}
		}
		return map[string]any{"outcome": outcomeSent}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeFull})

	text, isErr := callTool(t, app, ctx, "phone_batch", map[string]any{
		"steps": []any{
			map[string]any{"action": "open_app", "app": "闲鱼"},
			map[string]any{"action": "close_app", "app": "闲鱼"},
		},
	})
	if isErr {
		t.Fatalf("phone_batch with close_app failed: %s", text)
	}
	if len(seen) != 2 || seen[0].Action != "open_app" || seen[1].Action != "close_app" {
		t.Fatalf("unexpected bridge requests: %+v", seen)
	}
	if seen[1].Params["app"] != "闲鱼" {
		t.Errorf("close_app step app mismatch: %+v", seen[1].Params)
	}
}
