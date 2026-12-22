package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

func newAgentTestApp(t *testing.T, llmHandler http.HandlerFunc, bridgeHandler func(bridgeRequest) any) (*App, *httptest.Server) {
	t.Helper()
	llmSrv := httptest.NewServer(llmHandler)
	t.Cleanup(llmSrv.Close)

	app := newBridgeApp(t, bridgeHandler)
	// 测试环境下允许访问 httptest 的 loopback 服务
	app.localAgent.allowLoopbackForTest = true
	app.localAgent.httpClient = llmSrv.Client()
	app.localAgent.setConfig(localAgentConfig{
		Enabled: true,
		BaseURL: llmSrv.URL + "/v1",
		Model:   "deepseek-chat",
		APIKey:  "sk-test-secret-12345",
	})
	return app, llmSrv
}

func TestValidateAgentBaseURLAndPrivacy(t *testing.T) {
	good := []string{
		"https://api.deepseek.com/v1",
		"https://api.siliconflow.cn/v1/",
		"http://192.168.1.50:11434/v1",
		"http://100.64.0.10:11434/v1",
	}
	for _, u := range good {
		if _, err := validateAgentBaseURL(u); err != nil {
			t.Errorf("expected valid URL %q, got error: %v", u, err)
		}
	}
	bad := []string{
		"",
		"ftp://api.deepseek.com/v1",
		"http://localhost:11434/v1",
		"http://127.0.0.1:18788/control",
		"http://0.0.0.0:8080/v1",
		"http://[::1]:11434/v1",
		"https://user:pass@api.deepseek.com/v1",
	}
	for _, u := range bad {
		if _, err := validateAgentBaseURL(u); err == nil {
			t.Errorf("expected rejected URL %q", u)
		}
	}

	// 内网/Tailnet 自建服务（如 Ollama 跑 MiniCPM）允许免 API Key
	if !isAgentConfigComplete(localAgentConfig{Enabled: true, BaseURL: "http://192.168.1.50:11434/v1", Model: "minicpm-v"}) {
		t.Error("LAN Ollama config without API key should be complete")
	}
	if !isAgentConfigComplete(localAgentConfig{Enabled: true, BaseURL: "http://100.64.0.2:11434/v1", Model: "minicpm-v"}) {
		t.Error("Tailnet Ollama config without API key should be complete")
	}
	// 公网 API 必须填写 API Key
	if isAgentConfigComplete(localAgentConfig{Enabled: true, BaseURL: "https://api.deepseek.com/v1", Model: "deepseek-chat"}) {
		t.Error("public API config without API key must be incomplete")
	}
	if !isAgentConfigComplete(localAgentConfig{Enabled: true, BaseURL: "https://api.deepseek.com/v1", Model: "deepseek-chat", APIKey: "sk-ok"}) {
		t.Error("public API config with API key should be complete")
	}
}

func TestParseAgentActionFormats(t *testing.T) {
	// DeepSeek R1 / MiniCPM 思考块 + markdown 代码围栏 + 字符串节点 ID
	raw := "<think>\n先点关闭弹窗，节点是 12\n</think>\n```json\n{\"action\":\"click\",\"node_id\":\"n12\",\"reason\":\"关闭弹窗\"}\n```"
	act, err := parseAgentAction(raw)
	if err != nil {
		t.Fatalf("parse failed: %v", err)
	}
	if act.Action != "click" || !act.HasNodeID || act.NodeID != 12 {
		t.Fatalf("unexpected action: %+v", act)
	}

	act2, err := parseAgentAction(`{"action":"type","node_id":"[7]","text":"电子相册","submit":true}`)
	if err != nil || act2.Action != "type" || act2.NodeID != 7 || !act2.Submit {
		t.Fatalf("unexpected type action: %+v err=%v", act2, err)
	}
}

func TestPhoneAgentEndToEndWithDynamicIslandProgress(t *testing.T) {
	var (
		mu       sync.Mutex
		llmStep  int
		rpcCalls []bridgeRequest
	)
	replies := []string{
		`{"action":"click","node_id":5,"reason":"关闭活动弹窗"}`,
		`<think>现在输入电子相册搜索</think>{"action":"type","node_id":8,"text":"电子相册 300元","submit":true,"reason":"搜索电子相册"}`,
		`{"action":"read_list","max_scrolls":2,"reason":"采集商品列表"}`,
		"```json\n{\"action\":\"done\",\"summary\":\"已找到2款300元左右电子相册\",\"items\":[{\"title\":\"飞利浦10寸电子相册\",\"price\":\"299\"},{\"title\":\"纽曼12寸电子相册\",\"price\":\"319\"}]}\n```",
	}

	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/chat/completions" {
			http.Error(w, "not found", 404)
			return
		}
		if r.Header.Get("Authorization") != "Bearer sk-test-secret-12345" {
			http.Error(w, "unauthorized", 401)
			return
		}
		mu.Lock()
		idx := llmStep
		llmStep++
		mu.Unlock()
		if idx >= len(replies) {
			idx = len(replies) - 1
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"message": map[string]any{"content": replies[idx]}},
			},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		rpcCalls = append(rpcCalls, req)
		mu.Unlock()
		switch req.Action {
		case "agent_progress":
			return map[string]any{"ok": true}
		case "open_app":
			return map[string]any{
				"outcome": outcomeSent,
				"package": "com.taobao.taobao",
				"screen": map[string]any{
					"package":    "com.taobao.taobao",
					"node_count": 2,
					"tree":       "[5] Button \"关闭\"\n[8] EditText \"搜索\"",
				},
			}
		case "click":
			return map[string]any{
				"outcome":        outcomeSent,
				"window_changed": true,
				"screen": map[string]any{
					"package":    "com.taobao.taobao",
					"node_count": 1,
					"tree":       "[8] EditText \"搜索\"",
				},
			}
		case "type":
			return map[string]any{
				"outcome":        outcomeSent,
				"window_changed": true,
				"screen": map[string]any{
					"package":    "com.taobao.taobao",
					"node_count": 2,
					"tree":       "[20] TextView \"飞利浦10寸电子相册 ¥299\"\n[21] TextView \"纽曼12寸电子相册 ¥319\"",
				},
			}
		case "read_list":
			return map[string]any{
				"outcome": outcomeSent,
				"items": []any{
					"飞利浦10寸电子相册 ¥299",
					"纽曼12寸电子相册 ¥319",
				},
				"screen": map[string]any{
					"package":    "com.taobao.taobao",
					"node_count": 2,
					"tree":       "[20] TextView \"飞利浦10寸电子相册 ¥299\"",
				},
			}
		case "close_app":
			return map[string]any{"outcome": outcomeSent, "closed": []string{"com.taobao.taobao"}}
		default:
			return map[string]any{"outcome": outcomeNotSent, "error_code": "unknown_action"}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":      "帮我找300元左右的电子相册",
		"app":       "淘宝",
		"max_steps": 10,
		"close_app": true,
	})
	if isErr {
		t.Fatalf("phone_agent failed unexpectedly: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal result: %v (%s)", err, text)
	}
	if out["status"] != "done" || out["outcome"] != outcomeSent {
		t.Fatalf("unexpected status/outcome: %+v", out)
	}
	if out["steps_taken"] != float64(3) {
		t.Fatalf("expected 3 steps_taken, got %v", out["steps_taken"])
	}
	items, _ := out["items"].([]any)
	if len(items) != 2 {
		t.Fatalf("expected 2 items, got %v", out["items"])
	}

	// 验证灵动岛收到进度更新且输入步骤未泄露明文
	var sawProgress, sawClose, sawTypeStep bool
	for _, c := range rpcCalls {
		if c.Action == "agent_progress" {
			sawProgress = true
			if step, _ := c.Params["step_text"].(string); strings.Contains(step, "300元") {
				t.Errorf("agent_progress leaked typed text: %q", step)
			}
		}
		if c.Action == "type" {
			step, _ := c.Params["_agent_step"].(string)
			if step == "" || strings.Contains(step, "电子相册 300元") {
				t.Errorf("type _agent_step invalid or leaked text: %q", step)
			}
			if _, ok := c.Params["node_id"].(float64); !ok {
				t.Errorf("type node_id should be numeric, got %T (%v)", c.Params["node_id"], c.Params["node_id"])
			}
			sawTypeStep = true
		}
		if c.Action == "close_app" {
			sawClose = true
		}
	}
	if !sawProgress || !sawTypeStep || !sawClose {
		t.Fatalf("missing expected calls: progress=%v typeStep=%v close=%v", sawProgress, sawTypeStep, sawClose)
	}
}

func TestPhoneAgentBlocksHighRiskByNodeLookup(t *testing.T) {
	var (
		mu             sync.Mutex
		clicked        bool
		sawAttention   bool
		sawCloseApp    bool
	)
	app, _ := newAgentTestApp(t, func(w http.ResponseWriter, r *http.Request) {
		// 模型只传整型 node_id: 9，没有传文案；本地代理必须反查屏幕树识别「立即支付」并拦截
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"message": map[string]any{"content": `{"action":"click","node_id":9,"reason":"点击按钮"}`}},
			},
		})
	}, func(req bridgeRequest) any {
		mu.Lock()
		defer mu.Unlock()
		switch req.Action {
		case "get_tree":
			return map[string]any{
				"screen": map[string]any{
					"package":    "com.taobao.taobao",
					"node_count": 1,
					"tree":       "[9] Button \"立即支付 ¥299\" clickable",
				},
			}
		case "click":
			clicked = true
			return map[string]any{"outcome": outcomeSent}
		case "close_app":
			sawCloseApp = true
			return map[string]any{"outcome": outcomeSent}
		case "agent_progress":
			if att, _ := req.Params["needs_attention"].(bool); att {
				sawAttention = true
			}
			return map[string]any{"ok": true}
		default:
			return map[string]any{"ok": true}
		}
	})

	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Muse", Scope: scopeControl})
	text, isErr := callTool(t, app, ctx, "phone_agent", map[string]any{
		"goal":      "帮我下单买下来",
		"close_app": true,
	})
	if isErr {
		t.Fatalf("blocked_high_risk should return structured result, got error: %s", text)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if out["status"] != "blocked_high_risk" || out["blocked_category"] != "payment" {
		t.Fatalf("expected payment block, got: %+v", out)
	}
	if clicked {
		t.Fatal("high-risk click must NEVER be sent to the phone")
	}
	if !sawAttention {
		t.Error("expected Dynamic Island needs_attention=true on high-risk block")
	}
	if sawCloseApp {
		t.Error("must keep the app open on high-risk block for owner inspection")
	}
}

func TestPhoneAgentNotConfiguredAndScopeChecks(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any { return map[string]any{"ok": true} })
	ctrlCtx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeControl})
	text, isErr := callTool(t, app, ctrlCtx, "phone_agent", map[string]any{"goal": "搜电子相册"})
	if !isErr || !strings.Contains(text, "local_agent_not_configured") {
		t.Fatalf("expected local_agent_not_configured, got isErr=%v text=%s", isErr, text)
	}

	readCtx := withCaller(context.Background(), rpcCaller{ClientID: "c2", Scope: scopeRead})
	text2, isErr2 := callTool(t, app, readCtx, "phone_agent", map[string]any{"goal": "搜电子相册"})
	if !isErr2 || !strings.Contains(text2, "insufficient_scope") {
		t.Fatalf("expected insufficient_scope, got isErr=%v text=%s", isErr2, text2)
	}
}

func TestControlAgentConfigAndNoKeyLeak(t *testing.T) {
	llmSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []map[string]any{
				{"message": map[string]any{"content": "OK"}},
			},
		})
	}))
	defer llmSrv.Close()

	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"screen_on": true}
	})
	app.localAgent.allowLoopbackForTest = true
	app.localAgent.httpClient = llmSrv.Client()
	const secretKey = "sk-super-secret-do-not-leak"

	// 1. /control/agent-config
	cfgBody, _ := json.Marshal(map[string]any{
		"enabled":  true,
		"base_url": llmSrv.URL + "/v1",
		"model":    "deepseek-chat",
		"api_key":  secretKey,
	})
	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPost, "/control/agent-config", bytes.NewReader(cfgBody))
	app.handleControlAgentConfig(rec, req)
	if rec.Code != http.StatusOK || strings.Contains(rec.Body.String(), secretKey) {
		t.Fatalf("agent-config bad response: code=%d body=%s", rec.Code, rec.Body.String())
	}

	// 2. /control/status 不泄露 API Key
	stBytes, _ := json.Marshal(app.controlStatus())
	if strings.Contains(string(stBytes), secretKey) {
		t.Fatalf("controlStatus leaked API key: %s", string(stBytes))
	}

	// 3. phone_status 不泄露 API Key 和 Base URL
	text, isErr := callTool(t, app, context.Background(), "phone_status", map[string]any{})
	if isErr || strings.Contains(text, secretKey) || strings.Contains(text, llmSrv.URL) {
		t.Fatalf("phone_status leaked secret or failed: isErr=%v text=%s", isErr, text)
	}
	if !strings.Contains(text, `"model":"deepseek-chat"`) {
		t.Fatalf("phone_status missing local_agent model: %s", text)
	}

	// 4. /control/agent-test（不传 key 复用已存 key）
	rec2 := httptest.NewRecorder()
	req2 := httptest.NewRequest(http.MethodPost, "/control/agent-test", bytes.NewReader([]byte(`{}`)))
	app.handleControlAgentTest(rec2, req2)
	if rec2.Code != http.StatusOK || !strings.Contains(rec2.Body.String(), `"ok":true`) {
		t.Fatalf("agent-test failed: code=%d body=%s", rec2.Code, rec2.Body.String())
	}
}
