package main

import (
	"context"
	"fmt"
	"strings"
	"testing"
)

func largeScreenFixture(pkg string, title string, badgeCount int) map[string]any {
	lines := make([]string, 0, 12)
	for i := 1; i <= 10; i++ {
		lines = append(lines, fmt.Sprintf(`[10%02d] TextView "商品%d" [0,%d,1080,%d]`, i, i, i*100, i*100+80))
	}
	if badgeCount > 0 {
		lines = append(lines, fmt.Sprintf(`[2001] TextView "购物车(%d)" #cart [800,2100,1040,2200]`, badgeCount))
	}
	return map[string]any{
		"format":      "compact",
		"package":     pkg,
		"screen_on":   true,
		"is_locked":   false,
		"ime_visible": false,
		"truncated":   false,
		"node_count":  len(lines),
		"windows": []any{
			map[string]any{"type": "app", "package": pkg, "title": title, "bounds": []int{0, 0, 1080, 2400}, "active": true},
		},
		"tree": strings.Join(lines, "\n"),
	}
}

func TestScreenDiffSameWindowAndFallback(t *testing.T) {
	badge := 1
	winTitle := "盒马搜索"
	winChanged := false
	app := newBridgeApp(t, func(req bridgeRequest) any {
		sc := largeScreenFixture("com.wudaokou.hippo", winTitle, badge)
		if req.Action == "get_tree" {
			return map[string]any{"screen": sc}
		}
		return map[string]any{
			"outcome":        outcomeSent,
			"window_changed": winChanged,
			"app_changed":    false,
			"screen":         sc,
		}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Muse", Scope: scopeFull})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Other", Scope: scopeFull})

	// 1. 首次调用输出完整树
	t1, _ := callTool(t, app, ctxA, "phone_click", map[string]any{"text": "商品1"})
	if !strings.Contains(t1, "\nscreen: package=com.wudaokou.hippo") {
		t.Fatalf("first call must return full screen, got:\n%s", t1)
	}

	// 2. 同窗口仅购物车角标从 1 变 2：输出增量 screen_diff
	badge = 2
	t2, _ := callTool(t, app, ctxA, "phone_click", map[string]any{"text": "加购"})
	if !strings.Contains(t2, "\nscreen_diff: package=com.wudaokou.hippo") {
		t.Fatalf("second call should return screen_diff, got:\n%s", t2)
	}
	if !strings.Contains(t2, `- [2001] TextView "购物车(1)"`) || !strings.Contains(t2, `+ [2001] TextView "购物车(2)"`) {
		t.Errorf("screen_diff missing expected -/+ lines:\n%s", t2)
	}
	if strings.Contains(t2, `商品5`) {
		t.Errorf("unchanged lines should be omitted from screen_diff:\n%s", t2)
	}

	// 3. 画面无任何变化：输出 (no changes)
	t3, _ := callTool(t, app, ctxA, "phone_click", map[string]any{"text": "加购"})
	if !strings.Contains(t3, "unchanged=11 added=0 removed=0 (no changes)") {
		t.Errorf("unchanged screen should return compact summary, got:\n%s", t3)
	}

	// 4. 释放租约后另一个客户端 B 首次调用仍得到完整树（隔离不串缓存）
	app.lease.clear()
	tb, _ := callTool(t, app, ctxB, "phone_click", map[string]any{"text": "查看"})
	if !strings.Contains(tb, "\nscreen: package=com.wudaokou.hippo") {
		t.Errorf("client_b first call must return full screen:\n%s", tb)
	}
	app.lease.clear()

	// 5. full:true 强制全量，phone_get_tree 默认全量
	t4, _ := callTool(t, app, ctxA, "phone_click", map[string]any{"text": "商品2", "full": true})
	if !strings.Contains(t4, "\nscreen: package=com.wudaokou.hippo") {
		t.Errorf("full:true should return full screen:\n%s", t4)
	}
	t5, _ := callTool(t, app, ctxA, "phone_get_tree", nil)
	if !strings.HasPrefix(t5, "screen: package=com.wudaokou.hippo") {
		t.Errorf("phone_get_tree without diff:true should return full screen:\n%s", t5)
	}

	// 6. phone_get_tree 带 diff:true 在同界面无变化时也返回增量
	t6, _ := callTool(t, app, ctxA, "phone_get_tree", map[string]any{"diff": true})
	if !strings.HasPrefix(t6, "screen_diff: package=com.wudaokou.hippo") {
		t.Errorf("phone_get_tree with diff:true should return screen_diff:\n%s", t6)
	}

	// 7. window_changed=true 时回落全量
	winChanged = true
	winTitle = "购物车"
	t7, _ := callTool(t, app, ctxA, "phone_click", map[string]any{"text": "结算"})
	if !strings.Contains(t7, "\nscreen: package=com.wudaokou.hippo") {
		t.Errorf("window_changed=true must fall back to full screen:\n%s", t7)
	}
}
