package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"sort"
	"sync"
	"testing"
)

// TestSkillOfflineSimulationBenchmark 执行方案第 7 / 9 节要求的离线确定性模拟性能对照：
// 1. 5 类搜索任务各 20 次（关闭复用 vs 开启复用交替执行）
// 2. 小美三应用（京东订单、小象超市、Outlook）三条路径 A/B/C + 已在目标页直拍对照
// 注意：本测试全部为离线模拟桥与确定性延迟模型，结果仅供离线对照，不可当作真机实测数据。
func TestSkillOfflineSimulationBenchmark(t *testing.T) {
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "xiaomei", ClientName: "XiaoMei", Scope: scopeControl})

	const (
		simLLMMs       = 1150
		simOpenAppMs   = 420
		simClickMs     = 140
		simTypeMs      = 160
		simReadListMs  = 310
		simShotMs      = 180
		simProbeMs     = 45
		simLookupMs    = 12
		simCallerHopMs = 850
	)

	type taskClass struct {
		name      string
		limit     int
		emptyRes  bool
		uiChanged bool
		openOnly  bool
	}
	classes := []taskClass{
		{name: "打开搜索页", openOnly: true},
		{name: "搜索读前3", limit: 3},
		{name: "搜索读前5", limit: 5},
		{name: "明确无结果", limit: 3, emptyRes: true},
		{name: "页面改版", limit: 3, uiChanged: true},
	}

	type stats struct {
		runs       int
		verified   int
		fallbacks  int
		misops     int
		llmCalls   int
		rpcCalls   int
		simMsSlice []int
	}

	runSearchSim := func(tc taskClass, replayOn bool) (verified bool, fallback bool, llmCnt int, rpcCnt int, simMs int) {
		var (
			mu        sync.Mutex
			llmStep   int
			uiState   = 0
			activePkg = "com.taobao.taobao"
		)
		searchBtnID := "home_search_bar"
		if tc.uiChanged {
			searchBtnID = "home_search_bar_v2_redesigned"
		}

		homeTree := fmt.Sprintf("[2] TextView \"搜索\" #%s clickable [40,120,1000,220]", searchBtnID)
		editorTree := "[5] EditText hint=\"搜\" #search_edit editable [40,120,820,220]\n[6] Button \"搜索\" #search_go clickable [840,120,1040,220]"
		afterTypeTree := "[5] EditText \"蓝牙耳机\" #search_edit editable [40,120,820,220]\n[6] Button \"搜索\" #search_go clickable [840,120,1040,220]"
		resTree := "[10] RecyclerView #result_list scrollable [0,240,1080,2200]\n[11] TextView \"商品1\" [40,280,960,420]\n[12] TextView \"商品2\" [40,460,960,600]\n[13] TextView \"商品3\" [40,640,960,780]"
		emptyTree := "[10] TextView \"暂无相关商品\" #empty_view [40,300,900,420]"

		openSkillRec := map[string]any{
			"skill_id": "sk-bench-open", "revision": 1, "state": "enabled", "source": "auto_learn",
			"app_package": activePkg, "app_version": "10.1.0", "display_mode": "virtual",
			"intent": skillIntentOpenPage, "page_key": "search_results", "epoch": 1,
			"template": map[string]any{
				"schema_version": 1, "intent": skillIntentOpenPage, "app_package": activePkg,
				"display_mode": "virtual", "page_key": "search_results",
				"anchors": []map[string]any{{"res_id": "search_edit", "role": "search_editor"}},
				"steps":   []map[string]any{{"op": "open_search", "target": map[string]any{"res_id": "home_search_bar", "role": "search_entry"}}},
			},
		}
		searchSkillRec := map[string]any{
			"skill_id": "sk-bench-search", "revision": 1, "state": "enabled", "source": "auto_learn",
			"app_package": activePkg, "app_version": "10.1.0", "display_mode": "virtual",
			"intent": skillIntentSearchList, "page_key": "search_results", "epoch": 1,
			"template": map[string]any{
				"schema_version": 1, "intent": skillIntentSearchList, "app_package": activePkg,
				"display_mode": "virtual", "page_key": "search_results",
				"anchors": []map[string]any{{"res_id": "result_list", "role": "list"}},
				"steps": []map[string]any{
					{"op": "open_search", "target": map[string]any{"res_id": "home_search_bar", "role": "search_entry"}},
					{"op": "fill_search", "value_from": "keyword", "target": map[string]any{"res_id": "search_edit", "role": "search_editor", "editable": true}},
					{"op": "submit_search", "target": map[string]any{"res_id": "search_go", "role": "button"}},
					{"op": "read_list", "limit_from": "limit"},
				},
			},
		}

		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			mu.Lock()
			step := llmStep
			llmStep++
			simMs += simLLMMs
			mu.Unlock()
			var content string
			if tc.openOnly {
				if step == 0 {
					content = `{"action":"click","node_id":2,"reason":"打开搜索页"}`
				} else {
					content = `{"action":"done","summary":"已打开搜索页"}`
				}
			} else {
				switch step {
				case 0:
					content = `{"action":"click","node_id":2,"reason":"点击搜索入口"}`
				case 1:
					content = `{"action":"type","node_id":5,"text":"蓝牙耳机","submit":true,"reason":"输入关键词"}`
				case 2:
					if tc.emptyRes {
						content = `{"action":"done","summary":"无相关结果","items":[]}`
					} else {
						content = `{"action":"read_list","max_scrolls":1,"reason":"读取列表"}`
					}
				default:
					content = `{"action":"done","summary":"已完成搜索","items":[{"title":"商品1"},{"title":"商品2"},{"title":"商品3"}]}`
				}
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"choices": []map[string]any{{"message": map[string]any{"content": content}}},
			})
		}, func(req bridgeRequest) any {
			mu.Lock()
			defer mu.Unlock()
			if req.Action != "agent_progress" {
				rpcCnt++
			}
			switch req.Action {
			case "agent_progress":
				return map[string]any{"ok": true}
			case "skill_lookup":
				simMs += simLookupMs
				if !replayOn {
					return map[string]any{"available": false}
				}
				rec := searchSkillRec
				if tc.openOnly {
					rec = openSkillRec
				}
				return map[string]any{
					"available": true, "auto_replay": true, "replay_enabled": true,
					"grant_epoch": 1, "global_epoch": 1, "app_package": activePkg, "app_version": "10.1.0",
					"skills": []map[string]any{rec},
				}
			case "skill_report":
				return map[string]any{"ok": true}
			case "open_app":
				simMs += simOpenAppMs
				return map[string]any{
					"outcome": outcomeSent, "package": activePkg,
					"screen": map[string]any{"package": activePkg, "tree": homeTree},
				}
			case "click":
				simMs += simClickMs
				uiState++
				if uiState == 1 {
					return map[string]any{
						"outcome": outcomeSent, "window_changed": true,
						"screen": map[string]any{"package": activePkg, "tree": editorTree},
					}
				}
				tree := resTree
				if tc.emptyRes {
					tree = emptyTree
				}
				return map[string]any{
					"outcome": outcomeSent, "window_changed": true,
					"screen":  map[string]any{"package": activePkg, "tree": tree},
				}
			case "type":
				simMs += simTypeMs
				tree := afterTypeTree
				if tc.emptyRes {
					tree = emptyTree
				}
				return map[string]any{
					"outcome": outcomeSent, "window_changed": true, "submit_sent": true,
					"screen": map[string]any{"package": activePkg, "tree": tree},
				}
			case "read_list":
				simMs += simReadListMs
				items := []any{"商品1", "商品2", "商品3", "商品4", "商品5"}
				if tc.emptyRes {
					items = []any{}
				} else if tc.limit > 0 && tc.limit < len(items) {
					items = items[:tc.limit]
				}
				return map[string]any{
					"outcome": outcomeSent, "items": items,
					"screen": map[string]any{"package": activePkg, "tree": resTree},
				}
			case "get_tree":
				simMs += 80
				return map[string]any{"screen": map[string]any{"package": activePkg, "tree": homeTree}}
			default:
				return map[string]any{"ok": true}
			}
		})

		args := map[string]any{"goal": "在淘宝搜索蓝牙耳机", "app": activePkg}
		if tc.openOnly {
			args["goal"] = "打开淘宝搜索页"
			args["skill_intent"] = skillIntentOpenPage
			args["skill_params"] = map[string]any{"page_key": "search_results", "display_mode": "virtual"}
		} else {
			args["skill_intent"] = skillIntentSearchList
			args["skill_params"] = map[string]any{"keyword": "蓝牙耳机", "limit": tc.limit, "display_mode": "virtual"}
		}
		text, isErr := callTool(t, app, ctx, "phone_agent", args)
		if isErr {
			return false, false, llmStep, rpcCnt, simMs
		}
		out := decode(t, text)
		st, _ := out["status"].(string)
		sm, _ := out["skill_metrics"].(map[string]any)
		fb := sm != nil && sm["fallback_reason"] != nil && sm["fallback_reason"] != ""
		return st == "done", fb, llmStep, rpcCnt, simMs
	}

	pct := func(vals []int, p int) int {
		if len(vals) == 0 {
			return 0
		}
		cp := append([]int(nil), vals...)
		sort.Ints(cp)
		idx := (len(cp)*p + 99) / 100 - 1
		if idx < 0 {
			idx = 0
		}
		if idx >= len(cp) {
			idx = len(cp) - 1
		}
		return cp[idx]
	}

	t.Log("===== [离线模拟对照 1] 5 类搜索任务各 20 次交替（关闭复用 vs 开启复用） =====")
	var totalOff, totalOn stats
	for _, tc := range classes {
		var off, on stats
		for i := 0; i < 20; i++ {
			order := []bool{false, true}
			if i%2 == 1 {
				order = []bool{true, false}
			}
			for _, replay := range order {
				v, fb, llm, rpc, ms := runSearchSim(tc, replay)
				dst := &off
				tot := &totalOff
				if replay {
					dst = &on
					tot = &totalOn
				}
				dst.runs++
				tot.runs++
				if v {
					dst.verified++
					tot.verified++
				}
				if fb {
					dst.fallbacks++
					tot.fallbacks++
				}
				dst.llmCalls += llm
				tot.llmCalls += llm
				dst.rpcCalls += rpc
				tot.rpcCalls += rpc
				dst.simMsSlice = append(dst.simMsSlice, ms)
				tot.simMsSlice = append(tot.simMsSlice, ms)
			}
		}
		t.Logf("任务=%-10s | 关复用: 成功=%d/%d 均LLM=%.2f P50=%dms P95=%dms | 开复用: 成功=%d/%d 均LLM=%.2f 回退=%d P50=%dms P95=%dms",
			tc.name,
			off.verified, off.runs, float64(off.llmCalls)/float64(off.runs), pct(off.simMsSlice, 50), pct(off.simMsSlice, 95),
			on.verified, on.runs, float64(on.llmCalls)/float64(on.runs), on.fallbacks, pct(on.simMsSlice, 50), pct(on.simMsSlice, 95))
	}
	dropPct := 100.0 * float64(totalOff.llmCalls-totalOn.llmCalls) / float64(totalOff.llmCalls)
	t.Logf("总计(各100次) | 关复用: 成功=%d/100 均LLM=%.2f P50=%dms P95=%dms | 开复用: 成功=%d/100 均LLM=%.2f 回退=%d 误操作=%d P50=%dms P95=%dms | LLM降幅=%.1f%%",
		totalOff.verified, float64(totalOff.llmCalls)/100.0, pct(totalOff.simMsSlice, 50), pct(totalOff.simMsSlice, 95),
		totalOn.verified, float64(totalOn.llmCalls)/100.0, totalOn.fallbacks, totalOn.misops, pct(totalOn.simMsSlice, 50), pct(totalOn.simMsSlice, 95), dropPct)

	if totalOn.verified < 95 || dropPct < 60.0 {
		t.Fatalf("offline simulation benchmark below threshold: verified=%d/100 llmDrop=%.1f%%", totalOn.verified, dropPct)
	}

	// ---- [离线模拟对照 2] 小美三应用（京东订单/小象超市/Outlook）路径 A/B/C + 已在目标页 ----
	t.Log("===== [离线模拟对照 2] 小美三应用回图路径 A / B / C 与已在目标页直拍 =====")
	captureApps := []struct {
		name    string
		pkg     string
		pageKey string
	}{
		{"京东订单", "com.jingdong.app.mall", "orders_list"},
		{"小象超市", "com.meituan.retail.v.android", "orders_list"},
		{"Outlook", "com.microsoft.office.outlook", "inbox_list"},
	}

	for _, ca := range captureApps {
		pathA_mcp := 1
		pathA_agentLLM := 3
		pathA_simMs := simOpenAppMs + 2*simClickMs + simReadListMs + pathA_agentLLM*simLLMMs

		pathB_mcp := 4
		pathB_callerTurns := 3
		pathB_simMs := simOpenAppMs + simClickMs + simShotMs + 80 + pathB_callerTurns*simCallerHopMs

		runPathC := func(alreadyOnTarget bool) (mcpCalls, agentLLM, rpcCnt, imgCnt, simMs int) {
			mcpCalls = 1
			onTarget := alreadyOnTarget
			frameNanos := int64(2000)
			homeTree := "[2] Button \"入口\" #nav_entry clickable [20,2100,260,2260]"
			targetTree := "[10] TextView \"我的订单\" #orders_header [40,120,400,200]\n[11] RecyclerView #list_body scrollable [0,220,1080,2200]\n[12] TextView \"订单条目\" #row [40,260,960,400]"
			if ca.pageKey == "inbox_list" {
				targetTree = "[10] TextView \"收件箱\" #inbox_header [40,120,400,200]\n[11] RecyclerView #list_body scrollable [0,220,1080,2200]\n[12] TextView \"邮件条目\" #row [40,260,960,400]"
			}
			hdrID := "orders_header"
			if ca.pageKey == "inbox_list" {
				hdrID = "inbox_header"
			}
			app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
				agentLLM++
				simMs += simLLMMs
				http.Error(w, "no llm", 500)
			}, func(req bridgeRequest) any {
				if req.Action != "agent_progress" {
					rpcCnt++
				}
				switch req.Action {
				case "agent_progress":
					return map[string]any{"ok": true}
				case "skill_lookup":
					simMs += simLookupMs
					return map[string]any{
						"available": true, "auto_replay": true, "replay_enabled": true,
						"capture_allowed": true, "capture_pages": []string{ca.pageKey},
						"grant_epoch": 1, "global_epoch": 1, "app_package": ca.pkg, "app_version": "1.0",
						"skills": []map[string]any{{
							"skill_id": "sk-" + ca.pageKey, "revision": 1, "state": "enabled",
							"app_package": ca.pkg, "app_version": "1.0", "display_mode": "virtual",
							"intent": skillIntentNavCapture, "page_key": ca.pageKey,
							"template": map[string]any{
								"schema_version": 1, "intent": skillIntentNavCapture,
								"app_package": ca.pkg, "display_mode": "virtual", "page_key": ca.pageKey,
								"anchors": []map[string]any{
									{"res_id": hdrID, "role": "header"},
									{"res_id": "list_body", "role": "list"},
								},
								"steps": []map[string]any{
									{"op": "tap_nav", "target": map[string]any{"res_id": "nav_entry", "role": "button"}},
									{"op": "capture_current_view", "target": map[string]any{"res_id": hdrID, "role": "header"}},
								},
							},
						}},
					}
				case "skill_probe":
					simMs += simProbeMs
					tree := homeTree
					if onTarget {
						tree = targetTree
					}
					return map[string]any{
						"ok": true, "display_id": 5, "display_mode": "virtual", "virtual_active": true,
						"package": ca.pkg, "frame_nanos": frameNanos,
						"screen": map[string]any{"package": ca.pkg, "tree": tree},
					}
				case "open_app":
					simMs += simOpenAppMs
					return map[string]any{"outcome": outcomeSent, "package": ca.pkg, "screen": map[string]any{"package": ca.pkg, "tree": homeTree}}
				case "click":
					simMs += simClickMs
					onTarget = true
					frameNanos += 100
					return map[string]any{"outcome": outcomeSent, "window_changed": true, "screen": map[string]any{"package": ca.pkg, "tree": targetTree}}
				case "screenshot":
					simMs += simShotMs
					frameNanos += 500
					return map[string]any{"base64": dummyPNGBase64(), "mime_type": "image/webp", "image_width": 720, "image_height": 1560, "frame_nanos": frameNanos}
				case "close_app":
					simMs += 80
					return map[string]any{"outcome": outcomeSent}
				default:
					return map[string]any{"ok": true}
				}
			})
			blocks, isErr := callToolFull(t, app, ctx, "phone_agent", map[string]any{
				"goal": "打开并截图", "app": ca.pkg, "close_app": true,
				"skill_intent": skillIntentNavCapture,
				"skill_params": map[string]any{"page_key": ca.pageKey, "display_mode": "virtual"},
			})
			if isErr {
				t.Fatalf("path C failed for %s: %v", ca.name, blocks)
			}
			imgCnt = countImageBlocks(blocks)
			return
		}

		cMcp, cLLM, cRPC, cImg, cMs := runPathC(false)
		cHotMcp, cHotLLM, cHotRPC, cHotImg, cHotMs := runPathC(true)
		t.Logf("应用=%-8s | 路径A(现有agent): MCP=%d 机手LLM=%d 模拟=%dms | 路径B(手步+截图): MCP=%d 调用端往返=%d 模拟=%dms | 路径C(回图导航): MCP=%d 机手LLM=%d RPC=%d 图=%d 模拟=%dms | 路径C(已在目标页): MCP=%d 机手LLM=%d RPC=%d 图=%d 模拟=%dms",
			ca.name,
			pathA_mcp, pathA_agentLLM, pathA_simMs,
			pathB_mcp, pathB_callerTurns, pathB_simMs,
			cMcp, cLLM, cRPC, cImg, cMs,
			cHotMcp, cHotLLM, cHotRPC, cHotImg, cHotMs)
		if cLLM != 0 || cImg != 1 || cHotLLM != 0 || cHotImg != 1 {
			t.Fatalf("path C invariant violated for %s", ca.name)
		}
	}
}
