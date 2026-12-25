package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"testing"
)

// callToolFull 返回完整的 MCP content 块列表（区分 image 与 text）以及 isError。
func callToolFull(t *testing.T, app *App, ctx context.Context, name string, args map[string]any) ([]map[string]any, bool) {
	t.Helper()
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": name, "arguments": args},
	})
	result, ok := resp["result"].(map[string]any)
	if !ok {
		t.Fatalf("%s: no result in %v", name, resp)
	}
	isErr, _ := result["isError"].(bool)
	blocks, _ := result["content"].([]map[string]any)
	return blocks, isErr
}

func firstTextJSON(t *testing.T, blocks []map[string]any) map[string]any {
	t.Helper()
	for _, b := range blocks {
		if b["type"] == "text" {
			return decode(t, b["text"].(string))
		}
	}
	t.Fatalf("no text block in %v", blocks)
	return nil
}

func countImageBlocks(blocks []map[string]any) int {
	n := 0
	for _, b := range blocks {
		if b["type"] == "image" {
			n++
		}
	}
	return n
}

func dummyPNGBase64() string {
	return base64.StdEncoding.EncodeToString([]byte{0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4, 5, 6, 7, 8})
}

// M02 + M14: 外部 MCP / 批处理 / 脚本无法直接调用内部 skill_* 动作；结构化输入严格校验；自然语言绝不触发回图。
func TestSkillM02_ContractValidationAndInternalIsolation(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": outcomeNotSent, "error_code": "unexpected_bridge_call"}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "xiaomei", ClientName: "XiaoMei", Scope: scopeControl})

	// 1. 内部动作绝不出现在 tools/list 中，也不能通过 tools/call 调用
	resp := app.handleRPC(ctx, map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	tools := resp["result"].(map[string]any)["tools"].([]map[string]any)
	for _, tl := range tools {
		name, _ := tl["name"].(string)
		if strings.Contains(name, "skill_") {
			t.Fatalf("internal skill RPC leaked into MCP tools/list: %s", name)
		}
	}
	for _, internal := range []string{"skill_lookup", "skill_propose", "skill_report", "skill_probe", "phone_skill_lookup"} {
		r := app.handleRPC(ctx, map[string]any{
			"jsonrpc": "2.0", "id": 1, "method": "tools/call",
			"params": map[string]any{"name": internal, "arguments": map[string]any{}},
		})
		if r["error"] == nil {
			res, _ := r["result"].(map[string]any)
			if isErr, _ := res["isError"].(bool); !isErr {
				t.Fatalf("expected error calling internal tool %s, got %v", internal, r)
			}
		}
	}

	// 2. parseSkillRequest 严格校验缺字段、null、额外键、未知意图、高风险、屏幕模式冲突
	badCases := []struct {
		name string
		args map[string]any
	}{
		{"unknown_intent", map[string]any{"goal": "g", "app": "com.jd", "skill_intent": "pay_order", "skill_params": map[string]any{}}},
		{"missing_page_key", map[string]any{"goal": "g", "app": "com.jd", "skill_intent": "navigate_and_capture", "skill_params": map[string]any{}}},
		{"null_param_value", map[string]any{"goal": "g", "app": "com.jd", "skill_intent": "navigate_and_capture", "skill_params": map[string]any{"page_key": nil}}},
		{"forbidden_coords_in_params", map[string]any{"goal": "g", "app": "com.jd", "skill_intent": "navigate_and_capture", "skill_params": map[string]any{"page_key": "orders_list", "x": 100}}},
		{"extra_unknown_key", map[string]any{"goal": "g", "app": "com.jd", "skill_intent": "navigate_and_capture", "skill_params": map[string]any{"page_key": "orders_list", "extra_hack": "1"}}},
		{"unallowed_capture_page", map[string]any{"goal": "g", "app": "com.jd", "skill_intent": "navigate_and_capture", "skill_params": map[string]any{"page_key": "payment_pin"}}},
		{"display_mode_conflict", map[string]any{"goal": "g", "app": "com.jd", "on_main_screen": true, "skill_intent": "navigate_and_capture", "skill_params": map[string]any{"page_key": "orders_list", "display_mode": "virtual"}}},
		{"high_risk_goal", map[string]any{"goal": "打开订单并确认支付", "app": "com.jd", "skill_intent": "navigate_and_capture", "skill_params": map[string]any{"page_key": "orders_list"}}},
		{"missing_keyword_search", map[string]any{"goal": "搜索商品", "app": "com.jd", "skill_intent": "search_list", "skill_params": map[string]any{"limit": 3}}},
		{"oversized_limit", map[string]any{"goal": "搜索商品", "app": "com.jd", "skill_intent": "search_list", "skill_params": map[string]any{"keyword": "牛奶", "limit": 99}}},
		{"missing_app", map[string]any{"goal": "查订单", "skill_intent": "navigate_and_capture", "skill_params": map[string]any{"page_key": "orders_list"}}},
	}
	for _, tc := range badCases {
		goal, _ := tc.args["goal"].(string)
		appArg, _ := tc.args["app"].(string)
		onMain, hasOnMain := tc.args["on_main_screen"].(bool)
		_, errMsg := parseSkillRequest(tc.args, goal, appArg, onMain, hasOnMain, "", false)
		if errMsg == "" {
			t.Errorf("case %s: expected validation failure, got ok", tc.name)
		}
	}

	// 3. M14: 自然语言受限只读推断绝不触发 navigate_and_capture
	nlArgs := map[string]any{"goal": "帮我打开京东订单页并截图回传", "app": "com.jingdong.app.mall"}
	req, errMsg := parseSkillRequest(nlArgs, "帮我打开京东订单页并截图回传", "com.jingdong.app.mall", false, false, "", false)
	if errMsg != "" {
		t.Fatalf("unexpected error on NL goal: %s", errMsg)
	}
	if req != nil && req.Intent == skillIntentNavCapture {
		t.Fatalf("NL inference must NEVER trigger navigate_and_capture")
	}
}

// M19 + M20 + M24: 小美三场景（京东订单/小象超市/Outlook）navigate_and_capture 最短路径与已在目标页直拍。
func TestSkillM19_M20_M24_NavigateAndCaptureFastPathAndAlreadyOnTarget(t *testing.T) {
	scenarios := []struct {
		name            string
		pkg             string
		pageKey         string
		navResID        string
		anchorResID     string
		anchorLabel     string
		alreadyOnTarget bool
		shotMime        string
		wantMime        string
	}{
		{
			name: "JD_orders_nav_and_capture", pkg: "com.jingdong.app.mall", pageKey: "orders_list",
			navResID: "tab_orders", anchorResID: "orders_header", anchorLabel: "我的订单",
			alreadyOnTarget: false, shotMime: "image/webp", wantMime: "image/webp",
		},
		{
			name: "Xiaoxiang_orders_already_on_target", pkg: "com.meituan.retail.v.android", pageKey: "orders_list",
			navResID: "tab_orders", anchorResID: "orders_header", anchorLabel: "全部订单",
			alreadyOnTarget: true, shotMime: "image/jpeg", wantMime: "image/jpeg",
		},
		{
			name: "Outlook_inbox_nav_and_capture", pkg: "com.microsoft.office.outlook", pageKey: "inbox_list",
			navResID: "tab_inbox", anchorResID: "inbox_header", anchorLabel: "收件箱",
			alreadyOnTarget: false, shotMime: "", wantMime: "image/jpeg",
		},
	}

	for _, sc := range scenarios {
		t.Run(sc.name, func(t *testing.T) {
			var (
				mu          sync.Mutex
				llmCalls    int
				rpcOrder    []string
				onTarget    = sc.alreadyOnTarget
				frameNanos  int64 = 1000
				sawMeta     bool
				sawReadList bool
			)

			homeScreen := map[string]any{
				"package":    sc.pkg,
				"node_count": 6,
				"tree": "[1] FrameLayout #root [0,0,1080,2340]\n" +
					"[2] TextView \"入口\" #" + sc.navResID + " clickable [20,2100,260,2260]\n" +
					"[3] TextView \"首页推荐\" #home_banner [20,200,1060,600]",
			}
			targetScreen := map[string]any{
				"package":    sc.pkg,
				"node_count": 8,
				"tree": "[1] FrameLayout #root [0,0,1080,2340]\n" +
					"[10] TextView \"" + sc.anchorLabel + "\" #" + sc.anchorResID + " [40,120,400,200]\n" +
					"[11] RecyclerView #list_body scrollable [0,220,1080,2200]\n" +
					"[12] TextView \"订单条目A\" #row_item [40,260,960,420]",
			}

			app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
				mu.Lock()
				llmCalls++
				mu.Unlock()
				http.Error(w, "LLM must not be called on verified navigate_and_capture", 500)
			}, func(req bridgeRequest) any {
				mu.Lock()
				defer mu.Unlock()
				rpcOrder = append(rpcOrder, req.Action)
				if _, ok := req.Params["_skill_meta"]; ok {
					sawMeta = true
				}
				switch req.Action {
				case "agent_progress":
					return map[string]any{"ok": true}
				case "read_list":
					sawReadList = true
					return map[string]any{"outcome": outcomeSent, "items": []any{}}
				case "skill_lookup":
					return map[string]any{
						"available":       true,
						"auto_learn":      true,
						"auto_replay":     true,
						"learn_enabled":   true,
						"replay_enabled":  true,
						"capture_allowed": true,
						"capture_pages":   []string{sc.pageKey},
						"grant_epoch":     7,
						"global_epoch":    3,
						"app_package":     sc.pkg,
						"app_version":     "10.0.1",
						"locale":          "zh-CN",
						"skills": []map[string]any{{
							"skill_id":     "sk-" + sc.name,
							"revision":     1,
							"state":        "enabled",
							"source":       "teaching",
							"app_package":  sc.pkg,
							"app_version":  "10.0.1",
							"display_mode": "virtual",
							"locale":       "zh-CN",
							"intent":       skillIntentNavCapture,
							"page_key":     sc.pageKey,
							"epoch":        2,
							"template": map[string]any{
								"schema_version": 1,
								"intent":         skillIntentNavCapture,
								"app_package":    sc.pkg,
								"display_mode":   "virtual",
								"page_key":       sc.pageKey,
								"anchors": []map[string]any{
									{"res_id": sc.anchorResID, "role": "header"},
									{"res_id": "list_body", "role": "list"},
								},
								"steps": []map[string]any{
									{"op": "tap_nav", "target": map[string]any{"res_id": sc.navResID, "role": "tab"}},
									{"op": "capture_current_view", "target": map[string]any{"res_id": sc.anchorResID, "role": "header"}},
								},
							},
						}},
					}
				case "skill_probe":
					scr := homeScreen
					if onTarget {
						scr = targetScreen
					}
					return map[string]any{
						"ok":             true,
						"display_id":     5,
						"display_mode":   "virtual",
						"virtual_active": true,
						"package":        sc.pkg,
						"screen_on":      true,
						"is_locked":      false,
						"frame_nanos":    frameNanos,
						"screen":         scr,
					}
				case "open_app":
					frameNanos += 100
					return map[string]any{"outcome": outcomeSent, "package": sc.pkg, "screen": homeScreen}
				case "click":
					onTarget = true
					frameNanos += 100
					return map[string]any{"outcome": outcomeSent, "window_changed": true, "screen": targetScreen}
				case "screenshot":
					frameNanos += 500
					out := map[string]any{
						"base64":         dummyPNGBase64(),
						"image_width":    720,
						"image_height":   1560,
						"frame_nanos":    frameNanos,
						"display_id":     5,
						"capture_method": "image_reader",
					}
					if sc.shotMime != "" {
						out["mime_type"] = sc.shotMime
					}
					return out
				case "close_app":
					return map[string]any{"outcome": outcomeSent, "closed": []string{sc.pkg}}
				case "skill_report":
					return map[string]any{"ok": true, "state": "enabled"}
				default:
					return map[string]any{"outcome": outcomeNotSent, "error_code": "unknown_action"}
				}
			})

			ctx := withCaller(context.Background(), rpcCaller{ClientID: "xiaomei", ClientName: "XiaoMei", Scope: scopeControl})
			blocks, isErr := callToolFull(t, app, ctx, "phone_agent", map[string]any{
				"goal":         "查看" + sc.anchorLabel,
				"app":          sc.pkg,
				"close_app":    true,
				"skill_intent": skillIntentNavCapture,
				"skill_params": map[string]any{"page_key": sc.pageKey, "display_mode": "virtual"},
			})
			if isErr {
				t.Fatalf("unexpected error: %v", blocks)
			}
			if len(blocks) != 2 || countImageBlocks(blocks) != 1 {
				t.Fatalf("expected exactly 1 image + 1 text block, got %d blocks (%d images): %v", len(blocks), countImageBlocks(blocks), blocks)
			}
			if blocks[0]["type"] != "image" || blocks[0]["mimeType"] != sc.wantMime {
				t.Fatalf("expected first block image (%s), got %v", sc.wantMime, blocks[0])
			}
			out := firstTextJSON(t, blocks)
			if out["status"] != "done" {
				t.Fatalf("expected status=done, got %v", out)
			}
			capObj, _ := out["capture"].(map[string]any)
			if capObj["state"] != "captured" || capObj["content_verified"] != false {
				t.Fatalf("unexpected capture object: %v", capObj)
			}
			if llmCalls != 0 {
				t.Fatalf("expected 0 LLM calls on shortest capture path, got %d", llmCalls)
			}
			if sawReadList {
				t.Fatalf("navigate_and_capture must NEVER call read_list")
			}
			if !sawMeta {
				t.Fatalf("expected _skill_meta attached to replay/screenshot RPC")
			}
			shotIdx, closeIdx, openIdx := -1, -1, -1
			for i, a := range rpcOrder {
				if a == "screenshot" && shotIdx < 0 {
					shotIdx = i
				}
				if a == "close_app" && closeIdx < 0 {
					closeIdx = i
				}
				if a == "open_app" && openIdx < 0 {
					openIdx = i
				}
			}
			if shotIdx < 0 {
				t.Fatalf("screenshot was not called, order=%v", rpcOrder)
			}
			if !sc.alreadyOnTarget && closeIdx < shotIdx {
				t.Fatalf("close_app must happen after screenshot, order=%v", rpcOrder)
			}
			if sc.alreadyOnTarget && openIdx >= 0 {
				t.Fatalf("already on target page must skip open_app, order=%v", rpcOrder)
			}
		})
	}
}

// M21 + M22 + M23 + M25: 无路线 no_route / 弹窗遮挡 / 旧帧与空白帧 / 空树或假目标页均绝不回图。
func TestSkillM21_M22_M23_M25_CaptureRefusalGuards(t *testing.T) {
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "xiaomei", ClientName: "XiaoMei", Scope: scopeControl})

	t.Run("M21_no_route_returns_zero_images", func(t *testing.T) {
		llmCalled := false
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			llmCalled = true
			http.Error(w, "must not call LLM on no_route", 500)
		}, func(req bridgeRequest) any {
			switch req.Action {
			case "skill_lookup":
				return map[string]any{
					"available": true, "auto_replay": true, "replay_enabled": true,
					"capture_allowed": true, "capture_pages": []string{"orders_list"},
					"grant_epoch": 2, "global_epoch": 1, "app_package": "com.jingdong.app.mall",
					"skills": []any{},
				}
			case "skill_probe":
				return map[string]any{
					"ok": true, "display_id": 5, "display_mode": "virtual", "virtual_active": true,
					"package": "com.jingdong.app.mall",
					"screen":  map[string]any{"package": "com.jingdong.app.mall", "tree": "[1] TextView \"首页\" #home [0,0,1080,200]"},
				}
			default:
				return map[string]any{"ok": true}
			}
		})
		blocks, _ := callToolFull(t, app, ctx, "phone_agent", map[string]any{
			"goal": "看京东订单", "app": "com.jingdong.app.mall",
			"skill_intent": skillIntentNavCapture,
			"skill_params": map[string]any{"page_key": "orders_list", "display_mode": "virtual"},
		})
		if countImageBlocks(blocks) != 0 {
			t.Fatalf("no_route must return 0 images, got %d", countImageBlocks(blocks))
		}
		if llmCalled {
			t.Fatalf("no_route must not trigger LLM exploration")
		}
		capObj, _ := firstTextJSON(t, blocks)["capture"].(map[string]any)
		if capObj["state"] != "no_route" {
			t.Fatalf("expected capture.state=no_route, got %v", capObj)
		}
	})

	t.Run("M22_obstructed_by_login_wall_refuses_image", func(t *testing.T) {
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			http.Error(w, "no llm", 500)
		}, func(req bridgeRequest) any {
			switch req.Action {
			case "skill_lookup":
				return map[string]any{
					"available": true, "auto_replay": true, "replay_enabled": true,
					"capture_allowed": true, "capture_pages": []string{"orders_list"},
					"grant_epoch": 2, "global_epoch": 1, "app_package": "com.jingdong.app.mall",
					"skills": []map[string]any{{
						"skill_id": "sk1", "revision": 1, "state": "enabled",
						"app_package": "com.jingdong.app.mall", "display_mode": "virtual",
						"intent": skillIntentNavCapture, "page_key": "orders_list",
						"template": map[string]any{
							"schema_version": 1, "intent": skillIntentNavCapture,
							"app_package": "com.jingdong.app.mall", "display_mode": "virtual", "page_key": "orders_list",
							"anchors": []map[string]any{{"res_id": "orders_header", "role": "header"}},
							"steps":   []map[string]any{{"op": "capture_current_view"}},
						},
					}},
				}
			case "skill_probe":
				return map[string]any{
					"ok": true, "display_id": 5, "display_mode": "virtual", "virtual_active": true,
					"package": "com.jingdong.app.mall",
					"screen": map[string]any{
						"package": "com.jingdong.app.mall",
						"tree":    "[1] TextView \"我的订单\" #orders_header [20,100,400,200]\n[2] EditText \"请输入短信验证码登录\" #otp_input editable [40,400,900,520]",
					},
				}
			default:
				return map[string]any{"ok": true}
			}
		})
		blocks, _ := callToolFull(t, app, ctx, "phone_agent", map[string]any{
			"goal": "看京东订单", "app": "com.jingdong.app.mall",
			"skill_intent": skillIntentNavCapture,
			"skill_params": map[string]any{"page_key": "orders_list", "display_mode": "virtual"},
		})
		if countImageBlocks(blocks) != 0 {
			t.Fatalf("obstructed screen must return 0 images")
		}
		capObj, _ := firstTextJSON(t, blocks)["capture"].(map[string]any)
		// 短信验证码页属于更高优先级的受保护认证拦截（protected）
		if capObj["state"] != "protected" && capObj["state"] != "obstructed" {
			t.Fatalf("expected protected/obstructed, got %v", capObj)
		}
	})

	t.Run("M23_stale_or_blank_frame_refuses_image", func(t *testing.T) {
		for _, badKind := range []string{"stale", "blank"} {
			app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
				http.Error(w, "no llm", 500)
			}, func(req bridgeRequest) any {
				switch req.Action {
				case "skill_lookup":
					return map[string]any{
						"available": true, "auto_replay": true, "replay_enabled": true,
						"capture_allowed": true, "capture_pages": []string{"orders_list"},
						"grant_epoch": 2, "global_epoch": 1, "app_package": "com.jingdong.app.mall",
						"skills": []map[string]any{{
							"skill_id": "sk1", "revision": 1, "state": "enabled",
							"app_package": "com.jingdong.app.mall", "display_mode": "virtual",
							"intent": skillIntentNavCapture, "page_key": "orders_list",
							"template": map[string]any{
								"schema_version": 1, "intent": skillIntentNavCapture,
								"app_package": "com.jingdong.app.mall", "display_mode": "virtual", "page_key": "orders_list",
								"anchors": []map[string]any{{"res_id": "orders_header", "role": "header"}},
								"steps":   []map[string]any{{"op": "capture_current_view"}},
							},
						}},
					}
				case "skill_probe":
					return map[string]any{
						"ok": true, "display_id": 5, "display_mode": "virtual", "virtual_active": true,
						"package": "com.jingdong.app.mall", "frame_nanos": 5000,
						"screen": map[string]any{
							"package": "com.jingdong.app.mall",
							"tree":    "[1] TextView \"我的订单\" #orders_header [20,100,400,200]\n[2] TextView \"订单1\" #row [20,250,900,360]",
						},
					}
				case "screenshot":
					if badKind == "stale" {
						return map[string]any{"base64": dummyPNGBase64(), "mime_type": "image/jpeg", "frame_nanos": 5000, "stale_frame": true}
					}
					return map[string]any{"base64": dummyPNGBase64(), "mime_type": "image/jpeg", "frame_nanos": 9000, "blank_frame": true}
				default:
					return map[string]any{"ok": true}
				}
			})
			blocks, _ := callToolFull(t, app, ctx, "phone_agent", map[string]any{
				"goal": "看京东订单", "app": "com.jingdong.app.mall",
				"skill_intent": skillIntentNavCapture,
				"skill_params": map[string]any{"page_key": "orders_list", "display_mode": "virtual"},
			})
			if countImageBlocks(blocks) != 0 {
				t.Fatalf("%s frame must return 0 images", badKind)
			}
		}
	})

	t.Run("M25_empty_or_bare_scroll_tree_not_verified", func(t *testing.T) {
		anchors := []skillTarget{{ResID: "orders_header", Role: "header"}}
		if ok, _ := verifyTargetPageReached(map[string]any{"package": "com.jingdong.app.mall", "tree": ""}, "com.jingdong.app.mall", "orders_list", anchors, false); ok {
			t.Fatalf("empty tree must not verify target page")
		}
		if ok, _ := verifyTargetPageReached(map[string]any{"package": "com.jingdong.app.mall", "tree": "[1] RecyclerView scrollable [0,0,1080,2000]"}, "com.jingdong.app.mall", "orders_list", anchors, false); ok {
			t.Fatalf("bare scroll container must not verify target page")
		}
	})
}

// M03 + M05 + M08 + M09 + M11: search_list 复用、隐私哨兵零泄露、额外筛选前缀回退、not_sent 重试与 unknown 停止。
func TestSkillM03_M05_M08_M09_M11_SearchReplayFallbackAndPrivacy(t *testing.T) {
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeControl})
	sentinelKeyword := "SENTINEL_KW_99217"

	searchSkill := map[string]any{
		"skill_id":     "sk-search-1",
		"revision":     1,
		"state":        "enabled",
		"source":       "auto_learn",
		"app_package":  "com.taobao.taobao",
		"app_version":  "10.1.0",
		"display_mode": "virtual",
		"locale":       "zh-CN",
		"intent":       skillIntentSearchList,
		"page_key":     "search_results",
		"epoch":        1,
		"template": map[string]any{
			"schema_version": 1,
			"intent":         skillIntentSearchList,
			"app_package":    "com.taobao.taobao",
			"display_mode":   "virtual",
			"page_key":       "search_results",
			"anchors":        []map[string]any{{"res_id": "result_list", "role": "list"}},
			"steps": []map[string]any{
				{"op": "open_search", "target": map[string]any{"res_id": "home_search_bar", "role": "search_entry"}},
				{"op": "fill_search", "value_from": "keyword", "target": map[string]any{"res_id": "search_edit", "role": "search_editor", "editable": true}},
				{"op": "submit_search", "target": map[string]any{"res_id": "search_go", "role": "button"}},
				{"op": "read_list", "limit_from": "limit"},
			},
		},
	}

	homeTree := "[2] TextView \"搜索\" #home_search_bar clickable [40,120,1000,220]"
	editorTree := "[5] EditText hint=\"输入关键词\" #search_edit editable [40,120,820,220]\n[6] Button \"搜索\" #search_go clickable [840,120,1040,220]"
	afterTypeTree := "[5] EditText \"" + sentinelKeyword + "\" #search_edit editable [40,120,820,220]\n[6] Button \"搜索\" #search_go clickable [840,120,1040,220]"
	resultTree := "[10] RecyclerView #result_list scrollable [0,240,1080,2200]\n[11] TextView \"商品A ¥199\" [40,280,960,420]\n[12] TextView \"商品B ¥219\" [40,460,960,600]\n[13] TextView \"商品C ¥249\" [40,640,960,780]"

	t.Run("M05_M03_zero_llm_replay_and_not_sent_single_retry_and_privacy", func(t *testing.T) {
		var (
			mu          sync.Mutex
			llmCalls    int
			clickTries  int
			typedText   string
			proposeSeen []string
			reportSeen  []string
		)
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			mu.Lock()
			llmCalls++
			mu.Unlock()
			http.Error(w, "LLM must not run on clean search_list replay", 500)
		}, func(req bridgeRequest) any {
			mu.Lock()
			defer mu.Unlock()
			rawParams, _ := json.Marshal(req.Params)
			switch req.Action {
			case "skill_propose":
				proposeSeen = append(proposeSeen, string(rawParams))
				return map[string]any{"ok": true}
			case "skill_report":
				reportSeen = append(reportSeen, string(rawParams))
				return map[string]any{"ok": true}
			case "skill_lookup":
				return map[string]any{
					"available": true, "auto_learn": true, "auto_replay": true,
					"learn_enabled": true, "replay_enabled": true,
					"grant_epoch": 4, "global_epoch": 2,
					"app_package": "com.taobao.taobao", "app_version": "10.1.0", "locale": "zh-CN",
					"skills": []map[string]any{searchSkill},
				}
			case "open_app":
				return map[string]any{
					"outcome": outcomeSent, "package": "com.taobao.taobao",
					"screen": map[string]any{"package": "com.taobao.taobao", "tree": homeTree},
				}
			case "click":
				clickTries++
				// M09: 第 1 次点击模拟 not_sent，验证自动重试 1 次成功
				if clickTries == 1 {
					return map[string]any{
						"outcome": outcomeNotSent, "error_code": "stale_node",
						"screen": map[string]any{"package": "com.taobao.taobao", "tree": homeTree},
					}
				}
				if clickTries == 2 {
					return map[string]any{
						"outcome": outcomeSent, "window_changed": true,
						"screen": map[string]any{"package": "com.taobao.taobao", "tree": editorTree},
					}
				}
				return map[string]any{
					"outcome": outcomeSent, "window_changed": true,
					"screen": map[string]any{"package": "com.taobao.taobao", "tree": resultTree},
				}
			case "type":
				typedText, _ = req.Params["text"].(string)
				return map[string]any{
					"outcome": outcomeSent, "window_changed": true,
					"screen": map[string]any{"package": "com.taobao.taobao", "tree": afterTypeTree},
				}
			case "read_list":
				return map[string]any{
					"outcome": outcomeSent,
					"items":   []any{"商品A ¥199", "商品B ¥219", "商品C ¥249"},
					"screen":  map[string]any{"package": "com.taobao.taobao", "tree": resultTree},
				}
			default:
				return map[string]any{"ok": true}
			}
		})

		text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
			"goal":         "在淘宝搜索 " + sentinelKeyword + " 并列出前3个",
			"app":          "com.taobao.taobao",
			"skill_intent": skillIntentSearchList,
			"skill_params": map[string]any{"keyword": sentinelKeyword, "limit": 3, "display_mode": "virtual"},
		})
		if isErr {
			t.Fatalf("unexpected error: %s", text)
		}
		out := decode(t, text)
		if out["status"] != "done" || llmCalls != 0 {
			t.Fatalf("expected status=done & 0 llmCalls, got status=%v llmCalls=%d out=%v", out["status"], llmCalls, out)
		}
		if typedText != sentinelKeyword {
			t.Fatalf("expected runtime keyword %q typed, got %q", sentinelKeyword, typedText)
		}
		if clickTries != 2 {
			t.Fatalf("expected exactly 1 not_sent retry on open_search (2 clicks total; type submit=true skips redundant submit click), clickTries=%d", clickTries)
		}
		for _, raw := range append(proposeSeen, reportSeen...) {
			if strings.Contains(raw, sentinelKeyword) {
				t.Fatalf("privacy sentinel keyword leaked to skill RPC: %s", raw)
			}
		}
	})

	t.Run("M08_M11_extra_constraints_prefix_replay_then_single_fallback", func(t *testing.T) {
		var (
			mu       sync.Mutex
			llmCalls int
			clicks   int
		)
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			mu.Lock()
			llmCalls++
			mu.Unlock()
			_ = json.NewEncoder(w).Encode(map[string]any{
				"choices": []map[string]any{
					{"message": map[string]any{"content": `{"action":"done","summary":"已按价格从低到高筛选完成","items":[{"title":"商品A ¥199"}]}`}},
				},
			})
		}, func(req bridgeRequest) any {
			mu.Lock()
			defer mu.Unlock()
			switch req.Action {
			case "skill_lookup":
				return map[string]any{
					"available": true, "auto_learn": true, "auto_replay": true,
					"learn_enabled": true, "replay_enabled": true,
					"grant_epoch": 4, "global_epoch": 2,
					"app_package": "com.taobao.taobao", "app_version": "10.1.0", "locale": "zh-CN",
					"skills": []map[string]any{searchSkill},
				}
			case "open_app":
				return map[string]any{
					"outcome": outcomeSent, "package": "com.taobao.taobao",
					"screen": map[string]any{"package": "com.taobao.taobao", "tree": homeTree},
				}
			case "click":
				clicks++
				if clicks == 1 {
					return map[string]any{
						"outcome": outcomeSent, "window_changed": true,
						"screen": map[string]any{"package": "com.taobao.taobao", "tree": editorTree},
					}
				}
				return map[string]any{
					"outcome": outcomeSent, "window_changed": true,
					"screen": map[string]any{"package": "com.taobao.taobao", "tree": resultTree},
				}
			case "type":
				return map[string]any{
					"outcome": outcomeSent, "window_changed": true,
					"screen": map[string]any{"package": "com.taobao.taobao", "tree": "[5] EditText \"牛奶\" #search_edit editable [40,120,820,220]\n[6] Button \"搜索\" #search_go clickable [840,120,1040,220]"},
				}
			case "get_tree":
				return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "tree": resultTree}}
			default:
				return map[string]any{"ok": true}
			}
		})

		text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
			"goal":         "在淘宝搜索牛奶，只要自营且价格从低到高前3个",
			"app":          "com.taobao.taobao",
			"skill_intent": skillIntentSearchList,
			"skill_params": map[string]any{"keyword": "牛奶", "limit": 3, "display_mode": "virtual"},
		})
		if isErr {
			t.Fatalf("unexpected error: %s", text)
		}
		out := decode(t, text)
		if out["status"] != "done" {
			t.Fatalf("expected done after prefix replay + fallback, got %v", out)
		}
		if llmCalls != 1 || out["llm_calls"] != float64(1) {
			t.Fatalf("expected exactly 1 LLM call for remaining filter constraint, got actual=%d reported=%v", llmCalls, out["llm_calls"])
		}
	})

	t.Run("M09_unknown_outcome_stops_immediately_without_retry", func(t *testing.T) {
		clickCount := 0
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			http.Error(w, "must not call LLM after unknown outcome", 500)
		}, func(req bridgeRequest) any {
			switch req.Action {
			case "skill_lookup":
				return map[string]any{
					"available": true, "auto_replay": true, "replay_enabled": true,
					"grant_epoch": 4, "global_epoch": 2,
					"app_package": "com.taobao.taobao", "app_version": "10.1.0",
					"skills": []map[string]any{searchSkill},
				}
			case "open_app":
				return map[string]any{
					"outcome": outcomeSent, "package": "com.taobao.taobao",
					"screen": map[string]any{"package": "com.taobao.taobao", "tree": homeTree},
				}
			case "click":
				clickCount++
				return map[string]any{"outcome": outcomeUnknown, "error_code": "action_timeout"}
			default:
				return map[string]any{"ok": true}
			}
		})
		text, _ := callTool(t, app, ctx, "phone_agent", map[string]any{
			"goal": "搜索牛奶", "app": "com.taobao.taobao",
			"skill_intent": skillIntentSearchList,
			"skill_params": map[string]any{"keyword": "牛奶", "limit": 3, "display_mode": "virtual"},
		})
		out := decode(t, text)
		if clickCount != 1 {
			t.Fatalf("unknown outcome must NOT be retried, clickCount=%d", clickCount)
		}
		if out["outcome"] != outcomeUnknown {
			t.Fatalf("expected outcome=unknown, got %v", out["outcome"])
		}
	})
}

// M04 + M07 + M12: 自主学习合并搜索宏步骤、敏感/高风险污点丢弃、多匹配唯一锚点拒绝猜测。
func TestSkillM04_M07_M12_ObserverLearningAndUniqueAnchor(t *testing.T) {
	// M07: 多个相同 res_id 可见节点时 locateSkillTarget 必须判 ambiguous 而拒绝猜测
	dupNodes := []treeNode{
		{ID: 1, Class: "Button", ResID: "com.demo:id/btn_go", Text: "下一步", Clickable: true, Bounds: [4]int{20, 100, 300, 200}, HasBounds: true},
		{ID: 2, Class: "Button", ResID: "com.demo:id/btn_go", Text: "下一步", Clickable: true, Bounds: [4]int{340, 100, 620, 200}, HasBounds: true},
	}
	_, matched, ambig := locateSkillTarget(dupNodes, skillTarget{ResID: "btn_go", Role: "button"})
	if matched || !ambig {
		t.Fatalf("duplicate anchor must return ambiguous=true, matched=false; got matched=%v ambig=%v", matched, ambig)
	}

	// M04 + M12: 观察器记录有效只读步骤并在遇到高风险词时自动污点丢弃
	obs := newSkillObserver(
		skillLookupResp{Available: true, AutoLearn: true, LearnEnabled: true, AppPackage: "com.taobao.taobao", AppVersion: "10.1.0"},
		&skillRequest{
			Explicit: true, Intent: skillIntentSearchList, PageKey: "search_results",
			DisplayMode: "virtual", Keyword: "SENTINEL_SECRET_TERM", Limit: 5,
		},
		"com.taobao.taobao", nil,
	)
	searchEntry := treeNode{ID: 2, Class: "TextView", ResID: "com.taobao.taobao:id/home_search", Text: "搜索", Clickable: true, Bounds: [4]int{40, 120, 900, 220}, HasBounds: true}
	searchEditor := treeNode{ID: 5, Class: "EditText", ResID: "com.taobao.taobao:id/search_input", Editable: true, Bounds: [4]int{40, 120, 820, 220}, HasBounds: true}
	obs.observeClick(
		map[string]any{"package": "com.taobao.taobao", "tree": "[2] TextView \"搜索\" #home_search clickable [40,120,900,220]"},
		searchEntry, []treeNode{searchEntry}, "com.taobao.taobao",
	)
	obs.observeSearchInput(searchEditor, []treeNode{searchEditor}, "SENTINEL_SECRET_TERM", true)
	obs.observeReadList(5)
	tpl, ok := obs.buildCandidateTemplate(map[string]any{
		"package": "com.taobao.taobao",
		"tree":    "[10] RecyclerView #result_list scrollable [0,240,1080,2200]\n[11] TextView \"结果1\" [40,280,960,420]",
	})
	if !ok {
		t.Fatalf("expected clean search template built from observer")
	}
	raw, _ := json.Marshal(tpl)
	if strings.Contains(string(raw), "SENTINEL_SECRET_TERM") {
		t.Fatalf("observer template leaked keyword: %s", string(raw))
	}

	obs.markTainted("high_risk")
	if _, ok := obs.buildCandidateTemplate(map[string]any{"package": "com.taobao.taobao", "tree": "[10] RecyclerView #result_list scrollable [0,240,1080,2200]"}); ok {
		t.Fatalf("tainted observer must never emit a skill template")
	}
}

// v1.8.3: 验证小红书与微信/支付宝/银行类均命中硬编码隐私禁区，绝不放行技能复用或回图。
func TestSkill_ForbiddenPackagesIncludesXiaohongshu(t *testing.T) {
	for _, pkg := range []string{
		"com.xingin.xhs",
		"com.tencent.mm",
		"com.eg.android.AlipayGphone",
		"com.icbc.androidclient",
	} {
		if !isForbiddenSkillPackage(pkg) {
			t.Fatalf("expected %s to be forbidden", pkg)
		}
	}
	for _, pkg := range []string{
		"com.jingdong.app.mall",
		"com.meituan.retail.v.android",
		"com.microsoft.office.outlook",
	} {
		if isForbiddenSkillPackage(pkg) {
			t.Fatalf("expected non-sensitive %s to be allowed", pkg)
		}
	}
}

// v1.8.4: 实测三大卡点回归——自绘订单页组合语义核验（且不误判个人中心）、脏轨迹主干提纯与进度透出、open_readonly_page 路线供 navigate_and_capture 复用。
func TestSkill_V184_OrdersSignalsBackbonePruningAndProgressMetrics(t *testing.T) {
	// 1. 卡点一：京东待收货自绘页（无「我的订单」字样，仅顶部状态栏 Tab）应通过核验；带「首页+购物车」底栏的个人中心页必须拒绝。
	jdReceivingOrders := map[string]any{
		"package": "com.jingdong.app.mall",
		"tree": "[1] FrameLayout #root [0,0,1080,2340]\n" +
			"[2] ImageView \"返回\" #btn_back clickable [0,80,120,180]\n" +
			"[3] TextView \"全部\" #tab_all clickable [40,200,200,280]\n" +
			"[4] TextView \"待付款\" #tab_unpaid clickable [220,200,400,280]\n" +
			"[5] TextView \"待收货\" #tab_recv clickable [420,200,600,280]\n" +
			"[6] TextView \"待评价\" #tab_rev clickable [620,200,800,280]",
	}
	if ok, why := verifyTargetPageReached(jdReceivingOrders, "com.jingdong.app.mall", "orders_list", nil, false); !ok {
		t.Fatalf("expected JD receiving orders tab bar to pass verification, got ok=false why=%s", why)
	}

	jdProfileWithBottomBar := map[string]any{
		"package": "com.jingdong.app.mall",
		"tree": "[1] FrameLayout #root [0,0,1080,2340]\n" +
			"[2] TextView \"待付款\" #icon_unpaid clickable [40,500,200,600]\n" +
			"[3] TextView \"待收货\" #icon_recv clickable [240,500,400,600]\n" +
			"[4] TextView \"待评价\" #icon_rev clickable [440,500,600,600]\n" +
			"[5] TextView \"首页\" #nav_home clickable [0,2180,260,2320]\n" +
			"[6] TextView \"购物车\" #nav_cart clickable [520,2180,780,2320]\n" +
			"[7] TextView \"我的\" #nav_mine clickable [780,2180,1080,2320]",
	}
	if ok, why := verifyTargetPageReached(jdProfileWithBottomBar, "com.jingdong.app.mall", "orders_list", nil, false); ok {
		t.Fatalf("profile page with main bottom bar must NOT match orders_list, got why=%s", why)
	}

	// 2. 卡点二：自然语言只读订单请求识别为 open_readonly_page（绝不触发 navigate_and_capture），脏轨迹提纯只保留 2 步干净主干。
	nlReq, errMsg := parseSkillRequest(map[string]any{"goal": "进入京东待收货订单列表查看状态", "app": "com.jingdong.app.mall"},
		"进入京东待收货订单列表查看状态", "com.jingdong.app.mall", false, false, "", false)
	if errMsg != "" || nlReq == nil || nlReq.Intent != skillIntentOpenPage || nlReq.PageKey != "orders_list" {
		t.Fatalf("expected open_readonly_page/orders_list for NL order goal, got req=%+v err=%s", nlReq, errMsg)
	}

	obs := newSkillObserver(
		skillLookupResp{Available: true, AutoLearn: true, LearnEnabled: true, AppPackage: "com.jingdong.app.mall", AppVersion: "12.0.0"},
		nlReq, "com.jingdong.app.mall", nil,
	)
	mineNode := treeNode{ID: 1, Class: "TextView", ResID: "com.jingdong.app.mall:id/nav_mine", Text: "我的", Clickable: true}
	promoNode := treeNode{ID: 2, Class: "TextView", ResID: "com.jingdong.app.mall:id/promo_card", Text: "猜你喜欢", Clickable: true}
	recvNode := treeNode{ID: 3, Class: "TextView", ResID: "com.jingdong.app.mall:id/icon_recv", Text: "待收货", Clickable: true}
	logisticsNode := treeNode{ID: 4, Class: "TextView", ResID: "com.jingdong.app.mall:id/btn_logistics", Text: "查看物流", Clickable: true}
	closeNode := treeNode{ID: 5, Class: "Button", ResID: "com.jingdong.app.mall:id/btn_close", Text: "关闭", Clickable: true}

	// 模拟脏轨迹：点「我的」 -> 误点推荐 -> back 返回 -> 点「待收货」(到达目标页并定格主干) -> 点物流弹窗 -> 点关闭 -> 视觉看图
	obs.observeClick(nil, mineNode, []treeNode{mineNode}, "com.jingdong.app.mall")
	obs.observeClick(nil, promoNode, []treeNode{promoNode}, "com.jingdong.app.mall")
	obs.observeBack()
	obs.observeClick(nil, recvNode, []treeNode{recvNode}, "com.jingdong.app.mall")
	obs.observeScreenAfterStep(jdReceivingOrders)
	obs.observeClick(jdReceivingOrders, logisticsNode, []treeNode{logisticsNode}, "com.jingdong.app.mall")
	obs.observeClick(jdReceivingOrders, closeNode, []treeNode{closeNode}, "com.jingdong.app.mall")
	obs.markTainted("vision_coords") // 到达定格主干后不污染导航主干

	if !obs.hasReachedBackbone() {
		t.Fatalf("expected reached backbone snapshot")
	}
	tpl, ok := obs.buildCandidateTemplate(jdReceivingOrders)
	if !ok {
		t.Fatalf("expected clean candidate template from noisy run")
	}
	if len(tpl.Steps) != 2 || tpl.Steps[0].Target.ResID != "nav_mine" || tpl.Steps[1].Target.ResID != "icon_recv" {
		t.Fatalf("expected pruned 2-step backbone [nav_mine, icon_recv], got %+v", tpl.Steps)
	}
	if obs.prunedSteps < 2 {
		t.Fatalf("expected prunedSteps >= 2, got %d", obs.prunedSteps)
	}

	// 3. 卡点三 + 路线打通：navigate_and_capture 直接复用已启用的 open_readonly_page 导航路线，并在 skill_metrics 透出状态。
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "xiaomei", ClientName: "XiaoMei", Scope: scopeControl})
	var stepStage int
	var frameNanos int64 = 2000
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "LLM must not be called", 500)
	}, func(req bridgeRequest) any {
		switch req.Action {
		case "skill_lookup":
			return map[string]any{
				"available": true, "auto_replay": true, "replay_enabled": true,
				"capture_allowed": true, "capture_pages": []string{"orders_list"},
				"grant_epoch": 5, "global_epoch": 2,
				"app_package": "com.jingdong.app.mall", "app_version": "12.0.0", "locale": "zh-CN",
				"skills": []map[string]any{{
					"skill_id": "sk_open_orders", "revision": 1, "state": "enabled", "source": "auto_learn",
					"app_package": "com.jingdong.app.mall", "app_version": "12.0.0", "display_mode": "virtual",
					"locale": "zh-CN", "intent": skillIntentOpenPage, "page_key": "orders_list", "epoch": 1,
					"template": map[string]any{
						"schema_version": 1, "intent": skillIntentOpenPage,
						"app_package": "com.jingdong.app.mall", "display_mode": "virtual", "page_key": "orders_list",
						"steps": []map[string]any{
							{"op": "tap_nav", "target": map[string]any{"res_id": "nav_mine", "role": "nav_item"}},
							{"op": "tap_nav", "target": map[string]any{"res_id": "icon_recv", "role": "button"}},
						},
					},
				}},
			}
		case "skill_probe":
			return map[string]any{
				"ok": true, "display_id": 5, "display_mode": "virtual", "virtual_active": true,
				"package": "com.jingdong.app.mall", "frame_nanos": frameNanos,
				"screen": map[string]any{
					"package": "com.jingdong.app.mall",
					"tree":    "[1] TextView \"我的\" #nav_mine clickable [780,2180,1080,2320]\n[2] TextView \"首页\" #nav_home clickable [0,2180,260,2320]",
				},
			}
		case "click":
			stepStage++
			frameNanos += 100
			if stepStage == 1 {
				return map[string]any{
					"outcome": outcomeSent, "frame_nanos": frameNanos,
					"screen": map[string]any{
						"package": "com.jingdong.app.mall",
						"tree":    "[3] TextView \"待收货\" #icon_recv clickable [240,500,400,600]\n[4] TextView \"首页\" #nav_home clickable [0,2180,260,2320]\n[5] TextView \"购物车\" #nav_cart clickable [520,2180,780,2320]",
					},
				}
			}
			return map[string]any{"outcome": outcomeSent, "frame_nanos": frameNanos, "screen": jdReceivingOrders}
		case "screenshot":
			frameNanos += 500
			return map[string]any{"base64": dummyPNGBase64(), "mime_type": "image/jpeg", "frame_nanos": frameNanos, "display_id": 5}
		default:
			return map[string]any{"ok": true, "state": "enabled"}
		}
	})
	blocks, isErr := callToolFull(t, app, ctx, "phone_agent", map[string]any{
		"goal": "查看京东待收货订单", "app": "com.jingdong.app.mall",
		"skill_intent": skillIntentNavCapture,
		"skill_params": map[string]any{"page_key": "orders_list", "display_mode": "virtual"},
	})
	if isErr || countImageBlocks(blocks) != 1 {
		t.Fatalf("expected 1 image via reused open_readonly_page route, isErr=%v blocks=%v", isErr, blocks)
	}
	out := firstTextJSON(t, blocks)
	metrics, _ := out["skill_metrics"].(map[string]any)
	if metrics["skill_state"] != "enabled" || metrics["skill_id"] != "sk_open_orders" {
		t.Fatalf("expected skill_metrics state=enabled skill_id=sk_open_orders, got %v", metrics)
	}
}

// TestSkill_V185_FiveRealDeviceFixesRegression 覆盖 2026-12-25 真机实测 5 项问题的回归验证：
// 1. 启用技能后不再被新轨迹 merged 降级，且起点页不同不计失败；
// 2. 底栏/订单状态栏同 res_id 兄弟按钮通过脱敏 NavSlot 唯一定位，open_app 后已在目标页直接出图；
// 3. 前缀推荐流/视觉噪声在回到顶层主导航后自动裁剪，纯净主干可沉淀（未重置的视觉坐标仍拦下）；
// 4. 带角标导航入口（如「我买到的 12」）不进 visitedSet，视觉模式推进新页同坐标不误杀；
// 5. click(node_id) 返回 stale_node(not_sent) 时零 LLM 按唯一标签重绑成功，歧义绝不盲点。
func TestSkill_V185_FiveRealDeviceFixesRegression(t *testing.T) {
	// ---- 1. 启用技能保护：同版本已有 enabled 技能时 finalize 返回 already_enabled，绝不调 propose ----
	proposeCalled := 0
	appKeep, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "no LLM", 500)
	}, func(req bridgeRequest) any {
		if req.Action == "skill_propose" {
			proposeCalled++
		}
		return map[string]any{"ok": true}
	})
	enabledLookup := skillLookupResp{
		Available: true, AutoLearn: true, LearnEnabled: true, AutoReplay: true, ReplayEnabled: true,
		GrantEpoch: 3, GlobalEpoch: 2, AppPackage: "com.jingdong.app.mall", AppVersion: "12.0.0", Locale: "zh-CN",
		Skills: []skillRecord{{
			SkillID: "sk_jd_enabled", Revision: 1, State: "enabled", Source: "auto_learn",
			AppPackage: "com.jingdong.app.mall", AppVersion: "12.0.0", DisplayMode: "virtual",
			Locale: "zh-CN", Intent: skillIntentOpenPage, PageKey: "orders_list", Epoch: 1, ShadowMatches: 2,
		}},
	}
	reqOrders := &skillRequest{Intent: skillIntentOpenPage, PageKey: "orders_list", DisplayMode: "virtual", RootRunID: "run-keep-1"}
	obsKeep := newSkillObserver(enabledLookup, reqOrders, "com.jingdong.app.mall", nil)
	sumKeep := obsKeep.finalize(context.Background(), appKeep, rpcCaller{ClientID: "xiaomei"}, 5000, "done", true, 500, 2, nil)
	if proposeCalled != 0 || sumKeep.State != "enabled" || sumKeep.Outcome != "already_enabled" || sumKeep.SkillID != "sk_jd_enabled" {
		t.Fatalf("enabled skill must not be downgraded or re-proposed, got proposeCalled=%d sum=%+v", proposeCalled, sumKeep)
	}

	// ---- 2. 导航控件同 res_id 歧义通过 NavSlot 唯一定位 + open_app 拉回前台已在目标页直接取图 ----
	sharedResTree := "[1] FrameLayout #root [0,0,1080,2340]\n" +
		"[2] TextView \"首页\" #tab_text clickable [0,2180,260,2320]\n" +
		"[3] TextView \"购物车\" #tab_text clickable [520,2180,780,2320]\n" +
		"[4] TextView \"我的\" #tab_text clickable [780,2180,1080,2320]"
	sharedNodes := parseTreeNodes(sharedResTree)
	mineTarget := buildSkillTargetFromNode(sharedNodes[3], sharedNodes)
	if mineTarget.NavSlot != "mine" {
		t.Fatalf("expected NavSlot=mine, got %+v", mineTarget)
	}
	if err := validateSkillTarget(mineTarget); err != nil {
		t.Fatalf("validateSkillTarget failed: %v", err)
	}
	located, ok, amb := locateSkillTarget(sharedNodes, mineTarget)
	if !ok || amb || located.ID != 4 {
		t.Fatalf("expected unique locate ID=4 via NavSlot despite shared res_id, got ok=%v amb=%v id=%d", ok, amb, located.ID)
	}

	// open_app 拉回前台已在订单页时，直接跳过导航循环返回截图（0 次 LLM、0 次多余 click）
	jdOrdersScreen := map[string]any{
		"package": "com.jingdong.app.mall",
		"tree": "[1] FrameLayout #root [0,0,1080,2340]\n" +
			"[2] TextView \"待付款\" #tab clickable [40,200,200,280]\n" +
			"[3] TextView \"待收货\" #tab clickable [240,200,400,280]\n" +
			"[4] TextView \"待评价\" #tab clickable [440,200,600,280]",
	}
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "xiaomei", ClientName: "XiaoMei", Scope: scopeControl})
	var navClickCount int
	var frameNanos int64 = 5000
	appCap, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "LLM must not be called", 500)
	}, func(req bridgeRequest) any {
		switch req.Action {
		case "skill_lookup":
			return map[string]any{
				"available": true, "auto_replay": true, "replay_enabled": true,
				"capture_allowed": true, "capture_pages": []string{"orders_list"},
				"grant_epoch": 5, "global_epoch": 2,
				"app_package": "com.jingdong.app.mall", "app_version": "12.0.0", "locale": "zh-CN",
				"skills": []map[string]any{{
					"skill_id": "sk_jd_nav", "revision": 1, "state": "enabled", "source": "auto_learn",
					"app_package": "com.jingdong.app.mall", "app_version": "12.0.0", "display_mode": "virtual",
					"locale": "zh-CN", "intent": skillIntentOpenPage, "page_key": "orders_list", "epoch": 1,
					"template": map[string]any{
						"schema_version": 1, "intent": skillIntentOpenPage,
						"app_package": "com.jingdong.app.mall", "display_mode": "virtual", "page_key": "orders_list",
						"steps": []map[string]any{
							{"op": "tap_nav", "target": map[string]any{"res_id": "tab_text", "role": "nav_item", "nav_slot": "mine"}},
							{"op": "tap_nav", "target": map[string]any{"res_id": "icon_text", "role": "nav_item", "nav_slot": "orders_receiving"}},
						},
					},
				}},
			}
		case "skill_probe":
			return map[string]any{
				"ok": true, "display_id": 5, "display_mode": "virtual", "virtual_active": true,
				"package": "com.android.launcher", "frame_nanos": frameNanos,
				"screen": map[string]any{"package": "com.android.launcher", "tree": "[1] TextView \"京东\" clickable [10,10,100,100]"},
			}
		case "open_app":
			frameNanos += 100
			return map[string]any{"outcome": outcomeSent, "frame_nanos": frameNanos, "screen": jdOrdersScreen}
		case "click":
			navClickCount++
			return map[string]any{"outcome": outcomeSent, "frame_nanos": frameNanos, "screen": jdOrdersScreen}
		case "screenshot":
			frameNanos += 300
			return map[string]any{"base64": dummyPNGBase64(), "mime_type": "image/jpeg", "frame_nanos": frameNanos, "display_id": 5}
		default:
			return map[string]any{"ok": true, "state": "enabled"}
		}
	})
	blocks, isErr := callToolFull(t, appCap, ctx, "phone_agent", map[string]any{
		"goal": "截取京东订单页", "app": "com.jingdong.app.mall",
		"skill_intent": skillIntentNavCapture,
		"skill_params": map[string]any{"page_key": "orders_list", "display_mode": "virtual"},
	})
	if isErr || countImageBlocks(blocks) != 1 || navClickCount != 0 {
		t.Fatalf("expected direct screenshot after open_app already on orders_list, isErr=%v imgs=%d clicks=%d", isErr, countImageBlocks(blocks), navClickCount)
	}

	// ---- 3. 轨迹前缀去噪：推荐流误点 + 视觉坐标后回到顶层「我的」→「待收货」可裁剪前缀提取干净主干 ----
	obsPrune := newSkillObserver(
		skillLookupResp{Available: true, AutoLearn: true, LearnEnabled: true, AppPackage: "com.jingdong.app.mall", AppVersion: "12.0.0"},
		reqOrders, "com.jingdong.app.mall", nil,
	)
	feedNode := treeNode{ID: 10, Class: "TextView", ResID: "com.jingdong.app.mall:id/feed_card", Text: "热卖推荐商品", Clickable: true}
	mineTab := treeNode{ID: 11, Class: "TextView", ResID: "com.jingdong.app.mall:id/tab_text", Text: "我的", Clickable: true}
	recvBtn := treeNode{ID: 12, Class: "TextView", ResID: "com.jingdong.app.mall:id/icon_text", Text: "待收货 2", Clickable: true}
	obsPrune.observeClick(nil, feedNode, []treeNode{feedNode}, "com.jingdong.app.mall")
	obsPrune.markTainted("vision_coords") // 前缀噪声中的视觉坐标
	obsPrune.observeClick(nil, mineTab, []treeNode{mineTab}, "com.jingdong.app.mall")
	obsPrune.observeClick(nil, recvBtn, []treeNode{recvBtn}, "com.jingdong.app.mall")
	obsPrune.observeScreenAfterStep(jdOrdersScreen)
	tplPrune, okPrune := obsPrune.buildCandidateTemplate(jdOrdersScreen)
	if !okPrune || len(tplPrune.Steps) != 2 || tplPrune.Steps[0].Target.NavSlot != "mine" || tplPrune.Steps[1].Target.NavSlot != "orders_receiving" {
		t.Fatalf("expected pruned 2-step backbone [mine, orders_receiving], ok=%v steps=%+v", okPrune, tplPrune.Steps)
	}
	if obsPrune.prunedSteps < 2 {
		t.Fatalf("expected prunedSteps >= 2, got %d", obsPrune.prunedSteps)
	}
	// 反例：若视觉坐标未经过顶层主导航重置，仍必须拦下绝不入库
	obsDirty := newSkillObserver(
		skillLookupResp{Available: true, AutoLearn: true, LearnEnabled: true, AppPackage: "com.jingdong.app.mall", AppVersion: "12.0.0"},
		reqOrders, "com.jingdong.app.mall", nil,
	)
	obsDirty.observeClick(nil, mineTab, []treeNode{mineTab}, "com.jingdong.app.mall")
	obsDirty.markTainted("vision_coords")
	obsDirty.observeClick(nil, recvBtn, []treeNode{recvBtn}, "com.jingdong.app.mall")
	obsDirty.observeScreenAfterStep(jdOrdersScreen)
	sumDirty := obsDirty.finalize(context.Background(), appKeep, rpcCaller{ClientID: "xiaomei"}, 5000, "done", true, 500, 2, jdOrdersScreen)
	if sumDirty.State != "tainted" || sumDirty.Outcome != "tainted:vision_coords" {
		t.Fatalf("unpruned vision_coords must remain tainted, got %+v", sumDirty)
	}

	// ---- 4. 重复点击防误伤：带数字角标的导航入口不进 visitedSet ----
	for _, navFP := range []string{"我买到的 12", "我买到的(3)", "我买到的 | 5", "待收货 2", "待收货/使用(1)", "我的订单 8"} {
		if !isNavigationalLabel(navFP) {
			t.Fatalf("expected %q to be recognized as navigational label", navFP)
		}
	}
	if isNavigationalLabel("二手佳能相机 ¥2300") {
		t.Fatalf("normal order item must not be treated as navigational label")
	}

	// ---- 5. stale_node 零 LLM 唯一重定位兜底（歧义绝不盲点） ----
	freshNodes := parseTreeNodes("[2001] Button \"一键热车\" #btn_heat clickable [100,400,400,520]\n[2002] TextView \"22℃\" [100,200,200,260]")
	oldHeat := treeNode{ID: 1001, Class: "Button", ResID: "btn_heat", Text: "一键热车", Clickable: true}
	rebound, okRebound := findUniqueReboundNode(freshNodes, oldHeat)
	if !okRebound || rebound.ID != 2001 {
		t.Fatalf("expected unique stale rebound to 2001, got ok=%v node=%+v", okRebound, rebound)
	}
	dupNodes := parseTreeNodes("[2001] Button \"一键热车\" clickable [100,400,400,520]\n[2002] Button \"一键热车\" clickable [100,600,400,720]")
	if _, okDup := findUniqueReboundNode(dupNodes, treeNode{ID: 1001, Class: "Button", Text: "一键热车"}); okDup {
		t.Fatalf("ambiguous duplicate labels must NOT rebound blindly")
	}
}

// TestSkill_V186_AlreadyOnOrdersPageSkipsNavAndCaptures 验证本来就停在京东订单页时：
// 1. 带角标数字的状态栏 + 底部猜你喜欢「加入购物车」仍准确通过 orders_list 核验（纯商详页与首页/个人中心仍拒绝）；
// 2. probe 返回截断/稀疏树时自动只读补拉完整树复核，0 次点击、0 次 LLM 直接跳步出图。
func TestSkill_V186_AlreadyOnOrdersPageSkipsNavAndCaptures(t *testing.T) {
	// 1. 订单页带角标状态栏 + 底部推荐卡片「加入购物车」应通过核验
	jdOrdersWithPromo := map[string]any{
		"package": "com.jingdong.app.mall",
		"tree": "[1] FrameLayout #root [0,0,1080,2340]\n" +
			"[2] TextView \"待付款 1\" [40,200,200,280]\n" +
			"[3] TextView \"待收货(2)\" [240,200,400,280]\n" +
			"[4] TextView \"待评价\" [440,200,600,280]\n" +
			"[5] TextView \"猜你喜欢\" [40,1600,300,1660]\n" +
			"[6] Button \"加入购物车\" clickable [700,1800,1020,1900]",
	}
	if ok, why := verifyTargetPageReached(jdOrdersWithPromo, "com.jingdong.app.mall", "orders_list", nil, false); !ok {
		t.Fatalf("orders page with badge tabs and bottom promo add-to-cart must verify, got why=%s", why)
	}
	// 纯商品详情页绝不能误判为订单页
	productDetail := map[string]any{
		"package": "com.jingdong.app.mall",
		"tree": "[1] FrameLayout #root [0,0,1080,2340]\n" +
			"[2] TextView \"Apple AirPods\" [40,400,800,500]\n" +
			"[3] Button \"加入购物车\" clickable [400,2180,720,2320]\n" +
			"[4] Button \"立即购买\" clickable [740,2180,1060,2320]",
	}
	if ok, why := verifyTargetPageReached(productDetail, "com.jingdong.app.mall", "orders_list", nil, false); ok {
		t.Fatalf("product detail must NOT pass orders_list verification, got why=%s", why)
	}

	// 2. 本来就停在订单页（probe 树稀疏/截断）-> 自动补拉完整树核验 -> 0 click, 0 LLM 直接出图
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "xiaomei", ClientName: "XiaoMei", Scope: scopeControl})
	var clicks int
	var frameNanos int64 = 9000
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "LLM must not be called", 500)
	}, func(req bridgeRequest) any {
		switch req.Action {
		case "skill_lookup":
			return map[string]any{
				"available": true, "auto_replay": true, "replay_enabled": true,
				"capture_allowed": true, "capture_pages": []string{"orders_list"},
				"grant_epoch": 5, "global_epoch": 2,
				"app_package": "com.jingdong.app.mall", "app_version": "12.0.0", "locale": "zh-CN",
				"skills": []map[string]any{{
					"skill_id": "sk_jd_orders", "revision": 1, "state": "enabled", "source": "auto_learn",
					"app_package": "com.jingdong.app.mall", "app_version": "12.0.0", "display_mode": "virtual",
					"locale": "zh-CN", "intent": skillIntentOpenPage, "page_key": "orders_list", "epoch": 1,
					"template": map[string]any{
						"schema_version": 1, "intent": skillIntentOpenPage,
						"app_package": "com.jingdong.app.mall", "display_mode": "virtual", "page_key": "orders_list",
						"steps": []map[string]any{
							{"op": "tap_nav", "target": map[string]any{"role": "nav_item", "nav_slot": "mine"}},
							{"op": "tap_nav", "target": map[string]any{"role": "nav_item", "nav_slot": "orders_receiving"}},
						},
					},
				}},
			}
		case "skill_probe":
			return map[string]any{
				"ok": true, "display_id": 5, "display_mode": "virtual", "virtual_active": true,
				"package": "com.jingdong.app.mall", "frame_nanos": frameNanos,
				"screen": map[string]any{
					"package":    "com.jingdong.app.mall",
					"node_count": 2,
					"tree":       "[1] ImageView \"返回\" clickable [0,80,120,180]\n[2] RecyclerView scrollable [0,200,1080,2340]",
				},
			}
		case "get_tree":
			return map[string]any{"screen": jdOrdersWithPromo}
		case "click":
			clicks++
			return map[string]any{"outcome": outcomeSent}
		case "screenshot":
			frameNanos += 200
			return map[string]any{"base64": dummyPNGBase64(), "mime_type": "image/jpeg", "frame_nanos": frameNanos, "display_id": 5}
		default:
			return map[string]any{"ok": true, "state": "enabled"}
		}
	})
	blocks, isErr := callToolFull(t, app, ctx, "phone_agent", map[string]any{
		"goal": "截取京东订单页", "app": "com.jingdong.app.mall",
		"skill_intent": skillIntentNavCapture,
		"skill_params": map[string]any{"page_key": "orders_list", "display_mode": "virtual"},
	})
	if isErr || countImageBlocks(blocks) != 1 || clicks != 0 {
		t.Fatalf("already-on-orders-page must skip nav and return 1 image directly, isErr=%v imgs=%d clicks=%d blocks=%v", isErr, countImageBlocks(blocks), clicks, blocks)
	}
}
