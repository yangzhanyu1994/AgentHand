package main

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"
)

type skillReplayOutcome struct {
	Handled          bool
	Response         map[string]any // 当 Handled==true 时直接返回该 MCP 响应
	NavigatedBySkill bool           // true 表示已用启用技能成功导航到目标页，交由原模型继续读单/查内容（非失败回退）
	SkillID          string
	FallbackToAgent  bool // true 表示安全回退到原模型循环（最多一次）
	FallbackReason   string
	CompletedNotes   []string
	RemainingHint    string
	LastScreen       map[string]any
	OpenedPkg        string
	StepsTaken       int
	SkillSteps       int
	RPCCalls         int
	AnySent          bool
	AnyUnknown       bool
	CollectedItems   []any
}

type skillRPCCallFn func(ctx context.Context, action string, params map[string]any, budgetMs int64) (json.RawMessage, error)

// captureFailResult 构造 navigate_and_capture 失败的结构化纯文本响应（绝不返回图像块，不走通用自动附图旁路）。
func captureFailResult(
	id any,
	status, state, summary, errCode string,
	pageKey string,
	stepsTaken, skillSteps, llmCalls, rpcCalls int,
	llmWaitMs, durationMs int64,
	modelName, pkg string,
	anySent, anyUnknown bool,
	timings *agentTimings,
	trace []map[string]any,
) map[string]any {
	out := outcomeNotSent
	if anyUnknown {
		out = outcomeUnknown
	} else if anySent {
		out = outcomeSent
	}
	res := map[string]any{
		"outcome":      out,
		"status":       status,
		"skill_intent": skillIntentNavCapture,
		"capture": map[string]any{
			"page_key":         pageKey,
			"state":            state,
			"coverage":         skillCaptureCoverageVP,
			"content_verified": false,
		},
		"summary":          summary,
		"steps_taken":      stepsTaken,
		"calls":            stepsTaken,
		"llm_calls":        llmCalls,
		"duration_ms":      durationMs,
		"model":            modelName,
		"trace":            trace,
		"execution_timing": timings,
		"skill_metrics": skillRunMetrics{
			SkillHit:       state,
			SkillSteps:     skillSteps,
			FallbackReason: state,
			LLMCalls:       llmCalls,
			LLMWaitMs:      llmWaitMs,
			RPCCalls:       rpcCalls,
			DurationMs:     durationMs,
			Verified:       false,
		},
	}
	if pkg != "" {
		res["package"] = pkg
	}
	if errCode != "" {
		res["error_code"] = errCode
	}
	return agentToolResult(id, res)
}

func capturePageAllowed(lookup skillLookupResp, pageKey string) bool {
	if !lookup.Available || !lookup.CaptureAllowed {
		return false
	}
	for _, p := range lookup.CapturePages {
		if p == pageKey {
			return true
		}
	}
	return false
}

// runNavigateAndCapture 执行方案第 5.2 / 5.3 节定义的截图回传最短路径。
// 硬规则：
// - 不对目标页调用 read_list、盲滚、视觉模型或自动附图旁路；
// - 起点先做无副作用 skill_probe，已在可验证目标页则跳过 open_app；
// - 需要导航但无已启用路线时直接返回 capture.state="no_route"，零导航零视觉循环；
// - 成功时返回 1 个 MCP image 块 + 1 个 JSON text 块，校验后再执行 close_app。
func (a *App) runNavigateAndCapture(
	runCtx context.Context,
	id any,
	caller rpcCaller,
	ttl int64,
	req *skillRequest,
	cfg localAgentConfig,
	started time.Time,
	closeOnDone bool,
	timings *agentTimings,
	callScreenRPC skillRPCCallFn,
	refetchFn func(map[string]any) map[string]any,
) map[string]any {
	var (
		trace      []map[string]any
		stepsTaken int
		skillSteps int
		rpcCalls   int
		anySent    bool
		anyUnknown bool
		openedPkg  string
		navigated  bool
	)
	nowMs := func() int64 { return a.now().Sub(started).Milliseconds() }
	fail := func(status, state, summary, errCode string) map[string]any {
		return captureFailResult(
			id, status, state, summary, errCode, req.PageKey,
			stepsTaken, skillSteps, 0, rpcCalls, 0, nowMs(),
			cfg.Model, openedPkg, anySent, anyUnknown, timings, trace,
		)
	}

	if a.isPaused() || a.callerRevoked(caller) {
		return fail("error", "revoked", "访问已暂停或已撤销，已停止截图", "revoked")
	}

	// 1. 查询机主授权（含当前客户端自己的 capture_pages 授权）与可用路线
	rpcCalls++
	lookup := a.callSkillLookup(runCtx, caller, ttl, req.EffectiveApp, req.DisplayMode, req.Intent, req.PageKey)
	if !lookup.Available {
		return fail("need_user", "denied", "技能记忆或回图授权未开启，禁止截取目标页面", "")
	}
	if lookup.DenyReason != "" {
		state := mapSkillDenyToCaptureState(lookup.DenyReason)
		return fail("need_user", state, "当前请求未获机主授权或访问已被撤销（"+lookup.DenyReason+"）", "")
	}
	if !capturePageAllowed(lookup, req.PageKey) {
		return fail("need_user", "denied", fmt.Sprintf("当前客户端未获 %s 的页面回图授权（app=%s, display=%s）", req.PageKey, firstNonEmpty(lookup.AppPackage, req.EffectiveApp), req.DisplayMode), "")
	}
	expectedPkg := firstNonEmpty(lookup.AppPackage, req.EffectiveApp)
	if isForbiddenSkillPackage(expectedPkg) {
		return fail("need_user", "protected", "目标应用受隐私保护，禁止截取画面", "")
	}

	// 2. 无副作用起点检查：核实真实 displayId 与当前前台，不启动应用、不重建虚拟屏
	rpcCalls++
	probe := a.callSkillProbe(runCtx, caller, ttl, req.DisplayMode, expectedPkg)
	if !probe.OK {
		state := mapProbeErrorToCaptureState(probe.ErrorCode)
		return fail("need_user", state, firstNonEmpty(probe.Error, "无法核实目标执行屏幕状态"), "")
	}
	if probe.Protected {
		return fail("need_user", "protected", firstNonEmpty(probe.ProtectedReason, "目标屏幕受敏感/企业策略保护，禁止截图"), "")
	}
	if req.DisplayMode == skillDisplayVirtual && (probe.DisplayMode != skillDisplayVirtual || (!probe.VirtualActive && !probe.VirtualEnabled)) {
		return fail("need_user", "display_mismatch", "虚拟屏未启用或未激活，拒绝从主屏替代截图", "")
	}
	if req.DisplayMode == skillDisplayMain && probe.DisplayMode != skillDisplayMain {
		return fail("need_user", "display_mismatch", "当前执行屏幕与请求模式不匹配", "")
	}

	curScreen := probe.Screen
	if probe.Package != "" {
		openedPkg = probe.Package
	}
	minFrameNanos := probe.FrameNanos

	// 检查当前屏是否已被弹窗/受保护页遮挡
	if curScreen != nil && strings.EqualFold(screenPackage(curScreen), expectedPkg) {
		if obState, obDetail := detectCaptureObstruction(curScreen, expectedPkg); obState != "" {
			return fail("need_user", obState, fmt.Sprintf("目标页面被遮挡或受保护（%s），未盲点也未传图", obDetail), "")
		}
	}

	// 3. 判断是否已在可验证的目标页：若已在目标页，直接跳过 open_app 与导航！
	var activeSkill *skillRecord
	var activeAnchors []skillTarget
	match := selectSkillCandidate(lookup, curScreen, req)
	if match.Selected != nil {
		activeSkill = match.Selected
		activeAnchors = match.Selected.Template.Anchors
	}

	alreadyReached := false
	verifyFailWhy := ""
	if curScreen != nil && strings.EqualFold(screenPackage(curScreen), expectedPkg) {
		if ok, why := verifyTargetPageReached(curScreen, expectedPkg, req.PageKey, activeAnchors, false); ok {
			alreadyReached = true
		} else {
			verifyFailWhy = why
			// 若被动探测返回的树被截断或过于稀疏，补拉一次完整无障碍树（纯只读）复核，避免已在目标页误报 no_target_anchor
			if truncated, sparse := screenNeedsFullRefetch(curScreen); truncated || sparse {
				curScreen = refetchFn(curScreen)
				if match.Selected == nil {
					match = selectSkillCandidate(lookup, curScreen, req)
					if match.Selected != nil {
						activeSkill = match.Selected
						activeAnchors = match.Selected.Template.Anchors
					}
				}
				if ok2, why2 := verifyTargetPageReached(curScreen, expectedPkg, req.PageKey, activeAnchors, false); ok2 {
					alreadyReached = true
					verifyFailWhy = ""
				} else {
					verifyFailWhy = why2
				}
			}
		}
	}

	// 4. 若不在目标页：需要已启用的可验证路线；无路线直接返回 no_route（零导航、零视觉循环）
	if !alreadyReached {
		if activeSkill == nil {
			// 仅当 App 版本变化导致旧技能失效时才在匹配阶段回报暂停；当前起点页不同绝不计技能质量失败
			if match.StaleSkill != nil && match.VersionChanged && match.MismatchReason != "" {
				a.callSkillReport(runCtx, caller, ttl, *match.StaleSkill, req.RootRunID, match.MismatchReason, 0, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
			}
			// 检查是否因前台不是目标应用且根本没有启用技能：若有启用技能只是还没打开目标应用，允许打开后从首页起步
			if !strings.EqualFold(screenPackage(curScreen), expectedPkg) {
				if enabledForApp := pickEnabledSkillForAppLaunch(lookup, expectedPkg, req); enabledForApp != nil {
					activeSkill = enabledForApp
					activeAnchors = enabledForApp.Template.Anchors
				}
			}
		}
		if activeSkill == nil {
			detail := ""
			if verifyFailWhy != "" {
				detail = fmt.Sprintf("（目标页未通过核验=%s）", verifyFailWhy)
			}
			if match.ShadowCand != nil {
				detail += fmt.Sprintf("（已有待验证候选 %s，影子进度=%d/2）", match.ShadowCand.SkillID, match.ShadowCand.ShadowMatches)
			}
			return fail("need_user", "no_route", "当前不在已核验目标页且无已启用导航路线"+detail+"，请由调用端按原有受控导航到达目标页后重试取图，或由机主先试运行/教学", "")
		}

		// 若目标应用未在前台且确实有启用路线，才调用 open_app
		if !strings.EqualFold(screenPackage(curScreen), expectedPkg) {
			rpcCalls++
			openParams := attachSkillMeta(map[string]any{
				"app":         expectedPkg,
				"return_tree": true,
				"max_nodes":   agentActionMaxNodes,
			}, activeSkill, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey)
			raw, err := callScreenRPC(runCtx, "open_app", openParams, phoneBudgetFor("open_app"))
			if err != nil {
				st := mapRPCErrorToCaptureState(err)
				return fail("need_user", st, err.Error(), "")
			}
			var om map[string]any
			if json.Unmarshal(raw, &om) != nil || om == nil {
				return fail("need_user", "capture_failed", "open_app 返回无法解析", "")
			}
			if ec, _ := om["error_code"].(string); ec != "" {
				st := mapErrorCodeToCaptureState(ec)
				return fail("need_user", st, firstNonEmpty(optString(om, "error"), ec), "")
			}
			anySent = true
			navigated = true
			if fn, ok := asInt64(om["frame_nanos"]); ok && fn > minFrameNanos {
				minFrameNanos = fn
			}
			curScreen = refetchFn(extractScreenFromRPC(om))
			if p := screenPackage(curScreen); p != "" {
				openedPkg = p
			} else {
				openedPkg = expectedPkg
			}
			stepsTaken++
			skillSteps++
			trace = append(trace, map[string]any{"step": stepsTaken, "action": "skill_open_app", "outcome": outcomeSent})
			// 拉回前台后若原本就停在已核验的目标页，直接跳过导航去截图，避免在目标页硬找首页底栏控件报 target_unverified
			if okReached, _ := verifyTargetPageReached(curScreen, expectedPkg, req.PageKey, activeAnchors, false); okReached {
				alreadyReached = true
			}
		}

		// 若尚未到达目标页，定位可接续的起始步骤（支持从中间页如「我的」页继续，不必强求从第 0 步起步）
		startStepIdx := 0
		if !alreadyReached && len(activeSkill.Template.Steps) > 1 {
			curNodes := parseTreeNodes(screenTreeText(curScreen))
			for idx, st := range activeSkill.Template.Steps {
				if st.Op == "capture_current_view" {
					break
				}
				if st.Target == nil {
					continue
				}
				if _, ok, amb := locateSkillTarget(curNodes, *st.Target); ok && !amb {
					startStepIdx = idx
					break
				}
			}
		}

		// 逐步执行脱敏导航步骤（不包含末尾 capture_current_view）
		for stepIdx := startStepIdx; !alreadyReached && stepIdx < len(activeSkill.Template.Steps); stepIdx++ {
			st := activeSkill.Template.Steps[stepIdx]
			if st.Op == "capture_current_view" {
				break
			}
			if a.isPaused() || a.callerRevoked(caller) {
				return fail("error", "revoked", "导航途中访问已暂停或撤销", "revoked")
			}
			if runCtx.Err() != nil {
				return fail("timeout", "timeout", "导航超时，已停止", "")
			}
			if obState, obDetail := detectCaptureObstruction(curScreen, expectedPkg); obState != "" {
				if !activeSkill.Borrowed {
					a.callSkillReport(runCtx, caller, ttl, *activeSkill, req.RootRunID, obState, stepIdx, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				}
				return fail("need_user", obState, fmt.Sprintf("导航途中遇到遮挡或受保护窗口（%s），未盲点", obDetail), "")
			}
			if st.Op == "wait_ready" {
				meta := attachSkillMeta(nil, activeSkill, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey)
				rpcCalls++
				fresh, err := waitSkillLoading(runCtx, callScreenRPC, curScreen, 600, meta, timings)
				if err != nil {
					return fail("need_user", mapRPCErrorToCaptureState(err), "无法确认页面状态，导航已暂停", "")
				}
				curScreen = fresh
				continue
			}
			if st.Target == nil {
				return fail("need_user", "target_unverified", "导航步骤缺少结构化目标", "")
			}
			nodes := parseTreeNodes(screenTreeText(curScreen))
			node, ok, amb := locateSkillTarget(nodes, *st.Target)
			// 刚打开应用或刚切页可能仍在动画/骨架渲染期（未必出现“加载中”文案）：
			// 首次未找到且非歧义时，最多做 3 次有界短等待重抓树（合计 <=1800ms），命中或遮挡即停。
			for waitTry := 0; waitTry < 3 && !ok && !amb; waitTry++ {
				meta := attachSkillMeta(nil, activeSkill, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey)
				rpcCalls++
				fresh, err := waitSkillLoading(runCtx, callScreenRPC, curScreen, 600, meta, timings)
				if err != nil {
					return fail("need_user", mapRPCErrorToCaptureState(err), "无法确认导航目标，已暂停", "")
				}
				curScreen = fresh
				if state, _ := detectCaptureObstruction(fresh, expectedPkg); state != "" {
					return fail("need_user", state, "刷新后页面被遮挡，已暂停", "")
				}
				if reached, _ := verifyTargetPageReached(curScreen, expectedPkg, req.PageKey, activeAnchors, navigated); reached {
					alreadyReached = true
					break
				}
				nodes = parseTreeNodes(screenTreeText(fresh))
				node, ok, amb = locateSkillTarget(nodes, *st.Target)
			}
			if alreadyReached {
				break
			}
			if amb || !ok {
				reason := "target_unverified"
				kind := "not_found"
				if amb {
					reason = "ambiguous_target"
					kind = "ambiguous"
				}
				if !activeSkill.Borrowed {
					a.callSkillReport(runCtx, caller, ttl, *activeSkill, req.RootRunID, reason, stepIdx, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				}
				targetDesc := st.Target.Role
				if st.Target.NavSlot != "" {
					targetDesc += "/" + st.Target.NavSlot
				}
				return fail("need_user", "target_unverified", fmt.Sprintf("无法唯一定位导航控件（第%d步 %s %s），已停止不盲点", stepIdx+1, targetDesc, kind), "")
			}
			if isPasswordLikeNode(node) {
				return fail("need_user", "protected", "命中敏感密码输入框，立即停止", "")
			}
			rpcCalls++
			clickParams := attachSkillMeta(map[string]any{
				"node_id":     node.ID,
				"return_tree": true,
				"max_nodes":   agentActionMaxNodes,
			}, activeSkill, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey)
			craw, cerr := callScreenRPC(runCtx, "click", clickParams, phoneBudgetFor("click"))
			if cerr != nil {
				if pe, ok := cerr.(*phoneError); !ok || pe.Outcome != outcomeNotSent {
					anyUnknown = true
					return fail("unverified", "target_unverified", "导航点击送达状态未知，已停止不再重试", "")
				}
				state := mapRPCErrorToCaptureState(cerr)
				return fail("need_user", state, cerr.Error(), "")
			}
			cm, receiptErr := agentReceipt(craw, nil)
			if receiptErr != nil {
				anyUnknown = true
				return fail("unverified", "target_unverified", "导航点击送达状态未知，已停止不再重试", "")
			}
			if ec := optString(cm, "error_code"); ec != "" {
				return fail("need_user", mapErrorCodeToCaptureState(ec), firstNonEmpty(optString(cm, "error"), ec), "")
			}
			stepOut := optString(cm, "outcome")
			if stepOut == outcomeSent {
				anySent = true
				navigated = true
			}
			if fn, ok := asInt64(cm["frame_nanos"]); ok && fn > minFrameNanos {
				minFrameNanos = fn
			}
			curScreen = refetchFn(extractScreenFromRPC(cm))
			stepsTaken++
			skillSteps++
			trace = append(trace, map[string]any{"step": stepsTaken, "action": "skill_" + st.Op, "outcome": stepOut})
			// 每步导航后若已确认到达目标页，直接进入终点核验与取图（兼容模板尾部多余步骤）
			if okReached, _ := verifyTargetPageReached(curScreen, expectedPkg, req.PageKey, activeAnchors, navigated); okReached {
				alreadyReached = true
				break
			}
		}
	}

	// 5. 终点核验：若仍在加载，仅允许一次有界等待和复查
	if isScreenStillLoading(curScreen) {
		rpcCalls++
		fresh, err := waitSkillLoading(runCtx, callScreenRPC, curScreen, 800, attachSkillMeta(nil, activeSkill, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey), timings)
		if err != nil {
			return fail("need_user", mapRPCErrorToCaptureState(err), "无法确认加载后的页面，已停止取图", "")
		}
		curScreen = fresh
		if isScreenStillLoading(curScreen) {
			return fail("unverified", "target_unverified", "目标页仍在加载，未传图", "")
		}
	}
	if obState, obDetail := detectCaptureObstruction(curScreen, expectedPkg); obState != "" {
		return fail("need_user", obState, fmt.Sprintf("目标页被遮挡或受保护（%s），拒绝传图", obDetail), "")
	}
	if reached, why := verifyTargetPageReached(curScreen, expectedPkg, req.PageKey, activeAnchors, navigated); !reached {
		return fail("need_user", "target_unverified", fmt.Sprintf("未能证实到达目标页（%s），拒绝传图", why), "")
	}

	// 6. 拍摄单张最新当前帧（关闭网格，max_width<=1080，透传 after_frame_nanos 与 _skill_meta 核验授权代次）
	if a.isPaused() || a.callerRevoked(caller) {
		return fail("error", "revoked", "取图前访问已暂停或撤销", "revoked")
	}
	shotParams := attachSkillMeta(map[string]any{
		"grid":          false,
		"max_width":     skillCaptureMaxWidth,
		"require_fresh": true,
	}, activeSkill, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey)
	if navigated && minFrameNanos > 0 {
		shotParams["after_frame_nanos"] = minFrameNanos
	}
	rpcCalls++
	sraw, serr := callScreenRPC(runCtx, "screenshot", shotParams, 8000)
	if serr != nil {
		st := mapRPCErrorToCaptureState(serr)
		return fail("need_user", st, serr.Error(), "")
	}
	imgBlock, imgMeta, capState, capErr := verifyCapturedFrame(sraw, minFrameNanos, navigated)
	if capState != "captured" || imgBlock == nil {
		return fail("need_user", capState, firstNonEmpty(capErr, "截图核验未通过"), "")
	}

	// 7. 取图后再次复核撤销/暂停与授权代次（防止取图途中被撤权或切换窗口）
	if a.isPaused() || a.callerRevoked(caller) {
		return fail("error", "revoked", "取图后检测到访问已暂停或撤销，已丢弃图像", "revoked")
	}
	rpcCalls++
	postLookup := a.callSkillLookup(runCtx, caller, ttl, expectedPkg, req.DisplayMode, req.Intent, req.PageKey)
	if !postLookup.Available || postLookup.DenyReason != "" || !capturePageAllowed(postLookup, req.PageKey) ||
		postLookup.GrantEpoch != lookup.GrantEpoch || postLookup.GlobalEpoch != lookup.GlobalEpoch {
		return fail("need_user", "revoked", "取图途中授权已变更或被撤销，已丢弃图像", "")
	}
	if activeSkill != nil {
		// 若借用或自有技能已被停用/升级/删除，立即丢弃图像
		stillValid := false
		for _, s := range postLookup.Skills {
			if s.SkillID == activeSkill.SkillID && s.Revision == activeSkill.Revision && s.State == "enabled" {
				stillValid = true
				break
			}
		}
		if !stillValid {
			return fail("need_user", "revoked", "取图途中技能已停用、升级或删除，已丢弃图像", "")
		}
	}

	// 8. 上报成功结果（借用模板不改来源方计分，由 Android 侧按 borrowed/share_id 隔离）
	if activeSkill != nil {
		a.callSkillReport(runCtx, caller, ttl, *activeSkill, req.RootRunID, "success", -1, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
	}

	// 9. 先完成取图与校验，再按成功分支处理 close_app
	if closeOnDone && openedPkg != "" {
		cctx, ccancel := context.WithTimeout(context.Background(), 5*time.Second)
		_, _ = a.callPhoneRPCBudget(cctx, "close_app", map[string]any{"app": openedPkg}, caller, ttl, 5000)
		ccancel()
	}

	hitLabel := "direct_capture"
	if activeSkill != nil {
		if activeSkill.Borrowed {
			hitLabel = "borrowed_skill_capture"
		} else {
			hitLabel = "skill_capture"
		}
	}
	skillState := "direct_capture"
	skillID := ""
	if activeSkill != nil {
		skillState = "enabled"
		skillID = activeSkill.SkillID
	}
	out := outcomeOK
	if anySent {
		out = outcomeSent
	}
	res := map[string]any{
		"outcome":      out,
		"status":       "done",
		"skill_intent": skillIntentNavCapture,
		"capture": map[string]any{
			"page_key":         req.PageKey,
			"state":            "captured",
			"coverage":         skillCaptureCoverageVP,
			"content_verified": false,
		},
		"screenshot":       imgMeta,
		"summary":          fmt.Sprintf("已返回 %s 当前屏幕截图，页面内容待调用端核对。", req.PageKey),
		"steps_taken":      stepsTaken,
		"calls":            stepsTaken,
		"llm_calls":        0,
		"duration_ms":      nowMs(),
		"model":            cfg.Model,
		"package":          expectedPkg,
		"trace":            trace,
		"execution_timing": timings,
		"skill_metrics": skillRunMetrics{
			SkillHit:   hitLabel,
			SkillState: skillState,
			SkillID:    skillID,
			SkillSteps: skillSteps,
			LLMCalls:   0,
			LLMWaitMs:  0,
			RPCCalls:   rpcCalls,
			DurationMs: nowMs(),
			Verified:   true,
		},
	}
	return imageResult(id, imgBlock, marshalResult(res))
}

func pickEnabledSkillForAppLaunch(lookup skillLookupResp, pkg string, req *skillRequest) *skillRecord {
	if !lookup.AutoReplay || !lookup.ReplayEnabled {
		return nil
	}
	for i := range lookup.Skills {
		s := lookup.Skills[i]
		if s.State != "enabled" || !skillIntentCompatible(s.Intent, req.Intent) || s.DisplayMode != req.DisplayMode {
			continue
		}
		if pkg != "" && !strings.EqualFold(s.AppPackage, pkg) {
			continue
		}
		if req.PageKey != "" && s.PageKey != "" && s.PageKey != req.PageKey {
			continue
		}
		if lookup.AppVersion != "" && s.AppVersion != "" && s.AppVersion != lookup.AppVersion {
			continue
		}
		if len(s.Template.Steps) == 0 || (len(s.Template.Steps) == 1 && s.Template.Steps[0].Op == "capture_current_view") {
			// 纯“当前页截图”模板没有导航步骤，不能在非目标页当成全流程技能
			continue
		}
		if validateSkillTemplate(s.Template) != nil {
			continue
		}
		cp := s
		return &cp
	}
	return nil
}

func mapSkillDenyToCaptureState(reason string) string {
	switch reason {
	case "revoked", "paused", "epoch_mismatch", "client_revoked", "share_revoked":
		return "revoked"
	case "protected", "protected_app", "protected_ui", "sensitive_app":
		return "protected"
	case "display_mismatch":
		return "display_mismatch"
	default:
		return "denied"
	}
}

func mapProbeErrorToCaptureState(code string) string {
	switch code {
	case "protected_ui", "protected_app", "blocked_app":
		return "protected"
	case "paused", "revoked":
		return "revoked"
	case "virtual_display_not_active", "virtual_display_unavailable", "display_mismatch":
		return "display_mismatch"
	case "permission", "insufficient_scope", "denied":
		return "denied"
	case "bridge_timeout", "action_timeout":
		return "timeout"
	default:
		return "target_unverified"
	}
}

func mapErrorCodeToCaptureState(code string) string {
	switch code {
	case "protected_ui", "protected_app", "blocked_app":
		return "protected"
	case "paused", "revoked", "epoch_mismatch", "skill_revoked":
		return "revoked"
	case "denied", "permission", "insufficient_scope":
		return "denied"
	case "virtual_display_not_active", "virtual_display_unavailable", "display_mismatch":
		return "display_mismatch"
	case "screenshot_timeout", "action_timeout", "bridge_timeout":
		return "timeout"
	default:
		return "capture_failed"
	}
}

func mapRPCErrorToCaptureState(err error) string {
	if pe, ok := err.(*phoneError); ok {
		return mapErrorCodeToCaptureState(pe.Code)
	}
	return "capture_failed"
}

// runReadonlySkillReplay 执行已启用的 search_list 或 open_readonly_page 技能模板。
// - 全部约束满足时直接返回本次读取的真实结果（0 次模型调用）；
// - 若有额外筛选/排序约束或中途结构/锚点变化，最多安全回退到原模型循环 1 次；
// - 若送达未知（unknown）或命中风险/撤权，立即停止绝不回退重试。
func (a *App) runReadonlySkillReplay(
	runCtx context.Context,
	id any,
	caller rpcCaller,
	ttl int64,
	req *skillRequest,
	lookup skillLookupResp,
	rec skillRecord,
	curScreen map[string]any,
	openedPkg string,
	cfg localAgentConfig,
	started time.Time,
	closeOnDone bool,
	timings *agentTimings,
	callScreenRPC skillRPCCallFn,
	refetchFn func(map[string]any) map[string]any,
) skillReplayOutcome {
	res := skillReplayOutcome{
		LastScreen: curScreen,
		OpenedPkg:  openedPkg,
	}
	nowMs := func() int64 { return a.now().Sub(started).Milliseconds() }
	var trace []map[string]any
	var completedNotes []string
	beforeSearchTree := ""
	submittedQuery := false

	buildFallback := func(reason, remaining string) skillReplayOutcome {
		res.FallbackToAgent = true
		res.FallbackReason = reason
		res.CompletedNotes = completedNotes
		res.RemainingHint = remaining
		return res
	}
	buildStop := func(status, summary, errCode string, items []any, extra map[string]any) skillReplayOutcome {
		if closeOnDone && res.OpenedPkg != "" && status == "done" {
			cctx, ccancel := context.WithTimeout(context.Background(), 5*time.Second)
			_, _ = a.callPhoneRPCBudget(cctx, "close_app", map[string]any{"app": res.OpenedPkg}, caller, ttl, 5000)
			ccancel()
		}
		out := outcomeOK
		if res.AnyUnknown {
			out = outcomeUnknown
		} else if errCode != "" && !res.AnySent {
			out = outcomeNotSent
		} else if res.AnySent {
			out = outcomeSent
		}
		body := map[string]any{
			"outcome":          out,
			"status":           status,
			"summary":          summary,
			"steps_taken":      res.StepsTaken,
			"calls":            res.StepsTaken,
			"llm_calls":        0,
			"duration_ms":      nowMs(),
			"model":            cfg.Model,
			"trace":            trace,
			"execution_timing": timings,
			"skill_metrics": skillRunMetrics{
				SkillHit:   "skill_replay",
				SkillSteps: res.SkillSteps,
				LLMCalls:   0,
				LLMWaitMs:  0,
				RPCCalls:   res.RPCCalls,
				DurationMs: nowMs(),
				Verified:   status == "done",
			},
		}
		if res.OpenedPkg != "" {
			body["package"] = res.OpenedPkg
		}
		if len(items) > 0 {
			body["items"] = items
		}
		if errCode != "" {
			body["error_code"] = errCode
		}
		for k, v := range extra {
			body[k] = v
		}
		res.Handled = true
		res.Response = agentToolResult(id, body)
		return res
	}

	steps := rec.Template.Steps
	startIdx := 0
	// 若本就处于目标只读页，跳过全部前置导航步骤
	if req.Intent == skillIntentOpenPage {
		if reached, _ := verifyTargetPageReached(res.LastScreen, rec.AppPackage, req.PageKey, rec.Template.Anchors, false); reached {
			startIdx = len(steps)
		}
	}
	// 支持“已在中间页”接续：若第 0 步未命中但后续步骤在当前页唯一命中，则从该步骤继续
	if startIdx < len(steps) {
		nodes := parseTreeNodes(screenTreeText(res.LastScreen))
		for idx := 0; idx < len(steps); idx++ {
			if steps[idx].Target == nil {
				continue
			}
			if _, ok, amb := locateSkillTarget(nodes, *steps[idx].Target); ok && !amb {
				startIdx = idx
				break
			}
		}
	}

	for i := startIdx; i < len(steps); i++ {
		st := steps[i]
		if a.isPaused() || a.callerRevoked(caller) {
			return buildStop("error", "执行途中访问已暂停或撤销，已中止技能复用", "revoked", nil, nil)
		}
		if runCtx.Err() != nil {
			return buildStop("timeout", "技能复用超时，已停止", "", nil, nil)
		}
		// 遮挡/受保护窗口检查
		if obState, obDetail := detectCaptureObstruction(res.LastScreen, rec.AppPackage); obState != "" {
			if obState == "protected" {
				a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "risk_blocked", i, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				return buildStop("blocked_high_risk", "检测到敏感或受保护窗口（"+obDetail+"），已停止并隔离技能", "protected_app", nil, nil)
			}
			a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "ambiguous_target", i, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
			return buildFallback("obstructed_"+obDetail, "当前页面出现弹窗或窗口变化，请基于最新页面继续处理")
		}

		switch st.Op {
		case "open_search", "tap_nav":
			if st.Target == nil {
				return buildFallback("missing_target", "模板步骤缺少目标定义")
			}
			nodes := parseTreeNodes(screenTreeText(res.LastScreen))
			node, found, amb := locateSkillTarget(nodes, *st.Target)
			if !found && !amb {
				meta := attachSkillMeta(nil, &rec, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey)
				res.RPCCalls++
				fresh, err := waitSkillLoading(runCtx, callScreenRPC, res.LastScreen, 600, meta, timings)
				if err != nil {
					return a.handleSkillStepError(runCtx, caller, ttl, rec, req, lookup, i, nowMs(), err, buildStop, buildFallback)
				}
				res.LastScreen = fresh
				if state, _ := detectCaptureObstruction(fresh, rec.AppPackage); state != "" {
					return buildStop("need_user", "刷新后页面被遮挡，已暂停", state, nil, nil)
				}
				nodes = parseTreeNodes(screenTreeText(fresh))
				node, found, amb = locateSkillTarget(nodes, *st.Target)
			}
			if amb || !found {
				code := "fallback"
				if amb {
					code = "ambiguous_target"
				}
				a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, code, i, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				return buildFallback(code, "页面结构变化或存在多个候选控件，已安全回退给原流程")
			}
			if isPasswordLikeNode(node) {
				a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "risk_blocked", i, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				return buildStop("blocked_high_risk", "检测到密码框，已立即停止并隔离技能", "ime_password", nil, nil)
			}
			clickOut, cm, cerr := a.execSkillActionWithRetry(runCtx, callScreenRPC, "click", attachSkillMeta(map[string]any{
				"node_id":     node.ID,
				"return_tree": true,
				"max_nodes":   agentActionMaxNodes,
			}, &rec, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey), &res.RPCCalls, res.LastScreen, st.Target)
			if cerr != nil {
				return a.handleSkillStepError(runCtx, caller, ttl, rec, req, lookup, i, nowMs(), cerr, buildStop, buildFallback)
			}
			if clickOut == outcomeUnknown {
				res.AnyUnknown = true
				return buildStop("unverified", "点击送达状态未知，已停止操作避免重复触发", "", nil, nil)
			}
			if clickOut == outcomeSent {
				res.AnySent = true
			}
			if sc := extractScreenFromRPC(cm); sc != nil {
				res.LastScreen = refetchFn(sc)
			}
			res.StepsTaken++
			res.SkillSteps++
			completedNotes = append(completedNotes, "已完成 "+st.Op)
			trace = append(trace, map[string]any{"step": res.StepsTaken, "action": "skill_" + st.Op, "outcome": clickOut})

		case "fill_search":
			if st.Target == nil || req.Keyword == "" {
				return buildFallback("missing_keyword", "缺少搜索关键词或目标输入框")
			}
			nodes := parseTreeNodes(screenTreeText(res.LastScreen))
			node, found, amb := locateSkillTarget(nodes, *st.Target)
			if amb || !found {
				code := "fallback"
				if amb {
					code = "ambiguous_target"
				}
				a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, code, i, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				return buildFallback(code, "未唯一定位到搜索输入框，已安全回退")
			}
			if isPasswordLikeNode(node) {
				a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "risk_blocked", i, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				return buildStop("blocked_high_risk", "目标输入框疑似密码框，已中止并隔离技能", "ime_password", nil, nil)
			}
			if hasUnrelatedNonEmptyDraft(node, req.Keyword) {
				return buildStop("need_user", "检测到搜索框内存在未提交的非空草稿，为避免覆盖用户内容已暂停", "", nil, nil)
			}
			beforeSearchTree = screenTreeText(res.LastScreen)
			// 判断紧接其后是否有 submit_search 步骤；若无则尝试输入法提交，有则仅输入或按 submit_sent 核验
			willSubmitNow := true
			typeParams := attachSkillMeta(map[string]any{
				"node_id":     node.ID,
				"text":        req.Keyword,
				"append":      false,
				"submit":      willSubmitNow,
				"return_tree": true,
				"max_nodes":   agentActionMaxNodes,
			}, &rec, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey)
			typeOut, tm, terr := a.execSkillActionWithRetry(runCtx, callScreenRPC, "type", typeParams, &res.RPCCalls, res.LastScreen, st.Target)
			if terr != nil {
				return a.handleSkillStepError(runCtx, caller, ttl, rec, req, lookup, i, nowMs(), terr, buildStop, buildFallback)
			}
			if typeOut == outcomeUnknown {
				res.AnyUnknown = true
				// 最多一次无副作用读状态，绝不回退模型重提交
				res.RPCCalls++
				_, _ = callScreenRPC(runCtx, "get_tree", map[string]any{"only_interactive": false, "max_nodes": agentFullTreeMaxNodes}, phoneBudgetFor("get_tree"))
				return buildStop("unverified", "搜索输入/提交送达状态未知，已停止不再重试", "", nil, nil)
			}
			if typeOut == outcomeSent {
				res.AnySent = true
			}
			if sc := extractScreenFromRPC(tm); sc != nil {
				res.LastScreen = refetchFn(sc)
			}
			res.StepsTaken++
			res.SkillSteps++
			trace = append(trace, map[string]any{"step": res.StepsTaken, "action": "skill_fill_search", "outcome": typeOut})

			// 校验提交结果：只有明确 submit_sent==true 才视为已提交；submit_sent==false 时交由下一步 submit_search 补点一次
			if submitSent, hasSub := tm["submit_sent"].(bool); hasSub && submitSent {
				submittedQuery = true
				completedNotes = append(completedNotes, "已输入并提交本次搜索词")
			} else if !hasSub {
				// submit_sent 未返回（状态未知）：检查是否仍在同一输入页，绝不盲目重复提交
				if winChanged, _ := tm["window_changed"].(bool); winChanged {
					submittedQuery = true
					completedNotes = append(completedNotes, "已输入并进入搜索结果")
				} else {
					res.AnyUnknown = true
					return buildStop("unverified", "输入法提交送达状态未知，禁止自动补点搜索按钮", "", nil, nil)
				}
			} else {
				// submit_sent == false：确认当前输入框文本确实匹配本次关键词，允许下一步唯一搜索按钮补点一次
				if !verifySearchFieldValueMatches(res.LastScreen, req.Keyword) {
					return buildFallback("field_value_mismatch", "输入框内容未确认与本次关键词一致，已安全回退")
				}
				completedNotes = append(completedNotes, "已填入本次搜索词，待点击搜索按钮")
			}

		case "submit_search":
			if submittedQuery {
				continue
			}
			// 仅当输入法明确未提交且当前仍处于搜索输入页（输入框文本匹配本次关键词）时才补点唯一搜索按钮一次
			if !verifySearchFieldValueMatches(res.LastScreen, req.Keyword) {
				return buildStop("unverified", "无法确认搜索框仍持有本次关键词，禁止盲点提交按钮", "", nil, nil)
			}
			if st.Target == nil {
				return buildFallback("missing_submit_target", "缺少提交按钮目标定义")
			}
			nodes := parseTreeNodes(screenTreeText(res.LastScreen))
			node, found, amb := locateSkillTarget(nodes, *st.Target)
			if amb || !found {
				code := "fallback"
				if amb {
					code = "ambiguous_target"
				}
				a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, code, i, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				return buildFallback(code, "未唯一定位搜索提交按钮，已安全回退")
			}
			clickOut, cm, cerr := a.execSkillActionWithRetry(runCtx, callScreenRPC, "click", attachSkillMeta(map[string]any{
				"node_id":     node.ID,
				"return_tree": true,
				"max_nodes":   agentActionMaxNodes,
			}, &rec, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey), &res.RPCCalls, res.LastScreen, st.Target)
			if cerr != nil {
				return a.handleSkillStepError(runCtx, caller, ttl, rec, req, lookup, i, nowMs(), cerr, buildStop, buildFallback)
			}
			if clickOut == outcomeUnknown {
				res.AnyUnknown = true
				return buildStop("unverified", "搜索提交按钮送达状态未知，已停止不再重试", "", nil, nil)
			}
			if clickOut == outcomeSent {
				res.AnySent = true
				submittedQuery = true
			}
			if sc := extractScreenFromRPC(cm); sc != nil {
				res.LastScreen = refetchFn(sc)
			}
			res.StepsTaken++
			res.SkillSteps++
			completedNotes = append(completedNotes, "已点击唯一搜索按钮提交")
			trace = append(trace, map[string]any{"step": res.StepsTaken, "action": "skill_submit_search", "outcome": clickOut})

		case "read_list":
			// 若用户目标含额外排序/筛选约束（如“评分最高且营业中”），绝不用默认列表冒充筛选结果，
			// 在搜索安全完成后立即把当前屏幕与剩余约束交回原模型循环！
			if req.HasExtraConstraints {
				return buildFallback("extra_constraints_pending",
					"已通过已验证搜索步骤到达当前搜索结果页，但用户还要求额外筛选/排序条件（如评分最高、营业中等）；请基于当前结果页完成筛选/排序后再读取列表，严禁直接返回未筛选的默认列表。")
			}
			if isScreenStillLoading(res.LastScreen) {
				res.RPCCalls++
				fresh, err := waitSkillLoading(runCtx, callScreenRPC, res.LastScreen, 700, attachSkillMeta(nil, &rec, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey), timings)
				if err != nil {
					return buildStop("unverified", "无法确认加载后的搜索结果，已停止", "", nil, nil)
				}
				res.LastScreen = fresh
				if state, _ := detectCaptureObstruction(fresh, rec.AppPackage); state != "" || a.isPaused() || a.callerRevoked(caller) || runCtx.Err() != nil {
					return buildStop("need_user", "等待期间页面或访问状态变化，已停止", "", nil, nil)
				}
				if isScreenStillLoading(res.LastScreen) {
					return buildStop("unverified", "页面持续加载中，未误报完成也未重复提交", "", nil, nil)
				}
			}
			if isExplicitEmptySearchResults(res.LastScreen) {
				a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "success", -1, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
				return buildStop("done", fmt.Sprintf("已完成搜索「%s」，页面明确显示无匹配结果。", req.Keyword), "", nil, map[string]any{
					"empty_results": true,
				})
			}
			if resultsAppearStaleOrUnrelated(beforeSearchTree, screenTreeText(res.LastScreen), req.Keyword) {
				return buildStop("unverified", "当前列表疑似仍为上一查询结果或尚未刷新，已停止未返回旧数据", "", nil, nil)
			}
			limit := req.Limit
			if limit < skillMinListLimit || limit > skillMaxListLimit {
				limit = 5
			}
			res.RPCCalls++
			lraw, lerr := callScreenRPC(runCtx, "read_list", attachSkillMeta(map[string]any{
				"max_items":   limit,
				"max_scrolls": 3,
			}, &rec, lookup.GrantEpoch, lookup.GlobalEpoch, req.DisplayMode, req.PageKey), phoneBudgetFor("read_list"))
			if lerr != nil {
				return a.handleSkillStepError(runCtx, caller, ttl, rec, req, lookup, i, nowMs(), lerr, buildStop, buildFallback)
			}
			var lm map[string]any
			if json.Unmarshal(lraw, &lm) != nil || lm == nil {
				return buildFallback("read_list_bad_response", "read_list 返回无法解析")
			}
			if ec, _ := lm["error_code"].(string); ec != "" {
				if ec == "revoked" || ec == "paused" || ec == "epoch_mismatch" || ec == "skill_revoked" {
					return buildStop("error", "读取列表时权限已撤销或暂停", ec, nil, nil)
				}
				return buildFallback("read_list_"+ec, "读取列表受阻（"+ec+"），转交原流程处理")
			}
			rawItems, _ := lm["items"].([]any)
			if len(rawItems) > limit {
				rawItems = rawItems[:limit]
			}
			res.CollectedItems = rawItems
			reachedEnd, _ := lm["reached_end"].(bool)
			truncated, _ := lm["truncated"].(bool)
			res.StepsTaken++
			res.SkillSteps++
			trace = append(trace, map[string]any{"step": res.StepsTaken, "action": "skill_read_list", "collected": len(rawItems), "reached_end": reachedEnd, "truncated": truncated})

			if len(rawItems) == 0 {
				if isExplicitEmptySearchResults(res.LastScreen) {
					a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "success", -1, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
					return buildStop("done", fmt.Sprintf("已完成搜索「%s」，明确无结果。", req.Keyword), "", nil, map[string]any{"empty_results": true})
				}
				return buildStop("partial", fmt.Sprintf("搜索「%s」后未读取到列表条目（页面可能截断或不可读）。", req.Keyword), "", nil, map[string]any{
					"incomplete_reason": "list_unreadable_or_truncated",
				})
			}
			if truncated && len(rawItems) < limit {
				return buildStop("partial", fmt.Sprintf("已读取「%s」的前 %d 条结果，但页面树截断未能读满 %d 条。", req.Keyword, len(rawItems), limit), "", rawItems, map[string]any{
					"incomplete_reason": "list_truncated",
					"list_truncated":    true,
				})
			}
			if len(rawItems) < limit && !reachedEnd {
				return buildStop("partial", fmt.Sprintf("已读取「%s」的 %d 条结果（未确认到达列表末尾，少于请求的 %d 条）。", req.Keyword, len(rawItems), limit), "", rawItems, map[string]any{
					"incomplete_reason": "list_incomplete",
				})
			}
			a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "success", -1, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
			extra := map[string]any{}
			if len(rawItems) < limit && reachedEnd {
				extra["reached_end"] = true
			}
			return buildStop("done", fmt.Sprintf("已按本次关键词「%s」完成搜索并读取 %d 条当前结果。", req.Keyword, len(rawItems)), "", rawItems, extra)
		}
	}

	// open_readonly_page 终点核验
	if req.Intent == skillIntentOpenPage {
		if reached, why := verifyTargetPageReached(res.LastScreen, rec.AppPackage, req.PageKey, rec.Template.Anchors, res.AnySent); !reached {
			a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "target_unverified", len(steps)-1, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
			return buildFallback("target_unverified_"+why, "未确认到达目标只读页，转交原流程继续")
		}
		a.callSkillReport(runCtx, caller, ttl, rec, req.RootRunID, "success", -1, nowMs(), 0, lookup.GrantEpoch, lookup.GlobalEpoch)
		// 自然语言查单/查收件箱任务：技能负责 0-LLM 导航到达目标页，随后交由 phone_agent 在当前目标页直接读取订单/物流内容
		if !req.Explicit {
			res.NavigatedBySkill = true
			res.SkillID = rec.SkillID
			res.CompletedNotes = append(res.CompletedNotes, fmt.Sprintf("已由启用技能 0 次模型调用直达目标页 %s", req.PageKey))
			res.RemainingHint = fmt.Sprintf("已通过已启用技能直达目标页（%s），请直接读取当前页目标信息并在确认后输出 done，不要重复导航。", req.PageKey)
			return res
		}
		return buildStop("done", fmt.Sprintf("已到达并核验只读页面 %s。", req.PageKey), "", nil, map[string]any{
			"skill_intent": skillIntentOpenPage,
			"page_key":     req.PageKey,
		})
	}

	if req.HasExtraConstraints {
		return buildFallback("extra_constraints_pending", "已完成前置导航/搜索，请继续完成额外筛选或排序要求")
	}
	return buildFallback("incomplete_template", "模板步骤未覆盖完整目标，转交原流程")
}

// execSkillActionWithRetry 执行单步手机动作；仅在明确返回 outcome="not_sent" 且非权限/保护拒绝时重试最多 1 次。
func (a *App) execSkillActionWithRetry(
	ctx context.Context,
	callScreenRPC skillRPCCallFn,
	action string,
	params map[string]any,
	rpcCalls *int,
	before map[string]any,
	target *skillTarget,
) (string, map[string]any, error) {
	for attempt := 0; attempt < 2; attempt++ {
		*rpcCalls++
		raw, err := callScreenRPC(ctx, action, params, phoneBudgetFor(action))
		m, receiptErr := agentReceipt(raw, err)
		if receiptErr != nil {
			pe := receiptErr
			if pe.Outcome == outcomeUnknown {
				return outcomeUnknown, nil, nil
			}
			if attempt == 0 && pe.Code == "busy" && ctx.Err() == nil && !a.isPaused() {
				continue
			}
			return outcomeNotSent, nil, pe
		}
		out := optString(m, "outcome")
		code := optString(m, "error_code")
		if code == "" {
			return out, m, nil
		}
		if out == outcomeNotSent && attempt == 0 && ctx.Err() == nil && !a.isPaused() {
			if code == "busy" {
				continue
			}
			fresh := extractScreenFromRPC(m)
			truncated, _ := screenNeedsFullRefetch(fresh)
			if code == "stale_node" && action == "click" && target != nil && !truncated && screenFingerprint(fresh) == screenFingerprint(before) && screenPackage(before) != "" {
				if state, _ := detectCaptureObstruction(fresh, screenPackage(before)); state == "" {
					if node, ok, amb := locateSkillTarget(parseTreeNodes(screenTreeText(fresh)), *target); ok && !amb && !isPasswordLikeNode(node) {
						params["node_id"] = node.ID
						continue
					}
				}
			}
		}
		return out, m, &phoneError{out, code, firstNonEmpty(optString(m, "error"), code)}
	}
	return outcomeNotSent, nil, &phoneError{Outcome: outcomeNotSent, Code: "action_failed", Msg: "skill step failed after retry"}
}

func (a *App) handleSkillStepError(
	ctx context.Context,
	caller rpcCaller,
	ttl int64,
	rec skillRecord,
	req *skillRequest,
	lookup skillLookupResp,
	stepIdx int,
	durationMs int64,
	err error,
	buildStop func(status, summary, errCode string, items []any, extra map[string]any) skillReplayOutcome,
	buildFallback func(reason, remaining string) skillReplayOutcome,
) skillReplayOutcome {
	pe, ok := err.(*phoneError)
	if !ok {
		return buildFallback("rpc_error", "执行技能步骤遇错，转交原流程")
	}
	switch pe.Code {
	case "paused", "revoked", "epoch_mismatch", "skill_revoked", "permission", "insufficient_scope", "denied":
		// 权限拒绝/暂停/撤销不计入技能质量，立即停止
		return buildStop("error", "权限变更、暂停或访问被拒，已立即停止复用", pe.Code, nil, nil)
	case "protected_app", "protected_ui", "blocked_app", "ime_password":
		a.callSkillReport(ctx, caller, ttl, rec, req.RootRunID, "risk_blocked", stepIdx, durationMs, 0, lookup.GrantEpoch, lookup.GlobalEpoch)
		return buildStop("blocked_high_risk", "触发敏感/保护窗口拦截，已停止并隔离技能", pe.Code, nil, nil)
	case "manual_takeover":
		return buildStop("need_user", "机主已接管当前屏幕，停止自动复用", pe.Code, nil, nil)
	}
	if pe.Outcome == outcomeUnknown {
		return buildStop("unverified", "步骤送达状态未知，已停止不再重试", "", nil, nil)
	}
	a.callSkillReport(ctx, caller, ttl, rec, req.RootRunID, "fallback", stepIdx, durationMs, 0, lookup.GrantEpoch, lookup.GlobalEpoch)
	return buildFallback(pe.Code, "技能步骤未成功，已安全回退原流程")
}
