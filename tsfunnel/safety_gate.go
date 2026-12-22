package main

import (
	"context"
	"encoding/json"
	"fmt"
	"maps"
	"regexp"
	"strings"
	"time"
)

var salesPaymentNoiseRe = regexp.MustCompile(`(?i)\d+(?:\.\d+)?\+?\s*万?\s*人(?:已)?(?:付款|支付)|付款人数|支付人数|已付款\s*\d+|月销|预付款|先用后付`)

type riskRule struct {
	category string
	keywords []string
}

// highRiskRules 覆盖支付/转账、不可逆删除、公开/群发类高风险按钮文案（均要求明确意图词，避免误伤商品销量“400+人付款”等普通文案）。
var highRiskRules = []riskRule{
	{
		category: "payment",
		keywords: []string{
			"立即付款", "去付款", "确认付款", "马上付款", "付款购买", "立即支付", "去支付", "确认支付",
			"转账", "立即转账", "确认转账",
			"免密支付", "确认扣款", "去结算", "提交订单", "立即购买", "支付订单",
			"pay now", "confirm payment", "transfer money", "place order", "checkout",
		},
	},
	{
		category: "delete",
		keywords: []string{
			"彻底删除", "永久删除", "确认删除", "删除聊天", "清空聊天记录",
			"清空购物车", "注销账号", "删除账号",
			"delete permanently", "confirm delete", "delete account", "erase all",
		},
	},
	{
		category: "send_message",
		keywords: []string{
			"发送消息", "确认发送", "立即发布", "发表动态", "群发",
			"send message", "post now", "publish",
		},
	},
}

func matchRiskKeywords(s string) (category, matched string, ok bool) {
	if s == "" {
		return "", "", false
	}
	lower := strings.ToLower(strings.TrimSpace(s))
	if lower == "" {
		return "", "", false
	}
	// 先剥离电商销量类无害文案（如“400+人付款”“1万+人付款”“付款人数”），避免点进商品详情被误拦
	cleaned := strings.TrimSpace(salesPaymentNoiseRe.ReplaceAllString(lower, " "))
	if cleaned == "" {
		return "", "", false
	}
	// 独立按钮文字恰好为“付款/支付”时拦截（兼容“付款，按钮”无障碍后缀）
	for _, seg := range strings.Split(cleaned, "|") {
		tok := stripButtonRoleSuffix(seg)
		if tok == "付款" || tok == "支付" {
			return "payment", tok, true
		}
	}
	for _, rule := range highRiskRules {
		for _, kw := range rule.keywords {
			if strings.Contains(cleaned, kw) {
				return rule.category, kw, true
			}
		}
	}
	return "", "", false
}

func inspectMapFieldsForRisk(m map[string]any, keys ...string) (category, matched string, ok bool) {
	if m == nil {
		return "", "", false
	}
	for _, k := range keys {
		switch v := m[k].(type) {
		case string:
			if c, kw, hit := matchRiskKeywords(v); hit {
				return c, kw, true
			}
		case map[string]any:
			if c, kw, hit := inspectMapFieldsForRisk(v, "text", "desc", "hint"); hit {
				return c, kw, true
			}
		}
	}
	return "", "", false
}

// detectHighRiskAction 检查写入型工具或批处理步骤是否命中高风险确认策略。
func detectHighRiskAction(tool string, args map[string]any, requireConfirm bool) (category, matched string, risky bool) {
	if requireConfirm {
		return "explicit", "require_confirmation", true
	}
	switch tool {
	case "phone_click":
		return inspectMapFieldsForRisk(args, "text", "desc", "hint")
	case "phone_type":
		if args != nil && args["submit"] == true {
			if c, kw, hit := inspectMapFieldsForRisk(args, "into"); hit {
				return c, kw, true
			}
			return inspectMapFieldsForRisk(args, "text")
		}
	case "phone_batch":
		steps, _ := args["steps"].([]any)
		for _, raw := range steps {
			step, _ := raw.(map[string]any)
			if step == nil {
				continue
			}
			act, _ := step["action"].(string)
			act = strings.TrimPrefix(strings.ToLower(strings.TrimSpace(act)), "phone_")
			checkMap := step
			if nested, ok := step["params"].(map[string]any); ok && nested != nil {
				merged := maps.Clone(nested)
				maps.Copy(merged, step)
				checkMap = merged
			}
			switch act {
			case "click":
				if c, kw, hit := inspectMapFieldsForRisk(checkMap, "text", "desc", "hint"); hit {
					return c, kw, true
				}
			case "type":
				if checkMap["submit"] == true {
					if c, kw, hit := inspectMapFieldsForRisk(checkMap, "into"); hit {
						return c, kw, true
					}
					if c, kw, hit := inspectMapFieldsForRisk(checkMap, "text"); hit {
						return c, kw, true
					}
				}
			}
		}
	}
	return "", "", false
}

// extractApprovalArgs 剥离审批令牌和显式二次确认标记，避免透传给 Android RPC。
func extractApprovalArgs(args map[string]any) (clean map[string]any, approvalID string, requireConfirm bool, errMsg string) {
	if args == nil {
		return map[string]any{}, "", false, ""
	}
	clean = maps.Clone(args)
	if rawID, ok := clean["approval_id"]; ok {
		delete(clean, "approval_id")
		s, isStr := rawID.(string)
		if !isStr {
			return nil, "", false, "approval_id must be a string"
		}
		approvalID = strings.TrimSpace(s)
	}
	if rawReq, ok := clean["require_confirmation"]; ok {
		delete(clean, "require_confirmation")
		b, isBool := rawReq.(bool)
		if !isBool {
			return nil, "", false, "require_confirmation must be a boolean"
		}
		requireConfirm = b
	}
	return clean, approvalID, requireConfirm, ""
}

// checkOwnerConfirmation 为远程切模式和高风险操作签发/校验手机所有者一次性确认令牌。
func (a *App) checkOwnerConfirmation(
	id any,
	caller rpcCaller,
	kind, errCode, targetName, description, codeSummary string,
	payload map[string]any,
	approvalID, riskCategory string,
) (consume func(), errResp map[string]any) {
	clientID := caller.ClientID
	if clientID == "" {
		clientID = "local"
	}
	clientName := caller.displayName()
	if clientName == "" {
		clientName = clientID
	}
	argsHash, argsJSON := argsDigest(payload)
	req := approvalRequest{
		Kind:        kind,
		ClientID:    clientID,
		ClientName:  clientName,
		ScriptName:  targetName,
		Description: description,
		Code:        codeSummary,
		CodeHash:    codeHash(codeSummary),
		ArgsHash:    argsHash,
		ArgsJSON:    argsJSON,
		Reason:      errCode,
	}

	if approvalID != "" {
		if a.approvalUsable(approvalID, req) {
			return func() {
				a.consumeApproval(approvalID, req)
			}, nil
		}
		if prev, ok := a.approval(approvalID); ok && prev.sameRequest(req) {
			switch prev.Status {
			case approvalPending:
				m := map[string]any{
					"outcome":       outcomeNotSent,
					"error_code":    "approval_pending",
					"error":         "the user has not confirmed this request yet",
					"approval_id":   prev.ID,
					"approval_url":  a.baseURL(nil) + "/approve/" + prev.ID,
					"expires_in_s":  int64(prev.ExpiresAt.Sub(a.now()) / time.Second),
					"risk_category": riskCategory,
				}
				addHint(m, "approval_pending")
				return nil, textResult(id, marshalResult(m), true)
			case approvalDenied:
				m := map[string]any{
					"outcome":       outcomeNotSent,
					"error_code":    "approval_denied",
					"error":         "the user declined this request",
					"risk_category": riskCategory,
				}
				addHint(m, "approval_denied")
				return nil, textResult(id, marshalResult(m), true)
			}
		}
	}

	r := a.requestApproval(req)
	approvalURL := a.baseURL(nil) + "/approve/" + r.ID
	emit("OWNER_APPROVAL_NEEDED=%s|%s", kind, approvalURL)
	if kind == approvalHighRisk {
		a.recordEvent(activityHighRiskRequested, clientID, clientName, "", riskCategory)
	}
	m := map[string]any{
		"outcome":      outcomeNotSent,
		"error_code":   errCode,
		"error":        description,
		"approval_id":  r.ID,
		"approval_url": approvalURL,
		"expires_in_s": int64(r.ExpiresAt.Sub(a.now()) / time.Second),
	}
	if riskCategory != "" {
		m["risk_category"] = riskCategory
	}
	addHint(m, errCode)
	return nil, textResult(id, marshalResult(m), true)
}

// handleSetExecutionMode 处理远程切执行模式（virtual_display / main_screen），需手机所有者授权确认。
func (a *App) handleSetExecutionMode(ctx context.Context, id any, args map[string]any, caller rpcCaller, hasCaller bool) map[string]any {
	if args == nil {
		args = map[string]any{}
	}
	clean, approvalID, _, errMsg := extractApprovalArgs(args)
	if errMsg != "" {
		return errorResult(id, true, &phoneError{outcomeNotSent, "invalid_args", errMsg})
	}
	mode, _ := clean["mode"].(string)
	mode = strings.TrimSpace(mode)
	if mode != "virtual_display" && mode != "main_screen" {
		return errorResult(id, true, &phoneError{outcomeNotSent, "invalid_args", `mode must be "virtual_display" or "main_screen"`})
	}

	desc := fmt.Sprintf("Switch AgentHand execution mode to %s", mode)
	consume, errResp := a.checkOwnerConfirmation(
		id,
		caller,
		approvalSwitchMode,
		"approval_required",
		mode,
		desc,
		"execution_mode="+mode,
		map[string]any{"mode": mode},
		approvalID,
		"execution_mode",
	)
	if errResp != nil {
		return errResp
	}

	res, err := a.callPhoneRPCWithMeta(ctx, "set_execution_mode", map[string]any{"mode": mode}, caller, 0)
	if err != nil {
		return errorResult(id, true, err)
	}
	// RPC 成功返回后正式核销一次性确认令牌并记入审计日志
	consume()
	var parsed map[string]any
	if json.Unmarshal(res, &parsed) == nil && parsed["error_code"] == nil {
		clientID := caller.ClientID
		clientName := caller.displayName()
		if !hasCaller {
			clientID = "local"
			clientName = "local"
		}
		a.recordEvent(activityModeChanged, clientID, clientName, "", mode)
	}
	text, isErr := a.renderToolResultForClient(caller.ClientID, "phone_set_execution_mode", clean, res)
	return textResult(id, text, isErr)
}
