package main

import (
	"strings"
)

type skillMatchResult struct {
	Selected       *skillRecord // 可直接复用的唯一启用技能
	ShadowCand     *skillRecord // 影子验证候选（不主动执行）
	VersionChanged bool
	MismatchReason string
	StaleSkill     *skillRecord // 版本或结构失配需标记暂停的旧技能
}

// selectSkillCandidate 按硬条件过滤（授权、应用、屏幕、版本、语言、意图、页面键、当前页面唯一锚点），
// 仅在存在唯一明确胜者时允许执行，绝不以历史成功率覆盖缺失锚点或授权失败。
func selectSkillCandidate(lookup skillLookupResp, screen map[string]any, req *skillRequest) skillMatchResult {
	var res skillMatchResult
	if req == nil || !lookup.Available {
		return res
	}
	curPkg := screenPackage(screen)
	effectivePkg := firstNonEmpty(lookup.AppPackage, curPkg)
	nodes := parseTreeNodes(screenTreeText(screen))

	// 1. 先检查候选列表（用于影子验证，仅在允许学习时挂载）
	if lookup.AutoLearn && lookup.LearnEnabled {
		for i := range lookup.Candidates {
			cand := lookup.Candidates[i]
			if !skillMetadataMatches(cand, effectivePkg, req, lookup.AppVersion, lookup.Locale) {
				continue
			}
			if validateSkillTemplate(cand.Template) != nil {
				continue
			}
			c := cand
			res.ShadowCand = &c
			break
		}
	}

	// 2. 自动复用总开关或应用复用授权关闭时，绝不返回可执行技能
	if !lookup.AutoReplay || !lookup.ReplayEnabled {
		return res
	}

	type winner struct {
		rec   skillRecord
		score int
	}
	var winners []winner
	for i := range lookup.Skills {
		rec := lookup.Skills[i]
		if rec.State != "enabled" {
			continue
		}
		if err := validateSkillTemplate(rec.Template); err != nil {
			continue
		}
		if effectivePkg != "" && !strings.EqualFold(rec.AppPackage, effectivePkg) {
			continue
		}
		if rec.DisplayMode != req.DisplayMode || !skillIntentCompatible(rec.Intent, req.Intent) {
			continue
		}
		if req.PageKey != "" && rec.PageKey != "" && rec.PageKey != req.PageKey {
			continue
		}
		if lookup.Locale != "" && rec.Locale != "" && !strings.EqualFold(rec.Locale, lookup.Locale) {
			continue
		}
		// 版本变化检测：暂停旧版本，走原流程生成新候选
		if lookup.AppVersion != "" && rec.AppVersion != "" && rec.AppVersion != lookup.AppVersion {
			r := rec
			res.VersionChanged = true
			res.StaleSkill = &r
			res.MismatchReason = "version_changed"
			continue
		}
		// 检查第一步前置目标在当前屏幕是否可唯一定位（若当前已在目标页可跳过第一步检查）
		score, ok, amb, reason := scoreTemplateAgainstScreen(rec.Template, nodes, screen, effectivePkg, req)
		if !ok {
			if reason != "" {
				r := rec
				res.StaleSkill = &r
				if amb {
					res.MismatchReason = "ambiguous_target"
				} else {
					res.MismatchReason = reason
				}
			}
			continue
		}
		winners = append(winners, winner{rec: rec, score: score})
	}

	if len(winners) == 1 {
		r := winners[0].rec
		res.Selected = &r
		return res
	}
	if len(winners) > 1 {
		bestIdx := 0
		secondScore := -1
		for i := 1; i < len(winners); i++ {
			if winners[i].score > winners[bestIdx].score {
				secondScore = winners[bestIdx].score
				bestIdx = i
			} else if winners[i].score > secondScore {
				secondScore = winners[i].score
			}
		}
		if winners[bestIdx].score > secondScore {
			r := winners[bestIdx].rec
			res.Selected = &r
		} else {
			res.MismatchReason = "ambiguous_skill_match"
		}
	}
	return res
}

// skillIntentCompatible 允许 navigate_and_capture 复用同页面已验证的 open_readonly_page 导航路线
// （截图权限仍严格由机主 capture_allowed、目标页核验与帧新鲜度守卫单独校验）。
func skillIntentCompatible(recIntent, reqIntent string) bool {
	if recIntent == reqIntent {
		return true
	}
	return reqIntent == skillIntentNavCapture && recIntent == skillIntentOpenPage
}

func skillMetadataMatches(rec skillRecord, pkg string, req *skillRequest, appVersion, locale string) bool {
	if pkg != "" && !strings.EqualFold(rec.AppPackage, pkg) {
		return false
	}
	if rec.DisplayMode != req.DisplayMode || !skillIntentCompatible(rec.Intent, req.Intent) {
		return false
	}
	if req.PageKey != "" && rec.PageKey != "" && rec.PageKey != req.PageKey {
		return false
	}
	if appVersion != "" && rec.AppVersion != "" && rec.AppVersion != appVersion {
		return false
	}
	if locale != "" && rec.Locale != "" && !strings.EqualFold(rec.Locale, locale) {
		return false
	}
	return true
}

func scoreTemplateAgainstScreen(tpl skillTemplate, nodes []treeNode, screen map[string]any, pkg string, req *skillRequest) (score int, ok bool, ambiguous bool, reason string) {
	// 对于 navigate_and_capture / open_readonly_page，若当前已经在可验证目标页，直接允许命中（跳过导航步骤）
	if tpl.Intent == skillIntentNavCapture || tpl.Intent == skillIntentOpenPage {
		if reached, _ := verifyTargetPageReached(screen, pkg, req.PageKey, tpl.Anchors, false); reached {
			return 200, true, false, ""
		}
	}
	// 检查第一个需要定位目标的步骤；若已在中间页（如个人中心页），允许从后续唯一命中步骤接续
	for i, st := range tpl.Steps {
		if st.Target == nil {
			if st.Op == "capture_current_view" {
				// 仅当前页截图模板，但当前页未通过核验
				return 0, false, false, "target_unverified"
			}
			continue
		}
		_, found, amb := locateSkillTarget(nodes, *st.Target)
		if amb {
			return 0, false, true, "ambiguous_target"
		}
		if !found {
			// 允许“已在中间页”继续：检查后续步骤是否有唯一命中的入口（如 open_search->fill_search，或 tap_nav(mine)->tap_nav(orders)）
			for j := i + 1; j < len(tpl.Steps); j++ {
				next := tpl.Steps[j]
				if next.Target == nil {
					continue
				}
				if _, f2, a2 := locateSkillTarget(nodes, *next.Target); f2 && !a2 {
					return 90, true, false, ""
				}
			}
			return 0, false, false, "structure_mismatch"
		}
		s := 50
		if st.Target.ResID != "" {
			s += 100
		}
		if st.Target.NavSlot != "" {
			s += 80
		}
		if st.Target.ParentResID != "" {
			s += 30
		}
		s += len(st.Target.SiblingRoles) * 5
		return s, true, false, ""
	}
	return 0, false, false, "no_steps"
}
