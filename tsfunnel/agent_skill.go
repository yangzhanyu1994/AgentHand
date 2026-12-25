package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"regexp"
	"sort"
	"strings"
	"unicode/utf8"
)

const (
	skillSchemaVersion     = 1
	skillMaxTemplateBytes  = 16 * 1024
	skillMaxSteps          = 12
	skillMaxKeywordRunes   = 80
	skillMinListLimit      = 1
	skillMaxListLimit      = 20
	skillCaptureMaxWidth   = 1080
	skillIntentNavCapture  = "navigate_and_capture"
	skillIntentOpenPage    = "open_readonly_page"
	skillIntentSearchList  = "search_list"
	skillDisplayVirtual    = "virtual"
	skillDisplayMain       = "main"
	skillCaptureCoverageVP = "visible_viewport"
)

var allowedSkillIntents = map[string]bool{
	skillIntentNavCapture: true,
	skillIntentOpenPage:   true,
	skillIntentSearchList: true,
}

var allowedCapturePageKeys = map[string]bool{
	"orders_list": true,
	"inbox_list":  true,
}

var allowedReadonlyPageKeys = map[string]bool{
	"orders_list":     true,
	"inbox_list":      true,
	"search_results":  true,
	"readonly_detail": true,
	"catalog_home":    true,
}

var allowedSkillOps = map[string]bool{
	"open_search":          true,
	"fill_search":          true,
	"submit_search":        true,
	"read_list":            true,
	"tap_nav":              true,
	"wait_ready":           true,
	"capture_current_view": true,
}

var allowedSkillRoles = map[string]bool{
	"button":        true,
	"tab":           true,
	"search_entry":  true,
	"search_editor": true,
	"list":          true,
	"header":        true,
	"nav_item":      true,
	"container":     true,
}

// allowedSkillNavSlots 脱敏导航槽位封闭枚举：仅表达通用界面导航语义，绝不保存用户动态文本。
var allowedSkillNavSlots = map[string]bool{
	"mine":              true,
	"home":              true,
	"orders":            true,
	"orders_receiving":  true,
	"orders_unshipped":  true,
	"orders_unpaid":     true,
	"orders_review":     true,
	"orders_after_sale": true,
	"inbox":             true,
	"messages":          true,
	"cart":              true,
	"search":            true,
	"all":               true,
}

var forbiddenTemplateKeys = map[string]bool{
	"coords": true, "x": true, "y": true, "bounds": true, "node_id": true,
	"screenshot": true, "base64": true, "image_hash": true, "screenshot_id": true,
	"tree": true, "raw_tree": true, "goal": true, "reply": true, "model_reply": true,
	"text_value": true, "keyword_value": true, "items": true, "results": true,
	"phone": true, "contact": true, "password": true, "otp": true, "token": true,
	"caller_id": true, "client_id": true, "permission": true, "permissions": true,
	"script": true, "url": true,
}

var forbiddenSkillParamsKeys = map[string]bool{
	"action": true, "actions": true, "selector": true, "selectors": true,
	"coords": true, "x": true, "y": true, "node_id": true,
	"caller_id": true, "client_id": true, "source_client": true,
	"path": true, "steps": true, "permission": true, "permissions": true,
	"template": true, "script": true, "url": true,
}

var (
	reSkillUUID      = regexp.MustCompile(`(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}`)
	reSkillLongHex   = regexp.MustCompile(`(?i)[_-]?[0-9a-f]{10,}$`)
	reSkillLongNum   = regexp.MustCompile(`[_-]?\d{4,}$`)
	reSkillSafeID    = regexp.MustCompile(`^[a-zA-Z0-9._:/-]{1,96}$`)
	reNLSearchZH     = regexp.MustCompile(`(?:搜索|搜一下|查一下|查找)\s*([^\s，,。；;、]+?)(?:，|,|\s|$|并|列出|找|前)`)
	reNLTopNZH       = regexp.MustCompile(`前\s*([0-9一二三四五六七八九十两]+)\s*(?:家|个|条|项|款)`)
	reNLSearchEN     = regexp.MustCompile(`(?i)\bsearch\s+(?:for\s+)?([a-z0-9][a-z0-9 _-]{0,40}?)(?:\s+(?:and|top|list|,|\.)|$)`)
	reNLTopNEN       = regexp.MustCompile(`(?i)\b(?:top|first)\s+(\d{1,2})\b`)
)

// skillRequest 表示经过严格校验后的结构化技能意图或安全自然语言推断结果。
type skillRequest struct {
	Explicit            bool
	Intent              string
	PageKey             string
	DisplayMode         string
	Keyword             string
	Limit               int
	HasLimit            bool
	HasExtraConstraints bool
	EffectiveApp        string
	RootRunID           string
}

type skillInputSpec struct {
	Type      string `json:"type"`
	Required  bool   `json:"required,omitempty"`
	MaxLength int    `json:"max_length,omitempty"`
	Min       int    `json:"min,omitempty"`
	Max       int    `json:"max,omitempty"`
}

type skillTarget struct {
	ResID          string   `json:"res_id,omitempty"`
	Role           string   `json:"role"`
	ParentRole     string   `json:"parent_role,omitempty"`
	ParentResID    string   `json:"parent_res_id,omitempty"`
	SiblingRoles   []string `json:"sibling_roles,omitempty"`
	Editable       bool     `json:"editable,omitempty"`
	AnchorRole     string   `json:"anchor_role,omitempty"`
	AnchorResID    string   `json:"anchor_res_id,omitempty"`
	NavSlot        string   `json:"nav_slot,omitempty"`
}

type skillStep struct {
	Op        string       `json:"op"`
	When      string       `json:"when,omitempty"`
	Target    *skillTarget `json:"target,omitempty"`
	ValueFrom string       `json:"value_from,omitempty"`
	LimitFrom string       `json:"limit_from,omitempty"`
	Expect    string       `json:"expect,omitempty"`
}

type skillTemplate struct {
	SchemaVersion int                       `json:"schema_version"`
	Intent        string                    `json:"intent"`
	AppPackage    string                    `json:"app_package"`
	DisplayMode   string                    `json:"display_mode"`
	Locale        string                    `json:"locale,omitempty"`
	PageKey       string                    `json:"page_key,omitempty"`
	Inputs        map[string]skillInputSpec `json:"inputs,omitempty"`
	Anchors       []skillTarget             `json:"anchors,omitempty"`
	Steps         []skillStep               `json:"steps"`
}

type skillRecord struct {
	SkillID         string        `json:"skill_id"`
	Revision        int           `json:"revision"`
	State           string        `json:"state"`
	Source          string        `json:"source"`
	AppPackage      string        `json:"app_package"`
	AppVersion      string        `json:"app_version"`
	DisplayMode     string        `json:"display_mode"`
	Locale          string        `json:"locale"`
	Intent          string        `json:"intent"`
	PageKey         string        `json:"page_key"`
	Epoch           int64         `json:"epoch"`
	ShadowMatches   int           `json:"shadow_matches,omitempty"`
	StructureDigest string        `json:"structure_digest"`
	Borrowed        bool          `json:"borrowed,omitempty"`
	ShareID         string        `json:"share_id,omitempty"`
	Template        skillTemplate `json:"template"`
}

type skillLookupResp struct {
	Available       bool          `json:"available"`
	AutoLearn       bool          `json:"auto_learn"`
	AutoReplay      bool          `json:"auto_replay"`
	LearnEnabled    bool          `json:"learn_enabled"`
	ReplayEnabled   bool          `json:"replay_enabled"`
	CaptureAllowed  bool          `json:"capture_allowed"`
	CapturePages    []string      `json:"capture_pages"`
	GrantEpoch      int64         `json:"grant_epoch"`
	GlobalEpoch     int64         `json:"global_epoch"`
	AppPackage      string        `json:"app_package"`
	AppVersion      string        `json:"app_version"`
	Locale          string        `json:"locale"`
	DenyReason      string        `json:"deny_reason,omitempty"`
	Skills          []skillRecord `json:"skills"`
	Candidates      []skillRecord `json:"candidates"`
	UnavailableErr  string        `json:"unavailable_error,omitempty"`
}

type skillProbeResp struct {
	OK               bool           `json:"ok"`
	DisplayID        int            `json:"display_id"`
	DisplayMode      string         `json:"display_mode"`
	VirtualActive    bool           `json:"virtual_active"`
	VirtualEnabled   bool           `json:"virtual_enabled"`
	Package          string         `json:"package"`
	WindowTitle      string         `json:"window_title"`
	Protected        bool           `json:"protected"`
	ProtectedReason  string         `json:"protected_reason,omitempty"`
	ScreenOn         bool           `json:"screen_on"`
	IsLocked         bool           `json:"is_locked"`
	FrameNanos       int64          `json:"frame_nanos"`
	Screen           map[string]any `json:"screen"`
	ErrorCode        string         `json:"error_code,omitempty"`
	Error            string         `json:"error,omitempty"`
}

type skillRunMetrics struct {
	SkillHit       string `json:"skill_hit"`
	SkillState     string `json:"skill_state,omitempty"`
	SkillID        string `json:"skill_id,omitempty"`
	ShadowMatches  int    `json:"shadow_matches,omitempty"`
	LearnOutcome   string `json:"learn_outcome,omitempty"`
	PrunedSteps    int    `json:"pruned_steps,omitempty"`
	SkillSteps     int    `json:"skill_steps,omitempty"`
	FallbackReason string `json:"fallback_reason,omitempty"`
	LLMCalls       int    `json:"llm_calls"`
	LLMWaitMs      int64  `json:"llm_wait_ms"`
	RPCCalls       int    `json:"rpc_calls"`
	DurationMs     int64  `json:"duration_ms"`
	Verified       bool   `json:"verified"`
}

type skillProposeResp struct {
	OK            bool   `json:"ok"`
	SkillID       string `json:"skill_id,omitempty"`
	Revision      int    `json:"revision,omitempty"`
	State         string `json:"state,omitempty"`
	ShadowMatches int    `json:"shadow_matches,omitempty"`
	KeptEnabled   bool   `json:"kept_enabled,omitempty"`
	ErrorCode     string `json:"error_code,omitempty"`
}

type skillReportResp struct {
	OK            bool   `json:"ok"`
	State         string `json:"state,omitempty"`
	ShadowMatches int    `json:"shadow_matches,omitempty"`
	Deduplicated  bool   `json:"deduplicated,omitempty"`
	ErrorCode     string `json:"error_code,omitempty"`
}

func newSkillRunID() string {
	var b [8]byte
	_, _ = rand.Read(b[:])
	return "run_" + hex.EncodeToString(b[:])
}

// isHighRiskSkillGoal 检测目标描述是否包含禁止学习与禁止复用的高风险动作意图。
func isHighRiskSkillGoal(goal string) bool {
	lower := strings.ToLower(strings.TrimSpace(goal))
	if lower == "" {
		return false
	}
	highRisk := []string{
		// 发送、聊天、发消息、起草
		"发送消息", "发消息", "发私信", "发微信", "发短信", "回复消息", "起草", "草稿",
		"send message", "send dm", "reply to", "draft message", "compose message",
		// 电话与通讯
		"拨号", "打电话", "外呼", "接听", "挂断", "call ", "dial ",
		// 购物车、支付、下单、转账
		"加购", "加入购物车", "修改数量", "下单", "支付", "付款", "结算", "转账", "买单", "确认购买",
		"add to cart", "checkout", "pay ", "payment", "transfer", "place order", "purchase",
		// 删除、权限、账号、设置
		"删除", "清空", "注销", "切换账号", "退出登录", "授予权限", "允许权限", "开启权限",
		"delete ", "remove ", "logout", "sign out", "switch account", "grant permission",
		// 车辆与智能家居控制
		"解锁车门", "锁车", "开空调", "启动车辆", "车控", "鸣笛", "开灯", "关灯", "打开门锁", "智能家居",
		"unlock car", "lock car", "start engine", "turn on light", "turn off light", "unlock door", "smart home",
		// 密码与验证码
		"密码", "验证码", "身份认证", "人脸识别", "指纹", "password", "otp", "passcode", "verification code",
	}
	for _, kw := range highRisk {
		if strings.Contains(lower, kw) {
			return true
		}
	}
	return false
}

// isForbiddenSkillPackage 禁止对敏感应用、机手自身、系统设置、输入法、聊天与金融应用学习/复用。
func isForbiddenSkillPackage(pkg string) bool {
	p := strings.ToLower(strings.TrimSpace(pkg))
	if p == "" {
		return true
	}
	if p == "me.hyunseob.droidpod" || p == "com.android.settings" || p == "com.android.systemui" ||
		p == "com.android.permissioncontroller" || p == "com.google.android.permissioncontroller" ||
		p == "com.android.packageinstaller" || p == "com.google.android.packageinstaller" ||
		p == "com.android.dialer" || p == "com.samsung.android.dialer" ||
		p == "com.android.mms" || p == "com.samsung.android.messaging" ||
		p == "com.android.contacts" || p == "com.samsung.android.app.contacts" {
		return true
	}
	blockedSubstrings := []string{
		"tencent.mm", "xingin.xhs", "eg.android.alipaygphone", "bank", "wallet", "pay",
		"icbc", "chinamworld", "cmbchina", "cmb.pb", "cib.cibmb", "pingan.paces",
		"unionpay", "jd.jrapp", "ecitic", "cgbchina", "psbc", "spdb", "cmbc", "cebbank",
		"inputmethod", "keyboard", "ime", "authenticator", "keychain", "pass",
		"sgcc", "gas", "tesla", "byd", "nio", "xpeng", "xiaomi.smarthome", "homekit",
	}
	for _, sub := range blockedSubstrings {
		if strings.Contains(p, sub) {
			return true
		}
	}
	return false
}

// goalHasExtraFilterOrSortConstraints 检测搜索目标是否带有排序、筛选、营业状态等超出基础搜索模板的额外约束。
func goalHasExtraFilterOrSortConstraints(goal string) bool {
	lower := strings.ToLower(strings.TrimSpace(goal))
	if lower == "" {
		return false
	}
	markers := []string{
		"评分最高", "评分从高到低", "好评优先", "好评最多", "口碑最好",
		"仍在营业", "正在营业", "营业中", "距离最近", "离我最近",
		"价格最低", "价格从低到高", "销量最高", "按销量", "按价格", "按评分", "筛选", "过滤",
		"highest rated", "top rated", "open now", "nearest", "lowest price", "sort by", "filter by",
	}
	for _, m := range markers {
		if strings.Contains(lower, m) {
			return true
		}
	}
	return false
}

// goalConflictsWithIntent 检查自由文本 goal 与结构化 skill_intent 是否存在明显语义冲突。
func goalConflictsWithIntent(intent, pageKey, goal string) bool {
	if isHighRiskSkillGoal(goal) {
		return true
	}
	lower := strings.ToLower(strings.TrimSpace(goal))
	if lower == "" {
		return false
	}
	if intent == skillIntentNavCapture {
		// 明确要求打开单条邮件/改已读/搜索下单等，与“仅到页取图不打开详情”冲突
		conflictWords := []string{
			"打开第一封", "打开邮件", "标记已读", "标记未读", "删除邮件", "回复邮件",
			"取消订单", "申请退款", "确认收货", "修改地址",
			"open email", "mark as read", "cancel order", "refund",
		}
		for _, w := range conflictWords {
			if strings.Contains(lower, w) {
				return true
			}
		}
		if pageKey == "orders_list" && (strings.Contains(lower, "收件箱") || strings.Contains(lower, "inbox")) {
			return true
		}
		if pageKey == "inbox_list" && (strings.Contains(lower, "订单") || strings.Contains(lower, "order")) {
			return true
		}
	}
	if intent == skillIntentOpenPage {
		if strings.Contains(lower, "截图") || strings.Contains(lower, "screenshot") {
			return true
		}
	}
	return false
}

// parseSkillRequest 解析并严格校验 phone_agent 的 skill_intent / skill_params。
// 返回 (*skillRequest, errMsg)；errMsg 非空时调用方必须在任何动作之前返回 invalid_args。
func parseSkillRequest(args map[string]any, goal, targetApp string, onMainScreen bool, hasOnMainScreen bool, resumeID string, hasTasks bool) (*skillRequest, string) {
	rawIntent, hasIntent := args["skill_intent"]
	rawParams, hasParams := args["skill_params"]

	// 1. 两个字段均省略：兼容旧调用；禁止因 goal 含“订单/邮件”自动触发截图分支。
	if !hasIntent && !hasParams {
		if resumeID != "" || hasTasks || isHighRiskSkillGoal(goal) {
			return nil, ""
		}
		if inferred := inferReadonlyNaturalSkillRequest(goal, targetApp, onMainScreen); inferred != nil {
			return inferred, ""
		}
		return nil, ""
	}

	// 2. 结构化请求严格校验：任一缺失、显式 null、与 resume_id/tasks 冲突均直接拒绝。
	if !hasIntent || !hasParams || rawIntent == nil || rawParams == nil {
		return nil, "skill_intent and skill_params must both be provided and non-null"
	}
	if resumeID != "" {
		return nil, "skill_intent/skill_params cannot be combined with resume_id"
	}
	if hasTasks {
		return nil, "skill_intent/skill_params cannot be combined with write tasks"
	}
	intent, ok := rawIntent.(string)
	if !ok {
		return nil, "skill_intent must be a string"
	}
	intent = strings.TrimSpace(intent)
	if !allowedSkillIntents[intent] {
		return nil, fmt.Sprintf("unsupported skill_intent %q", intent)
	}
	paramsMap, ok := rawParams.(map[string]any)
	if !ok || paramsMap == nil {
		return nil, "skill_params must be a JSON object"
	}
	for k := range paramsMap {
		if forbiddenSkillParamsKeys[strings.ToLower(k)] {
			return nil, fmt.Sprintf("forbidden key %q in skill_params", k)
		}
	}
	if strings.TrimSpace(targetApp) == "" {
		return nil, "app is required when skill_intent is specified"
	}
	if strings.ContainsAny(targetApp, ",;/|") {
		return nil, "app must specify a single application"
	}

	req := &skillRequest{
		Explicit:     true,
		Intent:       intent,
		EffectiveApp: strings.TrimSpace(targetApp),
		DisplayMode:  skillDisplayVirtual,
		RootRunID:    newSkillRunID(),
	}
	if onMainScreen {
		req.DisplayMode = skillDisplayMain
	}

	switch intent {
	case skillIntentNavCapture:
		allowedKeys := map[string]bool{"page_key": true, "display_mode": true}
		for k := range paramsMap {
			if !allowedKeys[k] {
				return nil, fmt.Sprintf("unknown key %q in skill_params for %s", k, intent)
			}
		}
		pk, ok := paramsMap["page_key"].(string)
		pk = strings.TrimSpace(pk)
		if !ok || !allowedCapturePageKeys[pk] {
			return nil, "skill_params.page_key must be one of orders_list, inbox_list"
		}
		req.PageKey = pk
		dm := skillDisplayVirtual
		if rawDM, exists := paramsMap["display_mode"]; exists {
			s, ok := rawDM.(string)
			s = strings.TrimSpace(s)
			if !ok || (s != skillDisplayVirtual && s != skillDisplayMain) {
				return nil, "skill_params.display_mode must be virtual or main"
			}
			dm = s
		}
		// 屏幕模式一致性强约束：main 必须显式 on_main_screen=true，virtual 不得与 on_main_screen=true 矛盾
		if dm == skillDisplayMain && !onMainScreen {
			return nil, "display_mode=main requires on_main_screen=true"
		}
		if dm == skillDisplayVirtual && onMainScreen {
			return nil, "display_mode=virtual conflicts with on_main_screen=true"
		}
		req.DisplayMode = dm

	case skillIntentOpenPage:
		allowedKeys := map[string]bool{"page_key": true, "display_mode": true}
		for k := range paramsMap {
			if !allowedKeys[k] {
				return nil, fmt.Sprintf("unknown key %q in skill_params for %s", k, intent)
			}
		}
		pk, ok := paramsMap["page_key"].(string)
		pk = strings.TrimSpace(pk)
		if !ok || !allowedReadonlyPageKeys[pk] {
			return nil, "skill_params.page_key is unsupported for open_readonly_page"
		}
		req.PageKey = pk
		if rawDM, exists := paramsMap["display_mode"]; exists {
			s, ok := rawDM.(string)
			s = strings.TrimSpace(s)
			if !ok || (s != skillDisplayVirtual && s != skillDisplayMain) {
				return nil, "skill_params.display_mode must be virtual or main"
			}
			if s == skillDisplayMain && !onMainScreen {
				return nil, "display_mode=main requires on_main_screen=true"
			}
			if s == skillDisplayVirtual && onMainScreen {
				return nil, "display_mode=virtual conflicts with on_main_screen=true"
			}
			req.DisplayMode = s
		} else if hasOnMainScreen && onMainScreen {
			req.DisplayMode = skillDisplayMain
		}

	case skillIntentSearchList:
		allowedKeys := map[string]bool{"keyword": true, "limit": true, "display_mode": true}
		for k := range paramsMap {
			if !allowedKeys[k] {
				return nil, fmt.Sprintf("unknown key %q in skill_params for %s", k, intent)
			}
		}
		kw, ok := paramsMap["keyword"].(string)
		kw = strings.TrimSpace(kw)
		if !ok || kw == "" {
			return nil, "skill_params.keyword must be a non-empty string"
		}
		if utf8.RuneCountInString(kw) > skillMaxKeywordRunes {
			return nil, fmt.Sprintf("skill_params.keyword exceeds %d characters", skillMaxKeywordRunes)
		}
		if strings.ContainsAny(kw, "\r\n\x00") {
			return nil, "skill_params.keyword cannot contain control characters"
		}
		req.Keyword = kw
		req.PageKey = "search_results"
		if rawLim, exists := paramsMap["limit"]; exists {
			if rawLim == nil {
				return nil, "skill_params.limit must be an integer in 1..20"
			}
			n, ok := asInt64(rawLim)
			if !ok || n < skillMinListLimit || n > skillMaxListLimit {
				return nil, "skill_params.limit must be an integer in 1..20"
			}
			req.Limit = int(n)
			req.HasLimit = true
		} else {
			req.Limit = 5
			req.HasLimit = true
		}
		if rawDM, exists := paramsMap["display_mode"]; exists {
			s, ok := rawDM.(string)
			s = strings.TrimSpace(s)
			if !ok || (s != skillDisplayVirtual && s != skillDisplayMain) {
				return nil, "skill_params.display_mode must be virtual or main"
			}
			if s == skillDisplayMain && !onMainScreen {
				return nil, "display_mode=main requires on_main_screen=true"
			}
			if s == skillDisplayVirtual && onMainScreen {
				return nil, "display_mode=virtual conflicts with on_main_screen=true"
			}
			req.DisplayMode = s
		}
		req.HasExtraConstraints = goalHasExtraFilterOrSortConstraints(goal)
	}

	if goalConflictsWithIntent(req.Intent, req.PageKey, goal) {
		return nil, "goal conflicts with skill_intent or requests a forbidden action"
	}
	return req, ""
}

// inferReadonlyNaturalSkillRequest 仅对省略结构化参数的普通调用，做有限的只读搜索或只读页面查看推断，
// 绝不触发 navigate_and_capture 截图分支（满足 M14 边界）。
func inferReadonlyNaturalSkillRequest(goal, targetApp string, onMainScreen bool) *skillRequest {
	g := strings.TrimSpace(goal)
	if g == "" || strings.TrimSpace(targetApp) == "" || isHighRiskSkillGoal(g) {
		return nil
	}
	dm := skillDisplayVirtual
	if onMainScreen {
		dm = skillDisplayMain
	}
	var kw string
	if m := reNLSearchZH.FindStringSubmatch(g); len(m) == 2 {
		kw = strings.TrimSpace(m[1])
	} else if m := reNLSearchEN.FindStringSubmatch(g); len(m) == 2 {
		kw = strings.TrimSpace(m[1])
	}
	if kw != "" && utf8.RuneCountInString(kw) <= skillMaxKeywordRunes {
		limit := 5
		if m := reNLTopNZH.FindStringSubmatch(g); len(m) == 2 {
			if n := parseSmallCNOrArabicInt(m[1]); n >= skillMinListLimit && n <= skillMaxListLimit {
				limit = n
			}
		} else if m := reNLTopNEN.FindStringSubmatch(g); len(m) == 2 {
			if n := parseSmallCNOrArabicInt(m[1]); n >= skillMinListLimit && n <= skillMaxListLimit {
				limit = n
			}
		}
		return &skillRequest{
			Explicit:            false,
			Intent:              skillIntentSearchList,
			PageKey:             "search_results",
			DisplayMode:         dm,
			Keyword:             kw,
			Limit:               limit,
			HasLimit:            true,
			HasExtraConstraints: goalHasExtraFilterOrSortConstraints(g),
			EffectiveApp:        strings.TrimSpace(targetApp),
			RootRunID:           newSkillRunID(),
		}
	}
	// 受限只读页面推断（仅 open_readonly_page，绝不触发截图回传）
	lower := strings.ToLower(g)
	if strings.Contains(lower, "订单") || strings.Contains(lower, "待收货") || strings.Contains(lower, "待发货") ||
		strings.Contains(lower, "my orders") || strings.Contains(lower, "order list") {
		return &skillRequest{
			Explicit:     false,
			Intent:       skillIntentOpenPage,
			PageKey:      "orders_list",
			DisplayMode:  dm,
			EffectiveApp: strings.TrimSpace(targetApp),
			RootRunID:    newSkillRunID(),
		}
	}
	if strings.Contains(lower, "收件箱") || strings.Contains(lower, "邮件列表") || strings.Contains(lower, "新邮件") ||
		strings.Contains(lower, "inbox") {
		return &skillRequest{
			Explicit:     false,
			Intent:       skillIntentOpenPage,
			PageKey:      "inbox_list",
			DisplayMode:  dm,
			EffectiveApp: strings.TrimSpace(targetApp),
			RootRunID:    newSkillRunID(),
		}
	}
	return nil
}

func parseSmallCNOrArabicInt(s string) int {
	s = strings.TrimSpace(s)
	if s == "" {
		return 0
	}
	var n int
	allDigit := true
	for _, r := range s {
		if r < '0' || r > '9' {
			allDigit = false
			break
		}
		n = n*10 + int(r-'0')
	}
	if allDigit {
		return n
	}
	cn := map[string]int{
		"一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5,
		"六": 6, "七": 7, "八": 8, "九": 9, "十": 10,
	}
	return cn[s]
}

// sanitizeSkillResID 过滤资源 ID 中的动态标识（UUID、长数字、随机哈希），只保留静态稳定 ID 名称。
func sanitizeSkillResID(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	if idx := strings.LastIndex(s, ":id/"); idx >= 0 {
		s = s[idx+4:]
	} else if idx := strings.LastIndex(s, "/"); idx >= 0 {
		s = s[idx+1:]
	}
	s = strings.TrimSpace(s)
	if s == "" || !reSkillSafeID.MatchString(s) {
		return ""
	}
	if reSkillUUID.MatchString(s) || reSkillLongHex.MatchString(s) || reSkillLongNum.MatchString(s) {
		return ""
	}
	return s
}

// validateSkillTemplate 严格校验脱敏技能模板的封闭枚举、大小限制和隐私禁存边界。
func validateSkillTemplate(tpl skillTemplate) error {
	if tpl.SchemaVersion != skillSchemaVersion {
		return fmt.Errorf("unsupported schema_version %d", tpl.SchemaVersion)
	}
	if !allowedSkillIntents[tpl.Intent] {
		return fmt.Errorf("unsupported intent %q", tpl.Intent)
	}
	if isForbiddenSkillPackage(tpl.AppPackage) {
		return fmt.Errorf("forbidden app_package %q", tpl.AppPackage)
	}
	if tpl.DisplayMode != skillDisplayVirtual && tpl.DisplayMode != skillDisplayMain {
		return fmt.Errorf("invalid display_mode %q", tpl.DisplayMode)
	}
	if len(tpl.Steps) == 0 && tpl.Intent != skillIntentNavCapture {
		return fmt.Errorf("steps cannot be empty for intent %q", tpl.Intent)
	}
	if len(tpl.Steps) > skillMaxSteps {
		return fmt.Errorf("steps exceed max %d", skillMaxSteps)
	}
	captureCount := 0
	for i, step := range tpl.Steps {
		if !allowedSkillOps[step.Op] {
			return fmt.Errorf("step %d uses forbidden op %q", i, step.Op)
		}
		if step.Op == "capture_current_view" {
			captureCount++
			if tpl.Intent != skillIntentNavCapture || i != len(tpl.Steps)-1 {
				return fmt.Errorf("capture_current_view must be the final step of navigate_and_capture")
			}
		}
		if step.Target != nil {
			if err := validateSkillTarget(*step.Target); err != nil {
				return fmt.Errorf("step %d target: %w", i, err)
			}
		}
		if step.ValueFrom != "" && step.ValueFrom != "keyword" {
			return fmt.Errorf("step %d unsupported value_from %q", i, step.ValueFrom)
		}
		if step.LimitFrom != "" && step.LimitFrom != "limit" {
			return fmt.Errorf("step %d unsupported limit_from %q", i, step.LimitFrom)
		}
	}
	if tpl.Intent == skillIntentNavCapture && captureCount != 1 {
		return fmt.Errorf("navigate_and_capture requires exactly one capture_current_view step")
	}
	for i, a := range tpl.Anchors {
		if err := validateSkillTarget(a); err != nil {
			return fmt.Errorf("anchor %d: %w", i, err)
		}
	}
	raw, err := json.Marshal(tpl)
	if err != nil {
		return err
	}
	if len(raw) > skillMaxTemplateBytes {
		return fmt.Errorf("template exceeds %d bytes", skillMaxTemplateBytes)
	}
	var generic map[string]any
	if err := json.Unmarshal(raw, &generic); err != nil {
		return err
	}
	if badKey := findForbiddenTemplateKey(generic); badKey != "" {
		return fmt.Errorf("template contains forbidden key %q", badKey)
	}
	return nil
}

func validateSkillTarget(t skillTarget) error {
	if !allowedSkillRoles[t.Role] {
		return fmt.Errorf("unsupported role %q", t.Role)
	}
	if t.ParentRole != "" && !allowedSkillRoles[t.ParentRole] {
		return fmt.Errorf("unsupported parent_role %q", t.ParentRole)
	}
	if t.ResID != "" && sanitizeSkillResID(t.ResID) == "" {
		return fmt.Errorf("unstable res_id %q", t.ResID)
	}
	if t.ParentResID != "" && sanitizeSkillResID(t.ParentResID) == "" {
		return fmt.Errorf("unstable parent_res_id %q", t.ParentResID)
	}
	if t.AnchorResID != "" && sanitizeSkillResID(t.AnchorResID) == "" {
		return fmt.Errorf("unstable anchor_res_id %q", t.AnchorResID)
	}
	for _, sr := range t.SiblingRoles {
		if !allowedSkillRoles[sr] {
			return fmt.Errorf("unsupported sibling_role %q", sr)
		}
	}
	if t.NavSlot != "" && !allowedSkillNavSlots[t.NavSlot] {
		return fmt.Errorf("unsupported nav_slot %q", t.NavSlot)
	}
	return nil
}

func findForbiddenTemplateKey(v any) string {
	switch cur := v.(type) {
	case map[string]any:
		for k, val := range cur {
			if forbiddenTemplateKeys[strings.ToLower(k)] {
				return k
			}
			if bad := findForbiddenTemplateKey(val); bad != "" {
				return bad
			}
		}
	case []any:
		for _, item := range cur {
			if bad := findForbiddenTemplateKey(item); bad != "" {
				return bad
			}
		}
	}
	return ""
}

// computeSkillStructureDigest 只基于脱敏后的稳定结构字段计算 SHA-256 摘要。
func computeSkillStructureDigest(tpl skillTemplate) string {
	var parts []string
	parts = append(parts, fmt.Sprintf("v=%d|i=%s|p=%s|d=%s|k=%s",
		tpl.SchemaVersion, tpl.Intent, tpl.AppPackage, tpl.DisplayMode, tpl.PageKey))
	for _, a := range tpl.Anchors {
		parts = append(parts, "a:"+a.Role+":"+sanitizeSkillResID(a.ResID)+":"+a.ParentRole+":"+sanitizeSkillResID(a.ParentResID))
	}
	for _, s := range tpl.Steps {
		line := "s:" + s.Op + ":" + s.When + ":" + s.ValueFrom + ":" + s.LimitFrom + ":" + s.Expect
		if s.Target != nil {
			sib := append([]string(nil), s.Target.SiblingRoles...)
			sort.Strings(sib)
			line += ":" + s.Target.Role + ":" + sanitizeSkillResID(s.Target.ResID) + ":" +
				s.Target.ParentRole + ":" + sanitizeSkillResID(s.Target.ParentResID) + ":" +
				strings.Join(sib, ",") + fmt.Sprintf(":%v", s.Target.Editable) + ":" + s.Target.NavSlot
		}
		parts = append(parts, line)
	}
	sum := sha256.Sum256([]byte(strings.Join(parts, "\n")))
	return hex.EncodeToString(sum[:16])
}

// callSkillLookup 向 Android 私有库查询机主授权及当前应用的最多 3 条技能/候选模板。
func (a *App) callSkillLookup(ctx context.Context, caller rpcCaller, ttl int64, appQuery, displayMode, intent, pageKey string) skillLookupResp {
	params := map[string]any{
		"app":          appQuery,
		"display_mode": displayMode,
		"intent":       intent,
		"page_key":     pageKey,
	}
	raw, err := a.callPhoneRPCBudget(ctx, "skill_lookup", params, caller, ttl, 4000)
	if err != nil {
		var pe *phoneError
		if err != nil && pe != nil {
			_ = pe
		}
		return skillLookupResp{Available: false, UnavailableErr: err.Error()}
	}
	var resp skillLookupResp
	if json.Unmarshal(raw, &resp) != nil {
		return skillLookupResp{Available: false, UnavailableErr: "bad_skill_lookup"}
	}
	return resp
}

// callSkillProbe 无副作用探测目标屏幕的真实 displayId、前台应用与当前无障碍树，绝不打开应用或重建虚拟屏。
func (a *App) callSkillProbe(ctx context.Context, caller rpcCaller, ttl int64, displayMode, expectedApp string) skillProbeResp {
	params := map[string]any{
		"display_mode": displayMode,
		"app":          expectedApp,
	}
	raw, err := a.callPhoneRPCBudget(ctx, "skill_probe", params, caller, ttl, 4000)
	if err != nil {
		out := skillProbeResp{OK: false, Error: err.Error()}
		if pe, ok := err.(*phoneError); ok {
			out.ErrorCode = pe.Code
		}
		return out
	}
	var resp skillProbeResp
	if json.Unmarshal(raw, &resp) != nil {
		return skillProbeResp{OK: false, ErrorCode: "bridge_bad_response", Error: "unreadable skill_probe response"}
	}
	return resp
}

// callSkillPropose 提交经过脱敏与校验的候选模板；Android 端只会合并候选，绝不替机主授权或启用。
func (a *App) callSkillPropose(ctx context.Context, caller rpcCaller, ttl int64, tpl skillTemplate, source, runID string, grantEpoch, globalEpoch int64, appVersion string) skillProposeResp {
	if err := validateSkillTemplate(tpl); err != nil {
		return skillProposeResp{OK: false, ErrorCode: "invalid_template"}
	}
	tplBytes, err := json.Marshal(tpl)
	if err != nil || len(tplBytes) > skillMaxTemplateBytes {
		return skillProposeResp{OK: false, ErrorCode: "template_too_large"}
	}
	params := map[string]any{
		"template_json":    string(tplBytes),
		"structure_digest": computeSkillStructureDigest(tpl),
		"source":           source,
		"run_id":           runID,
		"grant_epoch":      grantEpoch,
		"global_epoch":     globalEpoch,
		"app_version":      appVersion,
	}
	raw, err := a.callPhoneRPCBudget(ctx, "skill_propose", params, caller, ttl, 4000)
	if err != nil {
		return skillProposeResp{OK: false, ErrorCode: "rpc_error"}
	}
	var resp skillProposeResp
	if json.Unmarshal(raw, &resp) != nil {
		return skillProposeResp{OK: false, ErrorCode: "bad_response"}
	}
	return resp
}

// callSkillReport 向 Android 端原子上报本次技能执行或影子验证结果（按 run_id 去重，过期 epoch/已删技能绝不重建）。
func (a *App) callSkillReport(ctx context.Context, caller rpcCaller, ttl int64, rec skillRecord, runID, resultCode string, failedStep int, durationMs int64, llmCalls int, grantEpoch, globalEpoch int64) skillReportResp {
	if rec.SkillID == "" || runID == "" {
		return skillReportResp{OK: false, ErrorCode: "invalid_args"}
	}
	params := map[string]any{
		"skill_id":     rec.SkillID,
		"revision":     rec.Revision,
		"epoch":        rec.Epoch,
		"grant_epoch":  grantEpoch,
		"global_epoch": globalEpoch,
		"run_id":       runID,
		"result_code":  resultCode,
		"failed_step":  failedStep,
		"duration_ms":  durationMs,
		"llm_calls":    llmCalls,
		"borrowed":     rec.Borrowed,
		"share_id":     rec.ShareID,
	}
	raw, err := a.callPhoneRPCBudget(ctx, "skill_report", params, caller, ttl, 4000)
	if err != nil {
		return skillReportResp{OK: false, ErrorCode: "rpc_error"}
	}
	var resp skillReportResp
	if json.Unmarshal(raw, &resp) != nil {
		return skillReportResp{OK: false, ErrorCode: "bad_response"}
	}
	return resp
}

// attachSkillMeta 将受信任的内部技能校验元数据注入发往 Android 的动作参数中，Android 在动作前复核代次与授权。
func attachSkillMeta(params map[string]any, rec *skillRecord, grantEpoch, globalEpoch int64, displayMode, pageKey string) map[string]any {
	out := make(map[string]any, len(params)+1)
	for k, v := range params {
		out[k] = v
	}
	meta := map[string]any{
		"grant_epoch":  grantEpoch,
		"global_epoch": globalEpoch,
		"display_mode": displayMode,
	}
	if pageKey != "" {
		meta["page_key"] = pageKey
	}
	if rec != nil && rec.SkillID != "" {
		meta["skill_id"] = rec.SkillID
		meta["revision"] = rec.Revision
		meta["skill_epoch"] = rec.Epoch
		if rec.Borrowed && rec.ShareID != "" {
			meta["borrowed"] = true
			meta["share_id"] = rec.ShareID
		}
	}
	out["_skill_meta"] = meta
	return out
}
