package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"sync/atomic"
	"testing"
)

func TestAgentMissingReceiptStops(t *testing.T) {
	for _, raw := range []string{"", "null", "{", "{}", "[]", `{"error_code":"busy"}`, `{"outcome":"unknown","error_code":"stale_node"}`, `{"outcome":"ok"}`, `{"outcome":"sent","error_code":"timeout"}`} {
		if _, err := agentReceipt([]byte(raw), nil); err == nil || err.Outcome != outcomeUnknown {
			t.Errorf("unsafe receipt %q", raw)
		}
	}
	for _, err := range []error{context.DeadlineExceeded, errors.New("transport"), &phoneError{outcomeUnknown, "action_timeout", "timeout"}} {
		if _, e := agentReceipt(nil, err); e == nil || e.Outcome != outcomeUnknown {
			t.Errorf("unsafe error %v", err)
		}
	}
}

func navFixture(n int, label string) map[string]any {
	return map[string]any{"package": "com.example.shop", "node_count": 7, "tree": fmt.Sprintf("[%d] Button %q #button clickable [20,30,200,90]", n, label)}
}
func TestNavigationRebindRequiresSameContext(t *testing.T) {
	for _, label := range []string{"我的订单", "加入购物车", "发送", "确定", "一键热车", "立即购买"} {
		src, dst := navFixture(1, label), navFixture(2, label)
		prev := parseTreeNodes(screenTreeText(src))[0]
		if n, ok := navigationRebound(src, dst, prev); ok != (label == "我的订单") || ok && n.ID != 2 {
			t.Errorf("unexpected rebound %s: %v", label, ok)
		}
		for _, field := range []string{"package", "tree", "truncated"} {
			moved := navFixture(2, label)
			moved[field] = map[string]any{"package": "other", "tree": screenTreeText(dst) + "\n[3] TextView \"other\"", "truncated": true}[field]
			if _, ok := navigationRebound(src, moved, prev); ok {
				t.Errorf("rebound after %s changed", field)
			}
		}
	}
}

func TestReboundLostReplyStopsAgent(t *testing.T) {
	var models, clicks atomic.Int32
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		reply := `{"action":"click","node_id":5}`
		if models.Add(1) > 1 {
			reply = `{"action":"done","summary":"unexpected"}`
		}
		json.NewEncoder(w).Encode(map[string]any{"choices": []any{map[string]any{"message": map[string]any{"content": reply}}}})
	}, func(req bridgeRequest) any {
		if req.Action == "click" {
			if req.Params["_require_original_node"] != true {
				t.Error("missing strict click")
			}
			if clicks.Add(1) == 1 {
				return map[string]any{"outcome": outcomeNotSent, "error_code": "stale_node", "screen": navFixture(8, "我的订单")}
			}
			if req.Params["node_id"] != float64(8) {
				t.Error("old ID retried")
			}
			return map[string]any{}
		}
		return map[string]any{"screen": navFixture(5, "我的订单")}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	blocks, _ := callToolFull(t, app, ctx, "phone_agent", map[string]any{"goal": "检查测试页面"})
	result := firstTextJSON(t, blocks)
	if models.Load() != 1 || clicks.Load() != 2 || result["outcome"] != outcomeUnknown || result["resume_id"] != nil || result["status"] != "error" {
		t.Fatalf("models=%d clicks=%d result=%v", models.Load(), clicks.Load(), result)
	}
}

func TestSkillWaitIsGuardedAndReadsOnce(t *testing.T) {
	t.Setenv("AGENTHAND_FIXED_WAIT", "")
	meta := attachSkillMeta(nil, nil, 5, 6, "virtual", "orders_list")
	calls := 0
	rpc := func(ctx context.Context, action string, p map[string]any, ms int64) (json.RawMessage, error) {
		calls++
		if action != "wait" || p["timeout_ms"] != int64(700) || p["text_gone"] != "Loading..." || p["_skill_meta"].(map[string]any)["grant_epoch"] != int64(5) {
			t.Fatalf("invalid wait: %+v", p)
		}
		return json.RawMessage(`{"screen":{"package":"com.example.shop","tree":"ready"}}`), nil
	}
	sc, err := waitSkillLoading(t.Context(), rpc, navFixture(1, "Loading..."), 700, meta)
	if err != nil || screenTreeText(sc) != "ready" {
		t.Fatal(err, sc)
	}
	if isScreenStillLoading(sc) || calls != 1 {
		t.Fatal("redundant wait")
	}
	for _, raw := range []string{`{}`, `{"error_code":"revoked","screen":{"package":"com.example.shop"}}`, `{"screen":{"package":"other"}}`} {
		bad := func(context.Context, string, map[string]any, int64) (json.RawMessage, error) { return []byte(raw), nil }
		if _, err := waitSkillLoading(t.Context(), bad, navFixture(1, "正在加载"), 700, meta); err == nil {
			t.Fatalf("accepted %s", raw)
		}
	}
}
