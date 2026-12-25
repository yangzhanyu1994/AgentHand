package main

import (
	"context"
	"encoding/json"
	"fmt"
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
			if s, ok := body.Messages[1].Content.(string); ok {
				prompts = append(prompts, s)
			}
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
			if s, ok := body.Messages[1].Content.(string); ok {
				prompts = append(prompts, s)
			}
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

// TestVerifyItemsRejectsPromoUpsellFakeEvidenceAndUnquantifiedCards 复现盒马换购区假证据与数量=2却误报 verified。
func TestVerifyItemsRejectsPromoUpsellFakeEvidenceAndUnquantifiedCards(t *testing.T) {
	// 换购区大段拼装文案：包含所有水饺的散字和 ¥19.9，但绝不是水饺商品
	promoOnlyTree := strings.Join([]string{
		`[1] LinearLayout "超值换购" [0,200,1080,620]`,
		`[2] TextView "￥7.9 | /瓶 | ￥9.9 | 加购，按钮 | ￥19.9 | /支 | 白兰地 | 菜籽油 | 荠菜花 | 玉米油 | 猪肉脯 | 苏打水 | 煎饺" [20,220,1060,600]`,
	}, "\n")
	tasks := []*agentTaskItem{
		{ID: "t1", VerifyMode: "cart", Status: "acted", Constraint: targetConstraint{Name: "白菜猪肉水饺", Spec: "1kg", Price: "19.9", Quantity: 1}},
		{ID: "t2", VerifyMode: "cart", Status: "acted", Constraint: targetConstraint{Name: "荠菜猪肉水饺", Spec: "1kg", Price: "19.9", Quantity: 1}},
		{ID: "t3", VerifyMode: "cart", Status: "acted", Constraint: targetConstraint{Name: "玉米猪肉水饺", Spec: "1kg", Price: "19.9", Quantity: 1}},
	}
	promoCollected := []any{
		map[string]any{"text": "￥7.9 | /瓶 | ￥9.9 | 加购，按钮 | ￥19.9 | /支 | 白兰地 | 菜籽油 | 荠菜花 | 玉米油 | 猪肉脯 | 苏打水 | 煎饺"},
	}
	v, miss, mis := verifyItemsAgainstScreen(parseTreeNodes(promoOnlyTree), promoCollected, tasks, map[string]*ledgerEntry{})
	if len(v) != 0 {
		t.Fatalf("promo upsell banner must NEVER verify dumpling tasks, got verified=%v", v)
	}
	if len(miss) != 3 || len(mis) != 0 {
		t.Fatalf("expected all 3 tasks missing on promo screen, got miss=%v mis=%v", miss, mis)
	}

	// 真实购物车：白菜实际为 2 袋，荠菜/玉米为 1 袋，底部同时带换购区 -> 白菜必须报 mismatch，荠菜/玉米真实通过且 evidence 不含换购文字
	realCartTree := strings.Join([]string{
		`[10] LinearLayout "卡片1" [0,200,1080,460]`,
		`[11] TextView "白菜鲜猪肉水饺 1kg" [200,220,800,280]`,
		`[12] TextView "¥39.8" [200,340,360,400]`,
		`[13] TextView "2" [880,340,940,400]`,
		`[20] LinearLayout "卡片2" [0,480,1080,740]`,
		`[21] TextView "荠菜鲜猪肉水饺 1kg" [200,500,800,560]`,
		`[22] TextView "¥19.9" [200,620,360,680]`,
		`[23] TextView "1" [880,620,940,680]`,
		`[30] LinearLayout "卡片3" [0,760,1080,1020]`,
		`[31] TextView "玉米鲜猪肉水饺 1kg" [200,780,800,840]`,
		`[32] TextView "¥19.9" [200,900,360,960]`,
		`[33] TextView "1" [880,900,940,960]`,
		`[40] LinearLayout "超值换购" [0,1060,1080,1400]`,
		`[41] TextView "￥7.9 | /瓶 | ￥19.9 | 加购，按钮" [20,1080,1060,1380]`,
	}, "\n")
	v2, miss2, mis2 := verifyItemsAgainstScreen(parseTreeNodes(realCartTree), nil, tasks, map[string]*ledgerEntry{})
	if len(v2) != 2 || len(mis2) != 1 || len(miss2) != 0 {
		t.Fatalf("expected 2 verified and 1 mismatch (qty=2), got v=%v miss=%v mis=%v", v2, miss2, mis2)
	}
	if !strings.Contains(mis2[0], "白菜猪肉水饺") || !strings.Contains(mis2[0], "实际 2") {
		t.Fatalf("expected qty mismatch for 白菜猪肉水饺, got %q", mis2[0])
	}
	for _, ev := range v2 {
		if strings.Contains(ev, "换购") || strings.Contains(ev, "/瓶") {
			t.Fatalf("verified evidence must come from real dumpling card, got %q", ev)
		}
		if !strings.Contains(ev, "实测数量=1") {
			t.Fatalf("verified evidence must include observed quantity=1, got %q", ev)
		}
	}
}

// TestVerifyItemsStopsLoopingAfterAllVerified 复现全部核验通过后模型反复调用 verify_items -> 绝不死循环且不盲目 read_list 滚飞屏幕。
func TestVerifyItemsStopsLoopingAfterAllVerified(t *testing.T) {
	scrollableCart := strings.Join([]string{
		`[1] RecyclerView scroll [0,100,1080,2100]`,
		`[10] LinearLayout "卡片1" [0,200,1080,460]`,
		`[11] TextView "白菜鲜猪肉水饺 1kg" [200,220,800,280]`,
		`[12] TextView "¥19.9" [200,340,360,400]`,
		`[13] TextView "1" [880,340,940,400]`,
	}, "\n")
	var (
		mu          sync.Mutex
		readListCnt int
		llmCalls    int
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		llmCalls++
		mu.Unlock()
		// 模拟模型一直重复输出 verify_items 不主动 done
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": `{"action":"verify_items"}`}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		if req.Action == "read_list" {
			readListCnt++
		}
		return map[string]any{"screen": map[string]any{"package": "com.wudaokou.hippo", "node_count": 10, "tree": scrollableCart}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":      "核对购物车白菜猪肉水饺1袋",
		"max_steps": 15,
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
		t.Fatalf("expected auto-finish done on repeated verify_items after all verified, got %+v", out)
	}
	if readListCnt != 0 {
		t.Fatalf("must NOT call read_list when current screen already verifies all items, got %d calls", readListCnt)
	}
	if llmCalls > 3 {
		t.Fatalf("expected quick stop within 2-3 LLM calls instead of looping, got %d", llmCalls)
	}
}

// TestSetQuantityIconStepperAndBrandPrefixDisambiguation 复现纯图标无文字减号、底部推荐区同名候选消歧与模型带品牌前缀。
func TestSetQuantityIconStepperAndBrandPrefixDisambiguation(t *testing.T) {
	cartBefore := strings.Join([]string{
		// 购物车里的 玉米水饺：减号是纯图标无文字 ImageView，位于数量 "2" 左侧
		`[10] LinearLayout "玉米行" [0,200,1080,460]`,
		`[11] TextView "玉米鲜猪肉水饺 1kg" [200,220,800,280]`,
		`[12] TextView "¥39.8" [200,340,360,400]`,
		`[13] ImageView "" click [780,340,850,400]`,
		`[14] TextView "2" [860,340,920,400]`,
		`[15] ImageView "" click [930,340,1000,400]`,
		// 购物车里的 荠菜水饺（带「减少，按钮」无障碍后缀）
		`[20] LinearLayout "荠菜行" [0,480,1080,740]`,
		`[21] TextView "荠菜鲜猪肉水饺 1kg" [200,500,800,560]`,
		`[22] TextView "¥39.8" [200,620,360,680]`,
		`[23] ImageView "" desc="减少，按钮" click [780,620,850,680]`,
		`[24] TextView "2" [860,620,920,680]`,
		// 底部推荐区也有一个同名 荠菜水饺（加购按钮、无数量）-> 必须被过滤不触发双候选冲突
		`[80] LinearLayout "推荐荠菜" [0,1200,520,1580]`,
		`[81] TextView "荠菜鲜猪肉水饺 1kg" [20,1220,500,1300]`,
		`[82] TextView "¥19.9" [20,1420,200,1480]`,
		`[83] TextView "加购，按钮" click [360,1420,480,1480]`,
	}, "\n")
	cartAfter1 := strings.Replace(cartBefore, `[14] TextView "2"`, `[14] TextView "1"`, 1)
	cartAfter2 := strings.Replace(cartAfter1, `[24] TextView "2"`, `[24] TextView "1"`, 1)

	var (
		mu      sync.Mutex
		llmStep int
		clicks  []int
		curTree = cartBefore
	)
	replies := []string{
		// 模型给玉米加上「盒马 」品牌前缀 + 纯图标减号
		`{"action":"set_quantity","target":"盒马 玉米猪肉水饺","spec":"1kg","price":"19.9","quantity":1}`,
		// 荠菜在页面同时有购物车行和推荐卡片，且减号 desc 为「减少，按钮」
		`{"action":"set_quantity","target":"荠菜猪肉水饺","spec":"1kg","price":"19.9","quantity":1}`,
		`{"action":"verify_items"}`,
		`{"action":"done","summary":"两款均已调回1袋"}`,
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
			return map[string]any{"screen": map[string]any{"package": "com.wudaokou.hippo", "node_count": 15, "tree": curTree}}
		case "click":
			nid, _ := req.Params["node_id"].(float64)
			clicks = append(clicks, int(nid))
			if int(nid) == 13 {
				curTree = cartAfter1
			} else if int(nid) == 23 {
				curTree = cartAfter2
			}
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.wudaokou.hippo", "node_count": 15, "tree": curTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "调整两款水饺为各1袋",
		"tasks": []any{
			map[string]any{"name": "玉米猪肉水饺", "spec": "1kg", "price": "19.9", "quantity": 1},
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
	if len(clicks) != 2 || clicks[0] != 13 || clicks[1] != 23 {
		t.Fatalf("expected stepper clicks [13, 23], got %v", clicks)
	}
}

// TestCrossRunAddToCartSkipsExistingQuantityOnCard 复现跨轮防重：全新会话（空 ledger）在搜索页看到商品卡片已显示数量 1，必须跳过重复加购。
func TestCrossRunAddToCartSkipsExistingQuantityOnCard(t *testing.T) {
	searchAlreadyInCart := strings.Join([]string{
		`[10] LinearLayout "水饺卡片" [0,200,1080,480]`,
		`[11] TextView "白菜鲜猪肉水饺 1kg" [200,230,800,300]`,
		`[12] TextView "¥19.9" [200,360,360,420]`,
		`[13] TextView "-" click [800,360,860,420]`,
		`[14] TextView "1" [870,360,920,420]`,
		`[15] ImageView "+" click [930,360,1000,420]`,
	}, "\n")
	var (
		mu       sync.Mutex
		llmStep  int
		addClick int
	)
	replies := []string{
		`{"action":"add_to_cart","target":"白菜猪肉水饺","spec":"1kg","price":"19.9","quantity":1}`,
		`{"action":"verify_items"}`,
		`{"action":"done","summary":"白菜猪肉水饺已在购物车中为1袋，未重复加购"}`,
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
		if req.Action == "click" {
			addClick++
		}
		return map[string]any{"screen": map[string]any{"package": "com.wudaokou.hippo", "node_count": 10, "tree": searchAlreadyInCart}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "确保购物车里有白菜猪肉水饺1袋且不重复加购",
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
	if addClick != 0 {
		t.Fatalf("must NOT click + when card already shows quantity=1, got %d clicks", addClick)
	}
}

// TestResumeAfterStalledReplansAndHandlesScreenChange 复现 stalled 后 resume_id 续跑：注入换策略纠偏提示，并在页面已变时按新屏重规划。
func TestResumeAfterStalledReplansAndHandlesScreenChange(t *testing.T) {
	shopStuckTree := `[1] TextView "Aqara官方旗舰店" [0,100,1080,220]` + "\n" + `[2] ImageView "店内放大镜" click [940,120,1040,200]`
	searchResultTree := `[10] TextView "Aqara C200隐藏款 680元 400+人付款" click [0,260,1080,520]`

	var (
		mu          sync.Mutex
		phase       = 1
		llmStep     int
		seenPrompts []string
		curTree     = shopStuckTree
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []agentMessage `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		mu.Lock()
		if len(body.Messages) > 1 {
			if s, ok := body.Messages[1].Content.(string); ok {
				seenPrompts = append(seenPrompts, s)
			}
		}
		p := phase
		step := llmStep
		llmStep++
		mu.Unlock()

		var reply string
		if p == 1 {
			// 第 1 轮在无搜索框的店内页连调 3 次 search -> stalled 并保存 lastBlockAction=search
			reply = `{"action":"search","query":"C200"}`
		} else if step == 0 {
			// 第 2 轮（同页 resume）：看到换策略纠偏后改用 click 点放大镜进入结果页
			reply = `{"action":"click","node_id":2,"reason":"换策略直接点店内搜索图标"}`
		} else {
			reply = `{"action":"done","summary":"已进入结果页找到商品"}`
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		if req.Action == "click" {
			curTree = searchResultTree
		}
		return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text1, isErr1 := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "在官旗搜C200"})
	if isErr1 {
		t.Fatalf("round 1 error: %s", text1)
	}
	var out1 map[string]any
	_ = json.Unmarshal([]byte(text1), &out1)
	if out1["status"] != "stalled" {
		t.Fatalf("expected round 1 stalled, got %+v", out1)
	}
	resumeID, _ := out1["resume_id"].(string)
	if resumeID == "" {
		t.Fatalf("expected resume_id after stalled, got %+v", out1)
	}

	mu.Lock()
	phase = 2
	llmStep = 0
	promptStart := len(seenPrompts)
	mu.Unlock()

	text2, isErr2 := callTool(t, app, ctx, "phone_agent", map[string]any{"resume_id": resumeID})
	if isErr2 {
		t.Fatalf("round 2 error: %s", text2)
	}
	var out2 map[string]any
	_ = json.Unmarshal([]byte(text2), &out2)
	if out2["status"] != "done" {
		t.Fatalf("expected round 2 done after replanning, got %+v", out2)
	}
	if lc, _ := out2["llm_calls"].(float64); lc < 2 {
		t.Fatalf("expected llm_calls >= 2 in resumed run, got %v", out2["llm_calls"])
	}
	if len(seenPrompts) <= promptStart || !strings.Contains(seenPrompts[promptStart], "严禁再重复失败动作 search") {
		t.Fatalf("expected stalled replanning feedback in first resumed prompt, got: %s", seenPrompts[promptStart])
	}
}

// TestMultiTaskEvidenceIsolatedPerCard 复现扁平无外层容器的 3 款水饺购物车：验证荠菜/玉米的 evidence 绝不混入上一行白菜的文字。
func TestMultiTaskEvidenceIsolatedPerCard(t *testing.T) {
	// 模拟读屏瘦身后无外层 LinearLayout 壳的扁平节点树
	flatCart := strings.Join([]string{
		`[11] TextView "白菜鲜猪肉水饺 1kg" [200,200,800,260]`,
		`[12] TextView "¥19.9" [200,340,360,400]`,
		`[13] TextView "1" [880,340,940,400]`,
		`[21] TextView "荠菜鲜猪肉水饺 1kg" [200,440,800,500]`,
		`[22] TextView "¥19.9" [200,580,360,640]`,
		`[23] TextView "1" [880,580,940,640]`,
		`[31] TextView "玉米鲜猪肉水饺 1kg" [200,680,800,740]`,
		`[32] TextView "¥19.9" [200,820,360,880]`,
		`[33] TextView "1" [880,820,940,880]`,
	}, "\n")
	tasks := []*agentTaskItem{
		{ID: "t1", VerifyMode: "cart", Status: "acted", Constraint: targetConstraint{Name: "白菜猪肉水饺", Spec: "1kg", Price: "19.9", Quantity: 1}},
		{ID: "t2", VerifyMode: "cart", Status: "acted", Constraint: targetConstraint{Name: "荠菜猪肉水饺", Spec: "1kg", Price: "19.9", Quantity: 1}},
		{ID: "t3", VerifyMode: "cart", Status: "acted", Constraint: targetConstraint{Name: "玉米猪肉水饺", Spec: "1kg", Price: "19.9", Quantity: 1}},
	}
	v, miss, mis := verifyItemsAgainstScreen(parseTreeNodes(flatCart), nil, tasks, map[string]*ledgerEntry{})
	if len(v) != 3 || len(miss) != 0 || len(mis) != 0 {
		t.Fatalf("expected 3 verified, got v=%v miss=%v mis=%v", v, miss, mis)
	}
	if !strings.Contains(tasks[0].Evidence, "白菜") {
		t.Fatalf("task 0 evidence missing 白菜: %q", tasks[0].Evidence)
	}
	if !strings.Contains(tasks[1].Evidence, "荠菜") || strings.Contains(tasks[1].Evidence, "白菜") {
		t.Fatalf("task 1 evidence leaked 白菜 or missed 荠菜: %q", tasks[1].Evidence)
	}
	if !strings.Contains(tasks[2].Evidence, "玉米") || strings.Contains(tasks[2].Evidence, "白菜") || strings.Contains(tasks[2].Evidence, "荠菜") {
		t.Fatalf("task 2 evidence leaked sibling card text: %q", tasks[2].Evidence)
	}
}

// TestUnreadableWeexScreenStopsAuxLoopAndAttachesScreenshot 复现淘宝 Weex 购物车 4 个空节点：不再白等 8 次，快速拦截并随 MCP 响应附带截图。
func TestUnreadableWeexScreenStopsAuxLoopAndAttachesScreenshot(t *testing.T) {
	weexCartTree := strings.Join([]string{
		`[1] FrameLayout #com.taobao.taobao:id/cart_activity_root [0,0,1080,2400]`,
		`[2] FrameLayout #com.taobao.taobao:id/icart_weex_root_view [0,120,1080,2240]`,
		`[3] ViewGroup [0,120,1080,2240]`,
		`[4] FrameLayout [0,2240,1080,2400]`,
	}, "\n")
	var (
		mu         sync.Mutex
		shotCalled int
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		// 模拟模型对着空树一直反复 wait
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": `{"action":"wait","ms":200}`}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		if req.Action == "screenshot" {
			shotCalled++
			return map[string]any{"base64": "QUJDRA==", "mime_type": "image/jpeg", "screenshot_id": "s-weex", "image_width": 540, "image_height": 1200}
		}
		return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 4, "tree": weexCartTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{
			"name": "phone_agent",
			"arguments": map[string]any{
				"goal": "核验淘宝购物车Aqara C200",
				"tasks": []any{
					map[string]any{"name": "Aqara C200", "price": "760", "quantity": 1},
				},
			},
		},
	})
	result := resp["result"].(map[string]any)
	contents := result["content"].([]map[string]any)
	var hasImg bool
	var jsonText string
	for _, c := range contents {
		if c["type"] == "image" && c["data"] == "QUJDRA==" {
			hasImg = true
		}
		if c["type"] == "text" {
			jsonText = c["text"].(string)
		}
	}
	if !hasImg || shotCalled != 1 {
		t.Fatalf("expected unreadable Weex screen to attach screenshot via imageResult, hasImg=%v shotCalled=%d", hasImg, shotCalled)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(jsonText), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["unreadable_page"] != true {
		t.Fatalf("expected unreadable_page=true, got %+v", out)
	}
	if reason, _ := out["unreadable_reason"].(string); !strings.Contains(reason, "icart_weex_root_view") {
		t.Fatalf("expected icart_weex_root_view in unreadable_reason, got %q", reason)
	}
	// 1 次放行 wait + 3 次拦截 -> llm_calls=4，绝不再烧满 8 次 aux_steps
	if lc, _ := out["llm_calls"].(float64); lc > 5 {
		t.Fatalf("expected fast bailout within <=5 llm_calls instead of 8-loop, got %v", out["llm_calls"])
	}
}

// TestResumeAutoBacksOutOfUnreadableStalledPage 复现淘宝 Weex 购物车 stalled 后 resume_id 续跑：自动 back 退回商品详情页推进，绝不 0 步打转。
func TestResumeAutoBacksOutOfUnreadableStalledPage(t *testing.T) {
	weexCartTree := strings.Join([]string{
		`[1] FrameLayout #com.taobao.taobao:id/cart_activity_root [0,0,1080,2400]`,
		`[2] FrameLayout #com.taobao.taobao:id/icart_weex_root_view [0,120,1080,2240]`,
	}, "\n")
	detailPageTree := strings.Join([]string{
		`[10] TextView "Aqara C200隐藏款 ¥760" [40,400,960,500]`,
		`[11] TextView "加入购物车" click [500,2100,820,2240]`,
	}, "\n")

	var (
		mu        sync.Mutex
		phase     = 1
		backCount int
		curTree   = weexCartTree
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		p := phase
		mu.Unlock()
		reply := `{"action":"wait","ms":200}`
		if p == 2 {
			// 自动 back 回到详情页后，模型看到正常详情页直接完成任务
			reply = `{"action":"done","summary":"已退回详情页完成处理"}`
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		if req.Action == "global_action" && req.Params["action"] == "back" {
			backCount++
			curTree = detailPageTree
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		}
		return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 2, "tree": curTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text1, isErr1 := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "处理淘宝C200", "verify_write": false})
	if isErr1 {
		t.Fatalf("round 1 error: %s", text1)
	}
	var out1 map[string]any
	_ = json.Unmarshal([]byte(text1), &out1)
	if out1["status"] != "stalled" {
		t.Fatalf("expected round 1 stalled on unreadable page, got %+v", out1)
	}
	resumeID, _ := out1["resume_id"].(string)
	if resumeID == "" {
		t.Fatalf("expected resume_id, got %+v", out1)
	}

	mu.Lock()
	phase = 2
	mu.Unlock()

	text2, isErr2 := callTool(t, app, ctx, "phone_agent", map[string]any{"resume_id": resumeID, "verify_write": false})
	if isErr2 {
		t.Fatalf("round 2 error: %s", text2)
	}
	var out2 map[string]any
	_ = json.Unmarshal([]byte(text2), &out2)
	if out2["status"] != "done" {
		t.Fatalf("expected round 2 to recover and finish done, got %+v", out2)
	}
	if backCount != 1 {
		t.Fatalf("expected auto-back out of unreadable page once on resume, got backCount=%d", backCount)
	}
	if st, _ := out2["steps_taken"].(float64); st < 1 {
		t.Fatalf("resumed run must make real progress (steps_taken >= 1), got %v", out2["steps_taken"])
	}
}

// TestVerifyItemsOnUnreadableEmptyScreenBlocksWithClearReason 验证在空容器页调 verify_items 直接报不可读原因且不盲目 read_list。
func TestVerifyItemsOnUnreadableEmptyScreenBlocksWithClearReason(t *testing.T) {
	weexCartTree := `[1] FrameLayout #com.taobao.taobao:id/icart_weex_root_view [0,0,1080,2400]`
	readListCalls := 0
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": `{"action":"verify_items"}`}}},
		})
	}, func(req bridgeRequest) any {
		if req.Action == "read_list" {
			readListCalls++
		}
		return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 1, "tree": weexCartTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "核验购物车",
		"tasks": []any{
			map[string]any{"name": "Aqara C200", "price": "760", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if readListCalls != 0 {
		t.Fatalf("must NOT call read_list on unreadable empty Weex screen, got %d", readListCalls)
	}
	if !strings.Contains(text, "icart_weex_root_view") || !strings.Contains(text, `"unreadable_page":true`) {
		t.Fatalf("expected clear unreadable Weex reason in output, got %s", text)
	}
}

// TestDetailPageAddToCartIdempotencyAndWeexCartVisualVerify 完整复现淘宝 Aqara C200 流程：
// 详情页点加入购物车弹 SKU（不误锁）-> 选款式2 -> 点确定真加购（写账本 acted）-> 试图连点第2次加入购物车被幂等拦截 -> 点购物车进 Weex 空树页 -> 原地自动附截图与 unreadable_page=true 返回！
func TestDetailPageAddToCartIdempotencyAndWeexCartVisualVerify(t *testing.T) {
	detailTree := strings.Join([]string{
		`[1] TextView "Aqara C200隐藏款电动窗帘电机 限时补贴¥760" [40,300,1040,420]`,
		`[2] TextView "加入购物车" click [500,2100,780,2240]`,
		`[3] TextView "购物车" click [160,2100,320,2240]`,
	}, "\n")
	skuPopupTree := strings.Join([]string{
		`[10] TextView "已选：款式1" [40,900,800,960]`,
		`[11] TextView "C200电机+3米内直轨+安装+测量" click [40,1100,900,1180]`,
		`[12] TextView "确定" click [100,2100,980,2240]`,
	}, "\n")
	weexCartTree := strings.Join([]string{
		`[1] FrameLayout #com.taobao.taobao:id/cart_activity_root [0,0,1080,2400]`,
		`[2] FrameLayout #com.taobao.taobao:id/icart_weex_root_view [0,120,1080,2240]`,
	}, "\n")

	var (
		mu              sync.Mutex
		llmStep         int
		confirmAddCount int
		shotCalled      int
		curTree         = detailTree
	)
	replies := []string{
		// 1. 详情页底栏点加入购物车 -> 弹 SKU 选择框（不算最终加购）
		`{"action":"click","node_id":2,"reason":"打开规格选择弹窗"}`,
		// 2. 选款式2
		`{"action":"click","node_id":11,"reason":"选择款式2"}`,
		// 3. 点 SKU 弹窗确定 -> 真正加入购物车（写入账本、task=acted）
		`{"action":"click","node_id":12,"reason":"确认加入购物车"}`,
		// 4. 试图在详情页连点第 2 次加入购物车 -> 必须被幂等账本硬拦截！
		`{"action":"click","node_id":2,"reason":"再点一次加入购物车"}`,
		// 5. 点购物车进入 Weex 空树页 -> 运行时原地自动拍截图并以 unreadable_page=true 返回，不再踢皮球！
		`{"action":"click","node_id":3,"reason":"进入购物车核验"}`,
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
		case "screenshot":
			shotCalled++
			return map[string]any{"base64": "V0VFWF9DQVJU", "mime_type": "image/jpeg", "screenshot_id": "s-cart", "image_width": 540, "image_height": 1200}
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		case "click":
			nid, _ := req.Params["node_id"].(float64)
			switch int(nid) {
			case 2:
				if curTree == detailTree {
					curTree = skuPopupTree
				}
			case 12:
				confirmAddCount++
				curTree = detailTree
			case 3:
				curTree = weexCartTree
			}
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{
			"name": "phone_agent",
			"arguments": map[string]any{
				"goal": "在淘宝加购Aqara C200款式2并核验",
				"tasks": []any{
					map[string]any{"name": "Aqara C200", "spec": "3米内直轨", "price": "760", "quantity": 1},
				},
			},
		},
	})
	result := resp["result"].(map[string]any)
	contents := result["content"].([]map[string]any)
	var hasImg bool
	var jsonText string
	for _, c := range contents {
		if c["type"] == "image" && c["data"] == "V0VFWF9DQVJU" {
			hasImg = true
		}
		if c["type"] == "text" {
			jsonText = c["text"].(string)
		}
	}
	if !hasImg || shotCalled != 1 {
		t.Fatalf("expected Weex cart screenshot attached automatically, hasImg=%v shotCalled=%d", hasImg, shotCalled)
	}
	if confirmAddCount != 1 {
		t.Fatalf("expected exactly 1 confirmed add-to-cart, got %d", confirmAddCount)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(jsonText), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "need_user" || out["unreadable_page"] != true || out["needs_visual_verify"] != true {
		t.Fatalf("expected status=need_user with unreadable_page=true and needs_visual_verify=true, got %+v", out)
	}
	if reason, _ := out["unreadable_reason"].(string); !strings.Contains(reason, "icart_weex_root_view") {
		t.Fatalf("expected icart_weex_root_view in unreadable_reason, got %q", reason)
	}
	if lc, _ := out["llm_calls"].(float64); lc != 5 {
		t.Fatalf("expected clean 5 llm_calls with zero ping-pong, got %v", out["llm_calls"])
	}
	// 验证第 4 步试图连点第 2 次加入购物车确实被幂等账本拦住
	if evs, _ := out["blocked_events"].([]any); len(evs) != 1 {
		t.Fatalf("expected 1 idempotency block event on 2nd add-to-cart click, got %+v", out["blocked_events"])
	}
}

// TestUnreadableDetailPreservedWhenBackOnDetailPage 验证曾遇 Weex 不可读页后退回详情页停下时，顶层仍输出 unreadable_page=true 与原因，且同屏 0 命中 verify_items 不重复空转。
func TestUnreadableDetailPreservedWhenBackOnDetailPage(t *testing.T) {
	detailTree := `[1] TextView "Aqara C200隐藏款 ¥760" [40,300,1040,420]` + "\n" + `[3] TextView "购物车" click [160,2100,320,2240]`
	weexCartTree := `[1] FrameLayout #com.taobao.taobao:id/icart_weex_root_view [0,0,1080,2400]`

	var (
		mu      sync.Mutex
		llmStep int
		curTree = detailTree
	)
	replies := []string{
		`{"action":"click","node_id":3,"reason":"去购物车"}`,
		`{"action":"back","reason":"退回详情页"}`,
		`{"action":"verify_items"}`,
		`{"action":"verify_items"}`,
		`{"action":"verify_items"}`,
		`{"action":"verify_items"}`,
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
		case "screenshot":
			return map[string]any{"base64": "U0hPVA==", "mime_type": "image/jpeg", "screenshot_id": "s-1"}
		case "click":
			curTree = weexCartTree
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 1, "tree": curTree}}
		case "global_action":
			curTree = detailTree
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "查购物车",
		"tasks": []any{
			map[string]any{"name": "Aqara C200", "price": "760", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	_ = json.Unmarshal([]byte(text), &out)
	if out["unreadable_page"] != true {
		t.Fatalf("expected top-level unreadable_page=true even after backing to detail page, got %+v", out)
	}
	if reason, _ := out["unreadable_reason"].(string); !strings.Contains(reason, "icart_weex_root_view") {
		t.Fatalf("expected icart_weex_root_view in unreadable_reason, got %q", reason)
	}
	if aux, _ := out["aux_steps"].(float64); aux > 4 {
		t.Fatalf("expected tight aux_steps <= 4 on repeated zero-hit verify_items, got %v", aux)
	}
}

// TestOnMainScreenForwardsFlagToAllAgentRPCsAndTools 验证 on_main_screen=true 透传给 phone_open_app、phone_open_url 及 phone_agent 的全部屏幕 RPC（含续跑），不关前台应用。
func TestOnMainScreenForwardsFlagToAllAgentRPCsAndTools(t *testing.T) {
	amapHome := strings.Join([]string{
		`[1] TextView "去公司" click [40,300,320,400]`,
		`[2] TextView "开始导航" click [200,2000,880,2140]`,
	}, "\n")
	var (
		mu             sync.Mutex
		llmStep        int
		seenScreenRPCs []bridgeRequest
		closeAppCalled bool
	)
	replies := []string{
		`{"action":"click","node_id":1,"reason":"点击去公司"}`,
		`{"action":"click","node_id":2,"reason":"点击开始导航"}`,
		`{"action":"done","summary":"已在手机主屏前台开启高德导航前往单位"}`,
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
		if req.Action == "close_app" {
			closeAppCalled = true
		}
		if req.Action != "agent_progress" {
			seenScreenRPCs = append(seenScreenRPCs, req)
		}
		return map[string]any{
			"outcome": outcomeSent,
			"package": "com.autonavi.minimap",
			"display": "main_screen",
			"screen":  map[string]any{"package": "com.autonavi.minimap", "node_count": 10, "tree": amapHome},
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})

	// 1. 直接工具 phone_open_app / phone_open_url 校验参数与透传
	if textBad, isErrBad := callTool(t, app, ctx, "phone_open_app", map[string]any{"app": "高德地图", "on_main_screen": "yes"}); !isErrBad || !strings.Contains(textBad, "on_main_screen") {
		t.Fatalf("expected invalid_args for non-bool on_main_screen, got err=%v text=%s", isErrBad, textBad)
	}
	if _, isErr := callTool(t, app, ctx, "phone_open_url", map[string]any{
		"url":             "androidamap://navi?sourceApplication=AgentHand",
		"allow_deep_link": true,
		"on_main_screen":  true,
	}); isErr {
		t.Fatalf("phone_open_url with on_main_screen=true failed")
	}

	// 2. phone_agent(on_main_screen=true) 全程在主屏前台执行且结束后保留高德在前台
	mu.Lock()
	seenScreenRPCs = nil
	mu.Unlock()
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"app":            "高德地图",
		"goal":           "打开高德地图导航到单位并开始导航",
		"on_main_screen": true,
	})
	if isErr {
		t.Fatalf("phone_agent on_main_screen error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" || out["on_main_screen"] != true {
		t.Fatalf("expected status=done and on_main_screen=true, got %+v", out)
	}
	if closeAppCalled {
		t.Fatalf("must keep foreground app open when close_app defaults to false")
	}
	if len(seenScreenRPCs) < 3 {
		t.Fatalf("expected open_app + 2 click RPCs, got %d", len(seenScreenRPCs))
	}
	for _, r := range seenScreenRPCs {
		if r.Params["on_main_screen"] != true {
			t.Fatalf("screen RPC %s missing on_main_screen=true: %+v", r.Action, r.Params)
		}
	}
}

// TestNoEffectClickAutoUpgradesToGestureAndBlacklistsCoveredNode 复现高德自定义按钮/被抽屉遮挡节点：
// 第 1 次即默认带 prefer_gesture=true 真触摸 -> 若无推进第 2 次自动回退 ACTION_CLICK 兜底 -> 仍无推进则拉黑节点逼模型换搜索框/back。
func TestNoEffectClickAutoUpgradesToGestureAndBlacklistsCoveredNode(t *testing.T) {
	amapHome := strings.Join([]string{
		`[1] TextView "去单位" click [405,2323,496,2366]`,
		`[2] TextView "搜索目的地" click [80,180,960,260]`,
	}, "\n")
	searchPage := `[10] EditText "输入目的地" edit [80,180,960,260]`

	var (
		mu                sync.Mutex
		llmStep           int
		node1PreferFlags  []bool
		node1Clicks       int
		seenPrompts       []string
		curTree           = amapHome
	)
	replies := []string{
		// 第 1 次点被遮挡的「去单位」-> 默认 prefer_gesture=true 真实坐标触摸，无推进
		`{"action":"click","node_id":1,"reason":"点去单位"}`,
		// 第 2 次再点「去单位」-> 运行时回退 ACTION_CLICK（不传 prefer_gesture），依旧无推进 -> 拉黑 node 1
		`{"action":"click","node_id":1,"reason":"再试一次去单位"}`,
		// 第 3 次还想死磕 node 1 -> 必须被 deadClickNodes 硬拦截！
		`{"action":"click","node_id":1,"reason":"继续点去单位"}`,
		// 听从纠偏改点顶部可见搜索框 node 2 -> 成功跳搜索页！
		`{"action":"click","node_id":2,"reason":"改点顶部搜索框"}`,
		`{"action":"done","summary":"已切顶部搜索框进入导航输入页"}`,
	}
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []agentMessage `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		mu.Lock()
		if len(body.Messages) > 1 {
			if s, ok := body.Messages[1].Content.(string); ok {
				seenPrompts = append(seenPrompts, s)
			}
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
		if req.Action == "click" {
			nid, _ := req.Params["node_id"].(float64)
			if int(nid) == 1 {
				node1Clicks++
				pg := req.Params["prefer_gesture"] == true
				node1PreferFlags = append(node1PreferFlags, pg)
				method := "accessibility_action"
				if pg {
					method = "gesture_direct"
				}
				return map[string]any{
					"outcome":        outcomeSent,
					"method":         method,
					"window_changed": false,
					"screen":         map[string]any{"package": "com.autonavi.minimap", "node_count": 2, "tree": amapHome},
				}
			}
			curTree = searchPage
			return map[string]any{
				"outcome":        outcomeSent,
				"method":         "gesture_direct",
				"window_changed": true,
				"screen":         map[string]any{"package": "com.autonavi.minimap", "node_count": 1, "tree": searchPage},
			}
		}
		return map[string]any{"screen": map[string]any{"package": "com.autonavi.minimap", "node_count": 2, "tree": curTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":           "在高德地图导航到单位",
		"on_main_screen": true,
		"verify_write":   false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" {
		t.Fatalf("expected status=done after switching away from covered node, got %+v", out)
	}
	if len(node1PreferFlags) != 2 || !node1PreferFlags[0] || node1PreferFlags[1] {
		t.Fatalf("expected 1st click prefer_gesture=true and 2nd fallback false, got %v", node1PreferFlags)
	}
	if node1Clicks != 2 {
		t.Fatalf("expected 3rd click on dead/covered node 1 to be blocked (total 2 real clicks), got %d", node1Clicks)
	}
	if !strings.Contains(text, `"retried_with_accessibility":true`) {
		t.Fatalf("expected retried_with_accessibility=true in trace, got %s", text)
	}
}

// TestSkuPickerBlocksCartJumpUntilConfirmed 复现淘宝电子相册 IPS10寸 WiFi版 32G 场景：
// 点加入购物车弹出规格窗 -> 直接点「购物车」和 verify_items 均被硬拦截 -> 选规格并点「确定」弹窗关闭后 -> 进 Weex 购物车带 add_to_cart_confirmed=true 和截图。
func TestSkuPickerBlocksCartJumpUntilConfirmed(t *testing.T) {
	detailTree := strings.Join([]string{
		`[1] TextView "IPS10寸电子相册 WiFi版 32G ¥450" [40,300,1040,420]`,
		`[2] TextView "加入购物车" click [500,2100,780,2240]`,
		`[3] TextView "购物车" click [160,2100,320,2240]`,
	}, "\n")
	skuPopupTree := strings.Join([]string{
		`[10] TextView "版本/容量" [40,900,800,960]`,
		`[11] TextView "IPS10寸 WiFi版 32G" click [40,1100,900,1180]`,
		`[12] TextView "确定" click [100,2100,980,2240]`,
	}, "\n")
	addedDetailTree := strings.Join([]string{
		`[1] TextView "IPS10寸电子相册 WiFi版 32G ¥450" [40,300,1040,420]`,
		`[5] TextView "已加入购物车" [300,1200,780,1280]`,
		`[3] TextView "购物车" click [160,2100,320,2240]`,
	}, "\n")
	weexCartTree := strings.Join([]string{
		`[1] FrameLayout #com.taobao.taobao:id/cart_activity_root [0,0,1080,2400]`,
		`[2] FrameLayout #com.taobao.taobao:id/icart_weex_root_view [0,120,1080,2240]`,
	}, "\n")

	var (
		mu             sync.Mutex
		llmStep        int
		cartJumpClicks int
		curTree        = detailTree
	)
	replies := []string{
		// 1. 点加入购物车 -> 弹 SKU 规格弹窗（skuPickerPending=true）
		`{"action":"click","node_id":2,"reason":"点加入购物车"}`,
		// 2. 试图在弹窗未提交时直接点购物车（模拟原 bug 第 13 步）-> 必须被拦截！
		`{"action":"click","node_id":3,"reason":"直接去购物车"}`,
		// 3. 试图直接调 verify_items -> 同样必须被拦截！
		`{"action":"verify_items"}`,
		// 4. 听从纠偏选择目标规格
		`{"action":"click","node_id":11,"reason":"选IPS10寸 WiFi版 32G"}`,
		// 5. 点确定完成加购提交（弹窗关闭+出现已加入购物车）
		`{"action":"click","node_id":12,"reason":"确认加入购物车"}`,
		// 6. 此时才允许进入购物车页触发 Weex 自动截图
		`{"action":"click","node_id":3,"reason":"去购物车核验"}`,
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
		case "screenshot":
			return map[string]any{"base64": "U0tVX09L", "mime_type": "image/jpeg", "screenshot_id": "s-sku"}
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		case "click":
			nid := int(req.Params["node_id"].(float64))
			switch nid {
			case 2:
				curTree = skuPopupTree
			case 12:
				curTree = addedDetailTree
			case 3:
				cartJumpClicks++
				curTree = weexCartTree
			}
			return map[string]any{"outcome": outcomeSent, "method": "gesture_direct", "window_changed": true, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{
			"name": "phone_agent",
			"arguments": map[string]any{
				"goal": "在淘宝加购450元IPS10寸电子相册WiFi版32G",
				"tasks": []any{
					map[string]any{"name": "电子相册", "spec": "32G", "price": "450", "quantity": 1},
				},
			},
		},
	})
	result := resp["result"].(map[string]any)
	contents := result["content"].([]map[string]any)
	var hasImg bool
	var jsonText string
	for _, c := range contents {
		if c["type"] == "image" && c["data"] == "U0tVX09L" {
			hasImg = true
		}
		if c["type"] == "text" {
			jsonText = c["text"].(string)
		}
	}
	if !hasImg {
		t.Fatalf("expected cart screenshot after confirmed SKU submit")
	}
	if cartJumpClicks != 1 {
		t.Fatalf("expected only 1 cart jump click (after SKU confirmed), got %d", cartJumpClicks)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(jsonText), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "need_user" || out["add_to_cart_confirmed"] != true || out["unreadable_page"] != true {
		t.Fatalf("expected need_user with add_to_cart_confirmed=true and unreadable_page=true, got %+v", out)
	}
	if evs, _ := out["blocked_events"].([]any); len(evs) != 2 {
		t.Fatalf("expected 2 block events (premature cart click + verify_items while SKU picker open), got %+v", out["blocked_events"])
	}
}

// TestAddToCartMacroSkuPopupNotMarkedActedAndFailsClearly 验证 add_to_cart 宏弹开规格窗后不误标 acted/写账本，
// 若模型持续跳过提交去核验则明确返回 status=failed + error_code=add_to_cart_not_submitted。
func TestAddToCartMacroSkuPopupNotMarkedActedAndFailsClearly(t *testing.T) {
	detailTree := strings.Join([]string{
		`[10] LinearLayout "相册卡片" [0,200,1080,500]`,
		`[11] TextView "电子相册 32G" [40,220,900,300]`,
		`[12] TextView "¥450" [40,340,240,400]`,
		`[13] TextView "加入购物车" click [720,340,1020,440]`,
	}, "\n")
	skuPopupTree := strings.Join([]string{
		`[20] TextView "颜色分类/容量" [40,900,800,960]`,
		`[21] TextView "确定" click [100,2100,980,2240]`,
	}, "\n")

	var (
		mu      sync.Mutex
		llmStep int
		curTree = detailTree
	)
	replies := []string{
		// 1. add_to_cart 宏打开了规格弹窗（不应写 ledger 或 acted）
		`{"action":"add_to_cart","target":"电子相册","spec":"32G","price":"450","quantity":1}`,
		// 2..4. 连续忽略纠偏调 verify_items -> 第 3 次明确 fail 报 add_to_cart_not_submitted！
		`{"action":"verify_items"}`,
		`{"action":"verify_items"}`,
		`{"action":"verify_items"}`,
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
		if req.Action == "click" {
			curTree = skuPopupTree
			return map[string]any{"outcome": outcomeSent, "method": "gesture_direct", "window_changed": true, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 5, "tree": skuPopupTree}}
		}
		return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 5, "tree": curTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, _ := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "加购电子相册32G",
		"tasks": []any{
			map[string]any{"name": "电子相册", "spec": "32G", "price": "450", "quantity": 1},
		},
	})
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "failed" || out["error_code"] != "add_to_cart_not_submitted" || out["add_to_cart_confirmed"] != false || out["sku_picker_open"] != true {
		t.Fatalf("expected explicit failed/add_to_cart_not_submitted, got %+v", out)
	}
	if _, hasLedger := out["ledger"]; hasLedger {
		t.Fatalf("ledger must stay empty when only SKU picker opened, got %+v", out["ledger"])
	}
}

// TestFilterPanelConfirmNeverPollutesAddToCartLedger 复现淘宝搜索筛选面板点击「确定」的连锁 bug：
// 筛选面板含 发货地/江浙沪/价格区间/颜色/内存/重置/确定，点「确定」绝不能写入加购账本或拦死后续详情页真正加购。
func TestFilterPanelConfirmNeverPollutesAddToCartLedger(t *testing.T) {
	filterTree := strings.Join([]string{
		`[1] TextView "发货地" [40,200,260,260]`,
		`[2] TextView "北京" click [40,280,220,340]`,
		`[3] TextView "江浙沪" click [260,280,440,340]`,
		`[4] TextView "珠三角" click [480,280,660,340]`,
		`[5] TextView "价格区间" [40,420,260,480]`,
		`[6] TextView "颜色" [40,560,200,620]`,
		`[7] TextView "内存" [40,660,200,720]`,
		`[8] TextView "重置" click [40,2100,480,2240]`,
		`[9] TextView "确定" click [520,2100,1040,2240]`,
	}, "\n")
	searchResultTree := strings.Join([]string{
		`[20] TextView "综合" click [40,160,180,220]`,
		`[21] TextView "销量" click [220,160,360,220]`,
		`[22] TextView "筛选" click [880,160,1040,220]`,
		`[23] TextView "IPS10寸电子相册 WiFi版 32G ¥450" click [40,300,1040,500]`,
	}, "\n")
	detailTree := strings.Join([]string{
		`[30] TextView "IPS10寸电子相册 WiFi版 32G ¥450" [40,300,1040,420]`,
		`[31] TextView "店铺" click [40,2100,140,2240]`,
		`[32] TextView "客服" click [160,2100,260,2240]`,
		`[33] TextView "购物车" click [280,2100,400,2240]`,
		`[34] TextView "加入购物车" click [460,2100,760,2240]`,
	}, "\n")
	skuPopupTree := strings.Join([]string{
		`[40] TextView "颜色分类/容量" [40,900,800,960]`,
		`[41] TextView "IPS10寸 WiFi版 32G" click [40,1100,900,1180]`,
		`[42] TextView "确定" click [100,2100,980,2240]`,
	}, "\n")
	addedDetailTree := strings.Join([]string{
		`[30] TextView "IPS10寸电子相册 WiFi版 32G ¥450" [40,300,1040,420]`,
		`[35] TextView "已加入购物车" [300,1200,780,1280]`,
		`[33] TextView "购物车" click [280,2100,400,2240]`,
	}, "\n")
	weexCartTree := strings.Join([]string{
		`[1] FrameLayout #com.taobao.taobao:id/cart_activity_root [0,0,1080,2400]`,
		`[2] FrameLayout #com.taobao.taobao:id/icart_weex_root_view [0,120,1080,2240]`,
	}, "\n")

	var (
		mu              sync.Mutex
		llmStep         int
		confirmAddCount int
		curTree         = filterTree
	)
	replies := []string{
		`{"action":"click","node_id":9,"reason":"提交筛选条件"}`,
		`{"action":"click","node_id":23,"reason":"打开商品详情页"}`,
		`{"action":"click","node_id":34,"reason":"打开规格选择弹窗"}`,
		`{"action":"click","node_id":41,"reason":"选定IPS10寸 WiFi版 32G"}`,
		`{"action":"click","node_id":42,"reason":"确认加入购物车"}`,
		`{"action":"click","node_id":33,"reason":"进入购物车核验"}`,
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
		case "screenshot":
			return map[string]any{"base64": "RklMVEVSX09L", "mime_type": "image/jpeg", "screenshot_id": "s-filter"}
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		case "click":
			nid := int(req.Params["node_id"].(float64))
			switch nid {
			case 9:
				curTree = searchResultTree
			case 23:
				curTree = detailTree
			case 34:
				curTree = skuPopupTree
			case 42:
				confirmAddCount++
				curTree = addedDetailTree
			case 33:
				curTree = weexCartTree
			}
			return map[string]any{"outcome": outcomeSent, "method": "gesture_direct", "window_changed": true, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "在淘宝筛选400-500元并加购IPS10寸电子相册WiFi版32G",
		"tasks": []any{
			map[string]any{"name": "电子相册", "spec": "32G", "price": "450", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if confirmAddCount != 1 {
		t.Fatalf("expected exactly 1 confirmed SKU add, got %d; out=%s", confirmAddCount, text)
	}
	if evs, _ := out["blocked_events"].([]any); len(evs) != 0 {
		t.Fatalf("expected no blocked_events (filter confirm must not pollute ledger), got %+v", out["blocked_events"])
	}
	if out["add_to_cart_confirmed"] != true || out["add_action_submitted"] != true {
		t.Fatalf("expected add_to_cart_confirmed=true and add_action_submitted=true, got %+v", out)
	}
	ledgerRaw, _ := json.Marshal(out["ledger"])
	if strings.Contains(string(ledgerRaw), "发货地") || strings.Contains(string(ledgerRaw), "江浙沪") {
		t.Fatalf("ledger must NOT contain filter panel text, got %s", string(ledgerRaw))
	}
}

// TestChooseSpecRowOpensDualButtonSkuPickerEnforcesConfirm 复现详情页点击「选择规格」弹出双按钮 SKU 窗（无「确定」钮，底部是「加入购物车」+「立即购买」）：
// 必须锁死跳转购物车/verify_items，直到选规格并点击弹窗「加入购物车」关闭弹窗；且无 toast 时 add_to_cart_confirmed 必须诚实报 false。
func TestChooseSpecRowOpensDualButtonSkuPickerEnforcesConfirm(t *testing.T) {
	runCase := func(t *testing.T, withToast bool) {
		detailTree := strings.Join([]string{
			`[1] TextView "IPS10寸电子相册 WiFi版 32G ¥450" [40,300,1040,420]`,
			`[2] TextView "选择规格" click [40,900,1040,980]`,
			`[3] TextView "店铺" click [40,2100,140,2240]`,
			`[4] TextView "客服" click [160,2100,260,2240]`,
			`[5] TextView "购物车" click [280,2100,400,2240]`,
			`[6] TextView "加入购物车" click [460,2100,760,2240]`,
		}, "\n")
		dualBtnSkuTree := strings.Join([]string{
			`[10] TextView "颜色分类" [40,800,300,860]`,
			`[11] TextView "IPS10寸 WiFi版 32G" click [40,900,600,980]`,
			`[12] TextView "购买数量" [40,1200,300,1260]`,
			`[13] TextView "加入购物车" click [60,2100,520,2240]`,
			`[14] TextView "立即购买" click [560,2100,1020,2240]`,
		}, "\n")
		afterSubmitTree := detailTree
		if withToast {
			afterSubmitTree = detailTree + "\n" + `[15] TextView "已加入购物车" [300,1200,780,1280]`
		}
		weexCartTree := strings.Join([]string{
			`[1] FrameLayout #com.taobao.taobao:id/cart_activity_root [0,0,1080,2400]`,
			`[2] FrameLayout #com.taobao.taobao:id/icart_weex_root_view [0,120,1080,2240]`,
		}, "\n")

		if isSkuPickerScreen(detailTree) {
			t.Fatalf("ordinary detail page with shop/cs/cart nav must NOT be treated as SKU picker")
		}
		if !isSkuPickerScreen(dualBtnSkuTree) {
			t.Fatalf("dual-button SKU picker opened from choose-spec row MUST be detected as SKU picker")
		}

		var (
			mu             sync.Mutex
			llmStep        int
			cartJumpClicks int
			curTree        = detailTree
		)
		replies := []string{
			// 1. 点「选择规格」弹出双按钮 SKU 窗
			`{"action":"click","node_id":2,"reason":"点击选择规格"}`,
			// 2. 试图跳过确认直跳购物车 -> 必须拦截
			`{"action":"click","node_id":5,"reason":"直接去购物车"}`,
			// 3. 试图直接 verify_items -> 必须拦截
			`{"action":"verify_items"}`,
			// 4. 选定规格
			`{"action":"click","node_id":11,"reason":"选IPS10寸 WiFi版 32G"}`,
			// 5. 点弹窗内「加入购物车」关闭弹窗提交加购
			`{"action":"click","node_id":13,"reason":"弹窗确认加入购物车"}`,
			// 6. 进入 Weex 购物车
			`{"action":"click","node_id":5,"reason":"去购物车核验"}`,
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
			case "screenshot":
				return map[string]any{"base64": "RFVBTF9TS1U=", "mime_type": "image/jpeg", "screenshot_id": "s-dual"}
			case "get_tree":
				return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
			case "click":
				nid := int(req.Params["node_id"].(float64))
				switch nid {
				case 2:
					curTree = dualBtnSkuTree
				case 13:
					curTree = afterSubmitTree
				case 5:
					cartJumpClicks++
					curTree = weexCartTree
				}
				return map[string]any{"outcome": outcomeSent, "method": "gesture_direct", "window_changed": true, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
			default:
				return map[string]any{"ok": true}
			}
		})

		ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
		resp := app.handleRPC(ctx, map[string]any{
			"jsonrpc": "2.0", "id": 1, "method": "tools/call",
			"params": map[string]any{
				"name": "phone_agent",
				"arguments": map[string]any{
					"goal": "在淘宝加购450元IPS10寸电子相册WiFi版32G",
					"tasks": []any{
						map[string]any{"name": "电子相册", "spec": "32G", "price": "450", "quantity": 1},
					},
				},
			},
		})
		result := resp["result"].(map[string]any)
		contents := result["content"].([]map[string]any)
		var hasImg bool
		var jsonText string
		for _, c := range contents {
			if c["type"] == "image" && c["data"] == "RFVBTF9TS1U=" {
				hasImg = true
			}
			if c["type"] == "text" {
				jsonText = c["text"].(string)
			}
		}
		if !hasImg {
			t.Fatalf("expected screenshot attached on unreadable Weex cart")
		}
		if cartJumpClicks != 1 {
			t.Fatalf("expected exactly 1 cart jump click after popup submit, got %d", cartJumpClicks)
		}
		var out map[string]any
		if err := json.Unmarshal([]byte(jsonText), &out); err != nil {
			t.Fatalf("unmarshal: %v", err)
		}
		if out["status"] != "need_user" || out["needs_visual_verify"] != true || out["add_action_submitted"] != true {
			t.Fatalf("expected need_user with needs_visual_verify=true and add_action_submitted=true, got %+v", out)
		}
		if out["add_to_cart_confirmed"] != withToast {
			t.Fatalf("expected add_to_cart_confirmed=%v, got %v", withToast, out["add_to_cart_confirmed"])
		}
		if evs, _ := out["blocked_events"].([]any); len(evs) != 2 {
			t.Fatalf("expected 2 block events (cart jump + verify_items while dual-btn SKU open), got %+v", out["blocked_events"])
		}
		if !strings.Contains(jsonText, `"sku_confirmed":true`) {
			t.Fatalf("expected sku_confirmed=true in trace, got %s", jsonText)
		}
	}

	t.Run("NoToastHonestFalse", func(t *testing.T) { runCase(t, false) })
	t.Run("WithToastConfirmedTrue", func(t *testing.T) { runCase(t, true) })
}

// TestPrematureVerifyItemsBlockedOnSearchAndFilterPage 验证任务全部 pending 且当前处于搜索/筛选页时提前调 verify_items 会被拦截且不触发 read_list。
func TestPrematureVerifyItemsBlockedOnSearchAndFilterPage(t *testing.T) {
	runCase := func(t *testing.T, tree string) {
		readListCalls := 0
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			_ = json.NewEncoder(w).Encode(map[string]any{
				"choices": []map[string]any{{"message": map[string]any{"content": `{"action":"verify_items"}`}}},
			})
		}, func(req bridgeRequest) any {
			if req.Action == "read_list" {
				readListCalls++
			}
			return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": tree}}
		})

		ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
		text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
			"goal": "搜索并加购电子相册",
			"tasks": []any{
				map[string]any{"name": "电子相册", "spec": "32G", "price": "450", "quantity": 1},
			},
		})
		if isErr {
			t.Fatalf("unexpected error: %s", text)
		}
		if readListCalls != 0 {
			t.Fatalf("must NOT call read_list on premature verify_items, got %d", readListCalls)
		}
		var out map[string]any
		if err := json.Unmarshal([]byte(text), &out); err != nil {
			t.Fatalf("unmarshal: %v", err)
		}
		if out["status"] != "stalled" {
			t.Fatalf("expected stalled after repeated premature verify_items, got %+v", out)
		}
		if !strings.Contains(text, "尚未进入商品详情页完成加购") {
			t.Fatalf("expected clear premature verify block reason, got %s", text)
		}
	}

	t.Run("SearchResultPage", func(t *testing.T) {
		runCase(t, strings.Join([]string{
			`[1] TextView "综合" click [40,160,180,220]`,
			`[2] TextView "销量" click [220,160,360,220]`,
			`[3] TextView "筛选" click [880,160,1040,220]`,
			`[4] TextView "400-500" [40,260,300,320]`,
		}, "\n"))
	})
	t.Run("FilterPanelPage", func(t *testing.T) {
		runCase(t, strings.Join([]string{
			`[1] TextView "发货地" [40,200,260,260]`,
			`[2] TextView "江浙沪" click [260,280,440,340]`,
			`[3] TextView "重置" click [40,2100,480,2240]`,
			`[4] TextView "确定" click [520,2100,1040,2240]`,
		}, "\n"))
	})
}

// TestSendMessageIdempotencyBlocksDuplicateTypeAndSend 复现 X 私信给 Shihao Hou 发「你在干嘛呢。」重复发送 3 次的 bug：
// 输入 -> 点发送（输入框清空但气泡不在当前视口）-> 立刻判 verified 并记入账本 -> 后续重复输入/重复点击发送全部被硬拦截。
func TestSendMessageIdempotencyBlocksDuplicateTypeAndSend(t *testing.T) {
	chatEmptyInput := strings.Join([]string{
		`[1] TextView "Shihao Hou" [160,120,560,200]`,
		`[2] TextView "旧消息内容" [60,600,500,680]`,
		`[3] EditText "" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")
	chatWithDraft := strings.Join([]string{
		`[1] TextView "Shihao Hou" [160,120,560,200]`,
		`[2] TextView "旧消息内容" [60,600,500,680]`,
		`[3] EditText "你在干嘛呢。" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")

	var (
		mu        sync.Mutex
		llmStep   int
		typeCount int
		sendCount int
		curTree   = chatEmptyInput
	)
	replies := []string{
		`{"action":"type","node_id":3,"text":"你在干嘛呢。","reason":"输入私信内容"}`,
		`{"action":"click","node_id":4,"reason":"点击发送"}`,
		// 模拟原 bug：没滚到最新看不到气泡，模型抽风重复输入再发
		`{"action":"type","node_id":3,"text":"你在干嘛呢。","reason":"再输入一次"}`,
		`{"action":"click","node_id":4,"reason":"再点发送"}`,
		`{"action":"done","summary":"已发送私信"}`,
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
		case "type":
			typeCount++
			curTree = chatWithDraft
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 4, "tree": curTree}}
		case "click":
			if int(req.Params["node_id"].(float64)) == 4 {
				sendCount++
				// 模拟输入框清空但会话底部未滚到最新（气泡不在树里）
				curTree = chatEmptyInput
			}
			return map[string]any{"outcome": outcomeSent, "window_changed": false, "screen": map[string]any{"package": "com.twitter.android", "node_count": 4, "tree": curTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": "com.twitter.android", "node_count": 4, "tree": curTree}}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "在X给Shihao Hou发私信：你在干嘛呢。",
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if typeCount != 1 || sendCount != 1 {
		t.Fatalf("expected exactly 1 type and 1 send, got typeCount=%d sendCount=%d; out=%s", typeCount, sendCount, text)
	}
	if !strings.Contains(text, `"send_verified":true`) {
		t.Fatalf("expected send_verified=true via cleared input box, got %s", text)
	}
	if !strings.Contains(text, `"action":"send_message"`) || !strings.Contains(text, `"status":"verified"`) {
		t.Fatalf("expected verified send_message ledger entry, got %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if evs, _ := out["blocked_events"].([]any); len(evs) != 2 {
		t.Fatalf("expected 2 blocked events (duplicate type + duplicate empty send click), got %+v", out["blocked_events"])
	}
}

// TestSendMessageLedgerPersistsAcrossResumeAndAllowsDifferentText 验证 send_message 账本跨 resume 续跑保持防重，且允许在同一会话发送不同文本。
func TestSendMessageLedgerPersistsAcrossResumeAndAllowsDifferentText(t *testing.T) {
	chatEmpty := strings.Join([]string{
		`[1] TextView "Shihao Hou" [160,120,560,200]`,
		`[3] EditText "" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send" click [860,2100,1020,2220]`,
	}, "\n")
	makeDraft := func(msg string) string {
		return strings.Join([]string{
			`[1] TextView "Shihao Hou" [160,120,560,200]`,
			fmt.Sprintf(`[3] EditText %q hint="Start a message" edit click [40,2100,820,2220]`, msg),
			`[4] ImageButton desc="Send" click [860,2100,1020,2220]`,
		}, "\n")
	}

	var (
		mu       sync.Mutex
		phase    = 1
		llmStep  int
		sentMsgs []string
		lastText string
		curTree  = chatEmpty
	)
	round1 := []string{
		`{"action":"type","node_id":3,"text":"你在干嘛呢。","submit":true,"reason":"发送第一条"}`,
		`{"action":"need_user","summary":"请确认是否还有补充"}`,
	}
	round2 := []string{
		// 续跑试图重发同一句话 -> 必须被账本拦截
		`{"action":"type","node_id":3,"text":"你在干嘛呢。","submit":true,"reason":"误重发"}`,
		// 续跑发送不同内容 -> 必须放行
		`{"action":"type","node_id":3,"text":"晚点聊","submit":true,"reason":"发新消息"}`,
		`{"action":"done","summary":"完成"}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		p := phase
		i := llmStep
		llmStep++
		mu.Unlock()
		list := round1
		if p == 2 {
			list = round2
		}
		if i >= len(list) {
			i = len(list) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": list[i]}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		if req.Action == "type" {
			txt, _ := req.Params["text"].(string)
			lastText = txt
			if req.Params["submit"] == true {
				sentMsgs = append(sentMsgs, txt)
				curTree = chatEmpty + "\n" + fmt.Sprintf(`[9] TextView %q [200,1500,900,1600]`, txt)
			} else {
				curTree = makeDraft(lastText)
			}
			return map[string]any{"outcome": outcomeSent, "window_changed": true, "screen": map[string]any{"package": "com.twitter.android", "node_count": 5, "tree": curTree}}
		}
		return map[string]any{"screen": map[string]any{"package": "com.twitter.android", "node_count": 4, "tree": curTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text1, isErr1 := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "给Shihao Hou发消息",
		"verify_write": false,
	})
	if isErr1 {
		t.Fatalf("round 1 error: %s", text1)
	}
	var out1 map[string]any
	_ = json.Unmarshal([]byte(text1), &out1)
	resumeID, _ := out1["resume_id"].(string)
	if resumeID == "" {
		t.Fatalf("expected resume_id from round 1, got %+v", out1)
	}

	mu.Lock()
	phase = 2
	llmStep = 0
	mu.Unlock()

	text2, isErr2 := callTool(t, app, ctx, "phone_agent", map[string]any{
		"resume_id":    resumeID,
		"verify_write": false,
	})
	if isErr2 {
		t.Fatalf("round 2 error: %s", text2)
	}
	if len(sentMsgs) != 2 || sentMsgs[0] != "你在干嘛呢。" || sentMsgs[1] != "晚点聊" {
		t.Fatalf("expected exactly [你在干嘛呢。, 晚点聊], got %v; out2=%s", sentMsgs, text2)
	}
}

// TestVisionFallbackDismissesPopupAndResumesTreeMode 复现小象超市 6 空壳调查弹窗：
// 自动拍带网格截图并发送多模态消息 -> 模型看图坐标点击关闭 ×（透传 coord_space/screenshot_id）->
// 恢复可读「我的」页面后自动退出视觉模式，下一步恢复纯文本请求完成 done。
func TestVisionFallbackDismissesPopupAndResumesTreeMode(t *testing.T) {
	popupTree := strings.Join([]string{
		`[1] FrameLayout [0,0,1080,2400]`,
		`[2] ViewGroup [40,300,1040,2100]`,
		`[3] FrameLayout [40,300,1040,2100]`,
		`[4] View [80,400,1000,1900]`,
		`[5] ImageView [480,1950,600,2070]`,
		`[6] ViewGroup [0,2200,1080,2400]`,
	}, "\n")
	mineTree := strings.Join([]string{
		`[10] TextView "我的" [40,120,200,200]`,
		`[11] TextView "待收货 1" [40,400,320,480]`,
		`[12] TextView "会员中心" [40,560,360,640]`,
	}, "\n")

	var (
		mu              sync.Mutex
		llmCall         int
		seenContentKind []string
		clickParams     map[string]any
		shotCalled      int
		curTree         = popupTree
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Messages []struct {
				Role    string `json:"role"`
				Content any    `json:"content"`
			} `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		kind := "other"
		if len(body.Messages) >= 2 {
			switch body.Messages[1].Content.(type) {
			case string:
				kind = "string"
			case []any:
				kind = "multimodal"
			}
		}
		mu.Lock()
		seenContentKind = append(seenContentKind, kind)
		i := llmCall
		llmCall++
		mu.Unlock()
		reply := `{"action":"done","summary":"已关闭弹窗并进入我的页面"}`
		if i == 0 {
			reply = `{"action":"click","x":480.2,"y":280.6,"reason":"关闭调查弹窗"}`
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "screenshot":
			shotCalled++
			return map[string]any{
				"base64":        "UE9QVVBfSU1H",
				"mime_type":     "image/jpeg",
				"screenshot_id": "s-popup",
				"image_width":   540,
				"image_height":  1200,
				"grid_step":     90,
			}
		case "click":
			clickParams = req.Params
			curTree = mineTree
			return map[string]any{"outcome": outcomeSent, "window_changed": true, "screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 3, "tree": curTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 6, "tree": curTree}}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "进小象超市我的页面",
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" || out["vision_fallback"] != "used" {
		t.Fatalf("expected status=done and vision_fallback=used, got %+v", out)
	}
	if vs, _ := out["vision_steps"].(float64); vs != 1 {
		t.Fatalf("expected vision_steps=1, got %v", out["vision_steps"])
	}
	if shotCalled != 1 {
		t.Fatalf("expected 1 screenshot captured, got %d", shotCalled)
	}
	if clickParams["coord_space"] != "screenshot" || clickParams["screenshot_id"] != "s-popup" {
		t.Fatalf("expected screenshot coord_space and screenshot_id forwarded, got %+v", clickParams)
	}
	if clickParams["x"] != float64(480) || clickParams["y"] != float64(281) {
		t.Fatalf("expected rounded coords (480,281), got (%v,%v)", clickParams["x"], clickParams["y"])
	}
	if len(seenContentKind) != 2 || seenContentKind[0] != "multimodal" || seenContentKind[1] != "string" {
		t.Fatalf("expected [multimodal, string] messages after popup dismissed, got %v", seenContentKind)
	}
}

// TestVisionFallbackReadsOutlookSelfDrawnListAndVerifiesScroll 复现 Outlook >8 个无文字空壳自绘邮件列表：
// 放宽 >8 节点空壳识别 -> 第 1 步看图滚屏 -> 动作后重拍第 2 张不同哈希截图验证 visual_changed=true -> 第 2 步看图汇总 done。
func TestVisionFallbackReadsOutlookSelfDrawnListAndVerifiesScroll(t *testing.T) {
	var lines []string
	for i := 1; i <= 12; i++ {
		lines = append(lines, fmt.Sprintf(`[%d] ViewGroup [0,%d,1080,%d]`, i, (i-1)*180, i*180))
	}
	outlookTree := strings.Join(lines, "\n")

	var (
		mu      sync.Mutex
		llmCall int
		shotSeq int
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmCall
		llmCall++
		mu.Unlock()
		reply := `{"action":"done","summary":"已读取两屏 Outlook 邮件列表"}`
		if i == 0 {
			reply = `{"action":"scroll","direction":"down","reason":"向下翻看更多邮件"}`
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "screenshot":
			shotSeq++
			b64 := "T1VUTE9PS19QMQ=="
			if shotSeq >= 2 {
				b64 = "T1VUTE9PS19QMg=="
			}
			return map[string]any{
				"base64":        b64,
				"mime_type":     "image/jpeg",
				"screenshot_id": fmt.Sprintf("s-ol-%d", shotSeq),
				"image_width":   540,
				"image_height":  1200,
				"grid_step":     90,
			}
		case "scroll":
			return map[string]any{"outcome": outcomeSent, "window_changed": false, "screen": map[string]any{"package": "com.microsoft.office.outlook", "node_count": 12, "tree": outlookTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": "com.microsoft.office.outlook", "node_count": 12, "tree": outlookTree}}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "查看 Outlook 邮件列表",
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" || out["vision_fallback"] != "used" {
		t.Fatalf("expected status=done and vision_fallback=used, got %+v", out)
	}
	if vs, _ := out["vision_steps"].(float64); vs != 1 {
		t.Fatalf("expected vision_steps=1, got %v", out["vision_steps"])
	}
	if !strings.Contains(text, `"vision_mode":true`) || !strings.Contains(text, `"visual_changed":true`) {
		t.Fatalf("expected vision_mode=true and visual_changed=true in trace, got %s", text)
	}
	if shotSeq != 2 {
		t.Fatalf("expected 2 screenshots (before + after scroll), got %d", shotSeq)
	}
}

// TestVisionFallbackGracefullyDegradesOnTextOnlyModel 复现纯文本模型（如 deepseek-chat）遇自绘页：
// 收到 HTTP 400 image_url 不支持时零崩溃、不空转 8 步，直接秒出带网格截图并标记 vision_fallback=model_no_vision。
func TestVisionFallbackGracefullyDegradesOnTextOnlyModel(t *testing.T) {
	var lines []string
	for i := 1; i <= 10; i++ {
		lines = append(lines, fmt.Sprintf(`[%d] ViewGroup [0,%d,1080,%d]`, i, (i-1)*200, i*200))
	}
	outlookTree := strings.Join(lines, "\n")

	var (
		mu         sync.Mutex
		shotCalled int
		llmCalled  int
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		llmCalled++
		mu.Unlock()
		w.WriteHeader(http.StatusBadRequest)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"error": map[string]any{"message": "unknown variant image_url, expected text"},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		if req.Action == "screenshot" {
			shotCalled++
			return map[string]any{
				"base64":        "REVFUFNFRUtfRkFMTEJBQ0s=",
				"mime_type":     "image/jpeg",
				"screenshot_id": "s-ds",
				"image_width":   540,
				"image_height":  1200,
				"grid_step":     90,
			}
		}
		return map[string]any{"screen": map[string]any{"package": "com.microsoft.office.outlook", "node_count": 10, "tree": outlookTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{
			"name": "phone_agent",
			"arguments": map[string]any{
				"goal":         "读取 Outlook 收件箱",
				"verify_write": false,
			},
		},
	})
	result := resp["result"].(map[string]any)
	contents := result["content"].([]map[string]any)
	var hasImg bool
	var jsonText string
	for _, c := range contents {
		if c["type"] == "image" && c["data"] == "REVFUFNFRUtfRkFMTEJBQ0s=" {
			hasImg = true
		}
		if c["type"] == "text" {
			jsonText = c["text"].(string)
		}
	}
	if !hasImg || shotCalled != 1 {
		t.Fatalf("expected cached grid screenshot attached without re-capturing, hasImg=%v shotCalled=%d", hasImg, shotCalled)
	}
	if llmCalled != 1 {
		t.Fatalf("expected immediate graceful degrade in 1 llm call, got %d", llmCalled)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(jsonText), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "need_user" || out["unreadable_page"] != true || out["vision_fallback"] != "model_no_vision" || out["needs_visual_verify"] != true {
		t.Fatalf("expected graceful need_user/model_no_vision response, got %+v", out)
	}
}

// TestVisionModeBlocksABABTabPingPongLoop 复现小象超市自绘页「全部 ↔ 进行中」来回切换 15 步：
// 即使坐标存在 ±5px 抖动且两张图哈希交替变化，第 4 次形成 A->B->A->B 时必须被硬拦截并提前 stalled。
func TestVisionModeBlocksABABTabPingPongLoop(t *testing.T) {
	emptyTree := strings.Join([]string{
		`[1] FrameLayout [0,0,1080,2400]`,
		`[2] ViewGroup [0,120,1080,2240]`,
	}, "\n")
	replies := []string{
		`{"action":"click","x":120,"y":260,"reason":"点全部标签"}`,
		`{"action":"click","x":280,"y":260,"reason":"点进行中标签"}`,
		`{"action":"click","x":124,"y":262,"reason":"再点全部标签"}`,
		`{"action":"click","x":276,"y":258,"reason":"再点进行中标签"}`,
		`{"action":"click","x":282,"y":261,"reason":"继续点进行中"}`,
		`{"action":"click","x":279,"y":259,"reason":"死磕进行中"}`,
	}
	var (
		mu         sync.Mutex
		llmCall    int
		shotSeq    int
		clickCount int
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmCall
		llmCall++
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
		case "screenshot":
			shotSeq++
			b64 := "VEFCX0Ex"
			if shotSeq%2 == 0 {
				b64 = "VEFCX0Iy"
			}
			return map[string]any{
				"base64":        b64,
				"mime_type":     "image/jpeg",
				"screenshot_id": fmt.Sprintf("s-tab-%d", shotSeq),
				"image_width":   540,
				"image_height":  1200,
				"grid_step":     90,
			}
		case "click":
			clickCount++
			return map[string]any{"outcome": outcomeSent, "window_changed": false, "screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 2, "tree": emptyTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 2, "tree": emptyTree}}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "查询小象超市订单状态和送达时间",
		"max_steps":    15,
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "stalled" {
		t.Fatalf("expected stalled on ABAB tab ping-pong loop, got %+v", out)
	}
	if clickCount != 3 {
		t.Fatalf("expected 4th ABAB click blocked (only 3 real clicks), got %d", clickCount)
	}
	if vs, _ := out["vision_steps"].(float64); vs != 3 {
		t.Fatalf("expected vision_steps=3, got %v", out["vision_steps"])
	}
	if rid, _ := out["resume_id"].(string); rid == "" {
		t.Fatalf("expected resume_id on stalled loop, got %+v", out)
	}
	if !strings.Contains(text, "来回切换") {
		t.Fatalf("expected clear ping-pong block reason in blocked_events, got %s", text)
	}
}

// TestVisionModeBlocksDeadSameCoordAreaAfterNoChange 验证视觉点击后截图哈希零变化时，
// 下一步点击相邻像素（同 48px 桶）会被 deadVisionClicks 立即拦截，改点有效区域正常推进。
func TestVisionModeBlocksDeadSameCoordAreaAfterNoChange(t *testing.T) {
	emptyTree := `[1] FrameLayout [0,0,1080,2400]`
	replies := []string{
		`{"action":"click","x":300,"y":500,"reason":"点无效区域"}`,
		`{"action":"click","x":306,"y":504,"reason":"微调再点同区域"}`,
		`{"action":"click","x":300,"y":820,"reason":"改点下方订单卡片"}`,
		`{"action":"done","summary":"订单已送达，15:20签收"}`,
	}
	var (
		mu         sync.Mutex
		llmCall    int
		realClicks [][2]int
		shotVal    = "U0FNRV9G UkFNRQ=="
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmCall
		llmCall++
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
		case "screenshot":
			return map[string]any{
				"base64":        shotVal,
				"mime_type":     "image/jpeg",
				"screenshot_id": "s-dead",
				"image_width":   540,
				"image_height":  1200,
				"grid_step":     90,
			}
		case "click":
			x := int(req.Params["x"].(float64))
			y := int(req.Params["y"].(float64))
			realClicks = append(realClicks, [2]int{x, y})
			if y > 700 {
				shotVal = "TUVOVV9DSEFOR0VE"
			}
			return map[string]any{"outcome": outcomeSent, "window_changed": false, "screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 1, "tree": emptyTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 1, "tree": emptyTree}}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "进小象订单详情",
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	_ = json.Unmarshal([]byte(text), &out)
	if out["status"] != "done" {
		t.Fatalf("expected done after switching away from dead coord area, got %+v", out)
	}
	if len(realClicks) != 2 || realClicks[0] != [2]int{300, 500} || realClicks[1] != [2]int{300, 820} {
		t.Fatalf("expected 2nd nearby dead click blocked, got realClicks=%v", realClicks)
	}
	if !strings.Contains(text, "刚才点击后截图完全无变化") {
		t.Fatalf("expected dead vision area block reason, got %s", text)
	}
}

// TestIncompleteDoneDowngradedToPartialWithResumeAndScreenshot 验证主循环和步数耗尽汇总回合遇到「未获取到」类结果时绝不误报 done，自动降级为 partial。
func TestIncompleteDoneDowngradedToPartialWithResumeAndScreenshot(t *testing.T) {
	t.Run("MainLoopIncompleteDone", func(t *testing.T) {
		var closeCalled bool
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			_ = json.NewEncoder(w).Encode(map[string]any{
				"choices": []map[string]any{{"message": map[string]any{
					"content": `{"action":"done","summary":"未获取到订单状态和送达时间","items":[{"title":"小象订单","status":"未获取到"}]}`,
				}}},
			})
		}, func(req bridgeRequest) any {
			if req.Action == "close_app" {
				closeCalled = true
				return map[string]any{"ok": true}
			}
			if req.Action == "screenshot" {
				return map[string]any{"base64": "UEFSVElBTA==", "mime_type": "image/jpeg", "screenshot_id": "s-part", "image_width": 540, "image_height": 1200}
			}
			return map[string]any{"screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 2, "tree": "[1] ViewGroup [0,0,1080,2400]"}}
		})

		ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
		resp := app.handleRPC(ctx, map[string]any{
			"jsonrpc": "2.0", "id": 1, "method": "tools/call",
			"params": map[string]any{
				"name": "phone_agent",
				"arguments": map[string]any{
					"app":          "小象超市",
					"goal":         "查询订单状态和送达时间",
					"close_app":    true,
					"verify_write": false,
				},
			},
		})
		result := resp["result"].(map[string]any)
		contents := result["content"].([]map[string]any)
		var jsonText string
		for _, c := range contents {
			if c["type"] == "text" {
				jsonText = c["text"].(string)
			}
		}
		var out map[string]any
		_ = json.Unmarshal([]byte(jsonText), &out)
		if out["status"] != "partial" {
			t.Fatalf("expected status=partial instead of misleading done, got %+v", out)
		}
		if reason, _ := out["incomplete_reason"].(string); reason == "" {
			t.Fatalf("expected non-empty incomplete_reason, got %+v", out)
		}
		if rid, _ := out["resume_id"].(string); rid == "" {
			t.Fatalf("expected resume_id on partial result, got %+v", out)
		}
		if closeCalled {
			t.Fatalf("must NOT close app on partial result so caller can resume")
		}
	})

	t.Run("MaxStepsFinalSummaryIncompleteDone", func(t *testing.T) {
		var (
			mu      sync.Mutex
			llmCall int
		)
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			mu.Lock()
			i := llmCall
			llmCall++
			mu.Unlock()
			reply := `{"action":"scroll","direction":"down","reason":"向下查看"}`
			if i >= 1 {
				reply = `{"action":"done","summary":"步数用尽，未能读取到送达时间","items":[{"title":"订单","status":"未获取到"}]}`
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
			})
		}, func(req bridgeRequest) any {
			if req.Action == "scroll" {
				return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 2, "tree": `[1] TextView "订单列表" [40,120,400,200]`}}
			}
			return map[string]any{"screen": map[string]any{"package": "com.sankuai.grocery", "node_count": 2, "tree": `[1] TextView "订单列表" [40,120,400,200]`}}
		})

		ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
		text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
			"goal":         "查询订单送达时间",
			"max_steps":    1,
			"verify_write": false,
		})
		if isErr {
			t.Fatalf("unexpected error: %s", text)
		}
		var out map[string]any
		_ = json.Unmarshal([]byte(text), &out)
		if out["status"] != "partial" {
			t.Fatalf("expected status=partial when final summary after max_steps is incomplete, got %+v", out)
		}
	})
}

// TestSearchTypeSubmitNeverWritesSendMessageLedger 复现大众点评搜索提交时误将搜索词写入 send_message 账本与 findings 的问题。
func TestSearchTypeSubmitNeverWritesSendMessageLedger(t *testing.T) {
	searchPage := strings.Join([]string{
		`[1] EditText "" hint="输入商户名、地点或菜名" #com.dianping.v1:id/search_keyword_edit edit click [80,120,820,210]`,
		`[2] Button "搜索" click [840,120,1000,210]`,
		`[3] TextView "热门搜索" [40,260,300,320]`,
	}, "\n")
	resultPage := strings.Join([]string{
		`[1] EditText "北京超极合生汇" hint="输入商户名、地点或菜名" #com.dianping.v1:id/search_keyword_edit edit click [80,120,820,210]`,
		`[2] TextView "宽板凳老灶火锅 4.8分 ¥120/人" [40,320,980,460]`,
		`[3] TextView "综合" [40,240,180,300]`,
		`[4] TextView "筛选" [820,240,980,300]`,
	}, "\n")

	var (
		mu        sync.Mutex
		llmCall   int
		typeCount int
		curTree   = searchPage
	)
	replies := []string{
		`{"action":"type","node_id":1,"text":"北京超极合生汇","submit":true,"reason":"搜索北京超极合生汇美食"}`,
		// 再次输入同一搜索词必须不被 send_message 账本拦截
		`{"action":"type","node_id":1,"text":"北京超极合生汇","submit":true,"reason":"重新搜索确认"}`,
		`{"action":"done","summary":"搜索完成","items":[{"title":"宽板凳老灶火锅","status":"4.8分"}]}`,
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := llmCall
		llmCall++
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
		if req.Action == "type" {
			typeCount++
			curTree = resultPage
			return map[string]any{
				"outcome":        outcomeSent,
				"window_changed": true,
				"screen":         map[string]any{"package": "com.dianping.v1", "node_count": 4, "tree": curTree},
			}
		}
		return map[string]any{"screen": map[string]any{"package": "com.dianping.v1", "node_count": 3, "tree": curTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "在大众点评搜北京超极合生汇美食，汇报评分高的前几家",
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if typeCount != 2 {
		t.Fatalf("expected search type to execute twice without send_message block, got %d; out=%s", typeCount, text)
	}
	if strings.Contains(text, `"send_message"`) || strings.Contains(text, "已发送消息") {
		t.Fatalf("search input must NOT be recorded as send_message ledger or finding, got %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if ledger, ok := out["ledger"].([]any); ok && len(ledger) > 0 {
		t.Fatalf("expected empty ledger after search submit, got %+v", ledger)
	}
}

// TestConsecutiveScrollWithoutCollectInterceptsAndGuidesReadList 复现大众点评列表页连续 scroll 不调 read_list -> 第 3 次被拦截并引导采集。
func TestConsecutiveScrollWithoutCollectInterceptsAndGuidesReadList(t *testing.T) {
	makeScreen := func(idx int) map[string]any {
		return map[string]any{
			"package":    "com.dianping.v1",
			"node_count": 4,
			"tree": strings.Join([]string{
				`[1] TextView "综合" [40,220,180,280]`,
				`[2] TextView "筛选" [820,220,980,280]`,
				fmt.Sprintf(`[3] TextView "餐厅%d 4.8分 ¥110/人" [40,340,980,480]`, idx),
			}, "\n"),
		}
	}

	var (
		mu          sync.Mutex
		llmCall     int
		scrollCount int
		readListCnt int
		sawGuide    bool
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		var reqBody struct {
			Messages []struct {
				Content string `json:"content"`
			} `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&reqBody)
		prompt := ""
		if len(reqBody.Messages) > 1 {
			prompt = reqBody.Messages[1].Content
		}
		mu.Lock()
		i := llmCall
		llmCall++
		if strings.Contains(prompt, "read_list") && strings.Contains(prompt, "已拦截继续空翻") {
			sawGuide = true
		}
		mu.Unlock()

		var reply string
		switch i {
		case 0, 1, 2:
			reply = `{"action":"scroll","direction":"down","reason":"向下翻看更多餐厅"}`
		case 3:
			reply = `{"action":"read_list","max_scrolls":2,"reason":"批量采集餐厅列表"}`
		default:
			reply = `{"action":"done","summary":"已采集到评分较高的餐厅","items":[{"title":"宽板凳老灶火锅","status":"4.8分"},{"title":"西贝莜面村","status":"4.7分"}]}`
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "scroll":
			scrollCount++
			return map[string]any{"outcome": outcomeSent, "window_changed": true, "screen": makeScreen(scrollCount + 1)}
		case "read_list":
			readListCnt++
			return map[string]any{
				"outcome": outcomeSent,
				"items": []any{
					map[string]any{"text": "宽板凳老灶火锅 4.8分 ¥120/人"},
					map[string]any{"text": "西贝莜面村 4.7分 ¥98/人"},
				},
				"screen": makeScreen(99),
			}
		default:
			return map[string]any{"screen": makeScreen(1)}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "搜北京超极合生汇美食，汇报评分高的前几家",
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if scrollCount != 2 || readListCnt != 1 {
		t.Fatalf("expected 2 scrolls before intercept and 1 read_list, got scroll=%d read_list=%d; out=%s", scrollCount, readListCnt, text)
	}
	if !sawGuide {
		t.Fatalf("expected LLM prompt to receive read_list guard feedback")
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" {
		t.Fatalf("expected status=done, got %+v", out)
	}
	if evs, _ := out["blocked_events"].([]any); len(evs) == 0 {
		t.Fatalf("expected blocked_events to record scroll intercept, got %+v", out)
	}
}

// TestReadListEmptyFallbackAllowsNotedScrollAndMergesItems 验证 read_list 空返回后切换为引导 note/点击、带 note 滚动重置计数，以及多轮采集去重合并。
func TestReadListEmptyFallbackAllowsNotedScrollAndMergesItems(t *testing.T) {
	t.Run("MergeDedupAndLimit", func(t *testing.T) {
		a := []any{
			map[string]any{"text": "甲店 4.8分"},
			map[string]any{"text": "乙店 4.7分"},
		}
		b := []any{
			map[string]any{"text": "乙店 4.7分"},
			map[string]any{"text": "丙店 4.9分"},
			map[string]any{"text": "丁店 4.6分"},
		}
		merged := mergeCollectedItems(a, b, 3)
		if len(merged) != 3 {
			t.Fatalf("expected 3 merged items, got %d: %+v", len(merged), merged)
		}
		gotJSON := string(compactJSON(merged))
		if !strings.Contains(gotJSON, "甲店") || !strings.Contains(gotJSON, "乙店") || !strings.Contains(gotJSON, "丙店") || strings.Contains(gotJSON, "丁店") {
			t.Fatalf("unexpected merged order/limit result: %s", gotJSON)
		}
	})

	t.Run("EmptyReadListAndNotedScrollReset", func(t *testing.T) {
		makeScreen := func(idx int) map[string]any {
			return map[string]any{
				"package":    "com.dianping.v1",
				"node_count": 3,
				"tree":       fmt.Sprintf(`[1] TextView "门店卡片%d 4.8分" [40,300,980,450]`, idx),
			}
		}
		var (
			mu         sync.Mutex
			llmCall    int
			scrollCnt  int
			sawEmptyFB bool
		)
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			var reqBody struct {
				Messages []struct {
					Content string `json:"content"`
				} `json:"messages"`
			}
			_ = json.NewDecoder(r.Body).Decode(&reqBody)
			prompt := ""
			if len(reqBody.Messages) > 1 {
				prompt = reqBody.Messages[1].Content
			}
			mu.Lock()
			i := llmCall
			llmCall++
			if strings.Contains(prompt, "本页 read_list 无返回") {
				sawEmptyFB = true
			}
			mu.Unlock()

			var reply string
			switch i {
			case 0:
				reply = `{"action":"read_list","max_scrolls":2,"reason":"尝试采集"}`
			case 1:
				reply = `{"action":"scroll","direction":"down","note":"记录门店1 4.8分","reason":"边记边滚"}`
			case 2:
				reply = `{"action":"scroll","direction":"down","reason":"再滚第1次"}`
			case 3:
				reply = `{"action":"scroll","direction":"down","reason":"再滚第2次"}`
			case 4:
				reply = `{"action":"scroll","direction":"down","reason":"无note第3次应被拦"}`
			default:
				reply = `{"action":"done","summary":"已记录门店1 4.8分","items":[{"title":"门店1","status":"4.8分"}]}`
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
			})
		}, func(req bridgeRequest) any {
			mu.Lock()
			defer mu.Unlock()
			switch req.Action {
			case "read_list":
				return map[string]any{"outcome": outcomeSent, "items": []any{}, "screen": makeScreen(1)}
			case "scroll":
				scrollCnt++
				return map[string]any{"outcome": outcomeSent, "window_changed": true, "screen": makeScreen(scrollCnt + 1)}
			default:
				return map[string]any{"screen": makeScreen(1)}
			}
		})

		ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
		text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
			"goal":         "浏览门店信息",
			"verify_write": false,
		})
		if isErr {
			t.Fatalf("unexpected error: %s", text)
		}
		// case 1(带note->计数1), case 2(计数2), case 3(被拦!) — 若 note 重置生效则 case 1 执行后为 1，case 2 为 2，case 3 拦截
		if scrollCnt != 2 || !sawEmptyFB {
			t.Fatalf("expected 2 scrolls before empty-read_list fallback intercept and empty feedback, got scrollCnt=%d sawEmptyFB=%v; out=%s", scrollCnt, sawEmptyFB, text)
		}
	})
}

// TestBadModelResponseReturnsCollectedItemsAsPartial 复现大众点评 read_list 采集 17 家后模型输出截断/解析失败 -> 降级返回 partial + 顶层 items。
func TestBadModelResponseReturnsCollectedItemsAsPartial(t *testing.T) {
	items := make([]any, 0, 17)
	for i := 1; i <= 17; i++ {
		items = append(items, map[string]any{"text": fmt.Sprintf("餐厅%d 4.%d分 ¥%d/人", i, 10-(i%5), 80+i)})
	}
	screen := map[string]any{
		"package":    "com.dianping.v1",
		"node_count": 3,
		"tree":       `[1] TextView "宽板凳老灶火锅 4.8分" [40,300,980,440]`,
	}

	var (
		mu             sync.Mutex
		llmCall        int
		seenMaxTokens  []int
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		var reqBody struct {
			MaxTokens int `json:"max_tokens"`
		}
		_ = json.NewDecoder(r.Body).Decode(&reqBody)
		mu.Lock()
		i := llmCall
		llmCall++
		seenMaxTokens = append(seenMaxTokens, reqBody.MaxTokens)
		mu.Unlock()

		reply := `{"action":"read_list","max_scrolls":2,"reason":"采集餐厅列表"}`
		if i >= 1 {
			// 模拟超长 JSON 被截断、无法闭合
			reply = `{"action":"done","summary":"评分最高的餐厅有","items":[{"title":"餐厅1","status":"4.9分"}`
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
		})
	}, func(req bridgeRequest) any {
		if req.Action == "read_list" {
			return map[string]any{"outcome": outcomeSent, "items": items, "screen": screen}
		}
		return map[string]any{"screen": screen}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "搜北京超极合生汇美食，汇报评分高的前几家",
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("expected non-error partial result when items are already collected, got error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "partial" {
		t.Fatalf("expected status=partial, got %+v", out)
	}
	if out["incomplete_reason"] != "local_agent_bad_response" {
		t.Fatalf("expected incomplete_reason=local_agent_bad_response, got %+v", out)
	}
	if gotItems, _ := out["items"].([]any); len(gotItems) != 17 {
		t.Fatalf("expected 17 top-level items, got %d; out=%s", len(gotItems), text)
	}
	if rid, _ := out["resume_id"].(string); rid == "" {
		t.Fatalf("expected resume_id on partial result, got %+v", out)
	}
	if len(seenMaxTokens) < 2 || seenMaxTokens[1] < 1536 {
		t.Fatalf("expected expanded max_tokens>=1536 after read_list collection, got %+v", seenMaxTokens)
	}
}

// TestBadModelResponseRetrySucceedsWithCompactPrompt 验证解析失败重试时带精简提示并可在第二次正常返回 done。
func TestBadModelResponseRetrySucceedsWithCompactPrompt(t *testing.T) {
	items := []any{
		map[string]any{"text": "宽板凳老灶火锅 4.8分 ¥120/人"},
		map[string]any{"text": "西贝莜面村 4.7分 ¥98/人"},
	}
	screen := map[string]any{
		"package":    "com.dianping.v1",
		"node_count": 3,
		"tree":       `[1] TextView "宽板凳老灶火锅 4.8分" [40,300,980,440]`,
	}

	var (
		mu         sync.Mutex
		llmCall    int
		sawCompact bool
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		var reqBody struct {
			Messages []struct {
				Content string `json:"content"`
			} `json:"messages"`
		}
		_ = json.NewDecoder(r.Body).Decode(&reqBody)
		mu.Lock()
		i := llmCall
		llmCall++
		for _, m := range reqBody.Messages {
			if strings.Contains(m.Content, "精简 summary") {
				sawCompact = true
			}
		}
		mu.Unlock()

		var reply string
		switch i {
		case 0:
			reply = `{"action":"read_list","max_scrolls":2,"reason":"采集餐厅列表"}`
		case 1:
			reply = `{"action":"done","summary":"被截断`
		default:
			reply = `{"action":"done","summary":"评分前两家：宽板凳老灶火锅4.8分、西贝莜面村4.7分","items":[{"title":"宽板凳老灶火锅","status":"4.8分"},{"title":"西贝莜面村","status":"4.7分"}]}`
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{{"message": map[string]any{"content": reply}}},
		})
	}, func(req bridgeRequest) any {
		if req.Action == "read_list" {
			return map[string]any{"outcome": outcomeSent, "items": items, "screen": screen}
		}
		return map[string]any{"screen": screen}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "搜美食汇报前几家",
		"verify_write": false,
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" || !sawCompact {
		t.Fatalf("expected status=done and compact retry prompt, sawCompact=%v out=%s", sawCompact, text)
	}
	if gotItems, _ := out["items"].([]any); len(gotItems) != 2 {
		t.Fatalf("expected 2 items, got %d; out=%s", len(gotItems), text)
	}
}

// TestTaobaoHalfSheetSkuBlocksWrongPriceAndNeverPrematurelyLocksLedger 复现 2026-12-25 淘宝电子相册实测问题：
// 1. 详情页点击「加入购物车」弹出半屏 SKU 窗（底层仍残留 店铺/客服/收藏 节点）绝不提前记 acted 锁死幂等；
// 2. 在 SKU 弹窗选到 ¥499 款（目标 ¥450）点击确认加购，必须被价格校验拦截阻止误加；
// 3. 切换为 ¥450 32G 规格后点击确认提交成功，且 task.evidence 干净不含底栏导航文字。
func TestTaobaoHalfSheetSkuBlocksWrongPriceAndNeverPrematurelyLocksLedger(t *testing.T) {
	detailTree := strings.Join([]string{
		`[1] TextView "电子相册 WiFi触屏 32G ¥450-499" [40,300,1040,420]`,
		`[2] LinearLayout "底栏" [0,2080,1080,2260]`,
		`[3] TextView "店铺" click [40,2100,140,2240]`,
		`[4] TextView "客服" click [160,2100,260,2240]`,
		`[5] TextView "购物车" click [280,2100,400,2240]`,
		`[6] TextView "加入购物车" click [460,2100,760,2240]`,
		`[7] TextView "立即购买" click [780,2100,1040,2240]`,
	}, "\n")
	// 淘宝半屏 SKU 弹窗（底层店铺/客服仍残留在树里，且初始选中 499 元款）
	halfSheetWrongPrice := strings.Join([]string{
		`[3] TextView "店铺" click [40,2100,140,2240]`,
		`[4] TextView "客服" click [160,2100,260,2240]`,
		`[20] ImageView "关闭" #btn_close click [960,620,1040,700]`,
		`[21] TextView "¥499" [260,640,480,720]`,
		`[22] TextView "已选：柯达1012W 32G" [260,740,860,800]`,
		`[23] TextView "颜色分类" [40,860,300,920]`,
		`[24] TextView "IPS10寸 WiFi版 32G" click [40,940,560,1020]`,
		`[25] TextView "加入购物车" click [60,2100,520,2240]`,
	}, "\n")
	halfSheetRightPrice := strings.Join([]string{
		`[3] TextView "店铺" click [40,2100,140,2240]`,
		`[20] ImageView "关闭" #btn_close click [960,620,1040,700]`,
		`[21] TextView "¥450" [260,640,480,720]`,
		`[22] TextView "已选：IPS10寸 WiFi版 32G" [260,740,860,800]`,
		`[23] TextView "颜色分类" [40,860,300,920]`,
		`[25] TextView "加入购物车" click [60,2100,520,2240]`,
	}, "\n")
	afterSubmitTree := detailTree + "\n" + `[30] TextView "已加入购物车" [300,1200,780,1280]`
	cartTree := strings.Join([]string{
		`[40] LinearLayout "条目1" [0,300,1080,520]`,
		`[41] TextView "电子相册 IPS10寸 WiFi版 32G" [200,320,980,400]`,
		`[42] TextView "¥450" [200,420,360,480]`,
		`[43] TextView "1" [820,420,880,480]`,
		`[44] TextView "全选" [40,2120,160,2220]`,
		`[45] TextView "合计 ¥450" [400,2120,700,2220]`,
		`[46] TextView "去结算" click [740,2100,1040,2240]`,
	}, "\n")

	if !isSkuPickerOpened(detailTree, halfSheetWrongPrice) {
		t.Fatalf("Taobao half-sheet SKU popup with residual background nav must be detected by isSkuPickerOpened")
	}
	if ok, _ := checkSkuSubmitBinding(halfSheetWrongPrice, targetConstraint{Name: "电子相册", Spec: "32G", Price: "450", Quantity: 1}); ok {
		t.Fatalf("¥499 SKU popup must be rejected when target price is ¥450")
	}

	var (
		mu             sync.Mutex
		llmStep        int
		wrongSubmitHit int
		curTree        = detailTree
	)
	replies := []string{
		// 1. 详情页点底栏「加入购物车」-> 弹半屏 SKU 窗（不得误记 acted）
		`{"action":"click","node_id":6,"reason":"点加入购物车"}`,
		// 2. 在 499 元 SKU 窗里直接点提交 -> 必须被价格校验拦截，不得发出点击
		`{"action":"click","node_id":25,"reason":"尝试加购499元"}`,
		// 3. 切换选中 IPS10寸 WiFi版 32G (¥450)
		`{"action":"click","node_id":24,"reason":"选450元32G规格"}`,
		// 4. 在 450 元 SKU 窗点击确认加入购物车 -> 放行并成功提交
		`{"action":"click","node_id":25,"reason":"确认加入购物车"}`,
		// 5. 去购物车核验
		`{"action":"click","node_id":5,"reason":"进入购物车"}`,
		`{"action":"verify_items","reason":"核验购物车"}`,
		`{"action":"done","summary":"已加购电子相册 32G ¥450 x1 并核验通过"}`,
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
			return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		case "click":
			nid := int(req.Params["node_id"].(float64))
			switch nid {
			case 6:
				curTree = halfSheetWrongPrice
			case 24:
				curTree = halfSheetRightPrice
			case 25:
				if curTree == halfSheetWrongPrice {
					wrongSubmitHit++
				} else {
					curTree = afterSubmitTree
				}
			case 5:
				curTree = cartTree
			}
			return map[string]any{"outcome": outcomeSent, "method": "gesture_direct", "window_changed": true, "screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": curTree}}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "在淘宝加购 IPS10寸 WiFi版 32G ¥450 电子相册",
		"verify_write": true,
		"tasks": []any{
			map[string]any{"name": "电子相册", "spec": "32G", "price": "450", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if wrongSubmitHit != 0 {
		t.Fatalf("¥499 SKU submit must be blocked before clicking phone, got %d clicks", wrongSubmitHit)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "done" {
		t.Fatalf("expected status=done after switching to ¥450 and verifying cart, got %+v", out)
	}
	if !strings.Contains(text, "规格/价格校验拦截") {
		t.Fatalf("expected price guard block event in response, got %s", text)
	}
	if strings.Contains(text, "店铺 客服") {
		t.Fatalf("task evidence must not contain garbage bottom nav bar text, got %s", text)
	}
}

// TestTaobaoSplitPriceAndCouponBuyGuardNeverMarksActedOnOpenSku 复现 2026-12-25 v1.8.7 淘宝实测问题：
// 1. 淘宝把 "￥" 与 "499" 拆成相邻两个 TextView，且含 "10.1英寸" 干扰小数 -> extractTreePrices 精准识别 499 并拦截；
// 2. 只加购不下单任务中，点「领券购买」被直接拦截，不跑进确认订单页；
// 3. 停在半屏 SKU 弹窗（底部「加入购物车 / 领券购买」仍在）时，绝不提前写入 acted 或 ledger。
func TestTaobaoSplitPriceAndCouponBuyGuardNeverMarksActedOnOpenSku(t *testing.T) {
	splitPriceSkuTree := strings.Join([]string{
		`[3] TextView "店铺" click [40,2100,140,2240]`,
		`[4] TextView "客服" click [160,2100,260,2240]`,
		`[20] ImageView "关闭" #btn_close click [960,620,1040,700]`,
		`[21] TextView "￥" [240,640,280,720]`,
		`[22] TextView "499" [280,640,420,720]`,
		`[23] TextView "已选：柯达1012W 10.1英寸WiFi触屏款32G" [240,740,980,800]`,
		`[24] TextView "颜色分类" [40,860,300,920]`,
		`[25] TextView "加入购物车" click [60,2100,520,2240]`,
		`[26] TextView "领券购买" click [540,2100,1020,2240]`,
	}, "\n")

	prices := extractTreePrices(splitPriceSkuTree)
	if len(prices) != 1 || prices[0] != 499 {
		t.Fatalf("expected split price [499] ignoring 10.1英寸, got %v", prices)
	}
	if !isSkuPickerScreen(splitPriceSkuTree) {
		t.Fatalf("Taobao half-sheet SKU with 关闭 + 加入购物车/领券购买 must be detected by isSkuPickerScreen")
	}
	if ok, _ := checkSkuSubmitBinding(splitPriceSkuTree, targetConstraint{Name: "电子相册", Spec: "32G", Price: "450", Quantity: 1}); ok {
		t.Fatalf("split-node ¥499 SKU must be blocked against target ¥450")
	}

	var (
		mu          sync.Mutex
		llmStep     int
		phoneClicks int
	)
	replies := []string{
		// 1. 试图点「领券购买」-> 必须拦截，不点手机
		`{"action":"click","node_id":26,"reason":"点领券购买"}`,
		// 2. 试图在 499 元半屏 SKU 窗点「加入购物车」-> 必须被价格校验拦截，不点手机、不写 acted
		`{"action":"click","node_id":25,"reason":"尝试加购499元"}`,
		// 3. 如实回报 need_user（未加购）
		`{"action":"need_user","summary":"当前仅见柯达499元款，与目标450元不符，未加购"}`,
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
		if req.Action == "click" {
			phoneClicks++
		}
		if req.Action == "screenshot" {
			return map[string]any{"base64": "U0tVX0JMT0NL", "mime_type": "image/jpeg", "screenshot_id": "s-blk"}
		}
		return map[string]any{"screen": map[string]any{"package": "com.taobao.taobao", "node_count": 10, "tree": splitPriceSkuTree}}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":         "搜索电子相册，选 IPS10寸 WiFi版 32G ¥450，只加购不下单",
		"verify_write": true,
		"tasks": []any{
			map[string]any{"name": "电子相册", "spec": "32G", "price": "450", "quantity": 1},
		},
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if phoneClicks != 0 {
		t.Fatalf("both 领券购买 and ¥499 submit must be blocked before clicking phone, got %d clicks", phoneClicks)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if _, hasLedger := out["ledger"]; hasLedger {
		t.Fatalf("ledger must remain empty when SKU not submitted, got %+v", out["ledger"])
	}
	if !strings.Contains(text, "严禁下单") || !strings.Contains(text, "规格/价格校验拦截") {
		t.Fatalf("expected both checkout block and price block in blocked_events, got %s", text)
	}
}
