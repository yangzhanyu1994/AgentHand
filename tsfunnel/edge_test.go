package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
)

func TestEdgeTextSelector(t *testing.T) {
	chatEmptyInput := strings.Join([]string{
		`[1] TextView "Demo User" [160,120,560,200]`,
		`[2] TextView "旧消息内容" [60,600,500,680]`,
		`[3] EditText "" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send to Alex" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")
	chatWithDraft := strings.Join([]string{
		`[1] TextView "Demo User" [160,120,560,200]`,
		`[2] TextView "旧消息内容" [60,600,500,680]`,
		`[3] EditText "测试消息。" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send to Alex" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")

	var (
		mu        sync.Mutex
		llmStep   int
		typeCount int
		sendCount int
		curTree   = chatEmptyInput
	)
	replies := []string{
		`{"action":"type","node_id":3,"text":"测试消息。","reason":"输入私信内容"}`,
		`{"action":"click","text":"Send to Alex","reason":"点击发送"}`,
		// 模拟原 bug：没滚到最新看不到气泡，模型再次尝试，重复输入再发
		`{"action":"type","node_id":3,"text":"测试消息。","reason":"再输入一次"}`,
		`{"action":"click","text":"Send to Alex","reason":"再点发送"}`,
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
			id, _ := req.Params["node_id"].(float64)
			if req.Params["text"] == "Send to Alex" || id == 4 {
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
		"goal": "在X给Demo User发私信：测试消息。",
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	t.Logf("type=%d, send=%d, result=%s", typeCount, sendCount, text)
	if sendCount != 1 {
		t.Errorf("want one send, got %d", sendCount)
	}
}
func TestEdgeFalseDone(t *testing.T) {
	chatEmptyInput := strings.Join([]string{
		`[1] TextView "Demo User" [160,120,560,200]`,
		`[2] TextView "旧消息内容" [60,600,500,680]`,
		`[3] EditText "" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")
	chatWithDraft := strings.Join([]string{
		`[1] TextView "Demo User" [160,120,560,200]`,
		`[2] TextView "旧消息内容" [60,600,500,680]`,
		`[3] EditText "测试消息。" hint="Start a message" edit click [40,2100,820,2220]`,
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
		`{"action":"type","node_id":3,"submit":true,"text":"测试消息。","reason":"输入私信内容"}`,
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
			return map[string]any{"outcome": outcomeSent, "submit_sent": false, "submit_reason": "no_ime_action", "value_matches": true, "screen": map[string]any{"package": "com.twitter.android", "node_count": 4, "tree": curTree}}
		case "click":
			id, _ := req.Params["node_id"].(float64)
			if req.Params["desc"] == "Send" || id == 4 {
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
		"goal": "在X给Demo User发私信：测试消息。",
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	t.Logf("type=%d, send=%d, result=%s", typeCount, sendCount, text)
	if sendCount == 0 && strings.Contains(text, `"status":"done"`) {
		t.Error("said done without submitting")
	}
}

func TestEdgeDraftStillPresent(t *testing.T) {
	before := "[1] TextView \"Alex\" [160,120,560,200]\n[3] EditText \"hello\" edit click [40,2100,820,2220]"
	after := strings.Replace(before, "hello", "unrelated draft", 1)
	if ok, ev := isMessageSentConfirmed(before, after, "hello"); ok {
		t.Error(ev)
	}
}
func TestEdgeNullTimeForwarding(t *testing.T) {
	var got atomic.Bool
	app, _ := newAgentTestApp(t, nil, func(req bridgeRequest) any {
		if req.Action == "call_dial" {
			_, has := req.Params["schedule_at"]
			got.Store(has && req.Params["schedule_at"] == nil)
		}
		return map[string]any{"ok": true, "outcome": outcomeSent}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, _ := callTool(t, app, ctx, "call_dial", map[string]any{"number": "+12025550123", "schedule_at": nil})
	t.Logf("null reached mock bridge=%v; result=%s", got.Load(), text)
	if got.Load() {
		t.Error("null forwarded")
	}
}

func TestEdgeNullTimeVariants(t *testing.T) {
	var dialCalls atomic.Int32
	app, _ := newAgentTestApp(t, nil, func(req bridgeRequest) any {
		if req.Action == "call_dial" || req.Action == "call_tasks" {
			dialCalls.Add(1)
		}
		return map[string]any{"ok": true, "outcome": outcomeSent}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})

	// 1. at_ms: nil 必须在 Go 层拒绝
	if text, isErr := callTool(t, app, ctx, "call_dial", map[string]any{"number": "+12025550123", "at_ms": nil}); !isErr || !strings.Contains(text, "invalid_args") {
		t.Errorf("expected invalid_args for at_ms=nil, got isErr=%v text=%s", isErr, text)
	}
	// 2. schedule_at: "" 必须在 Go 层拒绝
	if text, isErr := callTool(t, app, ctx, "call_dial", map[string]any{"number": "+12025550123", "schedule_at": "   "}); !isErr || !strings.Contains(text, "invalid_args") {
		t.Errorf("expected invalid_args for blank schedule_at, got isErr=%v text=%s", isErr, text)
	}
	// 3. call_tasks update_dial 传 schedule_at: nil 必须在 Go 层拒绝
	if text, isErr := callTool(t, app, ctx, "call_tasks", map[string]any{"action": "update_dial", "task_id": "t1", "schedule_at": nil}); !isErr || !strings.Contains(text, "invalid_args") {
		t.Errorf("expected invalid_args for update_dial schedule_at=nil, got isErr=%v text=%s", isErr, text)
	}
	if dialCalls.Load() != 0 {
		t.Fatalf("invalid schedule args must not reach bridge, got %d calls", dialCalls.Load())
	}
	// 4. 省略时间字段时保留正常立即外呼
	if text, isErr := callTool(t, app, ctx, "call_dial", map[string]any{"number": "+12025550123", "goal": "立即拨号"}); isErr {
		t.Errorf("normal immediate call_dial should succeed, got error: %s", text)
	}
	if dialCalls.Load() != 1 {
		t.Errorf("expected 1 normal call_dial reaching bridge, got %d", dialCalls.Load())
	}
}

func TestEdgeSelectorSemanticsAndCrossSessionResume(t *testing.T) {
	nodes := parseTreeNodes(strings.Join([]string{
		`[1] TextView "Send to Alex now" click [0,0,100,50]`,
		`[2] ImageButton desc="Send to Alex" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
		`[3] TextView "Other" #com.twitter.android:id/other_btn click [0,100,100,150]`,
	}, "\n"))
	// EXACT（匹配 desc）优于 PARTIAL（子串匹配 text）
	n, ok, amb := resolveClickSelectorNode(nodes, "Send to Alex", "", "")
	if !ok || amb || n.ID != 2 {
		t.Fatalf("want exact desc match node 2, got ok=%v amb=%v id=%d", ok, amb, n.ID)
	}
	// 子串匹配与资源 ID 短名匹配
	nSub, okSub, ambSub := resolveClickSelectorNode(nodes, "Alex now", "", "")
	if !okSub || ambSub || nSub.ID != 1 {
		t.Fatalf("want partial text match node 1, got ok=%v amb=%v id=%d", okSub, ambSub, nSub.ID)
	}
	nRes, okRes, ambRes := resolveClickSelectorNode(nodes, "", "", "dm_send_btn")
	if !okRes || ambRes || nRes.ID != 2 {
		t.Fatalf("want short res_id match node 2, got ok=%v amb=%v id=%d", okRes, ambRes, nRes.ID)
	}

	// 跨会话（不同收件人允许发送相同文本）+ 断点续跑（同会话续跑仍拦截重复发送）
	chatAEmpty := strings.Join([]string{
		`[1] TextView "Alex" [160,120,560,200]`,
		`[3] EditText "" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send to Alex" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")
	chatADraft := strings.Replace(chatAEmpty, `EditText ""`, `EditText "你好"`, 1)
	chatBEmpty := strings.Join([]string{
		`[1] TextView "Bob" [160,120,560,200]`,
		`[3] EditText "" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send to Bob" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")
	chatBDraft := strings.Replace(chatBEmpty, `EditText ""`, `EditText "你好"`, 1)

	var (
		mu       sync.Mutex
		step     int
		sendsA   int
		sendsB   int
		onChatB  bool
		curTree  = chatAEmpty
	)
	replies := []string{
		// 第一轮：给 Alex 发送后，用 need_user 产生 resume_id
		`{"action":"type","node_id":3,"text":"你好","reason":"输入给Alex"}`,
		`{"action":"click","text":"Send to Alex","reason":"发送给Alex"}`,
		`{"action":"need_user","summary":"先暂停等待续跑"}`,
		// 断点续跑：模型试图在 Alex 会话重发（必须被拦），再切去 Bob 发相同文本（允许）
		`{"action":"type","node_id":3,"text":"你好","reason":"续跑后试图重发给Alex"}`,
		`{"action":"click","text":"Send to Alex","reason":"续跑后再点发给Alex"}`,
		`{"action":"click","node_id":1,"reason":"切换到Bob会话"}`,
		`{"action":"type","node_id":3,"text":"你好","reason":"输入给Bob"}`,
		`{"action":"click","text":"Send to Bob","reason":"发送给Bob"}`,
		`{"action":"done","summary":"已分别发给Alex和Bob"}`,
	}
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		i := step
		step++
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
			if onChatB {
				curTree = chatBDraft
			} else {
				curTree = chatADraft
			}
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
		case "click":
			id, _ := req.Params["node_id"].(float64)
			if id == 1 {
				onChatB = true
				curTree = chatBEmpty
			} else if id == 4 {
				if onChatB {
					sendsB++
					curTree = chatBEmpty
				} else {
					sendsA++
					curTree = chatAEmpty
				}
			}
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
		}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text1, isErr1 := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "在X给Alex和Bob分别发私信：你好"})
	if isErr1 {
		t.Fatalf("run1 unexpected error: %s", text1)
	}
	var res1 map[string]any
	if err := json.Unmarshal([]byte(text1), &res1); err != nil {
		t.Fatalf("unmarshal run1: %v", err)
	}
	rid, _ := res1["resume_id"].(string)
	if rid == "" {
		t.Fatalf("expected resume_id from need_user, got %s", text1)
	}
	text2, isErr2 := callTool(t, app, ctx, "phone_agent", map[string]any{"resume_id": rid})
	if isErr2 {
		t.Fatalf("run2 unexpected error: %s", text2)
	}
	if sendsA != 1 || sendsB != 1 {
		t.Errorf("want sendsA=1 sendsB=1 across resume+cross-chat, got sendsA=%d sendsB=%d result=%s", sendsA, sendsB, text2)
	}
}

func TestEdgeDraftOnlyAndRetryAndUncertainSend(t *testing.T) {
	chatEmpty := strings.Join([]string{
		`[1] TextView "Demo User" [160,120,560,200]`,
		`[3] EditText "" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")
	chatDraft := strings.Replace(chatEmpty, `EditText ""`, `EditText "测试草稿"`, 1)

	// 1. 仅要求起草时应正常完成 done
	t.Run("draft_only_can_done", func(t *testing.T) {
		var step, sends int
		curTree := chatEmpty
		replies := []string{
			`{"action":"type","node_id":3,"text":"测试草稿","reason":"起草消息"}`,
			`{"action":"done","summary":"已起草私信草稿，未发送"}`,
		}
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			i := step
			step++
			if i >= len(replies) {
				i = len(replies) - 1
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}}})
		}, func(req bridgeRequest) any {
			if req.Action == "type" {
				curTree = chatDraft
			} else if req.Action == "click" {
				sends++
			}
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
		})
		ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
		text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "在X给Demo User起草一条私信，不要发送：测试草稿"})
		if isErr || !strings.Contains(text, `"status":"done"`) || sends != 0 {
			t.Errorf("draft-only goal should finish done with 0 sends, got isErr=%v sends=%d text=%s", isErr, sends, text)
		}
	})

	// 2. 明确未提交（submit_sent=false）拦截一次假 done 后允许补点发送一次并成功 done
	t.Run("explicit_not_submitted_allows_one_retry", func(t *testing.T) {
		var step, sends int
		curTree := chatEmpty
		replies := []string{
			`{"action":"type","node_id":3,"submit":true,"text":"测试草稿","reason":"输入并提交"}`,
			`{"action":"done","summary":"已发送私信"}`,
			`{"action":"click","node_id":4,"reason":"补点发送按钮"}`,
			`{"action":"done","summary":"已发送私信"}`,
		}
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			i := step
			step++
			if i >= len(replies) {
				i = len(replies) - 1
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}}})
		}, func(req bridgeRequest) any {
			switch req.Action {
			case "type":
				curTree = chatDraft
				return map[string]any{"outcome": outcomeSent, "submit_sent": false, "submit_reason": "no_ime_action", "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
			case "click":
				sends++
				curTree = chatEmpty
				return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
			default:
				return map[string]any{"screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
			}
		})
		ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
		text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "在X给Demo User发私信：测试草稿"})
		if isErr || !strings.Contains(text, `"status":"done"`) || sends != 1 {
			t.Errorf("expected 1 retry send and done, got isErr=%v sends=%d text=%s", isErr, sends, text)
		}
	})

	// 3. 发送结果未知（页面与草稿无变化）时拒绝采信 done 且不得自动重试
	t.Run("uncertain_send_blocks_false_done_without_retry", func(t *testing.T) {
		var step, sends int
		curTree := chatEmpty
		replies := []string{
			`{"action":"type","node_id":3,"text":"测试草稿","reason":"输入"}`,
			`{"action":"click","node_id":4,"reason":"点发送"}`,
			`{"action":"done","summary":"已发送私信"}`,
		}
		app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
			i := step
			step++
			if i >= len(replies) {
				i = len(replies) - 1
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"choices": []map[string]any{{"message": map[string]any{"content": replies[i]}}}})
		}, func(req bridgeRequest) any {
			switch req.Action {
			case "type":
				curTree = chatDraft
				return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
			case "click":
				sends++
				// 模拟点击后页面和草稿均无变化 -> uncertain
				return map[string]any{"outcome": outcomeSent, "window_changed": false, "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
			default:
				return map[string]any{"screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
			}
		})
		ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
		text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{"goal": "在X给Demo User发私信：测试草稿"})
		if isErr || strings.Contains(text, `"status":"done"`) || !strings.Contains(text, `"status":"unverified"`) || sends != 1 {
			t.Errorf("uncertain send must return unverified with 1 send, got isErr=%v sends=%d text=%s", isErr, sends, text)
		}
	})
}

func TestEdgeComposerVerificationCases(t *testing.T) {
	before := "[1] TextView \"Alex\" [160,120,560,200]\n[3] EditText \"hello\" hint=\"Start a message\" #com.app:id/composer edit click [40,2100,820,2220]"
	// 1. 空白清空 -> 确认
	afterBlank := "[1] TextView \"Alex\" [160,120,560,200]\n[3] EditText \"   \" hint=\"Start a message\" #com.app:id/composer edit click [40,2100,820,2220]"
	if ok, _ := isMessageSentConfirmed(before, afterBlank, "hello"); !ok {
		t.Error("expected blank composer to confirm")
	}
	// 2. 占位符恢复 -> 确认
	afterHint := "[1] TextView \"Alex\" [160,120,560,200]\n[3] EditText \"Start a message\" hint=\"Start a message\" #com.app:id/composer edit click [40,2100,820,2220]"
	if ok, _ := isMessageSentConfirmed(before, afterHint, "hello"); !ok {
		t.Error("expected placeholder-only composer to confirm")
	}
	// 3. 换稿 -> 拒绝
	afterSwapped := "[1] TextView \"Alex\" [160,120,560,200]\n[3] EditText \"another draft\" hint=\"Start a message\" #com.app:id/composer edit click [40,2100,820,2220]"
	if ok, ev := isMessageSentConfirmed(before, afterSwapped, "hello"); ok {
		t.Errorf("swapped draft must not confirm: %s", ev)
	}
	// 4. 原输入框节点丢失，但页上只剩另一个不同 res_id 的空输入框 -> 拒绝
	afterDifferentComposer := "[1] TextView \"Alex\" [160,120,560,200]\n[9] EditText \"\" #com.app:id/other_input edit click [40,500,820,620]"
	if ok, ev := isMessageSentConfirmed(before, afterDifferentComposer, "hello"); ok {
		t.Errorf("different composer res_id must not confirm: %s", ev)
	}
	// 5. 同会话新增消息气泡（即使输入框保留草稿）-> 确认
	afterBubble := "[1] TextView \"Alex\" [160,120,560,200]\n[2] TextView \"hello\" [400,1500,900,1580]\n[3] EditText \"next draft\" hint=\"Start a message\" #com.app:id/composer edit click [40,2100,820,2220]"
	if ok, _ := isMessageSentConfirmed(before, afterBubble, "hello"); !ok {
		t.Error("expected new message bubble in same chat to confirm")
	}
}
