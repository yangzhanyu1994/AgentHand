package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"testing"
)

func TestReviewSelectorDuplicateTypeAndSend(t *testing.T) {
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
		`{"action":"type","node_id":3,"text":"测试消息。","reason":"输入私信内容"}`,
		`{"action":"click","desc":"Send","reason":"点击发送"}`,
		// 模拟原 bug：没滚到最新看不到气泡，模型再次尝试，重复输入再发
		`{"action":"type","node_id":3,"text":"测试消息。","reason":"再输入一次"}`,
		`{"action":"click","desc":"Send","reason":"再点发送"}`,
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
	if sendCount != 1 {
		t.Errorf("want one send, got %d", sendCount)
	}
}

func TestReviewSubmitDuplicateTypeAndSend(t *testing.T) {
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
		`{"action":"click","node_id":4,"reason":"点击发送"}`,
		// 模拟原 bug：没滚到最新看不到气泡，模型再次尝试，重复输入再发
		`{"action":"type","node_id":3,"submit":true,"text":"测试消息。","reason":"再输入一次"}`,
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
	if sendCount != 1 {
		t.Errorf("want one send, got %d", sendCount)
	}
}

func TestReviewMissingComposer(t *testing.T) {
	ok, ev := isMessageSentConfirmed(`[3] EditText "hello" edit click [40,2100,820,2220]`, `[1] TextView "Loading" [20,20,110,70]`, "hello")
	if ok {
		t.Errorf("unexpected verification: %s", ev)
	}
	// 跳到另一个会话页时不得误判为原会话已发送
	beforeChat := "[1] TextView \"Alice\" [160,120,560,200]\n[3] EditText \"hello\" edit click [40,2100,820,2220]"
	otherChat := "[1] TextView \"Bob\" [160,120,560,200]\n[3] EditText \"\" edit click [40,2100,820,2220]"
	if ok2, ev2 := isMessageSentConfirmed(beforeChat, otherChat, "hello"); ok2 {
		t.Errorf("different chat should not verify: %s", ev2)
	}
	// 树被截断时不得仅靠未见到草稿判定已清空
	truncatedAfter := "[1] TextView \"Alice\" [160,120,560,200]\n[3] EditText \"\" edit click [40,2100,820,2220]\n(truncated 40 nodes)"
	if ok3, ev3 := isMessageSentConfirmed(beforeChat, truncatedAfter, "hello"); ok3 {
		t.Errorf("truncated tree should not verify: %s", ev3)
	}
	// 同会话输入框仍可见且确实清空应正常确认
	sameCleared := "[1] TextView \"Alice\" [160,120,560,200]\n[3] EditText \"\" edit click [40,2100,820,2220]"
	if ok4, _ := isMessageSentConfirmed(beforeChat, sameCleared, "hello"); !ok4 {
		t.Errorf("expected same-chat cleared composer to verify")
	}
}

func TestReviewUnknownSubmitBlocksAutoRetryWithoutClaimingVerified(t *testing.T) {
	chatEmptyInput := strings.Join([]string{
		`[1] TextView "Demo User" [160,120,560,200]`,
		`[3] EditText "" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")
	chatWithDraft := strings.Join([]string{
		`[1] TextView "Demo User" [160,120,560,200]`,
		`[3] EditText "测试消息。" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send" #com.twitter.android:id/dm_send_btn click [860,2100,1020,2220]`,
	}, "\n")
	var (
		mu        sync.Mutex
		llmStep   int
		sendCount int
		curTree   = chatEmptyInput
	)
	replies := []string{
		// submit=true 但桥未返回 submit_sent 字段且草稿未清空 -> 状态未知，严禁自动重试点击发送
		`{"action":"type","node_id":3,"submit":true,"text":"测试消息。","reason":"尝试回车提交"}`,
		`{"action":"click","node_id":4,"reason":"再次尝试点击发送"}`,
		`{"action":"need_user","summary":"发送结果未知，请确认"}`,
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
			curTree = chatWithDraft
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
		case "click":
			sendCount++
			curTree = chatEmptyInput
			return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
		default:
			return map[string]any{"screen": map[string]any{"package": "com.twitter.android", "node_count": 3, "tree": curTree}}
		}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "在X给Demo User发私信：测试消息。",
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if sendCount != 0 {
		t.Errorf("unknown submit must block auto-retry click, got sendCount=%d, result=%s", sendCount, text)
	}
	if strings.Contains(text, `"status":"verified"`) {
		t.Errorf("unknown submit must not claim verified: %s", text)
	}
}

func TestReviewAmbiguousSendSelectorBlocked(t *testing.T) {
	chatAmbiguous := strings.Join([]string{
		`[1] TextView "Demo User" [160,120,560,200]`,
		`[3] EditText "测试消息。" hint="Start a message" edit click [40,2100,820,2220]`,
		`[4] ImageButton desc="Send" click [760,2100,860,2220]`,
		`[5] ImageButton desc="Send" click [880,2100,1020,2220]`,
	}, "\n")
	var (
		mu        sync.Mutex
		llmStep   int
		sendCount int
	)
	replies := []string{
		`{"action":"click","desc":"Send","reason":"模糊点击发送"}`,
		`{"action":"need_user","summary":"存在多个发送按钮"}`,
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
			sendCount++
		}
		return map[string]any{"outcome": outcomeSent, "screen": map[string]any{"package": "com.twitter.android", "node_count": 4, "tree": chatAmbiguous}}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal": "点击发送按钮",
	})
	if isErr {
		t.Fatalf("unexpected error: %s", text)
	}
	if sendCount != 0 {
		t.Errorf("ambiguous send selector must be blocked, got sendCount=%d, result=%s", sendCount, text)
	}
}
