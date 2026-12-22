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
	defaultAgentMaxSteps  = 15
	maxAgentSteps         = 25
	defaultAgentTimeoutMs = 90000
	minAgentTimeoutMs     = 10000
	maxAgentTimeoutMs     = 180000
	maxAgentGoalRunes     = 2000
	agentStepLLMTimeout   = 20 * time.Second
	agentTestTimeout      = 15 * time.Second
	agentMaxTreeChars     = 10000
	agentMaxItemsChars    = 4000
	agentMaxHistory       = 6
	agentMaxRespBytes     = 256 << 10
	agentMaxCollected     = 40
	agentMaxErrorLen      = 240
)

var (
	agentThinkRe     = regexp.MustCompile(`(?is)<think>.*?</think>`)
	agentNodeIDDigit = regexp.MustCompile(`^\[?n?(\d+)\]?$`)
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
	mu            sync.Mutex
	cfg           localAgentConfig
	tailnetDial   func(ctx context.Context, network, addr string) (net.Conn, error)
	tailnetLookup func(ctx context.Context, host string) []netip.Addr
	resolve              func(ctx context.Context, host string) ([]netip.Addr, error)
	directDial           func(ctx context.Context, network, addr string) (net.Conn, error)
	httpClient           *http.Client
	allowLoopbackForTest bool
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
	Content string `json:"content"`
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
	Action     string `json:"action"`
	NodeID     int    `json:"-"`
	HasNodeID  bool   `json:"-"`
	Text       string `json:"text,omitempty"`
	Desc       string `json:"desc,omitempty"`
	Hint       string `json:"hint,omitempty"`
	ResID      string `json:"res_id,omitempty"`
	Direction  string `json:"direction,omitempty"`
	App        string `json:"app,omitempty"`
	X          int    `json:"x,omitempty"`
	Y          int    `json:"y,omitempty"`
	HasCoords  bool   `json:"-"`
	Submit     bool   `json:"submit,omitempty"`
	Replace    bool   `json:"replace,omitempty"`
	MaxScrolls int    `json:"max_scrolls,omitempty"`
	MS         int64  `json:"ms,omitempty"`
	Summary    string `json:"summary,omitempty"`
	Items      []any  `json:"items,omitempty"`
	Reason     string `json:"reason,omitempty"`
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
	if act.Action == "" {
		return agentAction{}, errors.New("缺少 action 字段")
	}
	switch act.Action {
	case "click", "type", "scroll", "read_list", "back", "wait", "open_app", "done", "need_user":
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
	x, okX := asInt64(m["x"])
	y, okY := asInt64(m["y"])
	if okX && okY {
		act.X = int(x)
		act.Y = int(y)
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

// checkAgentActionRisk 双层校验本地代理动作是否命中支付/删除/发送等高风险词。
func checkAgentActionRisk(act agentAction, treeText string) (category, matched string, risky bool) {
	if act.Action != "click" && !(act.Action == "type" && act.Submit) {
		return "", "", false
	}
	fields := []string{act.Desc, act.Hint, act.Reason}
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
			if c, kw, hit := matchRiskKeywords(line); hit {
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

func agentActionSignature(act agentAction) string {
	switch act.Action {
	case "click":
		return fmt.Sprintf("click:%v:%d:%s:%s:%d,%d", act.HasNodeID, act.NodeID, act.Text, act.ResID, act.X, act.Y)
	case "type":
		return fmt.Sprintf("type:%v:%d:%v:%d", act.HasNodeID, act.NodeID, act.Submit, len(act.Text))
	case "scroll":
		return "scroll:" + act.Direction
	case "open_app":
		return "open_app:" + act.App
	default:
		return act.Action
	}
}

const agentSystemPrompt = `你是手机本地操作执行器，负责在 Android 屏幕上一步步完成目标。
每次必须且只能输出一个 JSON 对象，不要输出任何额外文字或解释。

可用动作（node_id 是屏幕树中 [数字] 的整数，例如 [12] 填 12）：
- {"action":"click","node_id":12,"reason":"点击搜索框"} （也支持 text/desc/res_id 或 x,y）
- {"action":"type","node_id":12,"text":"电子相册","submit":true,"reason":"输入搜索词"}
- {"action":"scroll","direction":"down","reason":"向下翻看"} （up/down/left/right）
- {"action":"read_list","max_scrolls":2,"reason":"采集商品列表"} （搜索结果/列表页优先使用，一次采集多屏）
- {"action":"back","reason":"返回"}
- {"action":"wait","ms":1200,"reason":"等待加载"}
- {"action":"open_app","app":"淘宝","reason":"打开目标应用"}
- {"action":"done","summary":"简洁中文总结","items":[{"title":"...","price":"..."}],"reason":"已完成"}
- {"action":"need_user","summary":"原因说明","reason":"需要机主处理"}

规则：
1. 遇广告、促销、更新、权限弹窗优先点关闭或跳过。
2. 不要反复点击没有变化的同一个元素。
3. 遇到登录、验证码、人脸验证、付款、提交订单、删除数据、发送消息时，必须返回 need_user，严禁自行点击。
4. 拿到足够信息后立即返回 done，并在 summary 与 items 中整理结果。`

func formatAgentUserPrompt(goal string, step, maxSteps int, history []string, screenText string, collectedJSON string, loopWarning bool) string {
	var b strings.Builder
	fmt.Fprintf(&b, "目标：%s\n进度：第 %d/%d 步\n", goal, step, maxSteps)
	if len(history) > 0 {
		b.WriteString("最近步骤：\n")
		for _, h := range history {
			fmt.Fprintf(&b, "- %s\n", h)
		}
	}
	if loopWarning {
		b.WriteString("注意：最近连续 3 步动作相同且页面无明显变化，请换用其他按钮、滚动或返回，避免死循环。\n")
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
	goal := optString(args, "goal")
	if goal == "" {
		return agentToolError(id, outcomeNotSent, "invalid_args", "goal is required")
	}
	if len([]rune(goal)) > maxAgentGoalRunes {
		return agentToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("goal exceeds %d characters", maxAgentGoalRunes))
	}
	targetApp := optString(args, "app")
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

	runCtx, cancel := context.WithTimeout(ctx, time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()

	started := a.now()
	var (
		lastScreen    map[string]any
		openedPkg     string
		collectedJSON string
		anySent       bool
		anyUnknown    bool
		stepsTaken    int
		history       []string
		trace         []map[string]any
		recentSigs    []string
		recentNoChg   []bool
	)

	appendHistory := func(entry string) {
		history = append(history, entry)
		if len(history) > agentMaxHistory {
			history = history[len(history)-agentMaxHistory:]
		}
	}

	finish := func(status, summary, errCode, errMsg string, items []any, extra map[string]any) map[string]any {
		shouldClose := closeOnDone && openedPkg != "" && status != "need_user" && status != "blocked_high_risk"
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
			"outcome":     out,
			"status":      status,
			"summary":     summary,
			"steps_taken": stepsTaken,
			"calls":       stepsTaken,
			"duration_ms": a.now().Sub(started).Milliseconds(),
			"model":       cfg.Model,
			"trace":       trace,
		}
		if pkg := screenPackage(lastScreen); pkg != "" {
			res["package"] = pkg
		} else if openedPkg != "" {
			res["package"] = openedPkg
		}
		if len(items) > 0 {
			res["items"] = items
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
		return agentToolResult(id, res)
	}

	// 初始化屏幕：若指定了 app 则先在后台虚拟屏打开目标应用，否则直接读取当前树。
	if targetApp != "" {
		raw, err := a.callPhoneRPCBudget(runCtx, "open_app", map[string]any{
			"app":         targetApp,
			"return_tree": true,
			"_agent_step": fmt.Sprintf("1/%d 打开 %s", maxSteps, clipText(targetApp, 10)),
		}, caller, ttl, phoneBudgetFor("open_app"))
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
		lastScreen = extractScreenFromRPC(m)
		if p, _ := m["package"].(string); p != "" {
			openedPkg = p
		} else {
			openedPkg = screenPackage(lastScreen)
		}
		if openedPkg == "" {
			openedPkg = targetApp
		}
		appendHistory("已打开应用 " + openedPkg)
		trace = append(trace, map[string]any{"step": 0, "action": "open_app", "app": openedPkg, "outcome": outcomeSent})
	} else {
		raw, err := a.callPhoneRPCBudget(runCtx, "get_tree", map[string]any{
			"only_interactive": true,
			"max_nodes":        120,
		}, caller, ttl, phoneBudgetFor("get_tree"))
		if err != nil {
			return errorResult(id, false, err)
		}
		var m map[string]any
		if json.Unmarshal(raw, &m) == nil && m != nil {
			lastScreen = extractScreenFromRPC(m)
		}
	}

	for step := 1; step <= maxSteps; step++ {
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
			return finish("timeout", fmt.Sprintf("执行超时（已完成 %d 步），可继续调用接力完成", stepsTaken), "", "", nil, nil)
		}

		// 在调用快模型思考前先更新灵动岛状态
		a.pushAgentProgress(runCtx, caller, fmt.Sprintf("%d/%d 思考中…", step, maxSteps), false)

		loopWarning := false
		if n := len(recentSigs); n >= 3 && recentSigs[n-1] == recentSigs[n-2] && recentSigs[n-2] == recentSigs[n-3] &&
			recentNoChg[n-1] && recentNoChg[n-2] && recentNoChg[n-3] {
			loopWarning = true
		}
		screenRendered := ""
		if lastScreen != nil {
			screenRendered = renderScreen(lastScreen)
		}
		userPrompt := formatAgentUserPrompt(goal, step, maxSteps, history, screenRendered, collectedJSON, loopWarning)

		var (
			act      agentAction
			parseErr error
		)
		messages := []agentMessage{
			{Role: "system", Content: agentSystemPrompt},
			{Role: "user", Content: userPrompt},
		}
		for attempt := 0; attempt < 2; attempt++ {
			llmCtx, llmCancel := context.WithTimeout(runCtx, agentStepLLMTimeout)
			reply, _, err := a.localAgent.chatCompletion(llmCtx, cfg, messages, 512)
			llmCancel()
			if err != nil {
				if runCtx.Err() != nil {
					return finish("timeout", fmt.Sprintf("执行超时（已完成 %d 步）", stepsTaken), "", "", nil, nil)
				}
				return finish("error", "本地代理调用模型失败", "local_agent_llm_error", err.Error(), nil, nil)
			}
			act, parseErr = parseAgentAction(reply)
			if parseErr == nil {
				break
			}
			messages = append(messages,
				agentMessage{Role: "assistant", Content: clipText(reply, 400)},
				agentMessage{Role: "user", Content: "输出格式错误：" + parseErr.Error() + "。请仅输出一个合法的 JSON 对象。"},
			)
		}
		if parseErr != nil {
			return finish("error", "模型输出无法解析为有效动作", "local_agent_bad_response", parseErr.Error(), nil, nil)
		}

		// 完成或请求机主接手
		if act.Action == "done" {
			summary := act.Summary
			if summary == "" {
				summary = fmt.Sprintf("已完成目标（共 %d 步）", stepsTaken)
			}
			return finish("done", summary, "", "", act.Items, nil)
		}
		if act.Action == "need_user" {
			summary := act.Summary
			if summary == "" {
				summary = "当前页面需要机主手动确认或操作"
			}
			a.pushAgentProgress(context.Background(), caller, "需机主确认", true)
			return finish("need_user", summary, "", "", act.Items, nil)
		}

		// 双层安全红线：在执行前拦截支付、删除、发送等高风险按钮
		if riskCat, kw, risky := checkAgentActionRisk(act, screenTreeText(lastScreen)); risky {
			a.pushAgentProgress(context.Background(), caller, "已拦截高风险操作", true)
			msg := fmt.Sprintf("已在本地拦截高风险操作（%s: %s），请向机主确认后再执行", riskCat, kw)
			return finish("blocked_high_risk", msg, "", "", nil, map[string]any{
				"blocked_category": riskCat,
				"blocked_keyword":  kw,
				"blocked_action":   act.Action,
				"blocked_node_id":  act.NodeID,
			})
		}

		islandStep := formatAgentIslandStep(step, maxSteps, act)
		stepsTaken++
		stepTrace := map[string]any{"step": step, "action": act.Action}
		if act.Reason != "" {
			stepTrace["reason"] = clipText(act.Reason, 60)
		}

		var (
			rpcAction string
			params    map[string]any
		)
		switch act.Action {
		case "click":
			rpcAction = "click"
			params = map[string]any{"return_tree": true, "_agent_step": islandStep}
			if act.HasNodeID {
				params["node_id"] = act.NodeID
			} else if act.HasCoords {
				params["x"] = act.X
				params["y"] = act.Y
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
			params = map[string]any{"text": act.Text, "return_tree": true, "_agent_step": islandStep}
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
			dir := act.Direction
			if dir != "up" && dir != "down" && dir != "left" && dir != "right" {
				dir = "down"
			}
			params = map[string]any{"direction": dir, "return_tree": true, "_agent_step": islandStep}
			if act.HasNodeID {
				params["node_id"] = act.NodeID
			}
		case "back":
			rpcAction = "global_action"
			params = map[string]any{"action": "back", "return_tree": true, "_agent_step": islandStep}
		case "open_app":
			rpcAction = "open_app"
			params = map[string]any{"app": act.App, "return_tree": true, "_agent_step": islandStep}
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
		case "wait":
			waitDur := act.MS
			if waitDur < 200 {
				waitDur = 1000
			}
			if waitDur > 5000 {
				waitDur = 5000
			}
			a.pushAgentProgress(runCtx, caller, islandStep, false)
			if err := sleepBatchDelay(runCtx, waitDur); err != nil {
				return finish("timeout", fmt.Sprintf("等待时超时（已完成 %d 步）", stepsTaken), "", "", nil, nil)
			}
			rpcAction = "get_tree"
			params = map[string]any{"only_interactive": true, "max_nodes": 120}
		}

		raw, err := a.callPhoneRPCBudget(runCtx, rpcAction, params, caller, ttl, phoneBudgetFor(rpcAction))
		if err != nil {
			var pe *phoneError
			if errors.As(err, &pe) && pe.Outcome == outcomeUnknown {
				anyUnknown = true
				stepTrace["outcome"] = outcomeUnknown
				stepTrace["error_code"] = pe.Code
				trace = append(trace, stepTrace)
				return finish("error", "动作送达状态未知，已停止以防重复操作", pe.Code, pe.Msg, nil, nil)
			}
			stepTrace["outcome"] = outcomeNotSent
			stepTrace["error_code"] = err.Error()
			trace = append(trace, stepTrace)
			appendHistory(fmt.Sprintf("%s 失败: %s", act.Action, clipText(err.Error(), 60)))
			continue
		}

		var m map[string]any
		if json.Unmarshal(raw, &m) != nil || m == nil {
			anyUnknown = true
			stepTrace["outcome"] = outcomeUnknown
			trace = append(trace, stepTrace)
			return finish("error", "手机桥接返回异常", "bridge_bad_response", "phone bridge sent an unreadable answer", nil, nil)
		}

		stepOut, _ := m["outcome"].(string)
		if stepOut == outcomeSent {
			anySent = true
		}
		if stepOut == outcomeUnknown {
			anyUnknown = true
			stepTrace["outcome"] = outcomeUnknown
			trace = append(trace, stepTrace)
			return finish("error", "动作送达状态未知，已停止以防重复操作", fmtString(m["error_code"]), fmtString(m["error"]), nil, nil)
		}
		errCode, _ := m["error_code"].(string)
		winChanged, _ := m["window_changed"].(bool)
		if sc := extractScreenFromRPC(m); sc != nil {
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
			traw, terr := a.callPhoneRPCBudget(runCtx, "get_tree", map[string]any{
				"only_interactive": true,
				"max_nodes":        120,
			}, caller, ttl, phoneBudgetFor("get_tree"))
			if terr == nil {
				var tm map[string]any
				if json.Unmarshal(traw, &tm) == nil {
					if sc := extractScreenFromRPC(tm); sc != nil {
						lastScreen = sc
					}
				}
			}
		}

		if act.Action == "read_list" {
			if rawItems, ok := m["items"].([]any); ok {
				if len(rawItems) > agentMaxCollected {
					rawItems = rawItems[:agentMaxCollected]
				}
				collectedJSON = clipRunes(string(compactJSON(rawItems)), agentMaxItemsChars)
				stepTrace["collected"] = len(rawItems)
				appendHistory(fmt.Sprintf("read_list 采集到 %d 条内容", len(rawItems)))
			} else {
				appendHistory("read_list 未采集到条目")
			}
		} else if errCode != "" {
			stepTrace["error_code"] = errCode
			appendHistory(fmt.Sprintf("%s 失败(%s)", act.Action, errCode))
		} else {
			appendHistory(fmt.Sprintf("%s ok(win_changed=%v)", act.Action, winChanged))
		}
		if stepOut != "" {
			stepTrace["outcome"] = stepOut
		}
		trace = append(trace, stepTrace)

		recentSigs = append(recentSigs, agentActionSignature(act))
		recentNoChg = append(recentNoChg, !winChanged && errCode == "")
		if len(recentSigs) > 3 {
			recentSigs = recentSigs[len(recentSigs)-3:]
			recentNoChg = recentNoChg[len(recentNoChg)-3:]
		}
	}

	return finish("max_steps", fmt.Sprintf("已达最大步数 %d，可继续调用或由云端接手", maxSteps), "", "", nil, nil)
}

const outcomeOK = "ok"
