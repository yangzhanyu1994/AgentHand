package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"testing"
)

// TestTargetBindingBlocksSimilarWrongItem 验收 1：羊排 500g ¥39.9 vs 西鲜记羊排 1kg ¥139，相似商品严禁误加。
func TestTargetBindingBlocksSimilarWrongItem(t *testing.T) {
	screenTree := strings.Join([]string{
		`[10] LinearLayout "商品卡片1" [0,200,1080,500]`,
		`[11] TextView "西鲜记羊排 1kg 明日达" [220,230,900,300]`,
		`[12] TextView "¥139" [220,380,400,440]`,
		`[13] ImageView "+" click [940,380,1020,460]`,
		`[20] LinearLayout "商品卡片2" [0,540,1080,840]`,
		`[21] TextView "鲜切羊排块 500g" [220,570,900,640]`,
		`[22] TextView "¥39.9" [220,720,400,780]`,
		`[23] ImageView "+" click [940,720,1020,800]`,
	}, "\n")

	var (
		mu          sync.Mutex
		llmStep     int
		clickedIDs  []int
		prompts     []string
	)
	replies := []string{
		// 模型错误选中了 1kg ¥139 卡片的按钮 node_id=13 -> 必须被目标绑定本地硬拦截！
		`{"action":"add_to_cart","node_id":13,"target":"鲜切羊排块","spec":"500g","price":"39.9","quantity":1}`,
		// 被拦截后模型改选正确的 500g ¥39.9 卡片按钮 node_id=23
		`{"action":"add_to_cart","node_id":23,"target":"鲜切羊排块","spec":"500g","price":"39.9","quantity":1}`,
		// 进入购物车核验
		`{"action":"verify_items","reason":"核验购物车明细"}`,
		`{"action":"done","summary":"已核验鲜切羊排块500g ¥39.9 x1"}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []agentMessage `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		mu.Lock()
		if len(body.Messages) > 1 {
			prompts = append(prompts, body.Messages[1].Content)
		}
		idx := llmStep
		llmStep++
		mu.Unlock()
		if idx >= len(replies) {
			idx = len(replies) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": replies[idx]}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.shop.app", "node_count": 12, "tree": screenTree}}
		case "click":
			nid, _ := req.Params["node_id"].(float64)
			clickedIDs = append(clickedIDs, int(nid))
			cartTree := strings.Join([]string{
				`[30] LinearLayout "购物车条目" [0,200,1080,460]`,
				`[31] TextView "鲜切羊排块 500g" [200,230,800,300]`,
				`[32] TextView "¥39.9" [200,360,360,420]`,
				`[33] TextView "1" [880,360,940,420]`,
			}, "\n")
			return map[string]any{"outcome": outcomeSent, "window_changed": false, "screen": map[string]any{"package": "com.shop.app", "node_count": 12, "tree": cartTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "加购鲜切羊排块500g ¥39.9",
		"tasks": []any{
			map[string]any{"name": "鲜切羊排块", "spec": "500g", "price": "39.9", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" {
		t.Fatalf("expected status=done, got %+v", out)
	}
	// 严禁点到错误的 node 13（1kg ¥139），只能点到正确的 node 23（500g ¥39.9）
	if len(clickedIDs) != 1 || clickedIDs[0] != 23 {
		t.Fatalf("expected only node 23 clicked, got %v", clickedIDs)
	}
	var sawBindingReject bool
	for _, p := range prompts {
		if strings.Contains(p, "目标绑定失败") {
			sawBindingReject = true
			break
		}
	}
	if !sawBindingReject {
		t.Error("expected target binding rejection feedback in prompt")
	}
}

// TestIdempotencyLedgerPreventsDuplicateAdd 验收 2：油麦菜目标 1 份，重复调用 add_to_cart 被幂等账本硬拦截。
func TestIdempotencyLedgerPreventsDuplicateAdd(t *testing.T) {
	screenTree := strings.Join([]string{
		`[10] LinearLayout "油麦菜卡片" [0,200,1080,480]`,
		`[11] TextView "油麦菜 300g" [200,230,800,300]`,
		`[12] TextView "¥4.9" [200,360,360,420]`,
		`[13] ImageView "+" click [940,360,1020,440]`,
	}, "\n")
	cartTree := strings.Join([]string{
		`[30] LinearLayout "购物车油麦菜" [0,200,1080,460]`,
		`[31] TextView "油麦菜 300g" [200,230,800,300]`,
		`[32] TextView "¥4.9" [200,360,360,420]`,
		`[33] TextView "1" [880,360,940,420]`,
	}, "\n")

	var (
		mu         sync.Mutex
		llmStep    int
		clickCount int
	)
	replies := []string{
		`{"action":"add_to_cart","target":"油麦菜","spec":"300g","price":"4.9","quantity":1}`,
		// 模型试图重复加购油麦菜 -> 必须被幂等账本硬拦截，绝不发第二次 click
		`{"action":"add_to_cart","target":"油麦菜","spec":"300g","price":"4.9","quantity":1}`,
		`{"action":"verify_items"}`,
		`{"action":"done","summary":"油麦菜 1 份已核验"}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmStep
		llmStep++
		mu.Unlock()
		if i >= len(replies) {
			i = len(replies) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": screenTree}}
		case "click":
			clickCount++
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": cartTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "加购1份油麦菜"})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if clickCount != 1 {
		t.Fatalf("expected exactly 1 add_to_cart click due to idempotency ledger, got %d", clickCount)
	}
}

// TestDeleteItemSelectsSmallestExactButtonAndVerifiesGone 验收 3：删除误加商品仅点面积最小精确「删除」按钮，不误点大卡片，并核验消失。
func TestDeleteItemSelectsSmallestExactButtonAndVerifiesGone(t *testing.T) {
	beforeTree := strings.Join([]string{
		// 整行大卡片可点击且含「删除」文案（以前容易误点这里跳进详情页！）
		`[50] LinearLayout "西鲜记羊排 1kg ¥139 | 删除" click [0,200,1080,500]`,
		`[51] TextView "西鲜记羊排 1kg" [200,230,800,300]`,
		`[52] TextView "¥139" [200,380,380,440]`,
		// 真正的精确小删除按钮
		`[53] TextView "删除" click [920,380,1040,450]`,
		`[60] LinearLayout "鲜切羊排块 500g" [0,540,1080,820]`,
		`[61] TextView "鲜切羊排块 500g ¥39.9" [200,570,800,640]`,
	}, "\n")
	afterTree := strings.Join([]string{
		`[60] LinearLayout "鲜切羊排块 500g" [0,200,1080,480]`,
		`[61] TextView "鲜切羊排块 500g ¥39.9" [200,230,800,300]`,
	}, "\n")

	var (
		mu        sync.Mutex
		clickedID int
		llmStep   int
	)
	replies := []string{
		`{"action":"delete_item","target":"西鲜记羊排","spec":"1kg","price":"139"}`,
		`{"action":"done","summary":"已删除误加的西鲜记羊排1kg"}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmStep
		llmStep++
		mu.Unlock()
		if i >= len(replies) {
			i = len(replies) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": beforeTree}}
		case "click":
			nid, _ := req.Params["node_id"].(float64)
			clickedID = int(nid)
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": afterTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "删除误加的西鲜记羊排1kg"})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if clickedID != 53 {
		t.Fatalf("expected smallest exact delete button node 53, got %d", clickedID)
	}
	if !strings.Contains(text, `"rolled_back"`) {
		t.Fatalf("expected ledger rolled_back status, got %s", text)
	}
}

// TestDoneGateBlocksUnverifiedWriteAndSupportsRollback 验收 4：未核验禁止自报 done，核验发现数量为 2 后自动 set_quantity 回滚到 1 再通过。
func TestDoneGateBlocksUnverifiedWriteAndSupportsRollback(t *testing.T) {
	searchTree := strings.Join([]string{
		`[10] LinearLayout "油麦菜卡片" [0,200,1080,480]`,
		`[11] TextView "油麦菜 300g" [200,230,800,300]`,
		`[12] TextView "¥4.9" [200,360,360,420]`,
		`[13] ImageView "+" click [940,360,1020,440]`,
	}, "\n")
	cartQty2 := strings.Join([]string{
		`[40] LinearLayout "购物车油麦菜" [0,200,1080,480]`,
		`[41] TextView "油麦菜 300g" [200,230,800,300]`,
		`[42] TextView "¥4.9" [200,360,360,420]`,
		`[43] TextView "-" click [800,360,860,420]`,
		`[44] TextView "2" [870,360,920,420]`,
		`[45] TextView "+" click [930,360,990,420]`,
	}, "\n")
	cartQty1 := strings.Join([]string{
		`[40] LinearLayout "购物车油麦菜" [0,200,1080,480]`,
		`[41] TextView "油麦菜 300g" [200,230,800,300]`,
		`[42] TextView "¥4.9" [200,360,360,420]`,
		`[43] TextView "-" click [800,360,860,420]`,
		`[44] TextView "1" [870,360,920,420]`,
		`[45] TextView "+" click [930,360,990,420]`,
	}, "\n")

	var (
		mu          sync.Mutex
		llmStep     int
		prompts     []string
		minusClicks int
	)
	replies := []string{
		`{"action":"add_to_cart","target":"油麦菜","spec":"300g","price":"4.9","quantity":1}`,
		// 未进购物车核验直接自报 done -> 必须被 Done Gate 拦住！
		`{"action":"done","summary":"加好了"}`,
		// 去核验 -> 发现实际数量为 2，触发 mismatch 提醒
		`{"action":"verify_items"}`,
		// 执行 set_quantity 回滚到 1
		`{"action":"set_quantity","target":"油麦菜","spec":"300g","price":"4.9","quantity":1}`,
		// 再次 verify_items 确认 1 份
		`{"action":"verify_items"}`,
		// 现已核验通过，放行 done
		`{"action":"done","summary":"油麦菜300g ¥4.9 x1 已核验"}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []agentMessage `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		mu.Lock()
		if len(body.Messages) > 1 {
			prompts = append(prompts, body.Messages[1].Content)
		}
		i := llmStep
		llmStep++
		mu.Unlock()
		if i >= len(replies) {
			i = len(replies) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": searchTree}}
		case "click":
			nid, _ := req.Params["node_id"].(float64)
			if int(nid) == 43 {
				minusClicks++
				return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": cartQty1}}
			}
			// 模拟加购后实际购物车里变成了 2 份
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": cartQty2}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "加购油麦菜1份",
		"tasks": []any{
			map[string]any{"name": "油麦菜", "spec": "300g", "price": "4.9", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" {
		t.Fatalf("expected final status=done, got %+v", out)
	}
	if minusClicks != 1 {
		t.Fatalf("expected 1 minus click to roll back quantity 2->1, got %d", minusClicks)
	}
	var sawDoneGate, sawMismatch bool
	for _, p := range prompts {
		if strings.Contains(p, "禁止自报 done") {
			sawDoneGate = true
		}
		if strings.Contains(p, "数量不符") {
			sawMismatch = true
		}
	}
	if !sawDoneGate || !sawMismatch {
		t.Fatalf("expected doneGate=%v and mismatch=%v", sawDoneGate, sawMismatch)
	}
}

// TestSearchMacroAndResumeContinuation 验收 5：search 宏 1 步完成搜索 + 步数耗尽后通过 resume_id 断点续跑不重开不重搜。
func TestSearchMacroAndResumeContinuation(t *testing.T) {
	homeTree := `[1] TextView "搜索想买的商品" click [40,120,900,210]`
	searchEditTree := `[2] EditText "" edit [40,120,820,210]` + "\n" + `[3] TextView "搜索" click [840,120,1020,210]`
	item1Tree := strings.Join([]string{
		`[10] LinearLayout "食材1" [0,260,1080,520]`,
		`[11] TextView "鸡蛋 10枚" [200,280,800,340]`,
		`[12] TextView "¥12.9" [200,400,360,460]`,
		`[13] ImageView "+" click [940,400,1020,480]`,
		`[2] EditText "鸡蛋" edit [40,120,820,210]`,
	}, "\n")
	item2Tree := strings.Join([]string{
		`[20] LinearLayout "食材2" [0,260,1080,520]`,
		`[21] TextView "番茄 500g" [200,280,800,340]`,
		`[22] TextView "¥6.9" [200,400,360,460]`,
		`[23] ImageView "+" click [940,400,1020,480]`,
	}, "\n")
	cartAllTree := strings.Join([]string{
		`[30] LinearLayout "鸡蛋" [0,200,1080,440]`,
		`[31] TextView "鸡蛋 10枚 ¥12.9" [200,220,800,290]`,
		`[32] TextView "1" [880,350,940,410]`,
		`[40] LinearLayout "番茄" [0,460,1080,700]`,
		`[41] TextView "番茄 500g ¥6.9" [200,480,800,550]`,
		`[42] TextView "1" [880,610,940,670]`,
	}, "\n")

	var (
		mu          sync.Mutex
		llmStep     int
		openAppCnt  int
		closeAppCnt int
		curTree     = homeTree
	)
	replies := []string{
		// 第 1 轮（max_steps=2）：1 步 search 宏 + 1 步 add_to_cart 鸡蛋 -> 步数耗尽返回 resume_id（保持应用打开）
		`{"action":"search","query":"鸡蛋"}`,
		`{"action":"add_to_cart","target":"鸡蛋","spec":"10枚","price":"12.9","quantity":1}`,
		// 第 2 轮（resume_id 续跑）：1 步 search 番茄 + 1 步 add_to_cart 番茄 + 1 步 verify_items + done
		`{"action":"search","query":"番茄"}`,
		`{"action":"add_to_cart","target":"番茄","spec":"500g","price":"6.9","quantity":1}`,
		`{"action":"verify_items"}`,
		`{"action":"done","summary":"鸡蛋和番茄全部核验通过"}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmStep
		llmStep++
		mu.Unlock()
		if i >= len(replies) {
			i = len(replies) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "open_app":
			openAppCnt++
			curTree = homeTree
			return map[string]any{"outcome": outcomeSent, "package": "com.shop.app", "screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": curTree}}
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": curTree}}
		case "click":
			nid, _ := req.Params["node_id"].(float64)
			switch int(nid) {
			case 1:
				curTree = searchEditTree
			case 3:
				curTree = item1Tree
			case 13:
				curTree = item1Tree
			case 23:
				curTree = cartAllTree
			}
			return map[string]any{"outcome": outcomeSent, "window_changed": true, "screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": curTree}}
		case "type":
			q, _ := req.Params["text"].(string)
			if q == "鸡蛋" {
				// 模拟 IME submit 未跳转，验证 search 宏自动补点 node 3「搜索」按钮
				return map[string]any{"outcome": outcomeSent, "window_changed": false, "submit_sent": false, "screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": searchEditTree}}
			}
			curTree = item2Tree
			return map[string]any{"outcome": outcomeSent, "window_changed": true, "submit_sent": true, "screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": curTree}}
		case "close_app":
			closeAppCnt++
			return map[string]any{"outcome": outcomeSent, "closed": []string{"com.shop.app"}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	// 第 1 轮：仅给 2 步，完成后应保留 App 并返回 resume_id
	t1, isErr1 := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":      "加购鸡蛋和番茄",
		"app":       "买菜",
		"max_steps": 2,
		"close_app": true,
		"tasks": []any{
			map[string]any{"name": "鸡蛋", "spec": "10枚", "price": "12.9", "quantity": 1},
			map[string]any{"name": "番茄", "spec": "500g", "price": "6.9", "quantity": 1},
		},
	})
	if isErr1 {
		t.Fatalf("round 1 failed: %s", t1)
	}
	var out1 map[string]any
	if err := json.Unmarshal([]byte(t1), &out1); err != nil {
		t.Fatalf("unmarshal r1: %v", err)
	}
	if out1["status"] != "max_steps" {
		t.Fatalf("expected round 1 status=max_steps, got %+v", out1)
	}
	resumeID, _ := out1["resume_id"].(string)
	if resumeID == "" {
		t.Fatalf("expected non-empty resume_id on max_steps: %+v", out1)
	}
	if closeAppCnt != 0 {
		t.Fatalf("must not close app on resumable max_steps exit, got closeAppCnt=%d", closeAppCnt)
	}

	// 第 2 轮：带 resume_id 接续，不应重复 open_app，最终 2 件全 verified 并自动 close_app
	t2, isErr2 := callTool(t, app, ctx, "phone_agent", map[string]any{
		"resume_id": resumeID,
		"max_steps": 5,
		"close_app": true,
	})
	if isErr2 {
		t.Fatalf("round 2 failed: %s", t2)
	}
	var out2 map[string]any
	if err := json.Unmarshal([]byte(t2), &out2); err != nil {
		t.Fatalf("unmarshal r2: %v", err)
	}
	if out2["status"] != "done" {
		t.Fatalf("expected round 2 status=done, got %+v", out2)
	}
	if openAppCnt != 1 {
		t.Fatalf("resume must not reopen app; openAppCnt=%d", openAppCnt)
	}
	if closeAppCnt != 1 {
		t.Fatalf("expected close_app once on final done, got %d", closeAppCnt)
	}
}

// TestCartSubtotalPriceAndMergedQuantityVerification 复现盒马 3 款水饺购物车（插字标题 + 小计 ¥39.8 + 合并行 "- | 2 | +"），核验检出 2!=1 后自动 set_quantity 减回 1。
func TestCartSubtotalPriceAndMergedQuantityVerification(t *testing.T) {
	cart2 := strings.Join([]string{
		`[10] LinearLayout "盒马工坊 白菜鲜猪肉水饺 1kg | ¥39.8 | - | 2 | +" [0,200,1080,460]`,
		`[11] TextView "-" click [800,360,860,420]`,
		`[12] TextView "+" click [930,360,990,420]`,
		`[20] LinearLayout "盒马 荠菜鲜肉水饺 1kg | ¥39.8 | - | 2 | +" [0,500,1080,760]`,
		`[21] TextView "-" click [800,660,860,720]`,
		`[22] TextView "+" click [930,660,990,720]`,
	}, "\n")
	cart1AfterFirst := strings.Join([]string{
		`[10] LinearLayout "盒马工坊 白菜鲜猪肉水饺 1kg | ¥19.9 | - | 1 | +" [0,200,1080,460]`,
		`[11] TextView "-" click [800,360,860,420]`,
		`[20] LinearLayout "盒马 荠菜鲜肉水饺 1kg | ¥39.8 | - | 2 | +" [0,500,1080,760]`,
		`[21] TextView "-" click [800,660,860,720]`,
	}, "\n")
	cartAll1 := strings.Join([]string{
		`[10] LinearLayout "盒马工坊 白菜鲜猪肉水饺 1kg | ¥19.9 | - | 1 | +" [0,200,1080,460]`,
		`[20] LinearLayout "盒马 荠菜鲜肉水饺 1kg | ¥19.9 | - | 1 | +" [0,500,1080,760]`,
	}, "\n")

	var (
		mu      sync.Mutex
		llmStep int
		curTree = cart2
		clicks  []int
	)
	replies := []string{
		`{"action":"verify_items"}`,
		`{"action":"set_quantity","target":"白菜猪肉水饺","spec":"1kg","price":"19.9","quantity":1}`,
		`{"action":"set_quantity","target":"荠菜猪肉水饺","spec":"1kg","price":"19.9","quantity":1}`,
		`{"action":"verify_items"}`,
		`{"action":"done","summary":"两款水饺均已调整为1袋并核验"}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmStep
		llmStep++
		mu.Unlock()
		if i >= len(replies) {
			i = len(replies) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.wudaokou.hippo", "node_count": 10, "tree": curTree}}
		case "click":
			nid, _ := req.Params["node_id"].(float64)
			clicks = append(clicks, int(nid))
			if int(nid) == 11 {
				curTree = cart1AfterFirst
			} else if int(nid) == 21 {
				curTree = cartAll1
			}
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.wudaokou.hippo", "node_count": 10, "tree": curTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "核对购物车并将两款水饺调整为各1袋",
		"tasks": []any{
			map[string]any{"name": "白菜猪肉水饺", "spec": "1kg", "price": "19.9", "quantity": 1},
			map[string]any{"name": "荠菜猪肉水饺", "spec": "1kg", "price": "19.9", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" {
		t.Fatalf("expected status=done, got %+v", out)
	}
	if len(clicks) != 2 || clicks[0] != 11 || clicks[1] != 21 {
		t.Fatalf("expected minus clicks [11, 21], got %v", clicks)
	}
	if nameMatchesText(normalizeMatchText("盒马工坊 白菜鲜猪肉水饺 1kg ¥39.8"), "荠菜猪肉水饺") {
		t.Fatalf("荠菜猪肉水饺 must not match 白菜鲜猪肉水饺")
	}
}

// TestPlainClickAddToCartEnforcesIdempotencyLedger 复现模型绕过 add_to_cart 宏直接用普通 click 点加购按钮 2 次 -> 第 2 次必须被幂等账本拦住。
func TestPlainClickAddToCartEnforcesIdempotencyLedger(t *testing.T) {
	searchTree := strings.Join([]string{
		`[10] LinearLayout "水饺卡片" [0,200,1080,480]`,
		`[11] TextView "白菜猪肉水饺 1kg" [200,230,800,300]`,
		`[12] TextView "¥19.9" [200,360,360,420]`,
		`[13] ImageView "+" click [940,360,1020,440]`,
		`[19] TextView "购物车" click [900,2100,1060,2240]`,
	}, "\n")
	cartTree := strings.Join([]string{
		`[30] LinearLayout "购物车水饺" [0,200,1080,460]`,
		`[31] TextView "白菜猪肉水饺 1kg" [200,230,800,300]`,
		`[32] TextView "¥19.9" [200,360,360,420]`,
		`[33] TextView "1" [880,360,940,420]`,
	}, "\n")

	var (
		mu            sync.Mutex
		llmStep       int
		addClickCount int
		inCart        bool
	)
	replies := []string{
		`{"action":"click","node_id":13,"reason":"加购水饺"}`,
		// 仍在搜索页，试图用普通 click 再次点加购 -> 必须被幂等账本硬拦截！
		`{"action":"click","node_id":13,"reason":"再点一次加购"}`,
		`{"action":"click","node_id":19,"reason":"去购物车核对"}`,
		`{"action":"verify_items"}`,
		`{"action":"done","summary":"白菜猪肉水饺1袋已核验"}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmStep
		llmStep++
		mu.Unlock()
		if i >= len(replies) {
			i = len(replies) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		cur := searchTree
		if inCart {
			cur = cartTree
		}
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.wudaokou.hippo", "node_count": 10, "tree": cur}}
		case "click":
			nid, _ := req.Params["node_id"].(float64)
			if int(nid) == 13 {
				addClickCount++
			} else if int(nid) == 19 {
				inCart = true
				cur = cartTree
			}
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.wudaokou.hippo", "node_count": 10, "tree": cur}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "加购白菜猪肉水饺1袋",
		"tasks": []any{
			map[string]any{"name": "白菜猪肉水饺", "spec": "1kg", "price": "19.9", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" {
		t.Fatalf("expected status=done, got %+v", out)
	}
	if addClickCount != 1 {
		t.Fatalf("plain click add-to-cart must be blocked on 2nd attempt, got %d clicks", addClickCount)
	}
}

// TestStalledReportsBlockedEventsReason 验证连续校验受阻时返回 blocked_events 与可读原因（绝不黑盒）。
func TestStalledReportsBlockedEventsReason(t *testing.T) {
	emptyTree := `[1] TextView "空白首页" [0,100,1080,300]`
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": `{"action":"set_quantity","target":"不存在的水饺","quantity":1}`}}},
		})
	}, func(req bridgeRequest) any {
		return map[string]any{"screen": map[string]any{"package": "com.shop.app", "node_count": 10, "tree": emptyTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "改数量"})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "stalled" {
		t.Fatalf("expected status=stalled, got %+v", out)
	}
	if evs, _ := out["blocked_events"].([]any); len(evs) != 3 {
		t.Fatalf("expected 3 blocked_events for diagnostics, got %+v", out["blocked_events"])
	}
	if sum, _ := out["summary"].(string); !strings.Contains(sum, "不存在的水饺") {
		t.Fatalf("expected concrete block reason in summary, got %q", sum)
	}
	if defaultAgentTimeoutMs >= 60000 {
		t.Fatalf("defaultAgentTimeoutMs=%d must stay below 60s MCP client timeout", defaultAgentTimeoutMs)
	}
}
