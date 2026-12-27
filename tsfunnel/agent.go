package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	defaultAgentMaxSteps     = 15
	maxAgentSteps            = 40
	defaultAgentTimeoutMs    = 48000
	minAgentTimeoutMs        = 10000
	maxAgentTimeoutMs        = 240000
	maxAgentGoalRunes        = 2000
	agentStepLLMTimeout      = 18 * time.Second
	agentMinRemainingForStep = 6 * time.Second
	agentTestTimeout         = 15 * time.Second
	agentMaxTreeChars        = 16000
	agentMaxItemsChars       = 4000
	agentMaxHistory          = 8
	agentMaxRespBytes        = 256 << 10
	agentMaxCollected        = 40
	agentMaxErrorLen         = 240
	agentActionMaxNodes      = 260
	agentFullTreeMaxNodes    = 300
	agentMaxAuxBudget        = 6
	agentMaxFindings         = 30
	agentMaxVisited          = 20
)

var (
	agentThinkRe     = regexp.MustCompile(`(?is)<think>.*?</think>`)
	agentNodeIDDigit = regexp.MustCompile(`^\[?n?(\d+)\]?$`)
	agentNodeIDHead  = regexp.MustCompile(`^\[\d+\]\s*`)
	agentBoundsTail  = regexp.MustCompile(`\s*\[\d+,\d+,\d+,\d+\]\s*$`)
	agentResIDTok    = regexp.MustCompile(`\s+#\S+`)
	agentQuotedText  = regexp.MustCompile(`"([^"]+)"`)
)

// localAgentConfig 保存本地极速代理直连 OpenAI 兼容模型的运行配置（仅内存持有，由手机端 KeyStore 加密存储并同步）。
type localAgentConfig struct {
	Enabled bool   `json:"enabled"`
	BaseURL string `json:"base_url"`
	Model   string `json:"model"`
	APIKey  string `json:"api_key"`
}

// localAgentStatus 对外暴露不含敏感 APIKey 的配置状态与校验哈希。
type localAgentStatus struct {
	Configured bool   `json:"configured"`
	Enabled    bool   `json:"enabled"`
	BaseURL    string `json:"base_url"`
	Model      string `json:"model"`
	ConfigHash string `json:"config_hash"`
}

// computeAgentConfigHash 计算与 Android 端一致的 SHA-256 前 16 位十六进制配置摘要。
func computeAgentConfigHash(cfg localAgentConfig) string {
	raw := fmt.Sprintf("%v|%s|%s|%s", cfg.Enabled, cfg.BaseURL, cfg.Model, cfg.APIKey)
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:])[:16]
}

// isPrivateOrTailnetHost 判断主机是否属于私有局域网或 Tailnet（此类自建服务允许免 API Key）。
func isPrivateOrTailnetHost(host string) bool {
	h := normalizeHost(host)
	if h == "" {
		return false
	}
	if ip, err := netip.ParseAddr(h); err == nil {
		ip = ip.Unmap()
		if !ip.IsValid() || blockedWebhookIP(ip) {
			return false
		}
		return ip.IsPrivate() || isTailnetIP(ip) || ip.IsLinkLocalUnicast()
	}
	// 无点主机名（局域网/MagicDNS）或 .ts.net / .local 域名视为内网节点
	return !strings.Contains(h, ".") || strings.HasSuffix(h, ".ts.net") || strings.HasSuffix(h, ".local")
}

// validateAgentBaseURL 校验本地代理模型 API 地址，允许公网、局域网与 Tailnet，严禁指向手机本机 loopback/unspecified。
func validateAgentBaseURL(raw string) (*url.URL, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return nil, errors.New("API Base URL 不能为空")
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return nil, errors.New("API Base URL 格式无效")
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return nil, errors.New("API Base URL 必须以 http:// 或 https:// 开头")
	}
	if u.User != nil {
		return nil, errors.New("API Base URL 不允许包含用户名或密码")
	}
	host := normalizeHost(u.Hostname())
	if host == "" {
		return nil, errors.New("API Base URL 缺少主机地址")
	}
	if isLocalhostName(host) {
		return nil, errWebhookTarget
	}
	if ip, err := netip.ParseAddr(host); err == nil && blockedWebhookIP(ip) {
		return nil, errWebhookTarget
	}
	u.Path = strings.TrimRight(u.Path, "/")
	u.RawQuery = ""
	u.Fragment = ""
	return u, nil
}

// isAgentConfigComplete 校验配置是否完整；内网/Tailnet 自建服务允许不填 API Key。
func isAgentConfigComplete(cfg localAgentConfig) bool {
	if strings.TrimSpace(cfg.BaseURL) == "" || strings.TrimSpace(cfg.Model) == "" {
		return false
	}
	u, err := validateAgentBaseURL(cfg.BaseURL)
	if err != nil {
		return false
	}
	if isPrivateOrTailnetHost(u.Hostname()) {
		return true
	}
	return strings.TrimSpace(cfg.APIKey) != ""
}

// buildChatCompletionsURL 规范化拼接 /chat/completions 端点。
func buildChatCompletionsURL(baseURL string) string {
	trimmed := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if strings.HasSuffix(strings.ToLower(trimmed), "/chat/completions") {
		return trimmed
	}
	return trimmed + "/chat/completions"
}

// localAgentStore 管理本地极速代理配置与安全的出站 HTTP 客户端。
type localAgentStore struct {
	mu                   sync.Mutex
	cfg                  localAgentConfig
	tailnetDial          func(ctx context.Context, network, addr string) (net.Conn, error)
	tailnetLookup        func(ctx context.Context, host string) []netip.Addr
	resolve              func(ctx context.Context, host string) ([]netip.Addr, error)
	directDial           func(ctx context.Context, network, addr string) (net.Conn, error)
	httpClient           *http.Client
	allowLoopbackForTest bool
	sessions             *agentSessionStore
}

func (s *localAgentStore) validateURL(raw string) (*url.URL, error) {
	if s != nil && s.allowLoopbackForTest {
		u, err := url.Parse(strings.TrimSpace(raw))
		if err != nil {
			return nil, err
		}
		u.Path = strings.TrimRight(u.Path, "/")
		return u, nil
	}
	return validateAgentBaseURL(raw)
}

func (s *localAgentStore) isComplete(cfg localAgentConfig) bool {
	if s != nil && s.allowLoopbackForTest {
		return strings.TrimSpace(cfg.BaseURL) != "" && strings.TrimSpace(cfg.Model) != ""
	}
	return isAgentConfigComplete(cfg)
}

func newLocalAgentStore() *localAgentStore {
	s := &localAgentStore{
		resolve: func(ctx context.Context, host string) ([]netip.Addr, error) {
			return net.DefaultResolver.LookupNetIP(ctx, "ip", host)
		},
		directDial: (&net.Dialer{Timeout: 8 * time.Second}).DialContext,
		sessions:   newAgentSessionStore(nil),
	}
	s.httpClient = &http.Client{
		Timeout: agentStepLLMTimeout,
		Transport: &http.Transport{
			DialContext:           s.dialContext,
			Proxy:                 nil,
			ForceAttemptHTTP2:     true,
			MaxIdleConns:          4,
			IdleConnTimeout:       60 * time.Second,
			TLSHandshakeTimeout:   8 * time.Second,
			ResponseHeaderTimeout: agentStepLLMTimeout,
		},
		// 禁用重定向以防跳转到 loopback 或其他未校验地址
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	return s
}

func (s *localAgentStore) setTailnet(
	dial func(ctx context.Context, network, addr string) (net.Conn, error),
	lookup func(ctx context.Context, host string) []netip.Addr,
) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.tailnetDial = dial
	s.tailnetLookup = lookup
}

func (s *localAgentStore) resolveTarget(ctx context.Context, host string) ([]netip.Addr, error) {
	host = normalizeHost(host)
	if host == "" || isLocalhostName(host) {
		return nil, errWebhookTarget
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		if blockedWebhookIP(ip) {
			return nil, errWebhookTarget
		}
		return []netip.Addr{ip.Unmap()}, nil
	}
	var addrs []netip.Addr
	bare := !strings.Contains(host, ".")
	if bare || strings.HasSuffix(host, ".ts.net") {
		s.mu.Lock()
		lookup := s.tailnetLookup
		s.mu.Unlock()
		if lookup != nil {
			addrs = lookup(ctx, host)
		} else if bare {
			return nil, errTailnetNotReady
		}
		if len(addrs) == 0 && bare {
			return nil, errors.New("no device named " + host + " in this tailnet")
		}
	}
	if len(addrs) == 0 {
		var err error
		if addrs, err = s.resolve(ctx, host); err != nil {
			return nil, err
		}
	}
	if len(addrs) == 0 {
		return nil, errors.New("the model host did not resolve to any address")
	}
	out := make([]netip.Addr, 0, len(addrs))
	for _, ip := range addrs {
		if blockedWebhookIP(ip) {
			return nil, errWebhookTarget
		}
		out = append(out, ip.Unmap())
	}
	sort.SliceStable(out, func(i, j int) bool { return out[i].Is4() && !out[j].Is4() })
	return out, nil
}

func (s *localAgentStore) dialContext(ctx context.Context, network, addr string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	addrs, err := s.resolveTarget(ctx, host)
	if err != nil {
		return nil, err
	}
	var firstErr error
	for _, ip := range addrs {
		target := net.JoinHostPort(ip.String(), port)
		dial := s.directDial
		if isTailnetIP(ip) {
			s.mu.Lock()
			dial = s.tailnetDial
			s.mu.Unlock()
			if dial == nil {
				return nil, errTailnetNotReady
			}
		}
		conn, err := dial(ctx, "tcp", target)
		if err == nil {
			return conn, nil
		}
		if firstErr == nil {
			firstErr = err
		}
	}
	return nil, firstErr
}

func (s *localAgentStore) config() localAgentConfig {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.cfg
}

func (s *localAgentStore) setConfig(cfg localAgentConfig) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.cfg = cfg
}

func (s *localAgentStore) status() localAgentStatus {
	s.mu.Lock()
	cfg := s.cfg
	s.mu.Unlock()
	return localAgentStatus{
		Configured: s.isComplete(cfg),
		Enabled:    cfg.Enabled,
		BaseURL:    cfg.BaseURL,
		Model:      cfg.Model,
		ConfigHash: computeAgentConfigHash(cfg),
	}
}

func (s *localAgentStore) client() *http.Client {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.httpClient
}

// sanitizeAgentError 清理并截断错误文本，确保不会泄露 API Key。
func sanitizeAgentError(msg, apiKey string) string {
	out := strings.Join(strings.Fields(strings.TrimSpace(msg)), " ")
	if k := strings.TrimSpace(apiKey); k != "" {
		out = strings.ReplaceAll(out, k, "[redacted]")
	}
	return clipText(out, agentMaxErrorLen)
}

// handleControlAgentConfig 处理 POST /control/agent-config，接收手机端下发的加密配置。
func (a *App) handleControlAgentConfig(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return
	}
	var body localAgentConfig
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<10)).Decode(&body); err != nil {
		writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid_json"})
		return
	}
	baseURL := strings.TrimRight(strings.TrimSpace(body.BaseURL), "/")
	if baseURL != "" {
		u, err := a.localAgent.validateURL(baseURL)
		if err != nil {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		baseURL = strings.TrimRight(u.String(), "/")
	}
	cfg := localAgentConfig{
		Enabled: body.Enabled,
		BaseURL: baseURL,
		Model:   strings.TrimSpace(body.Model),
		APIKey:  strings.TrimSpace(body.APIKey),
	}
	a.localAgent.setConfig(cfg)
	st := a.localAgent.status()
	log.Printf("[LocalAgent] config updated: enabled=%v configured=%v model=%s", st.Enabled, st.Configured, st.Model)
	writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "local_agent": st})
}

// handleControlAgentTest 处理 POST /control/agent-test，验证模型端点连通性与响应延迟。
func (a *App) handleControlAgentTest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return
	}
	var body struct {
		BaseURL string `json:"base_url"`
		Model   string `json:"model"`
		APIKey  string `json:"api_key"`
	}
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 8<<10)).Decode(&body)
	cur := a.localAgent.config()
	cfg := localAgentConfig{
		Enabled: true,
		BaseURL: strings.TrimRight(strings.TrimSpace(body.BaseURL), "/"),
		Model:   strings.TrimSpace(body.Model),
		APIKey:  strings.TrimSpace(body.APIKey),
	}
	if cfg.BaseURL == "" {
		cfg.BaseURL = cur.BaseURL
	}
	if cfg.Model == "" {
		cfg.Model = cur.Model
	}
	if cfg.APIKey == "" && cfg.BaseURL == cur.BaseURL {
		cfg.APIKey = cur.APIKey
	}
	u, err := a.localAgent.validateURL(cfg.BaseURL)
	if err != nil {
		writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	cfg.BaseURL = strings.TrimRight(u.String(), "/")
	if !a.localAgent.isComplete(cfg) {
		writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "请填写完整的 API Base URL、模型名称和 API Key（局域网/Tailnet 服务可留空 Key）"})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), agentTestTimeout)
	defer cancel()
	start := a.now()
	reply, status, err := a.localAgent.chatCompletion(ctx, cfg, []agentMessage{
		{Role: "user", Content: "Reply OK"},
	}, 16)
	latency := a.now().Sub(start).Milliseconds()
	if err != nil {
		writeControlJSON(w, http.StatusOK, map[string]any{
			"ok":         false,
			"status":     status,
			"latency_ms": latency,
			"error":      sanitizeAgentError(err.Error(), cfg.APIKey),
		})
		return
	}
	writeControlJSON(w, http.StatusOK, map[string]any{
		"ok":         true,
		"status":     status,
		"latency_ms": latency,
		"reply":      clipText(strings.TrimSpace(reply), 80),
	})
}

type agentMessage struct {
	Role    string `json:"role"`
	Content any    `json:"content"`
}

func (s *localAgentStore) chatCompletion(ctx context.Context, cfg localAgentConfig, messages []agentMessage, maxTokens int) (string, int, error) {
	endpoint := buildChatCompletionsURL(cfg.BaseURL)
	payload := map[string]any{
		"model":       cfg.Model,
		"messages":    messages,
		"temperature": 0,
		"max_tokens":  maxTokens,
		"stream":      false,
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return "", 0, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(raw))
	if err != nil {
		return "", 0, errors.New("无法构造模型请求")
	}
	req.Header.Set("Content-Type", "application/json")
	if strings.TrimSpace(cfg.APIKey) != "" {
		req.Header.Set("Authorization", "Bearer "+strings.TrimSpace(cfg.APIKey))
	}
	resp, err := s.client().Do(req)
	if err != nil {
		return "", 0, err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, agentMaxRespBytes))
	if err != nil {
		return "", resp.StatusCode, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		var errWrap struct {
			Error any `json:"error"`
		}
		detail := ""
		if json.Unmarshal(body, &errWrap) == nil && errWrap.Error != nil {
			switch v := errWrap.Error.(type) {
			case string:
				detail = v
			case map[string]any:
				if m, _ := v["message"].(string); m != "" {
					detail = m
				}
			}
		}
		if detail == "" {
			detail = string(body)
		}
		return "", resp.StatusCode, fmt.Errorf("HTTP %d: %s", resp.StatusCode, sanitizeAgentError(detail, cfg.APIKey))
	}
	var parsed struct {
		Choices []struct {
			Message struct {
				Content string `json:"content"`
			} `json:"message"`
		} `json:"choices"`
	}
	if err := json.Unmarshal(body, &parsed); err != nil {
		return "", resp.StatusCode, errors.New("模型响应不是有效 JSON")
	}
	if len(parsed.Choices) == 0 {
		return "", resp.StatusCode, errors.New("模型响应缺少 choices")
	}
	return parsed.Choices[0].Message.Content, resp.StatusCode, nil
}

type agentAction struct {
	Action     string           `json:"action"`
	NodeID     int              `json:"-"`
	HasNodeID  bool             `json:"-"`
	Text       string           `json:"text,omitempty"`
	Desc       string           `json:"desc,omitempty"`
	Hint       string           `json:"hint,omitempty"`
	ResID      string           `json:"res_id,omitempty"`
	Direction  string           `json:"direction,omitempty"`
	App        string           `json:"app,omitempty"`
	X          int              `json:"x,omitempty"`
	Y          int              `json:"y,omitempty"`
	HasCoords  bool             `json:"-"`
	Submit     bool             `json:"submit,omitempty"`
	Replace    bool             `json:"replace,omitempty"`
	MaxScrolls int              `json:"max_scrolls,omitempty"`
	MS         int64            `json:"ms,omitempty"`
	Summary    string           `json:"summary,omitempty"`
	Items      []any            `json:"items,omitempty"`
	Reason     string           `json:"reason,omitempty"`
	Note       string           `json:"note,omitempty"`
	Checklist  []string         `json:"checklist,omitempty"`
	Query      string           `json:"query,omitempty"`
	Target     string           `json:"target,omitempty"`
	Spec       string           `json:"spec,omitempty"`
	Price      string           `json:"price,omitempty"`
	Quantity   int              `json:"quantity,omitempty"`
	Expect     targetConstraint `json:"expect,omitempty"`
}

// parseRoundedCoord 兼容视觉模型输出的整型或浮点像素坐标（非负值四舍五入取整）。
func parseRoundedCoord(raw any) (int, bool) {
	if n, ok := asInt64(raw); ok && n >= 0 {
		return int(n), true
	}
	if f, ok := raw.(float64); ok && !math.IsNaN(f) && !math.IsInf(f, 0) && f >= 0 {
		return int(math.Round(f)), true
	}
	return 0, false
}

// parseFlexNodeID 兼容模型输出的整型 12 或字符串 "12" / "n12" / "[12]"。
func parseFlexNodeID(raw any) (int, bool) {
	if raw == nil {
		return 0, false
	}
	switch v := raw.(type) {
	case float64:
		if v >= 0 && v == float64(int(v)) {
			return int(v), true
		}
	case int:
		if v >= 0 {
			return v, true
		}
	case int64:
		if v >= 0 {
			return int(v), true
		}
	case string:
		m := agentNodeIDDigit.FindStringSubmatch(strings.TrimSpace(v))
		if len(m) == 2 {
			if n, err := strconv.Atoi(m[1]); err == nil && n >= 0 {
				return n, true
			}
		}
	}
	return 0, false
}

// extractFirstJSONObject 剥离 <think> 块与 markdown 代码块围栏后，提取首个平衡的 JSON 对象。
func extractFirstJSONObject(raw string) string {
	s := agentThinkRe.ReplaceAllString(raw, "")
	s = strings.TrimSpace(s)
	// 若存在未闭合的 <think>，尝试截断到最后一个 </think>（已在上一步处理）或直接寻找 '{'
	if strings.HasPrefix(s, "```") {
		if idx := strings.Index(s, "\n"); idx >= 0 {
			s = s[idx+1:]
		}
		if end := strings.LastIndex(s, "```"); end >= 0 {
			s = s[:end]
		}
		s = strings.TrimSpace(s)
	}
	start := strings.IndexByte(s, '{')
	if start < 0 {
		return ""
	}
	depth := 0
	inString := false
	escaped := false
	for i := start; i < len(s); i++ {
		c := s[i]
		if inString {
			if escaped {
				escaped = false
				continue
			}
			if c == '\\' {
				escaped = true
				continue
			}
			if c == '"' {
				inString = false
			}
			continue
		}
		switch c {
		case '"':
			inString = true
		case '{':
			depth++
		case '}':
			depth--
			if depth == 0 {
				return s[start : i+1]
			}
		}
	}
	return ""
}

// parseAgentAction 将快模型回复解析为受限的单步动作。
func parseAgentAction(raw string) (agentAction, error) {
	jsonStr := extractFirstJSONObject(raw)
	if jsonStr == "" {
		return agentAction{}, errors.New("未找到有效 JSON 对象")
	}
	var m map[string]any
	if err := json.Unmarshal([]byte(jsonStr), &m); err != nil {
		return agentAction{}, err
	}
	act := agentAction{}
	act.Action = strings.ToLower(strings.TrimSpace(fmtString(m["action"])))
	act.Action = strings.TrimPrefix(act.Action, "phone_")
	if act.Action == "global_action" {
		if ga := strings.ToLower(strings.TrimSpace(fmtString(m["global_action"]))); ga == "back" {
			act.Action = "back"
		}
	}
	if act.Action == "scroll_collect" {
		act.Action = "read_list"
	}
	if act.Action == "" {
		return agentAction{}, errors.New("缺少 action 字段")
	}
	switch act.Action {
	case "click", "type", "scroll", "read_list", "get_tree", "back", "wait", "open_app",
		"search", "add_to_cart", "set_quantity", "delete_item", "verify_items",
		"done", "need_user":
	default:
		return agentAction{}, fmt.Errorf("不支持的动作: %s", act.Action)
	}
	if nid, ok := parseFlexNodeID(m["node_id"]); ok {
		act.NodeID = nid
		act.HasNodeID = true
	}
	act.Text = fmtString(m["text"])
	act.Desc = fmtString(m["desc"])
	act.Hint = fmtString(m["hint"])
	act.ResID = fmtString(m["res_id"])
	act.Direction = strings.ToLower(strings.TrimSpace(fmtString(m["direction"])))
	act.App = strings.TrimSpace(fmtString(m["app"]))
	act.Summary = strings.TrimSpace(fmtString(m["summary"]))
	act.Reason = strings.TrimSpace(fmtString(m["reason"]))
	act.Note = strings.TrimSpace(fmtString(m["note"]))
	act.Query = strings.TrimSpace(firstNonEmpty(fmtString(m["query"]), fmtString(m["keyword"])))
	act.Target = strings.TrimSpace(firstNonEmpty(fmtString(m["target"]), fmtString(m["name"])))
	act.Spec = strings.TrimSpace(fmtString(m["spec"]))
	act.Price = strings.TrimSpace(fmtString(m["price"]))
	if q, okQ := asInt64(m["quantity"]); okQ {
		act.Quantity = int(q)
	}
	if exp, okE := m["expect"].(map[string]any); okE && exp != nil {
		act.Expect = targetConstraint{
			Name:  strings.TrimSpace(firstNonEmpty(fmtString(exp["name"]), fmtString(exp["target"]))),
			Spec:  strings.TrimSpace(fmtString(exp["spec"])),
			Price: strings.TrimSpace(fmtString(exp["price"])),
		}
		if q, okQ := asInt64(exp["quantity"]); okQ {
			act.Expect.Quantity = int(q)
		}
	}
	if cl, ok := m["checklist"].([]any); ok {
		for _, rawItem := range cl {
			if s := strings.TrimSpace(fmtString(rawItem)); s != "" {
				act.Checklist = append(act.Checklist, clipRunes(s, 120))
			}
		}
	}
	if b, ok := m["submit"].(bool); ok {
		act.Submit = b
	}
	if b, ok := m["replace"].(bool); ok {
		act.Replace = b
	}
	if items, ok := m["items"].([]any); ok {
		act.Items = items
	}
	if ms, ok := asInt64(m["ms"]); ok {
		act.MS = ms
	}
	if n, ok := asInt64(m["max_scrolls"]); ok {
		act.MaxScrolls = int(n)
	}
	x, okX := parseRoundedCoord(m["x"])
	y, okY := parseRoundedCoord(m["y"])
	if okX && okY {
		act.X = x
		act.Y = y
		act.HasCoords = true
	}
	return act, nil
}

func fmtString(v any) string {
	s, _ := v.(string)
	return s
}

// lookupNodeLine 在紧凑屏幕树文本中按 "[nodeID]" 前缀反查该节点的完整描述行。
func lookupNodeLine(treeText string, nodeID int) string {
	if treeText == "" {
		return ""
	}
	prefix := fmt.Sprintf("[%d]", nodeID)
	for _, line := range strings.Split(treeText, "\n") {
		trimmed := strings.TrimSpace(line)
		if strings.HasPrefix(trimmed, prefix+" ") || trimmed == prefix {
			return trimmed
		}
	}
	return ""
}

// checkAgentActionRisk 双层校验本地代理动作是否命中支付/删除/发送等高风险词（仅检查目标控件本身文案，不扫描 model reason 或销量文案）。
func checkAgentActionRisk(act agentAction, treeText string) (category, matched string, risky bool) {
	if act.Action != "click" && !(act.Action == "type" && act.Submit) {
		return "", "", false
	}
	fields := []string{act.Desc, act.Hint}
	if act.Action == "click" {
		fields = append([]string{act.Text}, fields...)
	}
	if act.Action == "type" && act.Submit {
		fields = append(fields, act.Text)
	}
	for _, f := range fields {
		if c, kw, hit := matchRiskKeywords(f); hit {
			return c, kw, true
		}
	}
	if act.HasNodeID {
		if line := lookupNodeLine(treeText, act.NodeID); line != "" {
			if parsed := parseTreeNodes(line); len(parsed) == 1 {
				n := parsed[0]
				for _, f := range []string{n.Text, n.Desc, n.Hint} {
					if c, kw, hit := matchRiskKeywords(f); hit {
						return c, kw, true
					}
				}
			} else if c, kw, hit := matchRiskKeywords(line); hit {
				return c, kw, true
			}
		}
	}
	return "", "", false
}

// formatAgentIslandStep 生成写入灵动岛的安全简短步骤文案（绝不包含输入正文）。
func formatAgentIslandStep(step, maxSteps int, act agentAction) string {
	label := ""
	switch act.Action {
	case "click":
		if r := strings.TrimSpace(act.Reason); r != "" {
			label = r
		} else if t := strings.TrimSpace(act.Text); t != "" {
			label = "点击 " + t
		} else {
			label = "点击元素"
		}
	case "type":
		label = "输入关键词"
	case "scroll":
		switch act.Direction {
		case "up":
			label = "向上滑动"
		case "left":
			label = "向左滑动"
		case "right":
			label = "向右滑动"
		default:
			label = "向下滑动"
		}
	case "read_list":
		label = "采集列表"
	case "get_tree":
		label = "刷新页面文本"
	case "search":
		label = "搜索商品"
	case "add_to_cart":
		label = "加入购物车"
	case "set_quantity":
		label = "调整数量"
	case "delete_item":
		label = "删除商品"
	case "verify_items":
		label = "核验明细"
	case "back":
		label = "返回上一页"
	case "wait":
		label = "等待加载"
	case "open_app":
		if act.App != "" {
			label = "打开 " + act.App
		} else {
			label = "打开应用"
		}
	default:
		label = "执行中"
	}
	label = clipText(strings.Join(strings.Fields(label), " "), 12)
	return fmt.Sprintf("%d/%d %s", step, maxSteps, label)
}

// screenFingerprint 剥离易变的 [node_id] 编号后计算当前屏的稳定内容指纹（16 位 hex）。
func screenFingerprint(sc map[string]any) string {
	if sc == nil {
		return ""
	}
	pkg := screenPackage(sc)
	tree := screenTreeText(sc)
	var b strings.Builder
	b.WriteString(pkg)
	b.WriteByte('\n')
	for _, line := range strings.Split(tree, "\n") {
		trimmed := strings.TrimSpace(line)
		if trimmed == "" {
			continue
		}
		b.WriteString(agentNodeIDHead.ReplaceAllString(trimmed, ""))
		b.WriteByte('\n')
	}
	sum := sha256.Sum256([]byte(b.String()))
	return hex.EncodeToString(sum[:])[:16]
}

// extractNodeFingerprint 从节点行提取去除了编号、资源 ID 与坐标的核心文案指纹（用于已访问订单/条目的去重）。
func extractNodeFingerprint(treeText string, nodeID int) string {
	line := lookupNodeLine(treeText, nodeID)
	if line == "" {
		return ""
	}
	var quoted []string
	for _, m := range agentQuotedText.FindAllStringSubmatch(line, -1) {
		if len(m) == 2 {
			t := strings.Join(strings.Fields(strings.TrimSpace(m[1])), " ")
			if t != "" {
				quoted = append(quoted, t)
			}
		}
	}
	if len(quoted) > 0 {
		return clipRunes(strings.Join(quoted, " | "), 80)
	}
	s := agentNodeIDHead.ReplaceAllString(line, "")
	s = agentBoundsTail.ReplaceAllString(s, "")
	s = agentResIDTok.ReplaceAllString(s, "")
	s = strings.Join(strings.Fields(strings.TrimSpace(s)), " ")
	if len([]rune(s)) < 4 {
		return ""
	}
	return clipRunes(s, 80)
}

// isNavigationalLabel 排除纯返回/筛选/Tab 等通用导航按钮（含带角标数字的如「我买到的 12」「待收货(2)」），
// 避免误判为“已访问的列表条目”而拦截正常导航路线。
func isNavigationalLabel(fp string) bool {
	if fp == "" {
		return true
	}
	lower := strings.ToLower(strings.TrimSpace(fp))
	cleaned := stripNavBadgeLabel(lower)
	common := []string{
		"返回", "关闭", "跳过", "确定", "确认", "取消", "完成", "重置", "搜索", "筛选", "全部",
		"我的", "个人中心", "我的淘宝", "我的京东", "我的闲鱼", "首页", "订单", "我的订单", "全部订单", "订单详情", "订单中心",
		"待付款", "待支付", "待发货", "待收货", "待收货/使用", "待使用", "待评价", "评价", "退换/售后", "退款/售后", "售后",
		"已买到", "我买到的", "我卖出的", "我发布的", "查看全部", "查看全部订单",
		"查看物流", "物流", "物流详情", "物流信息", "查看全部物流", "全部物流",
		"加入购物车", "确定加入购物车", "确认加入购物车", "确认加购", "选好了", "选择规格", "选规格",
		"发送", "发送消息", "send", "send message",
		"收件箱", "全部邮件", "未读邮件", "消息", "购物车", "设置", "back", "close", "search",
	}
	for _, c := range common {
		if lower == c || (cleaned != "" && cleaned == c) {
			return true
		}
	}
	// 多段拼接的导航指纹（如 "我买到的 | 12" 剥离数字后仍保留导航词）
	if cleaned != "" && len([]rune(cleaned)) <= 8 {
		navContains := []string{"我买到的", "我的订单", "全部订单", "待收货", "待发货", "待付款", "退换/售后", "退款/售后", "收件箱"}
		for _, nc := range navContains {
			if strings.Contains(cleaned, nc) {
				return true
			}
		}
	}
	return false
}

// findUniqueReboundNode 当 click(node_id) 返回 stale_node（not_sent）时，在最新树中按原节点精确标签查找唯一活节点。
// 仅当恰好唯一命中 1 个可见节点时返回 true；命中 0 个或多个同名节点绝不盲点。
func findUniqueReboundNode(nodes []treeNode, prev treeNode) (treeNode, bool) {
	wantLabel := strings.TrimSpace(prev.label())
	if wantLabel == "" || len(nodes) == 0 {
		return treeNode{}, false
	}
	wantRes := strings.ToLower(strings.TrimSpace(prev.ResID))
	var exactRes []treeNode
	var sameLabel []treeNode
	for _, n := range nodes {
		if n.width() <= 0 || n.height() <= 0 || isPasswordLikeNode(n) {
			continue
		}
		if strings.TrimSpace(n.label()) != wantLabel {
			continue
		}
		sameLabel = append(sameLabel, n)
		if wantRes != "" && strings.ToLower(strings.TrimSpace(n.ResID)) == wantRes {
			exactRes = append(exactRes, n)
		}
	}
	if len(exactRes) == 1 {
		return exactRes[0], true
	}
	if len(exactRes) == 0 && len(sameLabel) == 1 {
		return sameLabel[0], true
	}
	return treeNode{}, false
}

func semanticActionSignature(act agentAction, treeText string) string {
	switch act.Action {
	case "click":
		if act.HasNodeID {
			if fp := extractNodeFingerprint(treeText, act.NodeID); fp != "" {
				return "click:fp:" + fp
			}
			return fmt.Sprintf("click:id:%d", act.NodeID)
		}
		if act.HasCoords {
			return fmt.Sprintf("click:xy:%s", visionCoordBucket(act.X, act.Y))
		}
		return fmt.Sprintf("click:sel:%s|%s|%s", act.Text, act.Desc, act.ResID)
	case "type":
		return fmt.Sprintf("type:%v:%d:%v:%s", act.HasNodeID, act.NodeID, act.Submit, clipRunes(act.Text, 24))
	case "scroll":
		dir := act.Direction
		if dir == "" {
			dir = "down"
		}
		return "scroll:" + dir
	case "open_app":
		return "open_app:" + act.App
	default:
		return act.Action
	}
}

func screenNeedsFullRefetch(sc map[string]any) (truncated bool, sparse bool) {
	if sc == nil {
		return false, true
	}
	if tr, ok := sc["truncated"].(bool); ok && tr {
		truncated = true
	}
	if nc, ok := asInt64(sc["node_count"]); ok && nc <= 5 {
		sparse = true
	}
	return truncated, sparse
}

// finalizeChecklistOnDone 在任务 done 收尾时，把残留的「查看中/查询中/进行中」状态归一为「已查」。
func finalizeChecklistOnDone(list []string) []string {
	if len(list) == 0 {
		return list
	}
	repl := strings.NewReplacer(
		"[查看中]", "[已查]",
		"[查询中]", "[已查]",
		"[进行中]", "[已查]",
		"查看中", "已查",
		"查询中", "已查",
		"进行中", "已查",
	)
	out := make([]string, len(list))
	for i, item := range list {
		out[i] = repl.Replace(item)
	}
	return out
}

const agentSystemPrompt = `你是手机本地操作执行器，负责在 Android 屏幕上一步步完成目标。
每次必须且只能输出一个 JSON 对象，不要输出任何额外文字或解释。

可用动作（node_id 是屏幕树中 [数字] 的整数，例如 [12] 填 12）：
【推荐通用宏——1步完成并内置目标绑定/幂等/校验】
- {"action":"search","query":"鲜切羊排块","reason":"搜索商品"}
- {"action":"add_to_cart","node_id":42,"target":"鲜切羊排块","spec":"500g","price":"39.9","quantity":1,"reason":"绑定卡片后加购"} （target/spec/price 必填以防误加；也可省 node_id 由运行时唯一匹配）
- {"action":"set_quantity","target":"油麦菜","quantity":1,"reason":"调整购物车数量"}
- {"action":"delete_item","target":"西鲜记羊排","spec":"1kg","price":"139","reason":"精确删除误加项"}
- {"action":"verify_items","reason":"在购物车/结果页核验全部目标的名称/规格/价格/数量"}
【基础原子动作】
- {"action":"click","node_id":12,"expect":{"name":"可选:校验所属卡片"},"reason":"点击","note":"可选:记录本页事实","checklist":["可选:更新进度"]}
- {"action":"click","x":270,"y":610,"reason":"视觉坐标点击"} （仅在无可读节点/截图视觉模式下使用，按截图网格像素坐标填写）
- {"action":"type","node_id":12,"text":"关键词","submit":true,"reason":"输入"}
- {"action":"scroll","direction":"down","reason":"向下翻看"} （up/down/left/right）
- {"action":"read_list","max_scrolls":2,"reason":"采集列表"} （别名 scroll_collect）
- {"action":"get_tree","reason":"刷新完整页面文本"}
- {"action":"back","reason":"返回","note":"离开详情页前必须记录查到的关键信息"}
- {"action":"wait","ms":1200,"reason":"等待加载"}
- {"action":"open_app","app":"淘宝","reason":"打开目标应用"}
- {"action":"done","summary":"简洁中文总结","items":[{"title":"...","spec":"...","price":"...","quantity":1,"status":"..."}],"reason":"已完成"}
- {"action":"need_user","summary":"原因说明","reason":"需要机主处理"}

规则：
1. 遇广告、促销、更新、权限弹窗优先点关闭或跳过。
2. 购物/多件写操作优先使用 search、add_to_cart、set_quantity、delete_item、verify_items 宏，严禁猜测相似商品规格或价格；若任务要求确保购物车已有 N 份或防重复加购，优先先看购物车或用 verify_items 检查已有数量，已有则跳过加购或用 set_quantity 调整，严禁盲目再次加购。
3. 写操作（加购/改数量/删除）绝不可仅凭 click sent 自报 done！必须在购物车/结果页调用 verify_items 核验全部目标的名称、规格、价格、数量；若核验发现误加项或数量不对，立即用 delete_item 或 set_quantity 回滚修正后再 verify_items。
4. 查物流或预计送达时间（ETA）时，必须点进「查看物流」或物流轨迹行进入物流详情页，读取顶部预计送达时间。
5. 多目标任务用 checklist 追踪进度、离开详情页前用 note 落盘事实，严禁重复点击「已查看条目」。
6. 页面提示 reached_end 时禁止再向该方向滚动；遇登录、验证码、人脸、付款、提交订单、清空购物车、注销账号、发送消息时，必须返回 need_user，严禁自行点击。
7. 一旦 verify_items 返回全部任务核验通过，下一步必须立刻返回 done（并将 checklist 已完成项标为 [已查]），严禁重复调用 verify_items。
8. 若当前运行在手机主屏前台（如导航、放歌、打开给机主看），完成最终目标操作（例如已点「开始导航」进入导航态）后立即返回 done，保留应用在前台。
9. 在搜索结果页或筛选面板严禁调用 verify_items；点「加入购物车」或「选择规格」打开规格弹窗后，必须先选定规格并点弹窗内「确定/确认加入购物车/加入购物车」等弹窗关闭后，才可进入购物车或 verify_items。
10. 发送消息/私信属于不可逆写操作：点击发送或 type(submit=true) 后，若输入框已清空或会话中出现该消息即视为发送成功，严禁再次输入或重发；如未立即看到气泡，先 wait 或滚动确认，绝不重复发送。
11. 若当前附带了带网格的屏幕截图（自绘/空树页面），请直接看图按网格像素坐标使用 {"action":"click","x":...,"y":...} 点击（如弹窗关闭 × 按钮或目标条目）、或用 scroll 滚动、或直接输出 done 总结画面内容；仍严禁点击支付/删除/发送等高风险按钮。严禁在两个标签/按钮之间反复来回切换；若未能读取到目标关键信息，必须返回 need_user 说明卡点，严禁强行返回 done。
12. 在搜索结果页、餐厅/商品/订单等列表页需要浏览多家信息、对比评分/价格或汇总前几名时，严禁连续手动 scroll 翻屏！必须优先调用 read_list（max_scrolls=2）一次批量采集多屏列表内容，再基于已采集列表条目直接总结输出 done。
13. 查订单、查快递/物流、查收件箱等页面浏览任务时，优先走最短直达路径（如底栏「我的/个人中心」→「我的订单/待收货/我买到的」），严禁在首页推荐流来回滚动瞎逛；只要无障碍树中有可用控件，优先用 node_id 点击，避免不必要的视觉坐标点击。`

func formatAgentUserPrompt(
	goal string,
	stepsTaken, maxSteps int,
	tasks []*agentTaskItem,
	ledger map[string]*ledgerEntry,
	findings, checklist, visited, history []string,
	reachedDirs []string,
	guardFeedback string,
	screenText string,
	collectedJSON string,
) string {
	var b strings.Builder
	fmt.Fprintf(&b, "目标：%s\n进度：已执行 %d/%d 步\n", goal, stepsTaken, maxSteps)
	if len(tasks) > 0 {
		b.WriteString("结构化任务清单（含约束与核验状态）：\n")
		for _, t := range tasks {
			fmt.Fprintf(&b, "- [%s] %s", t.Status, t.Constraint.display())
			if t.Evidence != "" {
				fmt.Fprintf(&b, "（%s）", clipRunes(t.Evidence, 60))
			}
			b.WriteByte('\n')
		}
	}
	if len(ledger) > 0 {
		b.WriteString("幂等账本（已达目标数量严禁重复加购）：\n")
		keys := make([]string, 0, len(ledger))
		for k := range ledger {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			le := ledger[k]
			fmt.Fprintf(&b, "- %s: action=%s count=%d/%d status=%s\n", le.Target, le.Action, le.ExecutedCount, le.TargetQty, le.Status)
		}
	}
	if len(checklist) > 0 {
		b.WriteString("子目标清单：\n")
		for _, c := range checklist {
			fmt.Fprintf(&b, "- %s\n", c)
		}
	}
	if len(findings) > 0 {
		b.WriteString("已记录发现（工作记忆，不会丢失）：\n")
		for _, f := range findings {
			fmt.Fprintf(&b, "- %s\n", f)
		}
	}
	if len(visited) > 0 {
		b.WriteString("已打开/已查看过的条目（禁止重复点击）：\n")
		for _, v := range visited {
			fmt.Fprintf(&b, "- %s\n", v)
		}
	}
	if len(history) > 0 {
		b.WriteString("最近步骤：\n")
		for _, h := range agentHistoryView(history) {
			fmt.Fprintf(&b, "- %s\n", h)
		}
	}
	if len(reachedDirs) > 0 {
		fmt.Fprintf(&b, "当前页已触底方向：%s（严禁继续向该方向滚动）\n", strings.Join(reachedDirs, ", "))
	}
	if guardFeedback != "" {
		fmt.Fprintf(&b, "系统纠偏：%s\n", guardFeedback)
	}
	if collectedJSON != "" {
		b.WriteString("已采集列表条目：\n")
		b.WriteString(collectedJSON)
		b.WriteByte('\n')
	}
	b.WriteString("当前屏幕：\n")
	if screenText == "" {
		b.WriteString("(空屏幕或无可用树)")
	} else {
		b.WriteString(clipRunes(screenText, agentMaxTreeChars))
	}
	return b.String()
}

// pushAgentProgress 最佳努力向手机灵动岛推送实时进度（失败不阻塞主流程）。
func (a *App) pushAgentProgress(ctx context.Context, caller rpcCaller, stepText string, attention bool) {
	pctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	_, _ = a.callPhoneRPCBudget(pctx, "agent_progress", map[string]any{
		"step_text":       stepText,
		"needs_attention": attention,
	}, caller, 0, 2000)
}

func agentToolResult(id any, m map[string]any) map[string]any {
	isError := false
	if code, _ := m["error_code"].(string); code != "" {
		isError = true
		addHint(m, code)
	}
	return textResult(id, marshalResult(m), isError)
}

func agentToolError(id any, outcome, code, msg string) map[string]any {
	return agentToolResult(id, map[string]any{
		"outcome":    outcome,
		"error_code": code,
		"error":      msg,
	})
}

func extractScreenFromRPC(m map[string]any) map[string]any {
	if m == nil {
		return nil
	}
	if sc, ok := m["screen"].(map[string]any); ok && sc != nil {
		return sc
	}
	return nil
}

func screenPackage(sc map[string]any) string {
	if sc == nil {
		return ""
	}
	if pkg, _ := sc["package"].(string); pkg != "" {
		return pkg
	}
	pkg, _ := sc["tree_package"].(string)
	return pkg
}

func screenTreeText(sc map[string]any) string {
	if sc == nil {
		return ""
	}
	t, _ := sc["tree"].(string)
	return t
}

// handleAgentTool 在手机本地闭环执行开放式多步任务，大幅压缩云端往返耗时。
func (a *App) handleAgentTool(ctx context.Context, id any, args map[string]any, caller rpcCaller, hasCaller bool) map[string]any {
	if args == nil {
		args = map[string]any{}
	}
	if hasCaller && !scopeAllowsControl(caller.Scope) {
		return agentToolError(id, outcomeNotSent, "insufficient_scope",
			"this connection was approved for "+scopeRead+" only, so it cannot use phone_agent")
	}
	if a.isPaused() {
		return agentToolError(id, outcomeNotSent, "paused", pausedMessage)
	}
	args, prio, waitMs, hasWait, qErr := extractQueueOptions(args)
	if qErr != "" {
		return agentToolError(id, outcomeNotSent, "invalid_args", qErr)
	}
	resumeID := optString(args, "resume_id")
	var resumedSession *agentSession
	if resumeID != "" {
		if a.localAgent.sessions == nil {
			return agentToolError(id, outcomeNotSent, "invalid_args", "resume_id session store unavailable")
		}
		sess, ok := a.localAgent.sessions.load(caller.ClientID, resumeID)
		if !ok {
			return agentToolError(id, outcomeNotSent, "invalid_args", "resume_id not found or expired")
		}
		resumedSession = sess
	}
	goal := optString(args, "goal")
	if goal == "" && resumedSession != nil {
		goal = resumedSession.Goal
	}
	if goal == "" {
		return agentToolError(id, outcomeNotSent, "invalid_args", "goal is required")
	}
	if len([]rune(goal)) > maxAgentGoalRunes {
		return agentToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("goal exceeds %d characters", maxAgentGoalRunes))
	}
	targetApp := optString(args, "app")
	initialTasks, tErr := parseInitialTasks(args["tasks"])
	if tErr != nil {
		return agentToolError(id, outcomeNotSent, "invalid_args", tErr.Error())
	}
	verifyWrite := true
	if v, has := args["verify_write"]; has {
		b, ok := v.(bool)
		if !ok {
			return agentToolError(id, outcomeNotSent, "invalid_args", "verify_write must be a boolean")
		}
		verifyWrite = b
	}
	maxSteps := defaultAgentMaxSteps
	if v, has := args["max_steps"]; has {
		n, ok := asInt64(v)
		if !ok || n < 1 || n > maxAgentSteps {
			return agentToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("max_steps must be 1..%d", maxAgentSteps))
		}
		maxSteps = int(n)
	}
	timeoutMs := int64(defaultAgentTimeoutMs)
	if v, has := args["timeout_ms"]; has {
		n, ok := asInt64(v)
		if !ok || n < minAgentTimeoutMs || n > maxAgentTimeoutMs {
			return agentToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("timeout_ms must be %d..%d", minAgentTimeoutMs, maxAgentTimeoutMs))
		}
		timeoutMs = n
	}
	closeOnDone := false
	if v, has := args["close_app"]; has {
		b, ok := v.(bool)
		if !ok {
			return agentToolError(id, outcomeNotSent, "invalid_args", "close_app must be a boolean")
		}
		closeOnDone = b
	}
	onMainScreen := false
	hasOnMainScreen := false
	if v, has := args["on_main_screen"]; has {
		b, ok := v.(bool)
		if !ok {
			return agentToolError(id, outcomeNotSent, "invalid_args", "on_main_screen must be a boolean")
		}
		onMainScreen = b
		hasOnMainScreen = true
	} else if resumedSession != nil && resumedSession.OnMainScreen {
		onMainScreen = true
	}

	skillReq, skillArgErr := parseSkillRequest(args, goal, targetApp, onMainScreen, hasOnMainScreen, resumeID, len(initialTasks) > 0)
	if skillArgErr != "" {
		return agentToolError(id, outcomeNotSent, "invalid_args", skillArgErr)
	}

	cfg := a.localAgent.config()
	if !cfg.Enabled || !a.localAgent.isComplete(cfg) {
		return agentToolError(id, outcomeNotSent, "local_agent_not_configured",
			"local agent is not enabled or configured on the phone")
	}

	ctx, untrack := a.trackRun(ctx, caller.ClientID)
	defer untrack()

	release, ttl, errResp := a.acquireScreenAndQueue(
		ctx, id, caller, hasCaller, "phone_agent", screenControl, true, prio, waitMs, hasWait,
	)
	if errResp != nil {
		return errResp
	}
	defer release()
	// A queued resume must not reuse a snapshot invalidated by the preceding action.
	if resumedSession != nil {
		if current, ok := a.localAgent.sessions.load(caller.ClientID, resumeID); !ok || current != resumedSession {
			return agentToolError(id, outcomeNotSent, "invalid_args", "Session changed while queued. Check current state before continuing.")
		}
	}
	runCtx, cancel := context.WithTimeout(ctx, time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()

	started := a.now()
	var (
		lastScreen                  map[string]any
		openedPkg                   string
		collectedJSON               string
		collectedItems              []any
		anySent                     bool
		anyUnknown                  bool
		stepsTaken                  int
		llmCalls                    int
		llmWaitMs                   int64
		rpcCalls                    int
		skillSteps                  int
		skillHit                    = "miss"
		navSkillID                  string
		skillFallback               string
		skillObs                    *skillObserver
		auxUsed                     int
		consecutiveBlocked          int
		doneGateBlocks              int
		guardFeedback               string
		history                     []string
		findings                    []string
		findingSet                  = map[string]bool{}
		checklist                   []string
		tasks                       = initialTasks
		ledger                      = map[string]*ledgerEntry{}
		visitedTargets              []string
		visitedSet                  = map[string]bool{}
		reachedEndDirs              = map[string]map[string]bool{}
		screenActionCounts          = map[string]int{}
		noEffectGestureClick        = map[string]bool{}
		deadClickNodes              = map[string]bool{}
		trace                       []map[string]any
		blockedEvents               []map[string]any
		lastBlockReason             string
		lastBlockAction             string
		resumedStalled              bool
		priorStalledCount           int
		priorBlockAction            string
		priorBlockReason            string
		priorScreenFP               string
		sawUnreadableDetail         string
		skuPickerPending            bool
		addSubmitted                bool
		addToastSeen                bool
		lastTypedText               string
		pendingSendDraft            string
		pendingSendCtx              string
		pendingSendReason           string
		sendDoneBlocks              int
		visionMode                  bool
		visionUnsupported           bool
		visionFallbackStatus        string
		visionSteps                 int
		activeVisionShot            *visionShot
		sameVisionHashCount         int
		recentVisionBuckets         []string
		deadVisionClicks            = map[string]bool{}
		visionHashVisits            = map[string]int{}
		consecutiveScrollsNoCollect int
		readListEmptyHere           bool
	)

	recordBlock := func(actionName, reason string) {
		lastBlockReason = reason
		lastBlockAction = actionName
		blockedEvents = append(blockedEvents, map[string]any{
			"action": actionName,
			"reason": clipRunes(reason, 160),
		})
		if len(blockedEvents) > 10 {
			blockedEvents = blockedEvents[len(blockedEvents)-10:]
		}
	}

	// 断点续跑：从已保存会话恢复任务清单、幂等账本、工作记忆与上轮受阻诊断，不重做已完成项
	if resumedSession != nil {
		openedPkg = resumedSession.OpenedPkg
		for _, f := range resumedSession.Findings {
			findingSet[f] = true
			findings = append(findings, f)
		}
		checklist = append([]string(nil), resumedSession.Checklist...)
		if len(tasks) == 0 && len(resumedSession.Tasks) > 0 {
			for _, t := range resumedSession.Tasks {
				cp := *t
				tasks = append(tasks, &cp)
			}
		}
		for k, le := range resumedSession.Ledger {
			cp := *le
			ledger[k] = &cp
		}
		for _, v := range resumedSession.VisitedTargets {
			visitedSet[v] = true
			visitedTargets = append(visitedTargets, v)
		}
		if len(resumedSession.CollectedItems) > 0 {
			collectedItems = append([]any(nil), resumedSession.CollectedItems...)
			collectedJSON = clipRunes(string(compactJSON(collectedItems)), agentMaxItemsChars)
		}
		resumedStalled = resumedSession.LastStatus == "stalled"
		priorStalledCount = resumedSession.StalledCount
		priorBlockAction = resumedSession.LastBlockAction
		priorBlockReason = resumedSession.LastBlockReason
		priorScreenFP = resumedSession.LastScreenFP
		sawUnreadableDetail = resumedSession.SawUnreadableDetail
		skuPickerPending = resumedSession.SkuPickerPending
		addSubmitted = resumedSession.AddSubmitted
		addToastSeen = resumedSession.AddToastSeen
		lastTypedText = resumedSession.LastTypedText
		pendingSendDraft = resumedSession.PendingSendDraft
		pendingSendCtx = resumedSession.PendingSendCtx
		pendingSendReason = resumedSession.PendingSendReason
		appendMsg := fmt.Sprintf("已从断点 %s 续跑（保留 %d 条任务与 %d 条账本）", resumedSession.ID, len(tasks), len(ledger))
		history = append(history, appendMsg)
	}

	var past agentPast
	appendHistory := func(entry string) {
		history = append(history, entry)
		if len(history) > agentMaxHistory {
			for _, old := range history[:len(history)-agentMaxHistory] {
				past.evict(old)
			}
			history = history[len(history)-agentMaxHistory:]
		}
	}

	recordFinding := func(note string) {
		note = strings.TrimSpace(note)
		if note == "" || len(findings) >= agentMaxFindings {
			return
		}
		note = clipRunes(note, 200)
		if findingSet[note] {
			return
		}
		findingSet[note] = true
		findings = append(findings, note)
	}

	recordVisited := func(fp string) {
		if fp == "" || isNavigationalLabel(fp) || visitedSet[fp] || len(visitedTargets) >= agentMaxVisited {
			return
		}
		visitedSet[fp] = true
		visitedTargets = append(visitedTargets, fp)
	}

	unverifiedTaskDescriptions := func() []string {
		var out []string
		for _, t := range tasks {
			if t.Status != "verified" {
				out = append(out, fmt.Sprintf("[%s] %s", t.Status, t.Constraint.display()))
			}
		}
		return out
	}

	// callScreenRPC 统一透传单次主屏前台参数（on_main_screen=true），保证整轮任务都在手机主屏前台执行且不改全局模式
	var timings agentTimings
	callScreenRPC := func(c context.Context, action string, params map[string]any, budgetMs int64) (json.RawMessage, error) {
		rpcCalls++
		defer timings.record(action, time.Now())
		if action == "click" && params["node_id"] != nil {
			params["_require_original_node"] = true
		}
		if onMainScreen {
			cloned := make(map[string]any, len(params)+1)
			for k, v := range params {
				cloned[k] = v
			}
			cloned["on_main_screen"] = true
			params = cloned
		}
		return a.callPhoneRPCBudget(c, action, params, caller, ttl, budgetMs)
	}

	// captureVisionShot 拍摄带网格坐标的屏幕截图并按无障碍树指纹复用缓存，避免重复拍图。
	captureVisionShot := func(force bool) *visionShot {
		curTreeFP := screenFingerprint(lastScreen)
		if !force && activeVisionShot != nil && activeVisionShot.ScreenFP == curTreeFP {
			return activeVisionShot
		}
		sctx, scancel := context.WithTimeout(runCtx, 6*time.Second)
		sraw, serr := callScreenRPC(sctx, "screenshot", map[string]any{"grid": true, "max_width": 540}, 6000)
		scancel()
		if serr != nil {
			return nil
		}
		shot := parseVisionShot(sraw, curTreeFP)
		if shot != nil {
			activeVisionShot = shot
		}
		return shot
	}

	// 当 click/open_app 返回被截断（truncated=true）或极稀疏（WebView 仍在渲染）时，自动补抓全量树保留不可点纯文本。
	refetchFullTreeIfNeeded := func(sc map[string]any) map[string]any {
		truncated, sparse := screenNeedsFullRefetch(sc)
		if !truncated && !sparse {
			return sc
		}
		if sparse {
			if sleepBatchDelay(runCtx, 500) != nil {
				return sc
			}
		}
		traw, terr := callScreenRPC(runCtx, "get_tree", map[string]any{
			"only_interactive": false,
			"max_nodes":        agentFullTreeMaxNodes,
		}, phoneBudgetFor("get_tree"))
		if terr != nil {
			return sc
		}
		var tm map[string]any
		if json.Unmarshal(traw, &tm) == nil && tm != nil {
			if fullSc := extractScreenFromRPC(tm); fullSc != nil {
				return fullSc
			}
		}
		return sc
	}

	buildPartialSummary := func(prefix string) string {
		if len(tasks) > 0 {
			verCount := 0
			for _, t := range tasks {
				if t.Status == "verified" {
					verCount++
				}
			}
			prefix = fmt.Sprintf("%s（结构化清单已核验 %d/%d）", prefix, verCount, len(tasks))
		}
		if len(findings) > 0 {
			show := findings
			if len(show) > 3 {
				show = show[:3]
			}
			return fmt.Sprintf("%s；已记录 %d 条发现：%s", prefix, len(findings), strings.Join(show, "；"))
		}
		if len(collectedItems) > 0 {
			return fmt.Sprintf("%s；已采集 %d 条列表内容（见 partial_result）", prefix, len(collectedItems))
		}
		return prefix
	}

	finish := func(status, summary, errCode, errMsg string, items []any, extra map[string]any) map[string]any {
		if anyUnknown && resumeID != "" && a.localAgent.sessions != nil {
			a.localAgent.sessions.delete(resumeID)
		}
		resumable := status == "max_steps" || status == "timeout" || status == "stalled" || status == "unverified" || status == "partial"
		// 仅在真正 done（或明确报错/中止）时自动关应用；可续跑或需机主确认状态保留现场以便 resume_id 无缝续跑
		shouldClose := closeOnDone && openedPkg != "" && status == "done"
		if shouldClose {
			cctx, ccancel := context.WithTimeout(context.Background(), 5*time.Second)
			_, _ = a.callPhoneRPCBudget(cctx, "close_app", map[string]any{"app": openedPkg}, caller, ttl, 5000)
			ccancel()
		} else if status == "done" {
			a.pushAgentProgress(context.Background(), caller, fmt.Sprintf("已完成 · 共%d步", stepsTaken), false)
		}
		out := outcomeOK
		switch {
		case anyUnknown:
			out = outcomeUnknown
		case errCode != "" && !anySent:
			out = outcomeNotSent
		case anySent:
			out = outcomeSent
		}
		res := map[string]any{
			"outcome":          out,
			"status":           status,
			"summary":          summary,
			"steps_taken":      stepsTaken,
			"calls":            stepsTaken,
			"llm_calls":        llmCalls,
			"llm_wait_ms":      llmWaitMs,
			"execution_timing": timings,
			"duration_ms":      a.now().Sub(started).Milliseconds(),
			"model":            cfg.Model,
			"trace":            trace,
		}
		var learnSum skillLearnSummary
		if skillObs != nil {
			if anyUnknown || status != "done" {
				skillObs.markTainted("run_not_clean")
			}
			hasVerifiedEvidence := len(collectedItems) > 0 || len(items) > 0 || isExplicitEmptySearchResults(lastScreen)
			if skillReq != nil && skillReq.Intent == skillIntentOpenPage {
				if skillObs.hasReachedBackbone() {
					hasVerifiedEvidence = true
				} else if reached, _ := verifyTargetPageReached(lastScreen, openedPkg, skillReq.PageKey, nil, anySent); reached {
					hasVerifiedEvidence = true
				}
			}
			learnSum = skillObs.finalize(context.Background(), a, caller, ttl, status, hasVerifiedEvidence, a.now().Sub(started).Milliseconds(), llmCalls, lastScreen)
		}
		if skillReq != nil || skillObs != nil || skillSteps > 0 || skillFallback != "" {
			st := learnSum.State
			sid := learnSum.SkillID
			outcome := learnSum.Outcome
			if st == "" {
				if skillHit == "hit" || skillHit == "skill_nav" {
					st = "enabled"
				} else {
					st = "none"
				}
			}
			if sid == "" && navSkillID != "" {
				sid = navSkillID
			}
			if outcome == "" && skillHit == "skill_nav" {
				outcome = "already_enabled"
			}
			res["skill_metrics"] = skillRunMetrics{
				SkillHit:       skillHit,
				SkillState:     st,
				SkillID:        sid,
				ShadowMatches:  learnSum.ShadowMatches,
				LearnOutcome:   outcome,
				PrunedSteps:    learnSum.PrunedSteps,
				SkillSteps:     skillSteps,
				FallbackReason: skillFallback,
				LLMCalls:       llmCalls,
				LLMWaitMs:      llmWaitMs,
				RPCCalls:       rpcCalls,
				DurationMs:     a.now().Sub(started).Milliseconds(),
				Verified:       status == "done",
			}
		}
		if auxUsed > 0 {
			res["aux_steps"] = auxUsed
		}
		if openedPkg != "" {
			res["opened_app"] = openedPkg
		}
		if onMainScreen {
			res["on_main_screen"] = true
		}
		if pkg := screenPackage(lastScreen); pkg != "" {
			res["package"] = pkg
		} else if openedPkg != "" {
			res["package"] = openedPkg
		}
		if len(items) > 0 {
			res["items"] = items
		}
		if len(findings) > 0 {
			res["findings"] = findings
		}
		if len(checklist) > 0 {
			res["checklist"] = checklist
		}
		if len(tasks) > 0 {
			res["tasks"] = tasks
		}
		if len(ledger) > 0 {
			ledgerList := make([]*ledgerEntry, 0, len(ledger))
			keys := make([]string, 0, len(ledger))
			for k := range ledger {
				keys = append(keys, k)
			}
			sort.Strings(keys)
			for _, k := range keys {
				ledgerList = append(ledgerList, ledger[k])
			}
			res["ledger"] = ledgerList
		}
		if len(visitedTargets) > 0 {
			res["visited"] = visitedTargets
		}
		if len(blockedEvents) > 0 {
			res["blocked_events"] = blockedEvents
		}
		if !anyUnknown && (resumable || status == "need_user" || status == "blocked_high_risk") {
			if a.localAgent.sessions != nil {
				sid := resumeID
				nextStalledCount := 0
				if status == "stalled" {
					if stepsTaken == 0 && resumedStalled {
						nextStalledCount = priorStalledCount + 1
					} else {
						nextStalledCount = 1
					}
				}
				savedID := a.localAgent.sessions.save(&agentSession{
					ID:                  sid,
					ClientID:            caller.ClientID,
					Goal:                goal,
					OpenedPkg:           openedPkg,
					Findings:            append([]string(nil), findings...),
					Checklist:           append([]string(nil), checklist...),
					Tasks:               tasks,
					Ledger:              ledger,
					VisitedTargets:      append([]string(nil), visitedTargets...),
					CollectedItems:      collectedItems,
					LastStatus:          status,
					LastBlockAction:     lastBlockAction,
					LastBlockReason:     lastBlockReason,
					LastScreenFP:        screenFingerprint(lastScreen),
					SawUnreadableDetail: sawUnreadableDetail,
					OnMainScreen:        onMainScreen,
					SkuPickerPending:    skuPickerPending,
					AddSubmitted:        addSubmitted,
					AddToastSeen:        addToastSeen,
					LastTypedText:       lastTypedText,
					PendingSendDraft:    pendingSendDraft,
					PendingSendCtx:      pendingSendCtx,
					PendingSendReason:   pendingSendReason,
					StalledCount:        nextStalledCount,
				})
				res["resume_id"] = savedID
			}
		} else if status == "done" && resumeID != "" && a.localAgent.sessions != nil {
			a.localAgent.sessions.delete(resumeID)
		}
		if resumable {
			partial := map[string]any{}
			if len(findings) > 0 {
				partial["findings"] = findings
			}
			if len(checklist) > 0 {
				partial["checklist"] = checklist
			}
			if len(tasks) > 0 {
				partial["tasks"] = tasks
			}
			if len(visitedTargets) > 0 {
				partial["visited"] = visitedTargets
			}
			if len(collectedItems) > 0 {
				partial["collected_items"] = collectedItems
			}
			if len(partial) > 0 {
				res["partial_result"] = partial
			}
		}
		if errCode != "" {
			res["error_code"] = errCode
		}
		if errMsg != "" {
			res["error"] = sanitizeAgentError(errMsg, cfg.APIKey)
		}
		for k, v := range extra {
			res[k] = v
		}
		if !shouldClose && lastScreen != nil {
			res["screen"] = lastScreen
		}
		if visionFallbackStatus != "" {
			res["vision_fallback"] = visionFallbackStatus
		}
		if visionSteps > 0 {
			res["vision_steps"] = visionSteps
		}
		// 当因不可读空容器页（Weex/Canvas）或需机主/云端视觉确认而停下时，顶层明确返回 unreadable 字段并自动附带截图
		_, unreadableDetail := detectUnreadableEmptyScreen(lastScreen)
		effectiveUnreadable := firstNonEmpty(unreadableDetail, sawUnreadableDetail)
		if effectiveUnreadable != "" && status != "done" {
			res["unreadable_page"] = true
			res["unreadable_reason"] = effectiveUnreadable
		}
		needAttachShot := !shouldClose && (errCode == "" || errCode == "add_to_cart_not_submitted") &&
			(status == "need_user" || (status == "partial" && (effectiveUnreadable != "" || visionMode)) || (effectiveUnreadable != "" && status != "done"))
		if needAttachShot && !a.isPaused() && !a.callerRevoked(caller) {
			if activeVisionShot != nil && activeVisionShot.ScreenFP == screenFingerprint(lastScreen) && activeVisionShot.Image != nil {
				res["screenshot"] = activeVisionShot.Meta
				return imageResult(id, activeVisionShot.Image, marshalResult(res))
			}
			sctx, scancel := context.WithTimeout(context.Background(), 5*time.Second)
			sraw, serr := callScreenRPC(sctx, "screenshot", map[string]any{"grid": true, "max_width": 540}, 5000)
			scancel()
			if serr == nil {
				if img, meta := screenshotContent(sraw); img != nil {
					res["screenshot"] = meta
					return imageResult(id, img, marshalResult(res))
				}
			}
		}
		return agentToolResult(id, res)
	}

	// 结构化 navigate_and_capture 走最短路径：不先盲开应用、不进入通用视觉循环或 read_list。
	if skillReq != nil && skillReq.Explicit && skillReq.Intent == skillIntentNavCapture {
		return a.runNavigateAndCapture(runCtx, id, caller, ttl, skillReq, cfg, started, closeOnDone, &timings, callScreenRPC, refetchFullTreeIfNeeded)
	}

	// 初始化屏幕：断点续跑时跳过重新打开应用直接读屏；首次运行且指定了 app 则先打开目标应用。
	if targetApp != "" && resumedSession == nil {
		raw, err := callScreenRPC(runCtx, "open_app", map[string]any{
			"app":         targetApp,
			"return_tree": true,
			"max_nodes":   agentActionMaxNodes,
			"_agent_step": fmt.Sprintf("1/%d 打开 %s", maxSteps, clipText(targetApp, 10)),
		}, phoneBudgetFor("open_app"))
		if err != nil {
			return errorResult(id, true, err)
		}
		var m map[string]any
		if json.Unmarshal(raw, &m) != nil || m == nil {
			return agentToolError(id, outcomeUnknown, "bridge_bad_response", "phone bridge sent an unreadable answer")
		}
		if ec, _ := m["error_code"].(string); ec != "" {
			return textResult(id, marshalResult(m), true)
		}
		anySent = true
		lastScreen = refetchFullTreeIfNeeded(extractScreenFromRPC(m))
		if p, _ := m["package"].(string); p != "" {
			openedPkg = p
		} else {
			openedPkg = screenPackage(lastScreen)
		}
		if openedPkg == "" {
			openedPkg = targetApp
		}
		appendHistory("已打开应用 " + openedPkg)
	} else {
		raw, err := callScreenRPC(runCtx, "get_tree", map[string]any{
			"only_interactive": false,
			"max_nodes":        agentFullTreeMaxNodes,
		}, phoneBudgetFor("get_tree"))
		if err != nil {
			return errorResult(id, false, err)
		}
		var m map[string]any
		if json.Unmarshal(raw, &m) == nil && m != nil {
			lastScreen = extractScreenFromRPC(m)
		}
		// 断点续跑时对比当前屏与上次受阻屏：页面已变按新状态重规划；
		// 若仍在同一不可读空容器页或连续 stalled>=2，直接先自动 back 一步脱离死胡同，绝不 0 步原地打转
		if resumedSession != nil {
			newFP := screenFingerprint(lastScreen)
			unreadableNow, unreadableDetail := detectUnreadableEmptyScreen(lastScreen)
			if priorScreenFP != "" && newFP != "" && newFP != priorScreenFP {
				visitedTargets = nil
				visitedSet = map[string]bool{}
				guardFeedback = "已从断点续跑，且当前页面已发生变化；请直接基于当前最新屏幕树重新规划下一步，不要照搬旧页面步骤。"
			} else if unreadableNow || (resumedStalled && priorStalledCount >= 2) {
				braw, berr := callScreenRPC(runCtx, "global_action", map[string]any{
					"action":      "back",
					"return_tree": true,
					"max_nodes":   agentActionMaxNodes,
					"_agent_step": fmt.Sprintf("1/%d 脱离受阻页", maxSteps),
				}, phoneBudgetFor("global_action"))
				if berr == nil {
					var bm map[string]any
					if json.Unmarshal(braw, &bm) == nil && bm != nil {
						if outStr, _ := bm["outcome"].(string); outStr == outcomeSent {
							anySent = true
						}
						if sc := extractScreenFromRPC(bm); sc != nil {
							lastScreen = refetchFullTreeIfNeeded(sc)
						}
						stepsTaken++
						reasonMsg := "续跑自动脱离不可读/受阻页面"
						if unreadableDetail != "" {
							reasonMsg = "续跑自动脱离不可读空容器页"
						}
						trace = append(trace, map[string]any{
							"step":    stepsTaken,
							"action":  "back",
							"outcome": outcomeSent,
							"reason":  reasonMsg,
						})
						appendHistory("续跑已自动执行 back 脱离受阻页")
						visitedTargets = nil
						visitedSet = map[string]bool{}
						guardFeedback = fmt.Sprintf(
							"续跑检测到仍停留在上次受阻页（%s），系统已自动执行 back 退回上一页！请基于当前最新屏幕树换策略推进（例如在详情页直接选规格加购、或用 read_list 定位），严禁再次进入刚脱离的不可读页面。",
							firstNonEmpty(unreadableDetail, clipRunes(priorBlockReason, 60)),
						)
					}
				}
			} else if resumedStalled {
				guardFeedback = fmt.Sprintf(
					"上一轮在当前页面因「%s」受阻（stalled），本轮严禁再重复失败动作 %s！请立即换策略：改用普通 click 点击页面内搜索图标/具体商品、用 read_list 采集列表，或用 back 退回上一页重新定位。",
					firstNonEmpty(clipRunes(priorBlockReason, 70), "辅助等待或操作未推进"),
					firstNonEmpty(priorBlockAction, "重复等待"),
				)
			}
		}
	}

	// 首次运行且无待发草稿/写任务/续跑会话时，在进入模型循环前尝试技能匹配、复用或挂载自主学习/影子验证观察器
	if skillReq != nil && resumedSession == nil && len(tasks) == 0 && len(ledger) == 0 && pendingSendDraft == "" && !isHighRiskSkillGoal(goal) {
		lookupPkg := firstNonEmpty(openedPkg, screenPackage(lastScreen), targetApp)
		rpcCalls++
		lookup := a.callSkillLookup(runCtx, caller, ttl, lookupPkg, skillReq.DisplayMode, skillReq.Intent, skillReq.PageKey)
		if lookup.Available {
			match := selectSkillCandidate(lookup, lastScreen, skillReq)
			// 匹配阶段仅在 App 版本变化时上报暂停旧版；当前起点页不同绝不计技能质量失败
			if match.StaleSkill != nil && match.VersionChanged && match.MismatchReason != "" {
				a.callSkillReport(runCtx, caller, ttl, *match.StaleSkill, skillReq.RootRunID, match.MismatchReason, 0, a.now().Sub(started).Milliseconds(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
			}
			attachObserver := true
			if match.Selected != nil {
				replayOut := a.runReadonlySkillReplay(
					runCtx, id, caller, ttl, skillReq, lookup, *match.Selected,
					lastScreen, openedPkg, cfg, started, closeOnDone, &timings, callScreenRPC, refetchFullTreeIfNeeded,
				)
				if replayOut.Handled {
					return replayOut.Response
				}
				if replayOut.NavigatedBySkill {
					skillHit = "skill_nav"
					navSkillID = replayOut.SkillID
					skillSteps += replayOut.SkillSteps
					stepsTaken += replayOut.StepsTaken
					if replayOut.AnySent {
						anySent = true
					}
					if replayOut.LastScreen != nil {
						lastScreen = replayOut.LastScreen
					}
					for _, note := range replayOut.CompletedNotes {
						appendHistory(note)
					}
					if replayOut.RemainingHint != "" {
						guardFeedback = replayOut.RemainingHint
					}
					// 已由启用技能直达目标页，不再重复挂载学习观察器
					attachObserver = false
				} else if replayOut.FallbackToAgent {
					skillHit = "fallback"
					skillFallback = replayOut.FallbackReason
					skillSteps += replayOut.SkillSteps
					stepsTaken += replayOut.StepsTaken
					if replayOut.AnySent {
						anySent = true
					}
					if replayOut.AnyUnknown {
						anyUnknown = true
					}
					if replayOut.LastScreen != nil {
						lastScreen = replayOut.LastScreen
					}
					if len(replayOut.CollectedItems) > 0 {
						collectedItems = mergeCollectedItems(collectedItems, replayOut.CollectedItems, agentMaxCollected)
						collectedJSON = clipRunes(string(compactJSON(collectedItems)), agentMaxItemsChars)
					}
					for _, note := range replayOut.CompletedNotes {
						appendHistory(note)
					}
					if replayOut.RemainingHint != "" {
						guardFeedback = replayOut.RemainingHint
					}
				}
			} else if match.ShadowCand != nil {
				skillHit = "shadow"
			}
			if attachObserver {
				skillObs = newSkillObserver(lookup, skillReq, firstNonEmpty(lookup.AppPackage, openedPkg, screenPackage(lastScreen)), match.ShadowCand)
			}
		}
	}

	macroState := &agentRunState{
		timings:       &timings,
		app:           a,
		ctx:           runCtx,
		caller:        caller,
		ttl:           ttl,
		tasks:         tasks,
		ledger:        ledger,
		onMainScreen:  onMainScreen,
		refetchFn:     refetchFullTreeIfNeeded,
		recordFinding: recordFinding,
		skillObs:      skillObs,
	}
	if onMainScreen {
		appendHistory("本次运行在手机主屏前台（完成后请保留应用在前台）")
	}
	lastVerifyFP := ""
	verifySameFPCount := 0
	lastVerifyZeroHit := false
	allVerifiedAfterVerify := false
	lastAuxFP := ""
	sameFPAuxCount := 0
	lastAuxAction := ""
	var pendingOrder agentAction
	var cycle navCycle
	var cycleWarned bool
	orderEligible := (agentOrderPolicy == "shadow" || agentOrderPolicy == "enforce") && skillReq != nil && skillReq.Intent == skillIntentOpenPage && skillReq.PageKey == "orders_list" && !isHighRiskSkillGoal(goal) && resumeID == "" && !onMainScreen && !skillReq.HasExtraConstraints && !goalHasExtraFilterOrSortConstraints(goal)

	for stepsTaken < maxSteps && auxUsed < agentMaxAuxBudget {
		if a.isPaused() {
			return finish("paused", "任务已因手机端暂停而中止", "paused", pausedMessage, nil, nil)
		}
		if a.callerRevoked(caller) {
			return finish("revoked", "客户端授权已撤销", "revoked", errAccessRevoked.Error(), nil, nil)
		}
		if runCtx.Err() != nil {
			if revokedContext(runCtx) {
				return finish("revoked", "客户端授权已撤销", "revoked", errAccessRevoked.Error(), nil, nil)
			}
			return finish("timeout", buildPartialSummary(fmt.Sprintf("执行超时（已完成 %d 步）", stepsTaken)), "", "", nil, nil)
		}
		// 剩余时间不足以完成新一轮 LLM + RPC 时提前优雅收尾返回 resume_id，避免超过云端 60s 读超时导致结果丢失
		if dl, hasDL := runCtx.Deadline(); hasDL && time.Until(dl) < agentMinRemainingForStep {
			return finish("timeout", buildPartialSummary(fmt.Sprintf("剩余时间不足，已提前保存断点（已完成 %d 步）", stepsTaken)), "", "", nil, nil)
		}

		displayStep := stepsTaken + 1
		if displayStep > maxSteps {
			displayStep = maxSteps
		}
		// 在调用快模型思考前先更新灵动岛状态
		if !pendingOrder.HasNodeID {
			a.pushAgentProgress(runCtx, caller, fmt.Sprintf("%d/%d 思考中…", displayStep, maxSteps), false)
		}

		curFP := screenFingerprint(lastScreen)
		var curReached []string
		if dirs := reachedEndDirs[curFP]; len(dirs) > 0 {
			for d := range dirs {
				curReached = append(curReached, d)
			}
			sort.Strings(curReached)
		}
		screenRendered := ""
		if lastScreen != nil {
			screenRendered = renderScreen(lastScreen)
		}
		userPrompt := formatAgentUserPrompt(
			goal, stepsTaken, maxSteps,
			tasks, ledger,
			findings, checklist, visitedTargets, past.view(history),
			curReached, guardFeedback, screenRendered, collectedJSON,
		)
		guardFeedback = ""

		unreadableNow, unreadableDetail := detectUnreadableEmptyScreen(lastScreen)
		if unreadableNow {
			sawUnreadableDetail = unreadableDetail
		}
		usedVisionInThisCall := false
		prevShotHash := ""
		var userMessage agentMessage = agentMessage{Role: "user", Content: userPrompt}
		if !visionUnsupported && (unreadableNow || (sameFPAuxCount >= 1 && (lastAuxAction == "wait" || lastAuxAction == "get_tree"))) {
			visionMode = true
			if shot := captureVisionShot(false); shot != nil {
				usedVisionInThisCall = true
				prevShotHash = shot.Hash
				visionHint := fmt.Sprintf("\n\n【视觉兜底模式】当前页面无障碍树不可读或无推进（%s）。已附带带坐标网格的屏幕截图（分辨率 %dx%d，网格间距 %dpx）。请直接看图操作：点击请输出截图内像素坐标 {\"action\":\"click\",\"x\":0..%d,\"y\":0..%d,\"reason\":\"...\"}（例如弹窗关闭 × 按钮或目标条目），滚动用 scroll，已看清结果可直接输出 done 总结。",
					firstNonEmpty(unreadableDetail, "连续等待/刷新无变化"),
					shot.Width, shot.Height, shot.GridStep,
					max(0, shot.Width-1), max(0, shot.Height-1))
				userMessage = agentMessage{
					Role: "user",
					Content: []map[string]any{
						{"type": "text", "text": userPrompt + visionHint},
						{"type": "image_url", "image_url": map[string]any{"url": "data:" + shot.MIME + ";base64," + shot.Base64}},
					},
				}
			}
		}

		var (
			act      agentAction
			parseErr error
		)
		messages := []agentMessage{
			{Role: "system", Content: agentSystemPrompt},
			userMessage,
		}
		localFollowup := pendingOrder.HasNodeID && !usedVisionInThisCall && !unreadableNow
		if localFollowup {
			act = pendingOrder
		}
		pendingOrder = agentAction{}
		for attempt := 0; !localFollowup && attempt < 2; attempt++ {
			stepTO := agentStepLLMTimeout
			if dl, hasDL := runCtx.Deadline(); hasDL {
				if rem := time.Until(dl) - 2*time.Second; rem > 2*time.Second && rem < stepTO {
					stepTO = rem
				}
			}
			// 列表采集后模型总结容易超过 512 tokens 被截断，按语境与重试动态放宽上限
			maxTokens := 768
			if len(collectedItems) > 0 || attempt > 0 {
				maxTokens = 1536
			}
			llmCtx, llmCancel := context.WithTimeout(runCtx, stepTO)
			llmCalls++
			llmStart := a.now()
			reply, statusCode, err := a.localAgent.chatCompletion(llmCtx, cfg, messages, maxTokens)
			llmWaitMs += a.now().Sub(llmStart).Milliseconds()
			llmCancel()
			if err != nil && usedVisionInThisCall && isVisionUnsupportedError(statusCode, err) {
				visionUnsupported = true
				visionMode = false
				usedVisionInThisCall = false
				visionFallbackStatus = "model_no_vision"
				if unreadableNow && activeVisionShot != nil {
					msg := fmt.Sprintf("当前页面为不可读自绘页（%s），且本地模型 %s 不支持图片输入；已自动附带坐标网格截图供云端直接看图操作（切换为支持视觉的模型可开启端侧自动视觉处理）", unreadableDetail, cfg.Model)
					return finish("need_user", buildPartialSummary(msg), "", "", nil, map[string]any{
						"needs_visual_verify": true,
					})
				}
				// 非完全空壳页：回退纯文本静默重试一次，无缝继续执行
				messages[1] = agentMessage{Role: "user", Content: userPrompt}
				llmCtx2, llmCancel2 := context.WithTimeout(runCtx, stepTO)
				llmCalls++
				llmStart2 := a.now()
				reply, _, err = a.localAgent.chatCompletion(llmCtx2, cfg, messages, maxTokens)
				llmWaitMs += a.now().Sub(llmStart2).Milliseconds()
				llmCancel2()
			}
			if err != nil {
				if runCtx.Err() != nil {
					return finish("timeout", buildPartialSummary(fmt.Sprintf("执行超时（已完成 %d 步）", stepsTaken)), "", "", nil, nil)
				}
				return finish("error", buildPartialSummary("本地代理调用模型失败"), "local_agent_llm_error", err.Error(), nil, nil)
			}
			if usedVisionInThisCall {
				visionFallbackStatus = "used"
			}
			act, parseErr = parseAgentAction(reply)
			if parseErr == nil {
				break
			}
			retryHint := "输出格式错误：" + parseErr.Error() + "。请仅输出一个完整闭合的 JSON 对象；若因内容过长被截断，请精简 summary 且 items 仅保留最相关的前 10 条。"
			messages = append(messages,
				agentMessage{Role: "assistant", Content: clipText(reply, 400)},
				agentMessage{Role: "user", Content: retryHint},
			)
		}
		if parseErr != nil {
			if len(collectedItems) > 0 {
				return finish(
					"partial",
					buildPartialSummary("列表已采集，但模型总结输出无法解析，已返回原始采集条目"),
					"",
					"",
					collectedItems,
					map[string]any{
						"incomplete_reason": "local_agent_bad_response",
						"parse_error":       clipRunes(parseErr.Error(), 120),
					},
				)
			}
			return finish("error", buildPartialSummary("模型输出无法解析为有效动作"), "local_agent_bad_response", parseErr.Error(), nil, nil)
		}

		// 立即落盘模型附带的工作记忆与子目标清单（永不随历史滑动丢失）
		if act.Note != "" {
			prevFindings := len(findings)
			recordFinding(act.Note)
			if len(findings) > prevFindings {
				consecutiveScrollsNoCollect = 0
			}
		}
		if len(act.Checklist) > 0 {
			checklist = act.Checklist
		}

		// 完成或请求机主接手（含写操作结果核验 Done Gate：模型不可对未核验写操作自报 done）
		if act.Action == "done" {
			if verifyWrite && len(tasks) > 0 {
				if unverified := unverifiedTaskDescriptions(); len(unverified) > 0 {
					doneGateBlocks++
					if doneGateBlocks <= 2 {
						auxUsed++
						guardFeedback = "禁止自报 done！以下写任务尚未通过明细核验：" + strings.Join(unverified, "、") + "。请先进入购物车/目标页调用 verify_items 核对名称、规格、价格和数量（若有误加或数量不符先 delete_item / set_quantity 修正）。"
						appendHistory("Done门控拦截：存在未核验写任务")
						continue
					}
					return finish("unverified", buildPartialSummary("部分写操作尚未完成结果核验，拒绝标记为 done"), "", "", act.Items, map[string]any{
						"unverified_tasks": unverified,
					})
				}
			}
			checklist = finalizeChecklistOnDone(checklist)
			summary := act.Summary
			if summary == "" {
				summary = buildPartialSummary(fmt.Sprintf("已完成目标（共 %d 步）", stepsTaken))
			}
			// 发送消息门控：明确要求发送的任务（或模型声称已发送），若草稿尚未提交或发送结果不明，严禁采信 done
			wantSend := goalRequestsSendMessage(goal)
			claimsSent := summaryClaimsMessageSent(summary)
			if pendingSendDraft != "" && (wantSend || claimsSent || pendingSendReason != "draft_not_submitted") {
				sendDoneBlocks++
				if sendDoneBlocks <= 1 {
					auxUsed++
					guardFeedback = fmt.Sprintf("禁止自报 done！草稿「%s」仍在输入框中尚未提交发送（原因=%s）。请点击发送按钮完成一次提交；若无法发送请输出 need_user。", clipRunes(pendingSendDraft, 30), pendingSendReason)
					appendHistory("Done门控拦截：消息草稿尚未提交发送")
					continue
				}
				return finish("partial", buildPartialSummary("草稿已写入但尚未提交发送，已阻止误报 done"), "", "", act.Items, map[string]any{
					"incomplete_reason": "message_not_submitted",
					"message_sent":      false,
					"draft_pending":     true,
					"submit_reason":     pendingSendReason,
				})
			}
			if wantSend || claimsSent {
				hasVerifiedSend := false
				var uncertainEntry *ledgerEntry
				hasAnySend := false
				for _, le := range ledger {
					if le.Action != "send_message" {
						continue
					}
					hasAnySend = true
					if le.Status == "verified" {
						hasVerifiedSend = true
					} else if le.Status == "uncertain" && uncertainEntry == nil {
						uncertainEntry = le
					}
				}
				if uncertainEntry != nil && !hasVerifiedSend {
					return finish("unverified", buildPartialSummary("已执行发送操作但未能确认消息是否送达，已阻止误报 done（未自动重试）"), "", "", act.Items, map[string]any{
						"message_sent_confirmed": false,
						"send_status":            "uncertain",
					})
				}
				if wantSend && claimsSent && !hasAnySend {
					sendDoneBlocks++
					if sendDoneBlocks <= 1 {
						auxUsed++
						guardFeedback = "禁止自报 done！任务要求发送消息，但尚未记录到任何实际发送动作。请完成输入并点击发送按钮，或输出 need_user。"
						appendHistory("Done门控拦截：尚未执行任何消息发送动作")
						continue
					}
					return finish("partial", buildPartialSummary("尚未执行消息发送操作，已阻止误报 done"), "", "", act.Items, map[string]any{
						"incomplete_reason": "message_not_submitted",
						"message_sent":      false,
					})
				}
			}
			if incomplete, incReason := isIncompleteDoneResult(summary, act.Items); incomplete {
				return finish("partial", summary, "", "", act.Items, map[string]any{
					"incomplete_reason": incReason,
				})
			}
			return finish("done", summary, "", "", act.Items, nil)
		}
		if act.Action == "need_user" {
			summary := act.Summary
			if summary == "" {
				summary = "当前页面需要机主手动确认或操作"
			}
			extraNeed := map[string]any{}
			if len(tasks) > 0 {
				if skuPickerPending {
					extraNeed["sku_picker_open"] = true
					extraNeed["add_to_cart_confirmed"] = false
				} else {
					allVer := len(unverifiedTaskDescriptions()) == 0
					extraNeed["add_to_cart_confirmed"] = allVer || addToastSeen
					if addSubmitted {
						extraNeed["add_action_submitted"] = true
					}
				}
			}
			a.pushAgentProgress(context.Background(), caller, "需机主确认", true)
			return finish("need_user", summary, "", "", act.Items, extraNeed)
		}

		// 双层安全红线：在执行前拦截支付、删除账号/清空购物车、发送消息等高风险按钮
		curTree := screenTreeText(lastScreen)
		if riskCat, kw, risky := checkAgentActionRisk(act, curTree); risky {
			a.pushAgentProgress(context.Background(), caller, "已拦截高风险操作", true)
			msg := fmt.Sprintf("已在本地拦截高风险操作（%s: %s），请向机主确认后再执行", riskCat, kw)
			return finish("blocked_high_risk", msg, "", "", nil, map[string]any{
				"blocked_category": riskCat,
				"blocked_keyword":  kw,
				"blocked_action":   act.Action,
				"blocked_node_id":  act.NodeID,
			})
		}

		islandStep := formatAgentIslandStep(displayStep, maxSteps, act)

		// 通用运行时宏分发：search / add_to_cart / set_quantity / delete_item / verify_items
		switch act.Action {
		case "search", "add_to_cart", "set_quantity", "delete_item", "verify_items":
			// 规格弹窗未点确定提交前，硬拦截 verify_items，禁止把「打开规格窗」误当「已加购」直接去核验
			if act.Action == "verify_items" && skuPickerPending {
				auxUsed++
				consecutiveBlocked++
				reason := "规格选择弹窗尚未确认提交加购！请先选择匹配规格，再点击弹窗内「确定/确认加入购物车」并等弹窗关闭后，再去购物车核验"
				guardFeedback = reason
				recordBlock("verify_items", reason)
				appendHistory("守卫拦截: " + clipRunes(reason, 70))
				if consecutiveBlocked >= 3 {
					return finish("failed", buildPartialSummary("规格弹窗未确认提交，加购未执行（已阻止误报）"), "add_to_cart_not_submitted", reason, nil, map[string]any{
						"add_to_cart_confirmed": false,
						"sku_picker_open":       true,
					})
				}
				continue
			}
			// 防止 verify_items 在全部核验通过后死循环到超时，或在同一屏无进展空转，或在搜索/筛选页提前空跑
			if act.Action == "verify_items" {
				if len(tasks) > 0 && len(ledger) == 0 && isSearchOrFilterScreen(curTree) {
					allPending := true
					for _, t := range tasks {
						if t.Status != "pending" {
							allPending = false
							break
						}
					}
					if allPending {
						auxUsed++
						consecutiveBlocked++
						reason := "当前正处于搜索结果页或筛选面板，尚未进入商品详情页完成加购，禁止提前调用 verify_items！请先完成筛选并进入目标商品详情页，选定规格并确认加购后再去购物车核验。"
						guardFeedback = reason
						recordBlock("verify_items", reason)
						appendHistory("守卫拦截: " + clipRunes(reason, 70))
						if consecutiveBlocked >= 3 {
							return finish("stalled", buildPartialSummary(fmt.Sprintf("连续提前核验受阻提前结束（原因：%s）", clipRunes(lastBlockReason, 80))), "", "", nil, nil)
						}
						continue
					}
				}
				if allVerifiedAfterVerify && len(tasks) > 0 && len(unverifiedTaskDescriptions()) == 0 {
					checklist = finalizeChecklistOnDone(checklist)
					return finish("done", buildPartialSummary(fmt.Sprintf("全部 %d 项任务已通过明细核验（共 %d 步）", len(tasks), stepsTaken)), "", "", nil, nil)
				}
				if curFP != "" && curFP == lastVerifyFP && (verifySameFPCount >= 2 || (lastVerifyZeroHit && verifySameFPCount >= 1)) {
					auxUsed++
					consecutiveBlocked++
					reason := "当前屏幕已核验过且无新进展，已拦截重复 verify_items；请切换到购物车页、滚动页面或修正异常项"
					if sawUnreadableDetail != "" {
						reason = fmt.Sprintf("当前页无目标条目且本应用购物车为不可读空容器（%s）；请点击「购物车」触发自动截图视觉核验，或输出 need_user，严禁在详情页重复 verify_items", sawUnreadableDetail)
					}
					guardFeedback = reason
					recordBlock("verify_items", reason)
					appendHistory("守卫拦截: " + clipRunes(reason, 70))
					if consecutiveBlocked >= 3 {
						return finish("stalled", buildPartialSummary(fmt.Sprintf("连续重复核验受阻提前结束（原因：%s）", clipRunes(lastBlockReason, 80))), "", "", nil, nil)
					}
					continue
				}
			} else {
				allVerifiedAfterVerify = false
				verifySameFPCount = 0
			}

			macroState.lastScreen = lastScreen
			macroState.collectedItems = collectedItems
			macroState.collectedJSON = collectedJSON
			macroState.tasks = tasks
			macroState.ledger = ledger
			macroState.anySent = anySent
			macroState.anyUnknown = anyUnknown

			var (
				mo            macroOutcome
				extraFeedback string
			)
			switch act.Action {
			case "search":
				mo = macroState.execSearchMacro(firstNonEmpty(act.Query, act.Text), islandStep)
			case "add_to_cart":
				mo = macroState.execAddToCartMacro(act, islandStep)
			case "set_quantity":
				mo = macroState.execSetQuantityMacro(act, islandStep)
			case "delete_item":
				mo = macroState.execDeleteItemMacro(act, islandStep)
			case "verify_items":
				mo, extraFeedback = macroState.execVerifyItemsMacro(islandStep)
			}

			lastScreen = macroState.lastScreen
			collectedItems = macroState.collectedItems
			collectedJSON = macroState.collectedJSON
			tasks = macroState.tasks
			ledger = macroState.ledger
			anySent = macroState.anySent
			anyUnknown = macroState.anyUnknown

			if act.Action == "add_to_cart" && !mo.blocked && mo.err == nil {
				if opened, _ := mo.traceExtra["sku_picker_open"].(bool); opened {
					skuPickerPending = true
					extraFeedback = "已打开规格选择弹窗，加购尚未提交！请先选定目标规格，再点击弹窗内「确定/确认加入购物车」完成提交，弹窗关闭前禁止进购物车或调 verify_items。"
				} else if sub, _ := mo.traceExtra["add_submitted"].(bool); sub {
					skuPickerPending = false
					addSubmitted = true
					if seen, _ := mo.traceExtra["add_toast_seen"].(bool); seen {
						addToastSeen = true
					}
				}
			}
			if act.Action == "verify_items" && !mo.blocked && mo.err == nil {
				if curFP != "" && curFP == lastVerifyFP {
					verifySameFPCount++
				} else {
					lastVerifyFP = curFP
					verifySameFPCount = 1
				}
				verCnt, _ := mo.traceExtra["verified_count"].(int)
				missCnt, _ := mo.traceExtra["missing_count"].(int)
				misCnt, _ := mo.traceExtra["mismatch_count"].(int)
				lastVerifyZeroHit = verCnt == 0 && missCnt > 0
				if lastVerifyZeroHit && sawUnreadableDetail != "" {
					extraFeedback = fmt.Sprintf("当前页未看到目标（可能在商品详情页），且已知本应用购物车为无障碍不可读容器（%s）；若已完成加购请直接点击「购物车」进入购物车页，系统将自动截取购物车画面交由云端视觉核验，严禁在详情页继续 verify_items。", sawUnreadableDetail)
				}
				allVerifiedAfterVerify = len(tasks) > 0 && len(unverifiedTaskDescriptions()) == 0 && missCnt == 0 && misCnt == 0
			}

			if mo.highRisk {
				a.pushAgentProgress(context.Background(), caller, "已拦截高风险操作", true)
				msg := fmt.Sprintf("已在本地拦截高风险操作（%s: %s），请向机主确认后再执行", mo.riskCategory, mo.riskKeyword)
				return finish("blocked_high_risk", msg, "", "", nil, map[string]any{
					"blocked_category": mo.riskCategory,
					"blocked_keyword":  mo.riskKeyword,
					"blocked_action":   act.Action,
					"blocked_node_id":  mo.riskNodeID,
				})
			}
			if mo.err != nil {
				var pe *phoneError
				if errors.As(mo.err, &pe) && pe.Outcome == outcomeUnknown {
					anyUnknown = true
					stepsTaken++
					trace = append(trace, map[string]any{"step": stepsTaken, "action": act.Action, "outcome": outcomeUnknown, "error_code": pe.Code})
					return finish("error", buildPartialSummary("动作送达状态未知，已停止以防重复操作"), pe.Code, pe.Msg, nil, nil)
				}
				if pe != nil && stopAgentOnRefusal(pe.Code) {
					return finish("need_user", "操作被拒绝或已接管，已停止自动执行。", pe.Code, "", nil, nil)
				}
				auxUsed++
				appendHistory(fmt.Sprintf("%s 失败: %s", act.Action, clipText(mo.err.Error(), 60)))
				continue
			}
			if mo.blocked {
				auxUsed++
				consecutiveBlocked++
				guardFeedback = mo.blockReason
				recordBlock(act.Action, mo.blockReason)
				appendHistory("宏校验拦截: " + clipRunes(mo.blockReason, 70))
				if consecutiveBlocked >= 3 {
					return finish("stalled", buildPartialSummary(fmt.Sprintf("连续校验受阻提前结束（原因：%s）", clipRunes(lastBlockReason, 80))), "", "", nil, nil)
				}
				continue
			}
			consecutiveBlocked = 0
			consecutiveScrollsNoCollect = 0
			if act.Action == "search" {
				readListEmptyHere = false
				lastTypedText = ""
			}
			if extraFeedback != "" {
				guardFeedback = extraFeedback
			}
			stepsTaken++
			stepTrace := map[string]any{"step": stepsTaken, "action": act.Action, "outcome": outcomeSent}
			if act.Reason != "" {
				stepTrace["reason"] = clipText(act.Reason, 60)
			}
			for k, v := range mo.traceExtra {
				stepTrace[k] = v
			}
			trace = append(trace, stepTrace)
			appendHistory(mo.summary)
			continue
		}

		// 本地硬循环守卫 + 普通 click 目标绑定与加购幂等账本强制拦截（防止普通 click 绕过 add_to_cart 重复加购）
		blockReason := ""
		var beforeClickNode treeNode
		var hasBeforeClickNode bool
		var plainClickMatchedTask *agentTaskItem
		var plainClickFromDetail bool
		var plainClickCardText string
		var plainClickOpenedSkuEntry bool
		var plainClickSubmitted bool
		var plainClickSkuConfirmed bool
		var plainClickToastSeen bool
		var plainSendText string
		var plainSendVerified bool
		var resolvedSelectorNodeID int
		curPkg := firstNonEmpty(screenPackage(lastScreen), openedPkg)
		if act.Action == "type" && isChatMessageInputContext(curTree, act.NodeID, act.HasNodeID) {
			if sKey := sendMessageLedgerKey(curPkg, curTree, act.Text); sKey != "" {
				if le := ledger[sKey]; le != nil && le.Action == "send_message" && (le.Status == "acted" || le.Status == "verified" || le.Status == "uncertain") {
					blockReason = fmt.Sprintf("幂等拦截：消息「%s」已在当前会话执行过发送（状态=%s），严禁再次输入或重发！若未在最新区域看到，请 wait 或向下滚动确认；如已完成请直接输出 done。", clipRunes(act.Text, 30), le.Status)
				}
			}
		}
		if skuPickerPending && act.Action == "click" {
			selCart := false
			for _, raw := range []string{act.Text, act.Desc} {
				t := stripButtonRoleSuffix(raw)
				if t == "购物车" || t == "去购物车" || t == "查看购物车" || t == "cart" {
					selCart = true
					break
				}
			}
			if selCart {
				blockReason = "规格选择弹窗尚未确认提交加购！严禁直接点击「购物车」核验；请先在弹窗内选定规格并点击「确定/确认加入购物车」"
			} else if act.HasNodeID {
				if _, ok := findTreeNodeByID(parseTreeNodes(curTree), act.NodeID); !ok {
					blockReason = fmt.Sprintf("规格选择弹窗尚未确认提交加购！node_id=%d 不在当前规格弹窗中（可能是上一页旧按钮），请仅操作弹窗内规格与「确定/确认加入购物车」按钮", act.NodeID)
				}
			}
		}
		if blockReason == "" && act.Action == "click" && (act.HasNodeID || (!act.HasCoords && (act.Text != "" || act.Desc != "" || act.ResID != ""))) {
			curNodes := parseTreeNodes(curTree)
			var bn treeNode
			var ok, ambiguous bool
			if act.HasNodeID {
				bn, ok = findTreeNodeByID(curNodes, act.NodeID)
			} else {
				bn, ok, ambiguous = resolveClickSelectorNode(curNodes, act.Text, act.Desc, act.ResID)
				if ok && bn.ID > 0 {
					// 唯一确认目标节点：后续判断、执行与记账严格共用同一 node_id
					resolvedSelectorNodeID = bn.ID
				}
				if !ok {
					synth := treeNode{Text: act.Text, Desc: act.Desc, ResID: act.ResID, Clickable: true}
					inChatCtx := lastTypedText != "" || pendingSendDraft != "" || extractEditableDraftText(curTree) != ""
					if !inChatCtx {
						chatKey := extractChatContextKey(curPkg, curTree)
						for _, le := range ledger {
							if le.Action == "send_message" && le.LastCardText == chatKey {
								inChatCtx = true
								break
							}
						}
					}
					if ambiguous {
						hasSendCand := isSendMessageButton(synth)
						if !hasSendCand {
							for _, cn := range curNodes {
								if matchClickSelectorQuality(cn, act.Text, act.Desc, act.ResID) > 0 && isSendMessageButton(cn) {
									hasSendCand = true
									break
								}
							}
						}
						if hasSendCand || inChatCtx {
							blockReason = "选择器匹配到多个候选节点且无法确认唯一目标，请改用明确的 node_id 操作，禁止盲目重复发送。"
						}
					} else if isSendMessageButton(synth) {
						// 选择器在当前树中无唯一对应节点：先做幂等检查，否则拦截要求使用当前树中明确 node_id，严禁盲点发送
						cand := strings.TrimSpace(firstNonEmpty(lastTypedText, pendingSendDraft, extractEditableDraftText(curTree)))
						if cand != "" {
							if sKey := sendMessageLedgerKey(curPkg, curTree, cand); sKey != "" {
								if le := ledger[sKey]; le != nil && le.Action == "send_message" && (le.Status == "acted" || le.Status == "verified" || le.Status == "uncertain") {
									blockReason = fmt.Sprintf("幂等拦截：消息「%s」已在当前会话执行过发送（状态=%s），严禁重复点击发送！", clipRunes(cand, 30), le.Status)
								}
							}
						}
						if blockReason == "" {
							blockReason = "选择器未在当前无障碍树中定位到唯一发送按钮，请改用当前树中的明确 node_id 操作或暂停确认，禁止盲目发送。"
						}
					}
				}
			}
			if blockReason == "" && ok {
				beforeClickNode = bn
				hasBeforeClickNode = true
				cardReg := findCardRegionForNode(curNodes, bn)
				cardText := collectCardText(curNodes, cardReg)
				plainClickCardText = cardText
				if len(tasks) > 0 && !isFilterPanelScreen(curTree) && isSkuEntryTriggerButton(bn) {
					plainClickOpenedSkuEntry = true
				}
				if blockReason == "" && isSendMessageButton(bn) {
					cand := strings.TrimSpace(firstNonEmpty(lastTypedText, extractEditableDraftText(curTree)))
					if cand != "" {
						if sKey := sendMessageLedgerKey(curPkg, curTree, cand); sKey != "" {
							if le := ledger[sKey]; le != nil && le.Action == "send_message" && (le.Status == "acted" || le.Status == "verified" || le.Status == "uncertain") {
								blockReason = fmt.Sprintf("幂等拦截：消息「%s」已在当前会话执行过发送（状态=%s），严禁重复点击发送！若未在最新区域看到，请 wait 或向下滚动确认；如已完成请直接输出 done。", clipRunes(cand, 30), le.Status)
							} else {
								plainSendText = cand
							}
						}
					} else {
						chatKey := extractChatContextKey(curPkg, curTree)
						for _, le := range ledger {
							if le.Action == "send_message" && le.LastCardText == chatKey && (le.Status == "acted" || le.Status == "verified" || le.Status == "uncertain") {
								blockReason = fmt.Sprintf("幂等拦截：当前输入框为空，且本会话已发送过「%s」（状态=%s），严禁重复点击发送！如需发新内容请先 type，如已完成请直接输出 done。", clipRunes(le.Target, 30), le.Status)
								break
							}
						}
					}
				}
				if skuPickerPending && isCartNavButton(bn) {
					blockReason = "规格选择弹窗尚未确认提交加购！严禁直接点击「购物车」核验；请先在弹窗内选定规格并点击「确定/确认加入购物车」"
				}
				if blockReason == "" && goalForbidsDirectCheckout(goal, tasks) && isBuyNowButton(bn) {
					blockReason = fmt.Sprintf("当前任务仅要求加入购物车（严禁下单），已拦截点击「%s」！请点击左侧「加入购物车」或「确定」按钮", clipRunes(bn.label(), 20))
				}
				if blockReason == "" && !act.Expect.empty() {
					if okBind, reason := checkTargetBinding(cardText, act.Expect); !okBind {
						blockReason = fmt.Sprintf("目标绑定失败（已阻止误点）：node %d 所在卡片校验未通过 — %s", act.NodeID, reason)
					}
				}
				if blockReason == "" && len(tasks) > 0 && isDetailAddOrSkuConfirmButton(bn, curTree, skuPickerPending) {
					normCard := normalizeMatchText(cardText)
					var matchedTask *agentTaskItem
					matchedFromDetail := false
					if cardText != "" && isAddToCartButton(bn) {
						for _, t := range tasks {
							if t.Constraint.Name == "" || !nameMatchesText(normCard, t.Constraint.Name) {
								continue
							}
							if okBind, reason := checkTargetBinding(cardText, t.Constraint); !okBind {
								blockReason = fmt.Sprintf("目标绑定失败（已阻止普通 click 误加）：node %d 所在卡片与任务不符 — %s", act.NodeID, reason)
								break
							}
							matchedTask = t
							break
						}
					}
					// 商品详情页底栏「加入购物车」或 SKU 弹窗「确定」远离上方商品标题：按整页唯一匹配绑定到对应任务
					if blockReason == "" && matchedTask == nil {
						if dt := matchSingleDetailPageTask(curTree, tasks); dt != nil {
							matchedTask = dt
							matchedFromDetail = true
							// 详情页底栏/弹窗按钮周围常为「店铺/客服/收藏」导航字样，不将其作为商品证据
							plainClickCardText = dt.Constraint.display()
						}
					}
					if blockReason == "" && matchedTask != nil {
						inSkuNow := skuPickerPending || isSkuPickerScreen(curTree)
						// SKU 弹窗确认提交前严格校验当前弹窗展示价格与规格，防止错加高价（如 499 元冒充 450 元）或错规格商品
						if inSkuNow {
							if okSku, skuReason := checkSkuSubmitBinding(curTree, matchedTask.Constraint); !okSku {
								blockReason = fmt.Sprintf("规格/价格校验拦截（已阻止误加购）：%s", skuReason)
							}
						}
						key := matchedTask.Constraint.key()
						wantQty := matchedTask.Constraint.Quantity
						if wantQty <= 0 {
							wantQty = 1
						}
						// 跨轮防重：商品卡片本身已显示数量 >= 目标时，直接拦住普通 click 点 +
						if blockReason == "" && !matchedFromDetail {
							if curQty, hasQty := extractCardQuantity(curNodes, cardReg); hasQty && curQty >= wantQty {
								blockReason = fmt.Sprintf("幂等拦截：「%s」卡片已显示在购数量=%d（已达目标 %d），禁止普通 click 重复加购；请进购物车 verify_items 核验", matchedTask.Constraint.display(), curQty, wantQty)
							}
						}
						if blockReason == "" {
							if le := ledger[key]; le != nil {
								if le.Status == "uncertain" {
									blockReason = fmt.Sprintf("「%s」上次加购结果不确定，禁止普通 click 重试；请先到购物车 verify_items", matchedTask.Constraint.display())
								} else if (le.Status == "acted" || le.Status == "verified") && le.ExecutedCount >= wantQty {
									// 若当前确实正处于未确认 toast 的 SKU 规格弹窗内，放行弹窗内真正确认提交，避免误记 acted 锁死重试
									if !(inSkuNow && le.Status == "acted" && !addToastSeen) {
										blockReason = fmt.Sprintf("幂等拦截：「%s」已加购 %d 次（已达目标 %d 份），禁止连点重复加购；请进购物车核验", matchedTask.Constraint.display(), le.ExecutedCount, wantQty)
									}
								}
							}
						}
						if blockReason == "" {
							plainClickMatchedTask = matchedTask
							plainClickFromDetail = matchedFromDetail
						}
					}
				}
			}
		}
		if blockReason == "" && act.Action == "click" && act.HasCoords {
			bucket := visionCoordBucket(act.X, act.Y)
			if activeVisionShot != nil && activeVisionShot.Hash != "" && deadVisionClicks[activeVisionShot.Hash+"|"+bucket] {
				blockReason = fmt.Sprintf("当前画面坐标区域 (%d,%d) 刚才点击后截图完全无变化，已禁止重复点击同一区域！请换点其他可见条目、向下滚动页面，或输出 need_user。", act.X, act.Y)
			} else if usedVisionInThisCall {
				if looped, reason := detectVisionCoordLoop(recentVisionBuckets, bucket); looped {
					blockReason = reason
				}
			}
		}
		if blockReason == "" && act.Action == "scroll" {
			dir := act.Direction
			if dir != "up" && dir != "down" && dir != "left" && dir != "right" {
				dir = "down"
			}
			if reachedEndDirs[curFP][dir] {
				blockReason = fmt.Sprintf("当前页 %s 方向已到底部（reached_end），已拦截重复滚动；请读取当前页顶部/全部文字用 note 记录后返回（back），或向其他方向滚动/结束（done）", dir)
			} else if (dir == "down" || dir == "up") && !visionMode && consecutiveScrollsNoCollect >= 2 {
				if unreadableScroll, _ := detectUnreadableEmptyScreen(lastScreen); !unreadableScroll {
					if !readListEmptyHere {
						blockReason = fmt.Sprintf("已连续 scroll %d 次但未采集列表内容，已拦截继续空翻！当前若是搜索结果/商户/商品/订单列表页，请立即调用 {\"action\":\"read_list\",\"max_scrolls\":2,\"reason\":\"采集列表\"} 一次批量采集多屏条目；若无需采集列表，请点进目标条目、用 note 记录本页发现或直接输出 done。", consecutiveScrollsNoCollect)
					} else {
						blockReason = fmt.Sprintf("已连续 scroll %d 次且未记录任何新发现（本页 read_list 无返回），已拦截继续空翻！请在下一步附带 note 记录当前屏可见信息、点进目标条目，或基于已有发现输出 done。", consecutiveScrollsNoCollect)
					}
				}
			}
		}
		var clickedNodeFP string
		if act.Action == "click" && act.HasNodeID {
			clickedNodeFP = extractNodeFingerprint(curTree, act.NodeID)
			if blockReason == "" && clickedNodeFP != "" && visitedSet[clickedNodeFP] {
				blockReason = fmt.Sprintf("你已经打开并查看过「%s」，已拦截重复点击；请改点清单中尚未查看的其他条目，或直接返回 done 总结已查结果", clickedNodeFP)
			}
		}
		semSig := semanticActionSignature(act, curTree)
		if act.Action == "click" && act.HasNodeID {
			// 同页面下允许换点击不同 node_id（如父容器切子节点），仅对同一 node_id 重复无推进才计数拦截
			semSig = fmt.Sprintf("click:id:%d", act.NodeID)
		}
		effectiveFP := curFP
		if visionMode && activeVisionShot != nil && activeVisionShot.Hash != "" {
			effectiveFP = curFP + "|img:" + activeVisionShot.Hash
		}
		saKey := effectiveFP + "|" + semSig
		clickNodeKey := ""
		useGesture := true
		retriedWithAccessibility := false
		if act.Action == "click" && act.HasNodeID && curFP != "" {
			clickNodeKey = fmt.Sprintf("%s|%d", curFP, act.NodeID)
			if blockReason == "" && deadClickNodes[clickNodeKey] {
				blockReason = fmt.Sprintf(
					"节点 [%d] 经真实坐标触摸与无障碍点击均无界面推进（极可能被底部抽屉/浮层遮挡或不可点），严禁再重复点击！请立即换用顶部可见搜索框、先按 back 关闭弹窗，或滚动页面露出目标",
					act.NodeID,
				)
			} else if blockReason == "" && noEffectGestureClick[clickNodeKey] {
				// 第 1 次真实坐标触摸无推进 -> 第 2 次回退 ACTION_CLICK 无障碍动作兜底
				useGesture = false
				retriedWithAccessibility = true
			}
		}
		isAuxAction := act.Action == "wait" || act.Action == "get_tree"
		if blockReason == "" && isAuxAction {
			unreadableNow, unreadableDetail := detectUnreadableEmptyScreen(lastScreen)
			auxCap := 2
			if unreadableNow {
				auxCap = 1
			}
			if curFP == lastAuxFP && sameFPAuxCount >= auxCap {
				if unreadableNow {
					hasPending := false
					for _, t := range tasks {
						if t.Status == "pending" {
							hasPending = true
							break
						}
					}
					if hasPending {
						blockReason = fmt.Sprintf(
							"当前页面为不可读空容器（%s），继续 %s 无效且已被禁止！任务尚未加购，请立即执行 back 返回上一页（如商品详情页）完成选规格加购，或直接输出 need_user 附带截图交由云端核验",
							unreadableDetail, act.Action,
						)
					} else {
						blockReason = fmt.Sprintf(
							"当前页面为不可读空容器（%s），继续 %s 无效且已被禁止！请立即输出 need_user（系统将自动附带当前页截图交由云端视觉核验），或执行 back 换路径",
							unreadableDetail, act.Action,
						)
					}
				} else {
					blockReason = fmt.Sprintf("当前页面已连续 %s %d 次无变化，已拦截重复等待/刷新；请直接操作界面、back 返回上一页或换策略", act.Action, sameFPAuxCount)
				}
			}
		}
		if blockReason == "" && curFP != "" && !isAuxAction && screenActionCounts[saKey] >= 2 {
			blockReason = fmt.Sprintf("同一页面已重复执行相同动作（%s）2 次未产生推进，已拦截；请换用其他按钮、返回上一页，或基于已记录发现直接 done", act.Action)
		}
		if blockReason == "" && agentWriteCheckPolicy == "enforce" && act.Action == "click" && hasBeforeClickNode &&
			(isSendMessageButton(beforeClickNode) || isDetailAddOrSkuConfirmButton(beforeClickNode, curTree, skuPickerPending)) {
			raw, err := callScreenRPC(runCtx, "get_tree", map[string]any{"only_interactive": false, "max_nodes": agentFullTreeMaxNodes}, phoneBudgetFor("get_tree"))
			var reply map[string]any
			if err != nil || json.Unmarshal(raw, &reply) != nil || optString(reply, "error_code") != "" || !unchangedWriteTarget(lastScreen, extractScreenFromRPC(reply), beforeClickNode) || a.isPaused() || a.callerRevoked(caller) || runCtx.Err() != nil {
				return finish("need_user", "无法复核会话、草稿或商品规格，未执行点击。", "target_unverified", "", nil, nil)
			}
		}
		if blockReason == "" && act.Action == "click" && act.HasCoords && !act.HasNodeID && usedVisionInThisCall && agentVisionPolicy == "enforce" {
			previous := activeVisionShot
			live := captureVisionShot(true)
			timings.VisualChecks++
			switch compareAgentTarget(previous, live, act.X, act.Y) {
			case "stable":
				prevShotHash = live.Hash
			case "changed":
				timings.VisualChanges++
				blockReason = "点击区域已经变化，未执行旧坐标。请根据最新画面重新定位目标。"
			default:
				activeVisionShot = nil
				return finish("need_user", "无法确认最新画面，已停止坐标点击。", "stale_screenshot", "", nil, nil)
			}
		}
		if blockReason != "" {
			auxUsed++
			consecutiveBlocked++
			guardFeedback = blockReason
			recordBlock(act.Action, blockReason)
			appendHistory("守卫拦截: " + clipRunes(blockReason, 70))
			if consecutiveBlocked >= 3 {
				return finish("stalled", buildPartialSummary(fmt.Sprintf("连续重复受阻提前结束（原因：%s）", clipRunes(lastBlockReason, 80))), "", "", nil, nil)
			}
			continue
		}
		consecutiveBlocked = 0

		var (
			rpcAction string
			params    map[string]any
			scrollDir string
		)
		switch act.Action {
		case "click":
			rpcAction = "click"
			params = map[string]any{"return_tree": true, "max_nodes": agentActionMaxNodes, "_agent_step": islandStep}
			if act.HasNodeID {
				params["node_id"] = act.NodeID
				if useGesture {
					params["prefer_gesture"] = true
				}
			} else if resolvedSelectorNodeID > 0 {
				params["node_id"] = resolvedSelectorNodeID
				if useGesture {
					params["prefer_gesture"] = true
				}
			} else if act.HasCoords {
				cx, cy := act.X, act.Y
				if activeVisionShot != nil && activeVisionShot.ID != "" && activeVisionShot.Width > 0 && activeVisionShot.Height > 0 {
					if cx < 0 {
						cx = 0
					} else if cx >= activeVisionShot.Width {
						cx = activeVisionShot.Width - 1
					}
					if cy < 0 {
						cy = 0
					} else if cy >= activeVisionShot.Height {
						cy = activeVisionShot.Height - 1
					}
					params["coord_space"] = "screenshot"
					params["screenshot_id"] = activeVisionShot.ID
				}
				params["x"] = cx
				params["y"] = cy
			} else {
				if act.Text != "" {
					params["text"] = act.Text
				}
				if act.Desc != "" {
					params["desc"] = act.Desc
				}
				if act.ResID != "" {
					params["res_id"] = act.ResID
				}
			}
		case "type":
			rpcAction = "type"
			params = map[string]any{"text": act.Text, "return_tree": true, "max_nodes": agentActionMaxNodes, "_agent_step": islandStep}
			if act.HasNodeID {
				params["node_id"] = act.NodeID
			}
			if act.Submit {
				params["submit"] = true
			}
			if act.Replace {
				params["append"] = false
			}
		case "scroll":
			rpcAction = "scroll"
			scrollDir = act.Direction
			if scrollDir != "up" && scrollDir != "down" && scrollDir != "left" && scrollDir != "right" {
				scrollDir = "down"
			}
			params = map[string]any{"direction": scrollDir, "return_tree": true, "max_nodes": agentActionMaxNodes, "_agent_step": islandStep}
			if act.HasNodeID {
				params["node_id"] = act.NodeID
			}
		case "back":
			rpcAction = "global_action"
			params = map[string]any{"action": "back", "return_tree": true, "max_nodes": agentActionMaxNodes, "_agent_step": islandStep}
		case "open_app":
			rpcAction = "open_app"
			params = map[string]any{"app": act.App, "return_tree": true, "max_nodes": agentActionMaxNodes, "_agent_step": islandStep}
		case "read_list":
			rpcAction = "read_list"
			ms := act.MaxScrolls
			if ms < 1 {
				ms = 2
			}
			if ms > 4 {
				ms = 4
			}
			params = map[string]any{"max_scrolls": ms, "_agent_step": islandStep}
		case "get_tree":
			a.pushAgentProgress(runCtx, caller, islandStep, false)
			rpcAction = "get_tree"
			params = map[string]any{"only_interactive": false, "max_nodes": agentFullTreeMaxNodes}
		case "wait":
			waitDur := act.MS
			if waitDur < 200 {
				waitDur = 1000
			}
			if waitDur > 5000 {
				waitDur = 5000
			}
			a.pushAgentProgress(runCtx, caller, islandStep, false)
			waitStarted := time.Now()
			if err := sleepBatchDelay(runCtx, waitDur); err != nil {
				return finish("timeout", buildPartialSummary(fmt.Sprintf("等待时超时（已完成 %d 步）", stepsTaken)), "", "", nil, nil)
			}
			timings.record("wait", waitStarted)
			rpcAction = "get_tree"
			params = map[string]any{"only_interactive": false, "max_nodes": agentFullTreeMaxNodes}
		}

		raw, err := callScreenRPC(runCtx, rpcAction, params, phoneBudgetFor(rpcAction))
		var m map[string]any
		if rpcAction == "click" || rpcAction == "type" {
			var receiptErr *phoneError
			m, receiptErr = agentReceipt(raw, err)
			if receiptErr != nil {
				err = receiptErr
			}
		} else if err == nil && (json.Unmarshal(raw, &m) != nil || m == nil) {
			err = &phoneError{outcomeUnknown, "bridge_bad_response", "phone bridge sent an unreadable answer"}
		}
		if err != nil {
			var pe *phoneError
			if errors.As(err, &pe) && pe.Outcome == outcomeUnknown {
				anyUnknown = true
				stepsTaken++
				trace = append(trace, map[string]any{"step": stepsTaken, "action": act.Action, "outcome": outcomeUnknown, "error_code": pe.Code})
				return finish("error", buildPartialSummary("动作送达状态未知，已停止以防重复操作"), pe.Code, pe.Msg, nil, nil)
			}
			if pe != nil && stopAgentOnRefusal(pe.Code) {
				return finish("need_user", "操作被拒绝或已接管，已停止自动执行。", pe.Code, "", nil, nil)
			}
			auxUsed++
			appendHistory(fmt.Sprintf("%s 失败: %s", act.Action, clipText(err.Error(), 60)))
			continue
		}

		stepOut, _ := m["outcome"].(string)
		if stepOut == outcomeSent {
			anySent = true
		}
		if stepOut == outcomeUnknown {
			anyUnknown = true
			stepsTaken++
			trace = append(trace, map[string]any{"step": stepsTaken, "action": act.Action, "outcome": outcomeUnknown, "error_code": fmtString(m["error_code"])})
			return finish("error", buildPartialSummary("动作送达状态未知，已停止以防重复操作"), fmtString(m["error_code"]), fmtString(m["error"]), nil, nil)
		}
		errCode, _ := m["error_code"].(string)
		staleRebound := false
		if rb, ok := m["stale_node_rebound"].(bool); ok && rb {
			staleRebound = true
		}
		// Never silently move a write to a different card, SKU or conversation.
		if act.Action == "click" && act.HasNodeID && stepOut == outcomeNotSent && errCode == "stale_node" && hasBeforeClickNode {
			if fresh := extractScreenFromRPC(m); fresh != nil {
				fresh = refetchFullTreeIfNeeded(fresh)
				m["screen"] = fresh
				if next, ok := navigationRebound(lastScreen, fresh, beforeClickNode); ok && len(tasks) == 0 && plainSendText == "" && !skuPickerPending && !a.isPaused() && !a.callerRevoked(caller) && runCtx.Err() == nil {
					timings.Rebinds++
					params["node_id"] = next.ID
					retry, retryErr := agentReceipt(callScreenRPC(runCtx, "click", params, phoneBudgetFor("click")))
					if retryErr != nil {
						pe := retryErr
						anyUnknown = pe.Outcome == outcomeUnknown
						stepsTaken++
						trace = append(trace, map[string]any{"step": stepsTaken, "action": "click", "outcome": pe.Outcome, "error_code": pe.Code, "stale_node_rebound": true})
						return finish("error", buildPartialSummary("重新定位后的点击未获可靠确认，已停止"), pe.Code, pe.Msg, nil, nil)
					}
					m = retry
					stepOut = optString(m, "outcome")
					errCode = optString(m, "error_code")
					anySent = anySent || stepOut == outcomeSent
					staleRebound = true
				} else {
					guardFeedback = "原控件已失效，未重试。请在新页面重新核对目标和约束。"
				}
			}
		}
		if stopAgentOnRefusal(errCode) {
			return finish("need_user", "操作被拒绝或已接管，已停止自动执行。", errCode, "", nil, nil)
		}
		winChanged, _ := m["window_changed"].(bool)

		if curFP != "" && !isAuxAction && !retriedWithAccessibility {
			screenActionCounts[saKey]++
		}
		if act.Action == "scroll" && errCode == "reached_end" && curFP != "" {
			if reachedEndDirs[curFP] == nil {
				reachedEndDirs[curFP] = map[string]bool{}
			}
			reachedEndDirs[curFP][scrollDir] = true
		}
		if act.Action == "click" && errCode == "" && winChanged && clickedNodeFP != "" {
			recordVisited(clickedNodeFP)
		}
		if sc := extractScreenFromRPC(m); sc != nil {
			if act.Action == "click" || act.Action == "open_app" {
				sc = refetchFullTreeIfNeeded(sc)
			}
			lastScreen = sc
			if openedPkg == "" && act.Action == "open_app" {
				if p, _ := m["package"].(string); p != "" {
					openedPkg = p
				} else {
					openedPkg = screenPackage(sc)
				}
			}
		} else if act.Action == "read_list" {
			// 若 read_list 未附带 screen，紧跟一次 get_tree 刷新当前视图
			traw, terr := callScreenRPC(runCtx, "get_tree", map[string]any{
				"only_interactive": false,
				"max_nodes":        agentFullTreeMaxNodes,
			}, phoneBudgetFor("get_tree"))
			if terr == nil {
				var tm map[string]any
				if json.Unmarshal(traw, &tm) == nil {
					if sc := extractScreenFromRPC(tm); sc != nil {
						lastScreen = sc
					}
				}
			}
		}

		// 若在规格弹窗期间执行 back 并成功关闭弹窗，则解除锁定以便重新操作
		if skuPickerPending && act.Action == "back" && errCode == "" && !isSkuPickerScreen(screenTreeText(lastScreen)) {
			skuPickerPending = false
		}

		// 记录输入草稿；仅在真实聊天/私信发送语境下才写入 send_message 幂等账本，严禁把搜索输入或明确未提交的草稿误记为已发送消息
		isChatSubmit := isChatMessageInputContext(curTree, act.NodeID, act.HasNodeID)
		submitSentRaw, hasSubmitSent := m["submit_sent"]
		submitSentBool, _ := submitSentRaw.(bool)
		explicitNotSubmitted := hasSubmitSent && !submitSentBool
		if act.Action == "type" && errCode == "" {
			if !act.Submit || explicitNotSubmitted {
				if isChatSubmit {
					if txt := strings.TrimSpace(act.Text); txt != "" {
						lastTypedText = txt
						if act.Submit && explicitNotSubmitted {
							pendingSendDraft = txt
							pendingSendCtx = extractChatContextKey(curPkg, curTree)
							pendingSendReason = firstNonEmpty(fmtString(m["submit_reason"]), "submit_not_sent")
							guardFeedback = "文本已写入输入框但 submit 未触发发送（submit_sent=false），草稿尚未提交且未记入已发送账本。请点击发送按钮完成一次提交，切勿直接输出 done。"
						} else if goalRequestsSendMessage(goal) {
							pendingSendDraft = txt
							pendingSendCtx = extractChatContextKey(curPkg, curTree)
							pendingSendReason = "draft_not_submitted"
						}
					}
				}
			} else if !isChatSubmit {
				lastTypedText = ""
			}
		}
		submittedMsgText := ""
		if errCode == "" {
			if act.Action == "type" && act.Submit && !explicitNotSubmitted && strings.TrimSpace(act.Text) != "" && isChatSubmit {
				submittedMsgText = strings.TrimSpace(act.Text)
			} else if act.Action == "click" && plainSendText != "" {
				submittedMsgText = plainSendText
			}
		}
		if submittedMsgText != "" {
			afterTree := screenTreeText(lastScreen)
			afterFP := screenFingerprint(lastScreen)
			confirmed, sendEv := isMessageSentConfirmed(curTree, afterTree, submittedMsgText)
			if !confirmed {
				// 异步上屏容错：短等一次刷新再复核，避免因刷新慢误判未发送导致重发
				if sleepBatchDelay(runCtx, 600) == nil {
					if traw, terr := callScreenRPC(runCtx, "get_tree", map[string]any{
						"only_interactive": false,
						"max_nodes":        agentFullTreeMaxNodes,
					}, phoneBudgetFor("get_tree")); terr == nil {
						var tm map[string]any
						if json.Unmarshal(traw, &tm) == nil {
							if sc := extractScreenFromRPC(tm); sc != nil {
								lastScreen = sc
								afterTree = screenTreeText(lastScreen)
								afterFP = screenFingerprint(lastScreen)
								confirmed, sendEv = isMessageSentConfirmed(curTree, afterTree, submittedMsgText)
							}
						}
					}
				}
			}
			sKey := sendMessageLedgerKey(curPkg, curTree, submittedMsgText)
			stVal := "acted"
			if confirmed {
				stVal = "verified"
				plainSendVerified = true
				recordFinding(fmt.Sprintf("已发送消息：%s（%s）", clipRunes(submittedMsgText, 40), sendEv))
				guardFeedback = fmt.Sprintf("已确认消息「%s」发送成功（%s），已记入幂等账本，严禁再次输入或重发！如无其他步骤请直接输出 done。", clipRunes(submittedMsgText, 30), sendEv)
			} else if !winChanged && afterFP == curFP {
				stVal = "uncertain"
				sendEv = "发送后输入框未清空且页面无变化"
				guardFeedback = fmt.Sprintf("已点击发送「%s」但页面无变化（结果不确定），已记入幂等账本禁止自动重发！请先确认会话最新消息或交由机主处理。", clipRunes(submittedMsgText, 30))
			} else {
				sendEv = "已点击发送且页面已变化（待确认气泡）"
				guardFeedback = fmt.Sprintf("已点击发送「%s」且页面已变化，暂未检测到气泡，已记入幂等账本禁止重发！请先 wait 或向下滚动确认，不要重新输入或再点发送。", clipRunes(submittedMsgText, 30))
			}
			if sKey != "" {
				ledger[sKey] = &ledgerEntry{
					Key:           sKey,
					Target:        clipRunes(submittedMsgText, 60),
					Action:        "send_message",
					TargetQty:     1,
					ExecutedCount: 1,
					Status:        stVal,
					LastCardText:  extractChatContextKey(curPkg, curTree),
					LastEvidence:  sendEv,
				}
			}
			lastTypedText = ""
			pendingSendDraft = ""
			pendingSendCtx = ""
			pendingSendReason = ""
		}

		// 若点击的是详情页「选择规格/已选」入口行且弹出了 SKU 规格窗，进入强制状态机（不写账本）
		if act.Action == "click" && errCode == "" && plainClickOpenedSkuEntry && plainClickMatchedTask == nil {
			afterTree := screenTreeText(lastScreen)
			if isSkuPickerOpened(curTree, afterTree) || isSkuPickerScreen(afterTree) {
				skuPickerPending = true
				guardFeedback = "已通过规格入口打开规格选择弹窗（加购尚未提交）！请先选择匹配规格，再点击弹窗内「确定/确认加入购物车/加入购物车」按钮完成提交；弹窗关闭前禁止点购物车或调 verify_items。"
			}
		}

		// 普通 click 点击了任务对应的加购/SKU确认按钮：严格区分「刚弹开规格弹窗」「确认后弹窗仍未关闭」「无变化未提交」「误入下单页」「真正提交生效」
		if act.Action == "click" && errCode == "" && plainClickMatchedTask != nil {
			afterTree := screenTreeText(lastScreen)
			afterFP := screenFingerprint(lastScreen)
			toastNow := hasAddToCartSuccessSignal(afterTree)
			wasInSkuPicker := skuPickerPending || isSkuPickerScreen(curTree)
			// 详情页底栏点「加入购物车」且未见成功提示时，若页面出现半屏规格/选配变化或仍停留含规格语境页，按弹窗未提交处理，绝不提前记 acted
			detailOpenedOverlay := plainClickFromDetail && !wasInSkuPicker && !toastNow && !isCartPageTree(afterTree) &&
				hasSkuContext(afterTree) &&
				(strings.Contains(afterTree, "加入购物车") || strings.Contains(afterTree, "确定") || strings.Contains(afterTree, "关闭"))
			if isOrderConfirmPage(afterTree) {
				guardFeedback = "当前已跳转至确认订单/结算页（并非加入购物车），未记入已加购！请立即执行 back 返回商品页，点击「加入购物车」而非「领券购买/立即购买」。"
			} else if isSkuPickerOpened(curTree, afterTree) || detailOpenedOverlay {
				skuPickerPending = true
				guardFeedback = "已打开规格选择弹窗（加购尚未提交）！请先选择匹配目标价格与规格的选项，再点击弹窗内「确定/确认加入购物车/加入购物车」按钮完成提交；弹窗关闭前禁止点购物车或调 verify_items。"
			} else if (wasInSkuPicker || isSkuPickerScreen(curTree)) && isSkuPickerScreen(afterTree) && !toastNow {
				skuPickerPending = true
				guardFeedback = "已点击弹窗确认按钮，但规格弹窗仍未关闭（可能尚有必选规格未选中或点击未生效），加购未确认提交！请检查规格选择后重试，禁止直接去购物车核验。"
			} else if (wasInSkuPicker || plainClickFromDetail) && !winChanged && afterFP == curFP && !toastNow {
				guardFeedback = "刚点击加购/规格确认按钮后界面无任何变化且未见成功提示（可能点偏或有必选规格未选），未计入已加购，请检查当前屏后重试。"
			} else {
				skuPickerPending = false
				addSubmitted = true
				if toastNow {
					addToastSeen = true
				}
				plainClickSubmitted = true
				plainClickSkuConfirmed = wasInSkuPicker
				plainClickToastSeen = toastNow
				key := plainClickMatchedTask.Constraint.key()
				wantQty := plainClickMatchedTask.Constraint.Quantity
				if wantQty <= 0 {
					wantQty = 1
				}
				prev := 0
				if le := ledger[key]; le != nil && (le.Status == "acted" || le.Status == "verified") {
					prev = le.ExecutedCount
				}
				plainClickMatchedTask.Status = "acted"
				ev := fmt.Sprintf("已执行加购 %d 次（待购物车核验）；目标：%s", prev+1, clipRunes(plainClickCardText, 60))
				plainClickMatchedTask.Evidence = ev
				ledger[key] = &ledgerEntry{
					Key:           key,
					Target:        plainClickMatchedTask.Constraint.display(),
					Action:        "click_add",
					TargetQty:     wantQty,
					ExecutedCount: prev + 1,
					Status:        "acted",
					LastCardText:  clipRunes(plainClickCardText, 80),
					LastEvidence:  ev,
				}
			}
		}

		// 视觉模式下动作执行后核验：若恢复可读树则自动退出视觉模式；否则重拍新截图按哈希核验推进
		stepVisualChanged := false
		if usedVisionInThisCall && !isAuxAction && errCode == "" {
			visionSteps++
			if act.Action == "click" && act.HasCoords {
				recentVisionBuckets = append(recentVisionBuckets, visionCoordBucket(act.X, act.Y))
				if len(recentVisionBuckets) > 8 {
					recentVisionBuckets = recentVisionBuckets[len(recentVisionBuckets)-8:]
				}
			}
			stillUnreadable, _ := detectUnreadableEmptyScreen(lastScreen)
			if !stillUnreadable && screenFingerprint(lastScreen) != curFP {
				visionMode = false
				activeVisionShot = nil
				sameVisionHashCount = 0
				recentVisionBuckets = nil
				stepVisualChanged = true
			} else if nextShot := captureVisionShot(true); nextShot != nil && prevShotHash != "" {
				visionHashVisits[nextShot.Hash]++
				if nextShot.Hash != prevShotHash {
					sameVisionHashCount = 0
					stepVisualChanged = true
					// 仅当推进到从未到过的全新画面且与上一桶相同时，折叠连续同桶避免误杀正常翻页；保留 ABAB 乒乓检测历史
					if visionHashVisits[nextShot.Hash] == 1 && len(recentVisionBuckets) >= 2 &&
						recentVisionBuckets[len(recentVisionBuckets)-1] == recentVisionBuckets[len(recentVisionBuckets)-2] {
						recentVisionBuckets = recentVisionBuckets[:len(recentVisionBuckets)-1]
					}
					if visionHashVisits[nextShot.Hash] >= 3 && guardFeedback == "" {
						guardFeedback = "视觉模式检测到已多次回到同一画面，请勿在标签或按钮间来回切换；请改点下方具体列表条目、滚动页面、back 返回，或直接输出 need_user 说明卡点。"
					}
				} else {
					sameVisionHashCount++
					if act.Action == "click" && act.HasCoords {
						deadVisionClicks[prevShotHash+"|"+visionCoordBucket(act.X, act.Y)] = true
					}
					guardFeedback = fmt.Sprintf("刚才视觉操作(%s)后屏幕截图与之前完全一致（无画面推进），请核对最新网格坐标、尝试关闭弹窗或返回，严禁重复点击同一无效位置。", act.Action)
				}
			}
		}

		// 进入无障碍不可读空容器页（如淘宝 Weex 购物车）时，严格区分「已提交加购待视觉核验」与「根本未提交加购直接报失败」
		if !isAuxAction && errCode == "" {
			if unreadableNow, unreadableDetail := detectUnreadableEmptyScreen(lastScreen); unreadableNow {
				sawUnreadableDetail = unreadableDetail
				hasActed := false
				for _, t := range tasks {
					if t.Status == "acted" {
						hasActed = true
						break
					}
				}
				if hasActed && !skuPickerPending {
					// 已完成加购并进入不可读购物车页：短等一次确认不是慢加载，仍不可读则原地附截图供云端视觉核验
					if sleepBatchDelay(runCtx, 700) == nil {
						if traw, terr := callScreenRPC(runCtx, "get_tree", map[string]any{
							"only_interactive": false,
							"max_nodes":        agentFullTreeMaxNodes,
						}, phoneBudgetFor("get_tree")); terr == nil {
							var tm map[string]any
							if json.Unmarshal(traw, &tm) == nil {
								if sc := extractScreenFromRPC(tm); sc != nil {
									lastScreen = sc
								}
							}
						}
					}
					if stillUnreadable, stillDetail := detectUnreadableEmptyScreen(lastScreen); stillUnreadable {
						sawUnreadableDetail = stillDetail
						stepsTaken++
						trace = append(trace, map[string]any{
							"step":    stepsTaken,
							"action":  act.Action,
							"outcome": stepOut,
							"reason":  clipText(act.Reason, 60),
						})
						confirmed := addToastSeen
						msg := fmt.Sprintf("已点击加购/规格确认且弹窗已关闭，但未检测到加购成功提示且当前购物车页为无障碍不可读容器（%s），无法确认是否真正入车，请以附带高清截图核验", stillDetail)
						if confirmed {
							msg = fmt.Sprintf("已提交加购并检测到加购成功提示，但该购物车页为无障碍不可读容器（%s），已自动附带当前页高清截图供云端视觉复核", stillDetail)
						}
						return finish("need_user", buildPartialSummary(msg), "", "", nil, map[string]any{
							"needs_visual_verify":   true,
							"add_action_submitted":  true,
							"add_to_cart_confirmed": confirmed,
						})
					}
				} else if skuPickerPending {
					// 规格窗未提交就强行进了不可读购物车页：绝不用 need_user 糊弄过去，明确报加购未提交失败！
					stepsTaken++
					trace = append(trace, map[string]any{
						"step":    stepsTaken,
						"action":  act.Action,
						"outcome": stepOut,
						"reason":  clipText(act.Reason, 60),
					})
					msg := fmt.Sprintf("加购未提交：此前打开了规格选择弹窗但未确认提交就进入了不可读购物车页（%s），请附截图确认是否空车并重新选规格加购", unreadableDetail)
					return finish("failed", buildPartialSummary(msg), "add_to_cart_not_submitted", "规格选择弹窗未确认提交加购", nil, map[string]any{
						"add_to_cart_confirmed": false,
						"sku_picker_open":       true,
						"needs_visual_verify":   true,
					})
				} else {
					// 尚未加购即遇到不可读空容器页：首轮直接注入纠偏，省掉无意义 wait 轮次
					guardFeedback = fmt.Sprintf(
						"当前页面为无障碍不可读空容器（%s），继续 wait/get_tree 无效！若需云端直接看当前页截图防重请立刻输出 need_user（系统将自动附带高清截图）；若需返回商品详情页先选规格加购请立刻执行 back。",
						unreadableDetail,
					)
				}
			}
		}

		// 点击推进核验：首次默认真实坐标触摸，无推进再回退一次无障碍点击兜底，仍无推进则拉黑节点
		if act.Action == "click" && act.HasNodeID && errCode == "" && clickNodeKey != "" {
			afterFP := screenFingerprint(lastScreen)
			method, _ := m["method"].(string)
			if !winChanged && afterFP == curFP {
				if useGesture || strings.HasPrefix(method, "gesture") {
					noEffectGestureClick[clickNodeKey] = true
					guardFeedback = fmt.Sprintf(
						"刚对节点 [%d] 执行坐标触摸后页面无变化（可能被浮层/抽屉遮挡或仅响应无障碍点击）；若再点一次将尝试无障碍动作兜底，若确认被遮挡请立即换用顶部可见搜索框或按 back。",
						act.NodeID,
					)
				} else if !useGesture || method == "accessibility_action" {
					deadClickNodes[clickNodeKey] = true
					guardFeedback = fmt.Sprintf(
						"节点 [%d] 经真实坐标触摸与无障碍点击后页面仍无变化（可能被浮层/推荐卡片遮挡或不可点击），已禁止再次点击该节点！请立即改用其他可见入口（如顶部搜索框）、先按 back 关闭弹窗，或滚动页面。",
						act.NodeID,
					)
				}
			}
		}

		// wait / get_tree / reached_end 滚屏走独立辅助预算，保证主 max_steps 和 trace 严格 1:1 记录有效交互步
		if isAuxAction || (act.Action == "scroll" && errCode == "reached_end") {
			auxUsed++
			if isAuxAction {
				lastAuxAction = act.Action
				if curFP == lastAuxFP {
					sameFPAuxCount++
				} else {
					lastAuxFP = curFP
					sameFPAuxCount = 1
				}
			}
			if errCode == "reached_end" {
				appendHistory(fmt.Sprintf("scroll(%s) 触底(reached_end)，禁止继续向该方向滚动", scrollDir))
			} else {
				appendHistory(fmt.Sprintf("%s ok", act.Action))
			}
			continue
		}
		lastAuxFP = ""
		sameFPAuxCount = 0

		stepsTaken++
		stepTrace := map[string]any{"step": stepsTaken, "action": act.Action}
		if retriedWithAccessibility {
			stepTrace["retried_with_accessibility"] = true
		}
		if staleRebound {
			stepTrace["stale_node_rebound"] = true
		}
		if plainClickSubmitted {
			stepTrace["add_submitted"] = true
			if plainClickSkuConfirmed {
				stepTrace["sku_confirmed"] = true
			}
			if plainClickToastSeen {
				stepTrace["add_toast_seen"] = true
			}
		}
		if plainSendVerified {
			stepTrace["send_verified"] = true
		}
		if usedVisionInThisCall {
			stepTrace["vision_mode"] = true
			stepTrace["visual_changed"] = stepVisualChanged
			if act.Action == "click" && act.HasCoords {
				stepTrace["x"] = act.X
				stepTrace["y"] = act.Y
			}
		}
		if act.Reason != "" {
			stepTrace["reason"] = clipText(act.Reason, 60)
		}
		// 开关类控件（checkable）自动验证点击后 checked 状态是否真正翻转
		if act.Action == "click" && errCode == "" && hasBeforeClickNode && beforeClickNode.Checkable {
			afterNodes := parseTreeNodes(screenTreeText(lastScreen))
			for _, an := range afterNodes {
				if an.Checkable && an.label() == beforeClickNode.label() && an.label() != "" {
					flipped := an.Checked != beforeClickNode.Checked
					stepTrace["checked_flipped"] = flipped
					stepTrace["checked"] = an.Checked
					break
				}
			}
		}
		if act.Action == "read_list" {
			consecutiveScrollsNoCollect = 0
			if rawItems, ok := m["items"].([]any); ok && len(rawItems) > 0 {
				readListEmptyHere = false
				collectedItems = mergeCollectedItems(collectedItems, rawItems, agentMaxCollected)
				collectedJSON = clipRunes(string(compactJSON(collectedItems)), agentMaxItemsChars)
				stepTrace["collected"] = len(rawItems)
				appendHistory(fmt.Sprintf("read_list 采集到 %d 条内容", len(rawItems)))
				if skillObs != nil {
					skillObs.observeReadList(len(rawItems))
				}
			} else {
				readListEmptyHere = true
				appendHistory("read_list 未采集到条目")
			}
		} else if errCode != "" {
			stepTrace["error_code"] = errCode
			appendHistory(fmt.Sprintf("%s 失败(%s)", act.Action, errCode))
			if skillObs != nil && (errCode == "manual_takeover" || errCode == "protected_app" || errCode == "ime_password") {
				skillObs.markTainted(errCode)
			}
		} else {
			if skillObs != nil {
				if act.Action == "click" && act.HasCoords {
					skillObs.markTainted("vision_coords")
				} else if act.Action == "back" {
					skillObs.observeBack()
				} else if act.Action == "click" && hasBeforeClickNode {
					skillObs.observeClick(lastScreen, beforeClickNode, parseTreeNodes(curTree), screenPackage(lastScreen))
					skillObs.observeScreenAfterStep(lastScreen)
				} else if act.Action == "type" && strings.TrimSpace(act.Text) != "" {
					beforeNodes := parseTreeNodes(curTree)
					var tn treeNode
					if act.HasNodeID {
						if foundNode, ok := findTreeNodeByID(beforeNodes, act.NodeID); ok {
							tn = foundNode
						}
					} else if foundNode, _, ok := findSearchInputNode(beforeNodes); ok {
						tn = foundNode
					}
					subSent, _ := m["submit_sent"].(bool)
					skillObs.observeSearchInput(tn, beforeNodes, act.Text, subSent)
				}
			}
			if act.Action == "scroll" && (scrollDir == "down" || scrollDir == "up") {
				consecutiveScrollsNoCollect++
			} else if act.Action == "click" || act.Action == "type" || act.Action == "back" || act.Action == "open_app" {
				consecutiveScrollsNoCollect = 0
				readListEmptyHere = false
			}
			desc := act.Action
			if clickedNodeFP != "" {
				desc = fmt.Sprintf("click「%s」", clipRunes(clickedNodeFP, 28))
			}
			appendHistory(fmt.Sprintf("%s ok(win_changed=%v)", desc, winChanged))
		}
		if stepOut == outcomeSent && errCode == "" && act.Action == "click" && hasBeforeClickNode && !usedVisionInThisCall && extractScreenFromRPC(m) != nil && len(tasks) == 0 && len(ledger) == 0 && pendingSendDraft == "" && !skuPickerPending && !isHighRiskSkillGoal(goal) {
			after := screenFingerprint(lastScreen)
			if cycle.observe(after, len(collectedItems)+len(findings)+len(visitedTargets)) {
				stepTrace["incident"] = "alternating_pages"
				stepTrace["recovery"] = "replan"
				if cycleWarned {
					stepTrace["recovery"] = "stop"
					trace = append(trace, stepTrace)
					return finish("stalled", buildPartialSummary("切换路线后仍在页面间循环，已停止重复点击。"), "", "", nil, nil)
				}
				timings.Cycles++
				cycleWarned = true
				if guardFeedback == "" {
					guardFeedback = "已在两个页面间反复切换，未获得新内容。请换入口、读取当前列表或请求人工处理。"
				}
			} else {
				cycleWarned = false
				if orderEligible && !localFollowup && curFP != after && guardFeedback == "" && stepsTaken < maxSteps && !visionMode && !staleRebound && act.HasNodeID {
					if next, ok := nextOrderEntry(lastScreen, curPkg, beforeClickNode); ok {
						timings.OrderCandidates++
						if agentOrderPolicy == "enforce" {
							pendingOrder = next
						}
					}
				}
			}
		} else {
			cycleWarned = false
			cycle = navCycle{}
		}
		if localFollowup {
			stepTrace["local_navigation"] = true
		}
		if stepOut != "" {
			stepTrace["outcome"] = stepOut
		}
		trace = append(trace, stepTrace)
	}

	if auxUsed >= agentMaxAuxBudget && stepsTaken < maxSteps {
		if unreadableNow, detail := detectUnreadableEmptyScreen(lastScreen); unreadableNow {
			recordBlock(firstNonEmpty(lastAuxAction, "get_tree"), detail)
			return finish("stalled", buildPartialSummary(fmt.Sprintf("当前页面无障碍不可读（%s），已附截图并保存断点", detail)), "", "", nil, nil)
		}
		if lastBlockReason == "" {
			recordBlock(firstNonEmpty(lastAuxAction, "wait"), "辅助等待/刷新达上限且页面未推进")
		}
		return finish("stalled", buildPartialSummary(fmt.Sprintf("辅助等待/重试达上限提前结束（原因：%s；已执行 %d 步）", clipRunes(lastBlockReason, 60), stepsTaken)), "", "", nil, nil)
	}
	// 主步数耗尽时，若时间余量充足（>3s）且无未核验写任务，给模型最后一次零操作纯汇总回合
	if runCtx.Err() == nil && (!verifyWrite || len(unverifiedTaskDescriptions()) == 0) {
		if dl, hasDL := runCtx.Deadline(); !hasDL || time.Until(dl) > 3*time.Second {
			screenRendered := ""
			if lastScreen != nil {
				screenRendered = renderScreen(lastScreen)
			}
			finalPrompt := formatAgentUserPrompt(
				goal, stepsTaken, maxSteps,
				tasks, ledger,
				findings, checklist, visitedTargets, past.view(history),
				nil,
				"交互步数已用尽，禁止再操作手机。只有确实已读到全部目标关键信息时才输出 action=\"done\"（含 summary 和 items）；若仍未读到目标信息，请输出 action=\"need_user\" 如实说明缺什么，严禁硬报 done。",
				screenRendered, collectedJSON,
			)
			llmCtx, llmCancel := context.WithTimeout(runCtx, agentStepLLMTimeout)
			llmCalls++
			llmStartFinal := a.now()
			reply, _, err := a.localAgent.chatCompletion(llmCtx, cfg, []agentMessage{
				{Role: "system", Content: agentSystemPrompt},
				{Role: "user", Content: finalPrompt},
			}, 1536)
			llmWaitMs += a.now().Sub(llmStartFinal).Milliseconds()
			llmCancel()
			if err == nil {
				if act, perr := parseAgentAction(reply); perr == nil {
					if act.Note != "" {
						recordFinding(act.Note)
					}
					if len(act.Checklist) > 0 {
						checklist = act.Checklist
					}
					if act.Action == "done" {
						checklist = finalizeChecklistOnDone(checklist)
						summary := act.Summary
						if summary == "" {
							summary = buildPartialSummary(fmt.Sprintf("已完成目标（共 %d 步）", stepsTaken))
						}
						if incomplete, incReason := isIncompleteDoneResult(summary, act.Items); incomplete {
							return finish("partial", summary, "", "", act.Items, map[string]any{
								"incomplete_reason": incReason,
							})
						}
						return finish("done", summary, "", "", act.Items, nil)
					}
					if act.Action == "need_user" {
						return finish("need_user", firstNonEmpty(act.Summary, buildPartialSummary("步数用尽且未读到全部目标信息")), "", "", act.Items, nil)
					}
				}
			}
		}
	}
	return finish("max_steps", buildPartialSummary(fmt.Sprintf("已达最大步数 %d", maxSteps)), "", "", collectedItems, nil)
}

const outcomeOK = "ok"
