package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"testing"
)

func TestBuildAmapDeepLink(t *testing.T) {
	// 无坐标驾车 -> keywordNavi（官方支持文字关键词）
	got := buildAmapDeepLink("丰德中路9号", false, 0, 0, "driving", true)
	if !strings.HasPrefix(got, "androidamap://keywordNavi?sourceApplication=AgentHand&keyword=") ||
		!strings.Contains(got, "&style=2") ||
		!strings.Contains(got, "%E4%B8%B0%E5%BE%B7%E4%B8%AD%E8%B7%AF9%E5%8F%B7") {
		t.Fatalf("unexpected driving keywordNavi URI: %s", got)
	}
	// 无坐标非驾车 -> poi 搜索
	gotWalk := buildAmapDeepLink("海淀大悦城", false, 0, 0, "walking", true)
	if !strings.HasPrefix(gotWalk, "androidamap://poi?sourceApplication=AgentHand&keywords=") {
		t.Fatalf("unexpected walking poi URI: %s", gotWalk)
	}
	// 有坐标驾车且 start_now=true -> navi 直达导航
	gotNavi := buildAmapDeepLink("公司", true, 39.988483, 116.475608, "driving", true)
	if !strings.HasPrefix(gotNavi, "androidamap://navi?sourceApplication=AgentHand&poiname=") ||
		!strings.Contains(gotNavi, "lat=39.988483") ||
		!strings.Contains(gotNavi, "lon=116.475608") {
		t.Fatalf("unexpected coord navi URI: %s", gotNavi)
	}
	// 有坐标非驾车或 start_now=false -> amapuri route/plan
	gotPlan := buildAmapDeepLink("公司", true, 39.988483, 116.475608, "transit", true)
	if !strings.HasPrefix(gotPlan, "amapuri://route/plan/?sourceApplication=AgentHand&dlat=39.988483&dlon=116.475608") ||
		!strings.Contains(gotPlan, "&t=1") {
		t.Fatalf("unexpected transit route/plan URI: %s", gotPlan)
	}
}

func TestPhoneNavigateFastPathZeroLLM(t *testing.T) {
	routeTree := strings.Join([]string{
		`[1] TextView "驾车路线" [40,120,400,200]`,
		`[2] TextView "开始导航" click [200,2000,880,2140]`,
	}, "\n")
	navTree := strings.Join([]string{
		`[10] TextView "剩余2.1公里 8分钟" [40,120,600,220]`,
		`[11] TextView "退出导航" click [40,2100,280,2240]`,
	}, "\n")

	var (
		mu       sync.Mutex
		llmCalls int
		reqs     []bridgeRequest
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		llmCalls++
		mu.Unlock()
		http.Error(w, "LLM must not be called on fast path", http.StatusInternalServerError)
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		reqs = append(reqs, req)
		switch req.Action {
		case "open_url":
			return map[string]any{
				"outcome": outcomeSent,
				"screen":  map[string]any{"package": amapPackage, "node_count": 2, "tree": routeTree},
			}
		case "click":
			return map[string]any{
				"outcome":        outcomeSent,
				"method":         "gesture_direct",
				"window_changed": true,
				"screen":         map[string]any{"package": amapPackage, "node_count": 2, "tree": navTree},
			}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_navigate", map[string]any{"destination": "丰德中路9号"})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" || out["method"] != "deep_link_fast_path" || out["fallback_used"] != false {
		t.Fatalf("unexpected navigate output: %+v", out)
	}
	if llmCalls != 0 {
		t.Fatalf("expected 0 LLM calls on fast path, got %d", llmCalls)
	}
	if len(reqs) != 2 || reqs[0].Action != "open_url" || reqs[1].Action != "click" {
		t.Fatalf("unexpected RPC sequence: %+v", reqs)
	}
	if reqs[0].Params["on_main_screen"] != true || reqs[1].Params["on_main_screen"] != true {
		t.Fatalf("expected on_main_screen=true on all RPCs: %+v", reqs)
	}
	if reqs[1].Params["prefer_gesture"] != true {
		t.Fatalf("expected prefer_gesture=true on fast-path click: %+v", reqs[1].Params)
	}
}

func TestPhoneNavigateDismissesPopupAndPicksPoiZeroLLM(t *testing.T) {
	popupTree := `[1] TextView "跳过" click [880,120,1040,200]`
	poiListTree := strings.Join([]string{
		`[10] LinearLayout "海淀大悦城卡片" [0,300,1080,600]`,
		`[11] TextView "海淀大悦城" [40,320,600,400]`,
		`[12] TextView "去这里" click [800,460,1040,560]`,
	}, "\n")
	routeTree := `[20] TextView "开始导航" click [200,2000,880,2140]`
	navTree := `[30] TextView "退出" click [40,2100,200,2240]` + "\n" + `[31] TextView "剩余5公里 12分钟" [40,120,600,220]`

	var (
		mu       sync.Mutex
		llmCalls int
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		llmCalls++
		mu.Unlock()
		http.Error(w, "LLM must not be called", http.StatusInternalServerError)
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "open_url":
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": amapPackage, "node_count": 5, "tree": popupTree}}
		case "click":
			nid := int(req.Params["node_id"].(float64))
			next := navTree
			switch nid {
			case 1:
				next = poiListTree
			case 12:
				next = routeTree
			}
			return map[string]any{"outcome": outcomeSent, "method": "gesture_direct", "window_changed": true, "screen": map[string]any{"package": amapPackage, "node_count": 5, "tree": next}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_navigate", map[string]any{"destination": "海淀大悦城"})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	_ = json.Unmarshal([]byte(text), &out)
	if out["status"] != "done" || out["method"] != "deep_link_fast_path" || llmCalls != 0 {
		t.Fatalf("expected 0-LLM popup->POI->nav done, got llmCalls=%d out=%+v", llmCalls, out)
	}
}

func TestPhoneNavigateFallsBackToAgentWithoutLeaseDeadlock(t *testing.T) {
	unknownTree := strings.Join([]string{
		`[1] TextView "高德首页" [40,120,400,200]`,
		`[2] TextView "搜索目的地" click [40,240,960,340]`,
		`[3] TextView "打车" click [40,400,200,480]`,
		`[4] TextView "酒店" click [220,400,380,480]`,
		`[5] TextView "美食" click [400,400,560,480]`,
	}, "\n")
	navTree := `[30] TextView "退出导航" click [40,2100,240,2240]` + "\n" + `[31] TextView "剩余2公里" [40,120,400,200]`

	var (
		mu      sync.Mutex
		llmStep int
		curTree = unknownTree
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		step := llmStep
		llmStep++
		mu.Unlock()
		reply := `{"action":"click","node_id":2,"reason":"兜底搜索"}`
		if step >= 1 {
			reply = `{"action":"done","summary":"已通过代理兜底进入导航"}`
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "open_url":
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": amapPackage, "node_count": 5, "tree": unknownTree}}
		case "click":
			curTree = navTree
			return map[string]any{"outcome": outcomeSent, "method": "gesture_direct", "window_changed": true, "screen": map[string]any{"package": amapPackage, "node_count": 2, "tree": navTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": amapPackage, "node_count": 5, "tree": curTree}}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_navigate", map[string]any{"destination": "丰德中路9号"})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" || out["fallback_used"] != true || out["method"] != "agent_fallback" {
		t.Fatalf("expected agent_fallback done without lease deadlock, got %+v", out)
	}
}

func TestPhoneNavigateValidationAndScope(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"ok": true}
	})
	driver := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	cases := []map[string]any{
		{},
		{"destination": "公司", "lat": 39.9},
		{"destination": "公司", "lat": 120.0, "lon": 116.4},
		{"destination": "公司", "mode": "airplane"},
	}
	for _, args := range cases {
		text, isErr := callTool(t, app, driver, "phone_navigate", args)
		if !isErr || !strings.Contains(text, "invalid_args") {
			t.Fatalf("args=%+v expected invalid_args, got err=%v text=%s", args, isErr, text)
		}
	}
}
