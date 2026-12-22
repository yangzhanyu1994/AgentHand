package main

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"net/url"
	"strings"
	"time"
)

const (
	amapPackage         = "com.autonavi.minimap"
	navigateMaxSteps    = 5
	navigateFastTimeout = 12 * time.Second
	navigateMaxWaitCnt  = 2
	maxDestRunes        = 120
)

var (
	amapPopupDismissLabels = []string{"跳过", "关闭", "暂不", "以后再说", "取消", "我知道了", "残忍拒绝", "忽略"}
	amapStartNavLabels     = []string{"开始导航", "开始驾车导航", "立即导航", "开始步行导航", "开始骑行导航", "语音导航"}
	amapPoiGoLabels        = []string{"去这里", "到这去", "路线", "导航"}
	amapNavExitTerms       = []string{"退出导航", "结束导航", "全览", "继续导航", "导航中", "退出"}
	amapNavProgressTerms   = []string{"剩余", "公里", "分钟", "到达", "沿", "米后", "限速", "车速"}
	amapLoadingTerms       = []string{"规划中", "搜索中", "加载中"}
)

// buildAmapDeepLink 根据是否携带 GCJ-02 经纬度及出行方式构造高德地图官方 Android URI 深链。
func buildAmapDeepLink(dest string, hasCoords bool, lat, lon float64, mode string, startNow bool) string {
	esc := url.QueryEscape(strings.TrimSpace(dest))
	modeCode := 0
	switch mode {
	case "transit":
		modeCode = 1
	case "walking":
		modeCode = 2
	case "riding":
		modeCode = 3
	default:
		mode = "driving"
	}
	if hasCoords {
		if startNow && mode == "driving" {
			return fmt.Sprintf("androidamap://navi?sourceApplication=AgentHand&poiname=%s&lat=%.6f&lon=%.6f&dev=0&style=2", esc, lat, lon)
		}
		return fmt.Sprintf("amapuri://route/plan/?sourceApplication=AgentHand&dlat=%.6f&dlon=%.6f&dname=%s&dev=0&t=%d", lat, lon, esc, modeCode)
	}
	if mode == "driving" {
		return fmt.Sprintf("androidamap://keywordNavi?sourceApplication=AgentHand&keyword=%s&style=2", esc)
	}
	return fmt.Sprintf("androidamap://poi?sourceApplication=AgentHand&keywords=%s", esc)
}

func navModeCN(mode string) string {
	switch mode {
	case "transit":
		return "公交"
	case "walking":
		return "步行"
	case "riding":
		return "骑行"
	default:
		return "驾车"
	}
}

// isAmapNavigatingScreen 判断屏幕树是否已进入高德实时导航界面（控制词与路况进度词同时出现）。
func isAmapNavigatingScreen(tree string) bool {
	if strings.TrimSpace(tree) == "" {
		return false
	}
	hasExit := false
	for _, kw := range amapNavExitTerms {
		if strings.Contains(tree, kw) {
			hasExit = true
			break
		}
	}
	if !hasExit {
		return false
	}
	for _, kw := range amapNavProgressTerms {
		if strings.Contains(tree, kw) {
			return true
		}
	}
	return false
}

func findNavigateActionButton(nodes []treeNode, labels []string) (treeNode, bool) {
	fullRegion := [4]int{0, 0, 10000, 10000}
	return findSmallestExactButton(nodes, fullRegion, labels, nil)
}

func findMatchingPoiGoButton(nodes []treeNode, dest string) (treeNode, bool) {
	want := targetConstraint{Name: dest}
	if regions := findMatchingCardRegionsOpts(nodes, want, true); len(regions) > 0 {
		for _, reg := range regions {
			if btn, ok := findSmallestExactButton(nodes, reg, amapPoiGoLabels, nil); ok {
				return btn, true
			}
		}
	}
	// 仅在屏幕存在目的地文案时，才允许取首个「去这里/到这去/路线」兜底，避免误点无关历史条目
	normTree := normalizeMatchText(collectAllNodeLabels(nodes))
	if nameMatchesText(normTree, dest) {
		return findNavigateActionButton(nodes, []string{"去这里", "到这去", "路线"})
	}
	return treeNode{}, false
}

func collectAllNodeLabels(nodes []treeNode) string {
	var parts []string
	for _, n := range nodes {
		if lbl := strings.TrimSpace(n.label()); lbl != "" {
			parts = append(parts, lbl)
		}
	}
	return strings.Join(parts, " | ")
}

func isAmapLoadingScreen(nodes []treeNode, tree string) bool {
	if len(nodes) <= 4 {
		return true
	}
	for _, kw := range amapLoadingTerms {
		if strings.Contains(tree, kw) {
			return true
		}
	}
	return false
}

func isHardNavigateError(code string) bool {
	switch code {
	case "device_locked", "wake_failed", "blocked_app", "paused", "revoked", "screen_off":
		return true
	default:
		return false
	}
}

func parseOptionalFloat(args map[string]any, key string) (val float64, present bool, ok bool) {
	raw, exists := args[key]
	if !exists || raw == nil {
		return 0, false, true
	}
	switch v := raw.(type) {
	case float64:
		if math.IsNaN(v) || math.IsInf(v, 0) {
			return 0, true, false
		}
		return v, true, true
	case int:
		return float64(v), true, true
	case int64:
		return float64(v), true, true
	case json.Number:
		f, err := v.Float64()
		if err != nil || math.IsNaN(f) || math.IsInf(f, 0) {
			return 0, true, false
		}
		return f, true, true
	default:
		return 0, true, false
	}
}

// handleNavigateTool 高德地图极速深链导航工具：优先 0 LLM 确定性深链快通道，异常或未直达时自动释放 lease 并降级本地 phone_agent 兜底。
func (a *App) handleNavigateTool(ctx context.Context, id any, args map[string]any, caller rpcCaller, hasCaller bool) map[string]any {
	if args == nil {
		args = map[string]any{}
	}
	if hasCaller && !scopeAllowsControl(caller.Scope) {
		return agentToolError(id, outcomeNotSent, "insufficient_scope",
			"this connection was approved for "+scopeRead+" only, so it cannot use phone_navigate")
	}
	if a.isPaused() {
		return agentToolError(id, outcomeNotSent, "paused", pausedMessage)
	}
	args, prio, waitMs, hasWait, qErr := extractQueueOptions(args)
	if qErr != "" {
		return agentToolError(id, outcomeNotSent, "invalid_args", qErr)
	}

	dest := optString(args, "destination")
	if dest == "" {
		return agentToolError(id, outcomeNotSent, "invalid_args", "destination is required")
	}
	if len([]rune(dest)) > maxDestRunes {
		return agentToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("destination exceeds %d characters", maxDestRunes))
	}

	lat, hasLat, okLat := parseOptionalFloat(args, "lat")
	lon, hasLon, okLon := parseOptionalFloat(args, "lon")
	if !okLat || !okLon {
		return agentToolError(id, outcomeNotSent, "invalid_args", "lat and lon must be numbers")
	}
	if hasLat != hasLon {
		return agentToolError(id, outcomeNotSent, "invalid_args", "lat and lon must be provided together")
	}
	hasCoords := hasLat && hasLon
	if hasCoords && (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
		return agentToolError(id, outcomeNotSent, "invalid_args", "lat must be in [-90, 90] and lon in [-180, 180]")
	}

	mode := "driving"
	if rawMode, has := args["mode"]; has && rawMode != nil {
		s, ok := rawMode.(string)
		if !ok {
			return agentToolError(id, outcomeNotSent, "invalid_args", "mode must be a string")
		}
		s = strings.ToLower(strings.TrimSpace(s))
		switch s {
		case "driving", "transit", "walking", "riding":
			mode = s
		default:
			return agentToolError(id, outcomeNotSent, "invalid_args", "mode must be driving, transit, walking, or riding")
		}
	}

	startNow := true
	if v, has := args["start_now"]; has && v != nil {
		b, ok := v.(bool)
		if !ok {
			return agentToolError(id, outcomeNotSent, "invalid_args", "start_now must be a boolean")
		}
		startNow = b
	}
	onMainScreen := true
	if v, has := args["on_main_screen"]; has && v != nil {
		b, ok := v.(bool)
		if !ok {
			return agentToolError(id, outcomeNotSent, "invalid_args", "on_main_screen must be a boolean")
		}
		onMainScreen = b
	}
	fallbackToAgent := true
	if v, has := args["fallback_to_agent"]; has && v != nil {
		b, ok := v.(bool)
		if !ok {
			return agentToolError(id, outcomeNotSent, "invalid_args", "fallback_to_agent must be a boolean")
		}
		fallbackToAgent = b
	}

	deepLink := buildAmapDeepLink(dest, hasCoords, lat, lon, mode, startNow)

	ctx, untrack := a.trackRun(ctx, caller.ClientID)
	defer untrack()

	release, ttl, errResp := a.acquireScreenAndQueue(
		ctx, id, caller, hasCaller, "phone_navigate", screenControl, true, prio, waitMs, hasWait,
	)
	if errResp != nil {
		return errResp
	}
	released := false
	releaseOnce := func() {
		if !released {
			released = true
			release()
		}
	}
	defer releaseOnce()

	started := a.now()
	fastCtx, cancelFast := context.WithTimeout(ctx, navigateFastTimeout)
	defer cancelFast()

	var (
		trace             []map[string]any
		lastScreen        map[string]any
		anySent           bool
		openAppInFallback bool
		fastDone          bool
		doneSummary       string
		waitCnt           int
		clickedBtns       = map[string]bool{}
	)

	// 第一步：通过官方 URI 深链直达高德路线/关键词导航页
	openRaw, openErr := a.callPhoneRPCBudget(fastCtx, "open_url", map[string]any{
		"url":             deepLink,
		"allow_deep_link": true,
		"on_main_screen":  onMainScreen,
		"return_tree":     true,
		"max_nodes":       agentActionMaxNodes,
	}, caller, ttl, phoneBudgetFor("open_url"))

	if openErr != nil {
		var pe *phoneError
		if errIsHard := openErr != nil; errIsHard {
			if errorsAsPhoneErr(openErr, &pe) && isHardNavigateError(pe.Code) {
				return errorResult(id, true, openErr)
			}
			if !fallbackToAgent {
				return errorResult(id, true, openErr)
			}
			openAppInFallback = true
			trace = append(trace, map[string]any{"step": 1, "action": "open_url", "outcome": outcomeNotSent, "error": openErr.Error()})
		}
	} else {
		var m map[string]any
		if json.Unmarshal(openRaw, &m) == nil && m != nil {
			ec, _ := m["error_code"].(string)
			if ec != "" {
				if isHardNavigateError(ec) {
					return agentToolResult(id, m)
				}
				trace = append(trace, map[string]any{"step": 1, "action": "open_url", "outcome": outcomeNotSent, "error_code": ec})
				openAppInFallback = ec == "no_handler" || ec == "launch_failed"
			} else {
				anySent = true
				lastScreen = extractScreenFromRPC(m)
				trace = append(trace, map[string]any{"step": 1, "action": "open_url", "outcome": outcomeSent, "deep_link": deepLink})
			}
		} else {
			openAppInFallback = true
		}
	}

	// 第二步：0 LLM 确定性推进循环（关弹窗 / 选匹配目的地 / 点「开始导航」）
	if !openAppInFallback && anySent {
		for step := 0; step < navigateMaxSteps && fastCtx.Err() == nil; step++ {
			tree := screenTreeText(lastScreen)
			if isAmapNavigatingScreen(tree) {
				fastDone = true
				doneSummary = fmt.Sprintf("已通过高德深链直达并开启前往「%s」的%s导航", dest, navModeCN(mode))
				break
			}
			nodes := parseTreeNodes(tree)
			if btn, ok := findNavigateActionButton(nodes, amapStartNavLabels); ok {
				if !startNow {
					fastDone = true
					doneSummary = fmt.Sprintf("已打开前往「%s」的%s路线规划页（未点击开始导航）", dest, navModeCN(mode))
					break
				}
				btnKey := "start:" + btn.label() + ":" + fmt.Sprintf("%d", btn.ID)
				if clickedBtns[btnKey] {
					break
				}
				clickedBtns[btnKey] = true
				cm, cerr := a.navigateClickNode(fastCtx, caller, ttl, btn.ID, onMainScreen)
				if cerr != nil {
					break
				}
				if sc := extractScreenFromRPC(cm); sc != nil {
					lastScreen = sc
				}
				winChanged, _ := cm["window_changed"].(bool)
				trace = append(trace, map[string]any{"step": len(trace) + 1, "action": "click", "target": btn.label(), "method": cm["method"], "outcome": outcomeSent})
				afterTree := screenTreeText(lastScreen)
				if isAmapNavigatingScreen(afterTree) {
					fastDone = true
					doneSummary = fmt.Sprintf("已通过高德深链直达并开启前往「%s」的%s导航", dest, navModeCN(mode))
					break
				}
				if winChanged {
					if _, stillThere := findNavigateActionButton(parseTreeNodes(afterTree), amapStartNavLabels); !stillThere {
						fastDone = true
						doneSummary = fmt.Sprintf("已点击「%s」进入前往「%s」的%s导航", btn.label(), dest, navModeCN(mode))
						break
					}
				}
				continue
			}
			if btn, ok := findNavigateActionButton(nodes, amapPopupDismissLabels); ok {
				btnKey := "popup:" + btn.label() + ":" + fmt.Sprintf("%d", btn.ID)
				if !clickedBtns[btnKey] {
					clickedBtns[btnKey] = true
					cm, cerr := a.navigateClickNode(fastCtx, caller, ttl, btn.ID, onMainScreen)
					if cerr != nil {
						break
					}
					if sc := extractScreenFromRPC(cm); sc != nil {
						lastScreen = sc
					}
					trace = append(trace, map[string]any{"step": len(trace) + 1, "action": "click", "target": btn.label(), "method": cm["method"], "outcome": outcomeSent})
					continue
				}
			}
			if btn, ok := findMatchingPoiGoButton(nodes, dest); ok {
				btnKey := "poi:" + btn.label() + ":" + fmt.Sprintf("%d", btn.ID)
				if !clickedBtns[btnKey] {
					clickedBtns[btnKey] = true
					cm, cerr := a.navigateClickNode(fastCtx, caller, ttl, btn.ID, onMainScreen)
					if cerr != nil {
						break
					}
					if sc := extractScreenFromRPC(cm); sc != nil {
						lastScreen = sc
					}
					trace = append(trace, map[string]any{"step": len(trace) + 1, "action": "click", "target": btn.label(), "method": cm["method"], "outcome": outcomeSent})
					continue
				}
			}
			if isAmapLoadingScreen(nodes, tree) && waitCnt < navigateMaxWaitCnt {
				waitCnt++
				if sleepBatchDelay(fastCtx, 800) != nil {
					break
				}
				traw, terr := a.callPhoneRPCBudget(fastCtx, "get_tree", map[string]any{
					"only_interactive": false,
					"max_nodes":        agentFullTreeMaxNodes,
					"on_main_screen":   onMainScreen,
				}, caller, ttl, phoneBudgetFor("get_tree"))
				if terr == nil {
					var tm map[string]any
					if json.Unmarshal(traw, &tm) == nil {
						if sc := extractScreenFromRPC(tm); sc != nil {
							lastScreen = sc
						}
					}
				}
				continue
			}
			break
		}
	}

	if fastDone {
		res := map[string]any{
			"outcome":        outcomeSent,
			"status":         "done",
			"method":         "deep_link_fast_path",
			"summary":        doneSummary,
			"destination":    dest,
			"mode":           mode,
			"deep_link":      deepLink,
			"on_main_screen": onMainScreen,
			"fallback_used":  false,
			"llm_calls":      0,
			"steps_taken":    len(trace),
			"duration_ms":    a.now().Sub(started).Milliseconds(),
			"package":        amapPackage,
			"trace":          trace,
		}
		if lastScreen != nil {
			res["screen"] = lastScreen
		}
		return agentToolResult(id, res)
	}

	// 第三步：快通道未直达时，先释放 screen lease，再无缝降级本地 phone_agent 兜底
	if fallbackToAgent && a.localAgent != nil {
		cfg := a.localAgent.config()
		if cfg.Enabled && a.localAgent.isComplete(cfg) {
			releaseOnce()
			goalTail := fmt.Sprintf("并点击开始导航，进入导航界面后立即结束并保持高德在前台")
			if !startNow {
				goalTail = "，停留在路线规划页后立即结束并保持高德在前台"
			}
			fallbackArgs := map[string]any{
				"goal":           fmt.Sprintf("高德地图已在前台打开，请完成前往「%s」的%s路线规划%s", dest, navModeCN(mode), goalTail),
				"on_main_screen": onMainScreen,
				"close_app":      false,
				"verify_write":   false,
				"max_steps":      10,
				"timeout_ms":     35000,
			}
			if openAppInFallback {
				fallbackArgs["app"] = "高德地图"
			}
			resp := a.handleAgentTool(ctx, id, fallbackArgs, caller, hasCaller)
			return annotateNavigateFallbackResp(resp, deepLink, len(trace), a.now().Sub(started).Milliseconds())
		}
	}

	out := outcomeNotSent
	if anySent {
		out = outcomeSent
	}
	res := map[string]any{
		"outcome":        out,
		"status":         "incomplete",
		"method":         "deep_link_fast_path",
		"summary":        fmt.Sprintf("已尝试高德深链前往「%s」，但未检测到进入导航界面", dest),
		"destination":    dest,
		"mode":           mode,
		"deep_link":      deepLink,
		"on_main_screen": onMainScreen,
		"fallback_used":  false,
		"llm_calls":      0,
		"steps_taken":    len(trace),
		"duration_ms":    a.now().Sub(started).Milliseconds(),
		"trace":          trace,
	}
	if lastScreen != nil {
		res["screen"] = lastScreen
	}
	return agentToolResult(id, res)
}

func (a *App) navigateClickNode(ctx context.Context, caller rpcCaller, ttl int64, nodeID int, onMainScreen bool) (map[string]any, error) {
	raw, err := a.callPhoneRPCBudget(ctx, "click", map[string]any{
		"node_id":        nodeID,
		"prefer_gesture": true,
		"on_main_screen": onMainScreen,
		"return_tree":    true,
		"max_nodes":      agentActionMaxNodes,
	}, caller, ttl, phoneBudgetFor("click"))
	if err != nil {
		return nil, err
	}
	var m map[string]any
	if json.Unmarshal(raw, &m) != nil || m == nil {
		return nil, fmt.Errorf("invalid click response")
	}
	return m, nil
}

func errorsAsPhoneErr(err error, target **phoneError) bool {
	pe, ok := err.(*phoneError)
	if ok && target != nil {
		*target = pe
	}
	return ok
}

func annotateNavigateFallbackResp(resp map[string]any, deepLink string, fastSteps int, totalMS int64) map[string]any {
	result, ok := resp["result"].(map[string]any)
	if !ok {
		return resp
	}
	contents, ok := result["content"].([]map[string]any)
	if !ok {
		return resp
	}
	for i, c := range contents {
		if c["type"] != "text" {
			continue
		}
		txt, _ := c["text"].(string)
		var m map[string]any
		if json.Unmarshal([]byte(txt), &m) != nil || m == nil {
			continue
		}
		m["fallback_used"] = true
		m["method"] = "agent_fallback"
		m["deep_link"] = deepLink
		m["fast_path_steps"] = fastSteps
		m["total_duration_ms"] = totalMS
		contents[i]["text"] = marshalResult(m)
		break
	}
	return resp
}
