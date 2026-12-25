package main

import (
	"context"
	"strings"
)

// observedSkillStep 记录单次普通 phone_agent 运行中经白名单转换后的脱敏步骤（仅存内存，绝不记录文本原文/坐标/node_id）。
type observedSkillStep struct {
	Op     string
	Target *skillTarget
}

// skillLearnSummary 记录本次运行结束后的学习与影子验证进展（脱敏状态枚举，供 skill_metrics 透出给调用端）。
type skillLearnSummary struct {
	State         string
	SkillID       string
	ShadowMatches int
	Outcome       string
	PrunedSteps   int
}

// skillObserver 内存级自主学习与影子验证观察器。
// 生命周期严格绑定单次运行，绝不序列化到 agentSession、日志或 trace。
type skillObserver struct {
	enabled       bool
	lookup        skillLookupResp
	req           *skillRequest
	appPackage    string
	steps         []observedSkillStep
	reachedSteps  []observedSkillStep
	reachedScreen map[string]any
	prunedSteps   int
	tainted       bool
	taintReason   string
	prefixTainted string // 仅发生在噪声前缀中的视觉坐标/超步污点；回到顶层主导航重新走纯无障碍主干时可裁剪清除
	shadowCand    *skillRecord
	activeEnabled *skillRecord // 同范围同版本已启用技能；存在时绝不触发 propose 降级或覆盖
	verifiedDone  bool
}

func newSkillObserver(lookup skillLookupResp, req *skillRequest, appPkg string, shadow *skillRecord) *skillObserver {
	obs := &skillObserver{
		lookup:     lookup,
		req:        req,
		appPackage: strings.TrimSpace(appPkg),
		shadowCand: shadow,
	}
	if req != nil {
		for i := range lookup.Skills {
			s := lookup.Skills[i]
			if s.State == "enabled" && skillMetadataMatches(s, obs.appPackage, req, lookup.AppVersion, lookup.Locale) {
				cp := s
				obs.activeEnabled = &cp
				break
			}
		}
	}
	if lookup.Available && lookup.AutoLearn && lookup.LearnEnabled && req != nil && !isForbiddenSkillPackage(obs.appPackage) {
		obs.enabled = true
	}
	if obs.appPackage == "" {
		obs.enabled = false
	}
	return obs
}

func (o *skillObserver) markTainted(reason string) {
	if o == nil {
		return
	}
	// 若已通过干净导航主干到达目标页，后续在目标页上的视觉看图/翻页/详情弹窗不污染已定格的导航主干
	if len(o.reachedSteps) > 0 && (reason == "vision_coords" || reason == "too_many_steps") {
		return
	}
	// 到达目标页前的视觉坐标/超长前缀噪声先记为可裁剪前缀污点（最终未通过干净主导航重置仍会拦下绝不入库）
	if (reason == "vision_coords" || reason == "too_many_steps") &&
		o.req != nil && (o.req.Intent == skillIntentOpenPage || o.req.Intent == skillIntentNavCapture) {
		if o.prefixTainted == "" {
			o.prefixTainted = reason
		}
		return
	}
	o.tainted = true
	if o.taintReason == "" {
		o.taintReason = reason
	}
}

// hasReachedBackbone 返回是否已定格到达目标页的干净导航主干。
func (o *skillObserver) hasReachedBackbone() bool {
	return o != nil && len(o.reachedSteps) > 0
}

// isPopupDismissLabel 识别常见的广告/物流/提示弹窗关闭按钮，避免混入导航主干。
func isPopupDismissLabel(lbl string) bool {
	l := strings.ToLower(strings.TrimSpace(lbl))
	if l == "" {
		return false
	}
	switch l {
	case "关闭", "取消", "跳过", "暂不", "以后再说", "我知道了", "知道了", "不再提示", "忽略", "稍后再说", "收起",
		"close", "cancel", "skip", "dismiss", "got it", "later", "not now":
		return true
	}
	return false
}

// observeBack 当模型走错分支后执行 back 返回时，裁剪栈顶的误入导航步（主干去噪）。
func (o *skillObserver) observeBack() {
	if o == nil || !o.enabled || o.tainted || len(o.reachedSteps) > 0 {
		return
	}
	if len(o.steps) > 0 && o.steps[len(o.steps)-1].Op == "tap_nav" {
		o.steps = o.steps[:len(o.steps)-1]
		o.prunedSteps++
	}
}

// observeClick 观察一次已通过校验的点击动作，提取脱敏导航主干并过滤弹窗/重复噪声（绝不产生额外操作）。
func (o *skillObserver) observeClick(beforeScreen map[string]any, node treeNode, allNodes []treeNode, pkgAfter string) {
	if o == nil || !o.enabled || o.tainted {
		return
	}
	if len(o.reachedSteps) > 0 {
		// 到达目标页后的页内操作（如点开物流弹窗再关闭）不再追加到导航主干
		o.prunedSteps++
		return
	}
	if pkgAfter != "" && o.appPackage != "" && !strings.EqualFold(pkgAfter, o.appPackage) {
		o.markTainted("cross_app")
		return
	}
	if isPasswordLikeNode(node) || isForbiddenSkillPackage(pkgAfter) {
		o.markTainted("sensitive_node")
		return
	}
	lbl := strings.ToLower(strings.TrimSpace(node.label()))
	if isPopupDismissLabel(lbl) {
		o.prunedSteps++
		return
	}
	if isHighRiskSkillGoal(lbl) || isSendMessageButton(node) {
		o.markTainted("high_risk_click")
		return
	}
	target := buildSkillTargetFromNode(node, allNodes)
	op := "tap_nav"
	if target.Role == "search_entry" {
		op = "open_search"
	} else if target.Role == "button" && (lbl == "搜索" || lbl == "search" || lbl == "找一找") {
		op = "submit_search"
	}
	// 导航主干去噪：在只读页面导航任务中，若模型先在推荐流/广告浮层绕路或点过视觉坐标，
	// 当重新点击顶层主导航入口（我的/首页）起跑时，裁剪丢弃无效前缀噪声并从干净无障碍步重新计数。
	if op == "tap_nav" && o.req != nil && (o.req.Intent == skillIntentOpenPage || o.req.Intent == skillIntentNavCapture) {
		if (target.NavSlot == "mine" || target.NavSlot == "home") && (len(o.steps) > 0 || o.prefixTainted != "") {
			if len(o.steps) > 0 {
				o.prunedSteps += len(o.steps)
				o.steps = nil
			}
			if o.prefixTainted != "" {
				o.prunedSteps++
				o.prefixTainted = ""
			}
		}
	}
	// 合并连续重复点击同一控件（去抖）
	if len(o.steps) > 0 {
		last := o.steps[len(o.steps)-1]
		if last.Op == op && (op == "open_search" || sameObservedTarget(last.Target, &target)) {
			o.prunedSteps++
			return
		}
	}
	o.recordStep(observedSkillStep{Op: op, Target: &target})
}

// observeScreenAfterStep 在步骤执行后检查是否已首次到达目标只读页；若是则定格纯净导航主干。
func (o *skillObserver) observeScreenAfterStep(afterScreen map[string]any) {
	if o == nil || !o.enabled || o.tainted || o.prefixTainted != "" || len(o.reachedSteps) > 0 || o.req == nil || len(o.steps) == 0 {
		return
	}
	if o.req.Intent != skillIntentOpenPage && o.req.Intent != skillIntentNavCapture {
		return
	}
	if reached, _ := verifyTargetPageReached(afterScreen, o.appPackage, o.req.PageKey, nil, true); reached {
		cp := make([]observedSkillStep, len(o.steps))
		copy(cp, o.steps)
		o.reachedSteps = cp
		o.reachedScreen = afterScreen
	}
}

func sameObservedTarget(a, b *skillTarget) bool {
	if a == nil || b == nil {
		return false
	}
	if a.NavSlot != "" && b.NavSlot != "" && a.NavSlot == b.NavSlot {
		return true
	}
	return a.Role == b.Role && a.ResID != "" && strings.EqualFold(a.ResID, b.ResID)
}

// observeSearchInput 观察一次搜索关键词输入：把实际关键词替换为参数引用，合并连续输入更新。
func (o *skillObserver) observeSearchInput(node treeNode, allNodes []treeNode, typedText string, submitSent bool) {
	if o == nil || !o.enabled || o.tainted {
		return
	}
	if isPasswordLikeNode(node) {
		o.markTainted("password_field")
		return
	}
	// 必须能证实输入值就是本次请求的 keyword，否则视为未知来源写操作，丢弃整条候选
	if o.req == nil || strings.TrimSpace(o.req.Keyword) == "" ||
		!strings.EqualFold(strings.TrimSpace(typedText), strings.TrimSpace(o.req.Keyword)) {
		o.markTainted("unverified_param_source")
		return
	}
	target := buildSkillTargetFromNode(node, allNodes)
	target.Role = "search_editor"
	target.Editable = true
	// 合并连续对搜索输入框的聚焦/输入更新为一次 fill_search
	if len(o.steps) > 0 && o.steps[len(o.steps)-1].Op == "fill_search" {
		o.steps[len(o.steps)-1].Target = &target
		return
	}
	o.recordStep(observedSkillStep{Op: "fill_search", Target: &target})
	_ = submitSent
}

// observeReadList 观察一次受控列表读取，仅记录语义步骤，不记录任何列表正文。
func (o *skillObserver) observeReadList(itemCount int) {
	if o == nil || !o.enabled || o.tainted || itemCount <= 0 {
		return
	}
	if len(o.steps) > 0 && o.steps[len(o.steps)-1].Op == "read_list" {
		return
	}
	o.recordStep(observedSkillStep{Op: "read_list"})
}

func (o *skillObserver) recordStep(st observedSkillStep) {
	if len(o.steps) >= skillMaxSteps {
		o.markTainted("too_many_steps")
		return
	}
	o.steps = append(o.steps, st)
}

// matchShadowCandidate 在轨迹去噪提纯完成后，用干净主干比对影子候选模板，避免中途误点再回退破坏影子匹配。
func matchShadowCandidate(cand *skillRecord, cleanSteps []observedSkillStep) bool {
	if cand == nil || len(cleanSteps) == 0 {
		return false
	}
	wantSteps := cand.Template.Steps
	si := 0
	for _, st := range cleanSteps {
		if si >= len(wantSteps) {
			return false
		}
		want := wantSteps[si]
		if want.Op != st.Op {
			if want.Op == "submit_search" && si+1 < len(wantSteps) && wantSteps[si+1].Op == st.Op {
				si++
				want = wantSteps[si]
			} else {
				return false
			}
		}
		if want.Target != nil && st.Target != nil {
			if want.Target.NavSlot != "" && st.Target.NavSlot != "" && want.Target.NavSlot != st.Target.NavSlot {
				return false
			}
			if want.Target.ResID != "" && st.Target.ResID != "" && !strings.EqualFold(want.Target.ResID, st.Target.ResID) {
				if want.Target.NavSlot == "" || want.Target.NavSlot != st.Target.NavSlot {
					return false
				}
			}
			roleMatch := want.Target.Role == st.Target.Role ||
				(want.Target.NavSlot != "" && want.Target.NavSlot == st.Target.NavSlot)
			if !roleMatch {
				return false
			}
		}
		si++
	}
	remaining := len(wantSteps) - si
	return remaining == 0 || (remaining == 1 && wantSteps[si].Op == "capture_current_view")
}

func formatSkillProgressState(state string, shadowMatches int) string {
	switch state {
	case "enabled":
		return "enabled"
	case "ready_to_enable":
		return "ready_to_enable"
	case "candidate", "pending_verify":
		if shadowMatches >= 2 {
			return "shadow_2"
		}
		if shadowMatches == 1 {
			return "shadow_1"
		}
		return "candidate"
	default:
		if state == "" {
			return "none"
		}
		return state
	}
}

// finalize 在普通 phone_agent 运行结束且具备明确验证成功证据时，完成影子验证上报或提交脱敏候选模板，
// 并返回脱敏学习进度摘要供 skill_metrics 透出给调用端。
func (o *skillObserver) finalize(
	ctx context.Context,
	app *App,
	caller rpcCaller,
	ttl int64,
	status string,
	hasVerifiedEvidence bool,
	durationMs int64,
	llmCalls int,
	finalScreen map[string]any,
) skillLearnSummary {
	if o == nil {
		return skillLearnSummary{State: "none", Outcome: "no_observer"}
	}
	sum := skillLearnSummary{
		State:       "none",
		PrunedSteps: o.prunedSteps,
	}
	if o.activeEnabled != nil {
		sum.SkillID = o.activeEnabled.SkillID
		sum.ShadowMatches = o.activeEnabled.ShadowMatches
		sum.State = "enabled"
	} else if o.shadowCand != nil {
		sum.SkillID = o.shadowCand.SkillID
		sum.ShadowMatches = o.shadowCand.ShadowMatches
		sum.State = formatSkillProgressState(o.shadowCand.State, o.shadowCand.ShadowMatches)
	}
	if !o.enabled {
		sum.Outcome = "learn_disabled"
		return sum
	}
	// 若同范围同版本已有已启用技能，绝不因新轨迹再次 propose 覆盖或降级为 candidate/merged
	if o.activeEnabled != nil && !o.tainted {
		sum.State = "enabled"
		sum.Outcome = "already_enabled"
		return sum
	}
	if o.tainted || (o.prefixTainted != "" && len(o.reachedSteps) == 0) {
		sum.State = "tainted"
		sum.Outcome = "tainted:" + firstNonEmpty(o.taintReason, o.prefixTainted, "dirty_trace")
		return sum
	}
	if status != "done" || !hasVerifiedEvidence || o.req == nil {
		sum.Outcome = "unverified_result"
		return sum
	}
	if app.isPaused() || app.callerRevoked(caller) {
		sum.Outcome = "revoked"
		return sum
	}
	cleanSteps := o.effectiveSteps()
	targetScreen := o.effectiveFinalScreen(finalScreen)

	// 1. 影子验证通过上报（使用去噪后的纯净主干比对，按根任务 run_id 去重）
	if o.shadowCand != nil && matchShadowCandidate(o.shadowCand, cleanSteps) {
		rep := app.callSkillReport(ctx, caller, ttl, *o.shadowCand, o.req.RootRunID, "shadow_match", -1, durationMs, llmCalls, o.lookup.GrantEpoch, o.lookup.GlobalEpoch)
		if rep.OK {
			sum.SkillID = o.shadowCand.SkillID
			sum.ShadowMatches = rep.ShadowMatches
			sum.State = formatSkillProgressState(rep.State, rep.ShadowMatches)
			sum.Outcome = "shadow_match"
			return sum
		}
		sum.Outcome = "shadow_report_failed:" + firstNonEmpty(rep.ErrorCode, "unknown")
		return sum
	}

	// 2. 提取全新脱敏候选模板提交给 Android（只合并候选，绝不替机主授权或启用）
	tpl, ok := o.buildCandidateTemplate(targetScreen)
	if !ok {
		sum.Outcome = "no_clean_backbone"
		return sum
	}
	prop := app.callSkillPropose(ctx, caller, ttl, tpl, "auto_learn", o.req.RootRunID, o.lookup.GrantEpoch, o.lookup.GlobalEpoch, o.lookup.AppVersion)
	if prop.OK {
		sum.SkillID = prop.SkillID
		if prop.ShadowMatches > 0 {
			sum.ShadowMatches = prop.ShadowMatches
		}
		sum.State = formatSkillProgressState(firstNonEmpty(prop.State, "candidate"), sum.ShadowMatches)
		if prop.KeptEnabled || prop.State == "enabled" {
			sum.State = "enabled"
			sum.Outcome = "kept_enabled"
		} else if prop.Revision > 1 {
			sum.Outcome = "merged"
		} else {
			sum.Outcome = "proposed"
		}
		return sum
	}
	sum.Outcome = "propose_rejected:" + firstNonEmpty(prop.ErrorCode, "unknown")
	return sum
}

func (o *skillObserver) effectiveSteps() []observedSkillStep {
	if len(o.reachedSteps) > 0 {
		return o.reachedSteps
	}
	return o.steps
}

func (o *skillObserver) effectiveFinalScreen(finalScreen map[string]any) map[string]any {
	if o.reachedScreen != nil {
		return o.reachedScreen
	}
	return finalScreen
}

func (o *skillObserver) buildCandidateTemplate(finalScreen map[string]any) (skillTemplate, bool) {
	steps := o.effectiveSteps()
	if o.tainted || len(steps) == 0 || o.req == nil {
		return skillTemplate{}, false
	}
	tpl := skillTemplate{
		SchemaVersion: skillSchemaVersion,
		Intent:        o.req.Intent,
		AppPackage:    o.appPackage,
		DisplayMode:   o.req.DisplayMode,
		Locale:        firstNonEmpty(o.lookup.Locale, "zh-CN"),
		PageKey:       o.req.PageKey,
	}
	switch o.req.Intent {
	case skillIntentSearchList:
		hasFill := false
		hasRead := false
		for _, s := range steps {
			step := skillStep{Op: s.Op, Target: s.Target}
			switch s.Op {
			case "open_search":
				step.Expect = "unique_search_editor"
			case "fill_search":
				step.ValueFrom = "keyword"
				step.Expect = "field_matches_current_keyword"
				hasFill = true
			case "submit_search":
				step.Expect = "current_query_results_or_explicit_empty"
			case "read_list":
				step.LimitFrom = "limit"
				step.Expect = "requested_rows_or_confirmed_end"
				hasRead = true
			}
			tpl.Steps = append(tpl.Steps, step)
		}
		if !hasFill || !hasRead {
			return skillTemplate{}, false
		}
		tpl.Inputs = map[string]skillInputSpec{
			"keyword": {Type: "string", Required: true, MaxLength: skillMaxKeywordRunes},
			"limit":   {Type: "integer", Min: skillMinListLimit, Max: skillMaxListLimit},
		}
	case skillIntentOpenPage:
		for _, s := range steps {
			if s.Op != "tap_nav" {
				return skillTemplate{}, false
			}
			tpl.Steps = append(tpl.Steps, skillStep{Op: s.Op, Target: s.Target})
		}
		tpl.Anchors = extractPageAnchors(finalScreen)
		// 自绘页若确实无静态 res_id 锚点但已通过语义组合验证，也允许保存无静态 res_id 的干净导航主干
		if len(tpl.Anchors) == 0 {
			if reached, _ := verifyTargetPageReached(finalScreen, o.appPackage, o.req.PageKey, nil, true); !reached {
				return skillTemplate{}, false
			}
		}
	case skillIntentNavCapture:
		for _, s := range steps {
			if s.Op != "tap_nav" {
				return skillTemplate{}, false
			}
			tpl.Steps = append(tpl.Steps, skillStep{Op: s.Op, Target: s.Target})
		}
		tpl.Steps = append(tpl.Steps, skillStep{Op: "capture_current_view", Expect: "verified_target_viewport"})
		tpl.Anchors = extractPageAnchors(finalScreen)
		if len(tpl.Anchors) == 0 {
			if reached, _ := verifyTargetPageReached(finalScreen, o.appPackage, o.req.PageKey, nil, true); !reached {
				return skillTemplate{}, false
			}
		}
	default:
		return skillTemplate{}, false
	}
	if err := validateSkillTemplate(tpl); err != nil {
		return skillTemplate{}, false
	}
	return tpl, true
}

// extractPageAnchors 从最终页面提取最多 2 个脱敏稳定结构锚点（仅含静态 res_id 与角色，不含动态文本）。
func extractPageAnchors(screen map[string]any) []skillTarget {
	if screen == nil {
		return nil
	}
	nodes := parseTreeNodes(screenTreeText(screen))
	var primary, fallback []skillTarget
	seen := map[string]bool{}
	for _, n := range nodes {
		rid := sanitizeSkillResID(n.ResID)
		if rid == "" {
			continue
		}
		role := classifySkillNodeRole(n)
		key := role + ":" + rid
		if seen[key] {
			continue
		}
		seen[key] = true
		if role == "header" || role == "list" || role == "tab" || role == "nav_item" {
			primary = append(primary, skillTarget{ResID: rid, Role: role})
			if len(primary) >= 2 {
				return primary
			}
		} else if role == "button" || role == "container" {
			if len(fallback) < 2 {
				fallback = append(fallback, skillTarget{ResID: rid, Role: role})
			}
		}
	}
	for _, f := range fallback {
		if len(primary) >= 2 {
			break
		}
		primary = append(primary, f)
	}
	return primary
}
