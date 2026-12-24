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

// skillObserver 内存级自主学习与影子验证观察器。
// 生命周期严格绑定单次运行，绝不序列化到 agentSession、日志或 trace。
type skillObserver struct {
	enabled      bool
	lookup       skillLookupResp
	req          *skillRequest
	appPackage   string
	steps        []observedSkillStep
	tainted      bool
	taintReason  string
	shadowCand   *skillRecord
	shadowStep   int
	shadowFailed bool
	verifiedDone bool
}

func newSkillObserver(lookup skillLookupResp, req *skillRequest, appPkg string, shadow *skillRecord) *skillObserver {
	obs := &skillObserver{
		lookup:     lookup,
		req:        req,
		appPackage: strings.TrimSpace(appPkg),
		shadowCand: shadow,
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
	o.tainted = true
	if o.taintReason == "" {
		o.taintReason = reason
	}
	o.shadowFailed = true
}

// observeClick 观察一次已通过校验的点击动作，仅提取脱敏结构并推进影子验证（绝不产生额外操作）。
func (o *skillObserver) observeClick(beforeScreen map[string]any, node treeNode, allNodes []treeNode, pkgAfter string) {
	if o == nil || !o.enabled || o.tainted {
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
	lbl := strings.ToLower(node.label())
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
	// 合并连续重复点击同一搜索入口
	if len(o.steps) > 0 && o.steps[len(o.steps)-1].Op == op && op == "open_search" {
		return
	}
	o.recordStep(observedSkillStep{Op: op, Target: &target})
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
	// 影子验证：仅比对预测步骤与实际步骤是否一致，绝不额外点击
	if o.shadowCand != nil && !o.shadowFailed {
		if o.shadowStep >= len(o.shadowCand.Template.Steps) {
			o.shadowFailed = true
			return
		}
		want := o.shadowCand.Template.Steps[o.shadowStep]
		if want.Op != st.Op {
			// 允许候选含 submit_search 而本次输入法直接提交跳过了 submit_search
			if want.Op == "submit_search" && o.shadowStep+1 < len(o.shadowCand.Template.Steps) &&
				o.shadowCand.Template.Steps[o.shadowStep+1].Op == st.Op {
				o.shadowStep++
				want = o.shadowCand.Template.Steps[o.shadowStep]
			} else {
				o.shadowFailed = true
				return
			}
		}
		if want.Target != nil && st.Target != nil {
			if want.Target.ResID != "" && st.Target.ResID != "" && !strings.EqualFold(want.Target.ResID, st.Target.ResID) {
				o.shadowFailed = true
				return
			}
			if want.Target.Role != st.Target.Role {
				o.shadowFailed = true
				return
			}
		}
		o.shadowStep++
	}
}

// finalize 在普通 phone_agent 运行结束且具备明确验证成功证据时，完成影子验证上报或提交脱敏候选模板。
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
) {
	if o == nil || !o.enabled || o.tainted || status != "done" || !hasVerifiedEvidence || o.req == nil {
		return
	}
	if app.isPaused() || app.callerRevoked(caller) {
		return
	}
	// 1. 影子验证通过上报（按根任务 run_id 去重）
	if o.shadowCand != nil && !o.shadowFailed && o.shadowStep > 0 {
		remaining := len(o.shadowCand.Template.Steps) - o.shadowStep
		// 允许末尾 capture_current_view 或可省略 submit_search
		if remaining == 0 || (remaining == 1 && o.shadowCand.Template.Steps[o.shadowStep].Op == "capture_current_view") {
			app.callSkillReport(ctx, caller, ttl, *o.shadowCand, o.req.RootRunID, "shadow_match", -1, durationMs, llmCalls, o.lookup.GrantEpoch, o.lookup.GlobalEpoch)
			return
		}
	}

	// 2. 提取全新脱敏候选模板提交给 Android（只合并候选，绝不替机主授权或启用）
	tpl, ok := o.buildCandidateTemplate(finalScreen)
	if !ok {
		return
	}
	app.callSkillPropose(ctx, caller, ttl, tpl, "auto_learn", o.req.RootRunID, o.lookup.GrantEpoch, o.lookup.GlobalEpoch, o.lookup.AppVersion)
}

func (o *skillObserver) buildCandidateTemplate(finalScreen map[string]any) (skillTemplate, bool) {
	if o.tainted || len(o.steps) == 0 || o.req == nil {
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
		for _, s := range o.steps {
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
		for _, s := range o.steps {
			if s.Op != "tap_nav" {
				return skillTemplate{}, false
			}
			tpl.Steps = append(tpl.Steps, skillStep{Op: s.Op, Target: s.Target})
		}
		tpl.Anchors = extractPageAnchors(finalScreen)
		if len(tpl.Anchors) == 0 {
			return skillTemplate{}, false
		}
	case skillIntentNavCapture:
		for _, s := range o.steps {
			if s.Op != "tap_nav" {
				return skillTemplate{}, false
			}
			tpl.Steps = append(tpl.Steps, skillStep{Op: s.Op, Target: s.Target})
		}
		tpl.Steps = append(tpl.Steps, skillStep{Op: "capture_current_view", Expect: "verified_target_viewport"})
		tpl.Anchors = extractPageAnchors(finalScreen)
		if len(tpl.Anchors) == 0 {
			return skillTemplate{}, false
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
	var out []skillTarget
	seen := map[string]bool{}
	for _, n := range nodes {
		rid := sanitizeSkillResID(n.ResID)
		if rid == "" {
			continue
		}
		role := classifySkillNodeRole(n)
		if role != "header" && role != "list" && role != "tab" && role != "nav_item" {
			continue
		}
		key := role + ":" + rid
		if seen[key] {
			continue
		}
		seen[key] = true
		out = append(out, skillTarget{ResID: rid, Role: role})
		if len(out) >= 2 {
			break
		}
	}
	return out
}
