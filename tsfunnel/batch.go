package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"strings"
	"time"
)

const (
	maxBatchSteps       = 20
	maxBatchSleep       = 5000
	maxBatchRetries     = 2
	defaultRetryDelayMs = 400
	maxRetryDelayMs     = 2000
)

var batchActionSpecs = map[string]struct {
	mutating bool
	screen   screenUse
}{
	"open_app":      {true, screenControl},
	"close_app":     {true, screenNone},
	"open_url":      {true, screenControl},
	"click":         {true, screenControl},
	"type":          {true, screenControl},
	"scroll":        {true, screenControl},
	"global_action": {true, screenControl},
	"read_list":     {true, screenControl},
	"wait":          {false, screenRead},
	"wait_for":      {false, screenRead},
	"get_tree":      {false, screenRead},
}

var retryableBatchCodes = map[string]bool{
	"no_match":         true,
	"stale_node":       true,
	"wait_timeout":     true,
	"no_active_window": true,
	"no_focused_field": true,
	"screenshot_failed": true,
	"busy":             true,
}

func hasExplicitNodeID(params map[string]any) bool {
	if params == nil {
		return false
	}
	v, ok := params["node_id"]
	if !ok || v == nil {
		return false
	}
	if s, isStr := v.(string); isStr {
		return strings.TrimSpace(s) != ""
	}
	return true
}

func isRetryableBatchError(mutating bool, outcome, code string) bool {
	// 严禁对 outcome=unknown 或已送达动作重试，避免重复支付/点击
	if mutating && outcome != outcomeNotSent {
		return false
	}
	return retryableBatchCodes[code]
}

func isRetryableBatchErrorForStep(mutating bool, params map[string]any, outcome, code string) bool {
	if !isRetryableBatchError(mutating, outcome, code) {
		return false
	}
	// 硬编码旧 node_id 跨屏/失效时重放同一 node_id 无意义且不能盲点，直接返回最新树给模型重选
	if code == "stale_node" && hasExplicitNodeID(params) {
		return false
	}
	return true
}

func autoRetryLimitForCode(configured int, mutating bool, params map[string]any, outcome, code string) int {
	if !isRetryableBatchErrorForStep(mutating, params, outcome, code) {
		return 0
	}
	if configured > 0 {
		return configured
	}
	// 瞬态空窗、刚切页尚未获得焦点或基于语义选择器的 stale_node 在安全未送达时内置 1 次短延迟自愈重试
	if code == "no_active_window" || code == "no_focused_field" || (code == "stale_node" && !hasExplicitNodeID(params)) {
		return 1
	}
	return 0
}

func retryDelayForAttempt(step parsedBatchStep) int64 {
	if step.retries == 0 && step.retryDelayMs == defaultRetryDelayMs {
		return 350
	}
	return step.retryDelayMs
}

type parsedBatchStep struct {
	action       string
	sleepMs      int64
	retries      int
	retryDelayMs int64
	params       map[string]any
}

// handleBatchTool 在单次 MCP 调用内顺序执行多步手机动作，跳过中间全量抓树，减少云端往返。
func (a *App) handleBatchTool(ctx context.Context, id any, args map[string]any, caller rpcCaller, hasCaller bool) map[string]any {
	if args == nil {
		args = map[string]any{}
	}
	args, prio, waitMs, hasWait, qErr := extractQueueOptions(args)
	if qErr != "" {
		return batchToolError(id, outcomeNotSent, "invalid_args", qErr)
	}
	args, approvalID, reqConfirm, aErr := extractApprovalArgs(args)
	if aErr != "" {
		return batchToolError(id, outcomeNotSent, "invalid_args", aErr)
	}
	stepsRaw, ok := args["steps"].([]any)
	if !ok || len(stepsRaw) == 0 {
		return batchToolError(id, outcomeNotSent, "invalid_args", "steps must be a non-empty array")
	}
	if len(stepsRaw) > maxBatchSteps {
		return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("steps exceeds max %d", maxBatchSteps))
	}

	stopOnError := true
	if v, has := args["stop_on_error"]; has {
		b, ok := v.(bool)
		if !ok {
			return batchToolError(id, outcomeNotSent, "invalid_args", "stop_on_error must be a boolean")
		}
		stopOnError = b
	}
	wantTree := true
	if v, has := args["return_tree"]; has {
		b, ok := v.(bool)
		if !ok {
			return batchToolError(id, outcomeNotSent, "invalid_args", "return_tree must be a boolean")
		}
		wantTree = b
	}
	wantFinish := false
	if v, has := args["finish"]; has {
		b, ok := v.(bool)
		if !ok {
			return batchToolError(id, outcomeNotSent, "invalid_args", "finish must be a boolean")
		}
		wantFinish = b
	}
	defaultRetries := 0
	if v, has := args["default_retries"]; has {
		n, ok := asInt64(v)
		if !ok || n < 0 || n > maxBatchRetries {
			return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("default_retries must be 0..%d", maxBatchRetries))
		}
		defaultRetries = int(n)
	}
	if v, has := args["tree_mode"]; has {
		tm, ok := v.(string)
		if !ok || (tm != "diff" && tm != "full") {
			return batchToolError(id, outcomeNotSent, "invalid_args", `tree_mode must be "diff" or "full"`)
		}
	}

	parsed := make([]parsedBatchStep, 0, len(stepsRaw))
	needControl := false
	hasActionStep := false
	for i, raw := range stepsRaw {
		stepMap, ok := raw.(map[string]any)
		if !ok || stepMap == nil {
			return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("step %d must be an object", i))
		}
		actRaw, _ := stepMap["action"].(string)
		action := strings.TrimPrefix(strings.ToLower(strings.TrimSpace(actRaw)), "phone_")
		if action == "" {
			return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("step %d requires action", i))
		}
		if action == "sleep" {
			msVal, hasMs := stepMap["ms"]
			if !hasMs {
				msVal = stepMap["duration_ms"]
			}
			ms, ok := asInt64(msVal)
			if !ok || ms < 0 || ms > maxBatchSleep {
				return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("step %d sleep ms must be 0..%d", i, maxBatchSleep))
			}
			parsed = append(parsed, parsedBatchStep{action: "sleep", sleepMs: ms})
			continue
		}
		spec, valid := batchActionSpecs[action]
		if !valid {
			return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("step %d unsupported action: %s", i, actRaw))
		}
		hasActionStep = true
		if spec.mutating {
			needControl = true
		}
		params := map[string]any{}
		if nested, hasNested := stepMap["params"]; hasNested {
			nestedMap, ok := nested.(map[string]any)
			if !ok {
				return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("step %d params must be an object", i))
			}
			maps.Copy(params, nestedMap)
		}
		for k, v := range stepMap {
			if k == "action" || k == "params" {
				continue
			}
			params[k] = v
		}
		if action == "wait_for" {
			action = "wait"
			if _, hasMs := params["timeout_ms"]; !hasMs {
				if tVal, hasT := params["timeout"]; hasT {
					params["timeout_ms"] = tVal
				}
			}
			delete(params, "timeout")
		}
		retries := defaultRetries
		if rawRetries, hasR := params["retries"]; hasR {
			delete(params, "retries")
			n, ok := asInt64(rawRetries)
			if !ok || n < 0 || n > maxBatchRetries {
				return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("step %d retries must be 0..%d", i, maxBatchRetries))
			}
			retries = int(n)
		}
		retryDelayMs := int64(defaultRetryDelayMs)
		if rawDelay, hasD := params["retry_delay_ms"]; hasD {
			delete(params, "retry_delay_ms")
			d, ok := asInt64(rawDelay)
			if !ok || d < 0 || d > maxRetryDelayMs {
				return batchToolError(id, outcomeNotSent, "invalid_args", fmt.Sprintf("step %d retry_delay_ms must be 0..%d", i, maxRetryDelayMs))
			}
			retryDelayMs = d
		}
		parsed = append(parsed, parsedBatchStep{
			action:       action,
			retries:      retries,
			retryDelayMs: retryDelayMs,
			params:       params,
		})
	}

	if hasCaller && needControl && !scopeAllowsControl(caller.Scope) {
		return batchToolError(id, outcomeNotSent, "insufficient_scope",
			"this connection was approved for "+scopeRead+" only, so it cannot run mutating steps in phone_batch")
	}

	var consumeApproval func()
	if needControl {
		if riskCat, kw, hit := detectHighRiskAction("phone_batch", args, reqConfirm); hit {
			desc := fmt.Sprintf("Allow high-risk batch action (%s: %s)", riskCat, kw)
			c, errResp := a.checkOwnerConfirmation(
				id, caller, approvalHighRisk, "confirmation_required",
				"phone_batch", desc, "phone_batch:"+riskCat+":"+kw,
				map[string]any{"steps": stepsRaw}, approvalID, riskCat,
			)
			if errResp != nil {
				return errResp
			}
			consumeApproval = c
		}
	}

	ctx, untrack := a.trackRun(ctx, caller.ClientID)
	defer untrack()

	var leaseTTLMs int64
	if hasActionStep {
		use := screenRead
		if needControl {
			use = screenControl
		}
		release, ttl, errResp := a.acquireScreenAndQueue(
			ctx, id, caller, hasCaller, "phone_batch", use, needControl, prio, waitMs, hasWait,
		)
		if errResp != nil {
			return errResp
		}
		leaseTTLMs = ttl
		defer release()
	}
	if consumeApproval != nil {
		// 拿到槽位准备执行第 0 步前一次性核销确认令牌，防止部分执行后被重复回放
		consumeApproval()
	}

	results := make([]map[string]any, 0, len(parsed))
	anySent := false
	anyUnknown := false
	var lastScreen map[string]any
	var lastWindowChanged, lastAppChanged bool
	var termCode, termErr string
	failedStep := -1

	// 找到最后一个非 sleep 动作索引，默认仅对该步保留 return_tree，其余中间步骤自动关闭以跳过抓树。
	lastActionIdx := -1
	for i := len(parsed) - 1; i >= 0; i-- {
		if parsed[i].action != "sleep" {
			lastActionIdx = i
			break
		}
	}

	for i, step := range parsed {
		if a.isPaused() {
			termCode, termErr, failedStep = "paused", pausedMessage, i
			break
		}
		if a.callerRevoked(caller) {
			termCode, termErr, failedStep = "revoked", errAccessRevoked.Error(), i
			break
		}
		if ctx.Err() != nil {
			termCode = "request_cancelled"
			if revokedContext(ctx) {
				termCode, termErr = "revoked", errAccessRevoked.Error()
			} else {
				termErr = "request was cancelled"
			}
			failedStep = i
			break
		}

		if step.action == "sleep" {
			if step.sleepMs > 0 {
				timer := time.NewTimer(time.Duration(step.sleepMs) * time.Millisecond)
				select {
				case <-ctx.Done():
					timer.Stop()
					termCode = "request_cancelled"
					if revokedContext(ctx) {
						termCode, termErr = "revoked", errAccessRevoked.Error()
					} else {
						termErr = "request was cancelled"
					}
					failedStep = i
				case <-timer.C:
				}
				if failedStep >= 0 {
					break
				}
			}
			results = append(results, map[string]any{"step": i, "action": "sleep", "ms": step.sleepMs, "outcome": "ok"})
			continue
		}

		params := maps.Clone(step.params)
		if _, hasRT := params["return_tree"]; !hasRT {
			params["return_tree"] = wantTree && (i == lastActionIdx)
		}
		if wantFinish && i == lastActionIdx {
			if _, hasFin := params["finish"]; !hasFin {
				params["finish"] = true
			}
		}

		spec := batchActionSpecs[step.action]
		var (
			raw          json.RawMessage
			err          error
			m            map[string]any
			stepOut      string
			attempts     int
			fatalErrCode string
			fatalErrMsg  string
			fatalOutcome string
			aborted      bool
		)
		for attempts = 1; ; attempts++ {
			if a.isPaused() {
				termCode, termErr, failedStep, aborted = "paused", pausedMessage, i, true
				break
			}
			if a.callerRevoked(caller) {
				termCode, termErr, failedStep, aborted = "revoked", errAccessRevoked.Error(), i, true
				break
			}
			if ctx.Err() != nil {
				termCode = "request_cancelled"
				if revokedContext(ctx) {
					termCode, termErr = "revoked", errAccessRevoked.Error()
				} else {
					termErr = "request was cancelled"
				}
				failedStep, aborted = i, true
				break
			}

			raw, err = a.callPhoneRPCWithMeta(ctx, step.action, params, caller, leaseTTLMs)
			if err != nil {
				code, msg, outc := "bridge_error", err.Error(), outcomeNotSent
				var pe *phoneError
				if errors.As(err, &pe) {
					code, msg, outc = pe.Code, pe.Msg, pe.Outcome
				}
				limit := autoRetryLimitForCode(step.retries, spec.mutating, step.params, outc, code)
				if attempts <= limit {
					if waitErr := sleepBatchDelay(ctx, retryDelayForAttempt(step)); waitErr != nil {
						termCode, termErr, failedStep, aborted = "request_cancelled", "request was cancelled", i, true
						break
					}
					continue
				}
				fatalErrCode, fatalErrMsg, fatalOutcome = code, msg, outc
				break
			}

			m = nil
			if json.Unmarshal(raw, &m) != nil || m == nil {
				fatalErrCode, fatalErrMsg, fatalOutcome = "bridge_bad_response", "phone bridge sent an unreadable answer", outcomeUnknown
				break
			}

			stepOut, _ = m["outcome"].(string)
			if stepOut == "" {
				stepOut = "ok"
			}
			retryCode, _ := m["error_code"].(string)
			if retryCode == "" && step.action == "get_tree" {
				if sc, ok := m["screen"].(map[string]any); ok {
					if se, _ := sc["error"].(string); se == "no_active_window" {
						retryCode = "no_active_window"
					}
				}
			}
			if retryCode != "" {
				limit := autoRetryLimitForCode(step.retries, spec.mutating, step.params, stepOut, retryCode)
				if attempts <= limit {
					if waitErr := sleepBatchDelay(ctx, retryDelayForAttempt(step)); waitErr != nil {
						termCode, termErr, failedStep, aborted = "request_cancelled", "request was cancelled", i, true
						break
					}
					continue
				}
			}
			break
		}
		if aborted {
			break
		}

		if fatalErrCode != "" {
			if spec.mutating && fatalOutcome == outcomeUnknown {
				anyUnknown = true
			}
			entry := map[string]any{
				"step": i, "action": step.action, "outcome": fatalOutcome, "error_code": fatalErrCode, "error": fatalErrMsg,
			}
			if attempts > 1 {
				entry["attempts"] = attempts
			}
			results = append(results, entry)
			if fatalErrCode == "bridge_bad_response" {
				termCode, termErr, failedStep = fatalErrCode, fatalErrMsg, i
				break
			}
			if stopOnError || fatalOutcome == outcomeUnknown || scriptFatalCodes[fatalErrCode] {
				termCode, termErr, failedStep = fatalErrCode, fatalErrMsg, i
				break
			}
			continue
		}

		if spec.mutating {
			switch stepOut {
			case outcomeSent:
				anySent = true
			case outcomeUnknown:
				anyUnknown = true
			}
		}

		if sc, ok := m["screen"].(map[string]any); ok {
			lastScreen = sc
			lastWindowChanged = m["window_changed"] == true
			lastAppChanged = m["app_changed"] == true
		}

		summary := map[string]any{"step": i, "action": step.action, "outcome": stepOut}
		if attempts > 1 {
			summary["attempts"] = attempts
		}
		if code, _ := m["error_code"].(string); code != "" {
			summary["error_code"] = code
		}
		if msg, _ := m["error"].(string); msg != "" {
			summary["error"] = msg
		}
		if matched, hasM := m["matched"]; hasM {
			summary["matched"] = matched
		}
		if val, hasV := m["value"]; hasV {
			summary["value"] = val
		}
		results = append(results, summary)

		if fatal := nestedFatalCode(m); fatal != "" {
			msg, _ := m["error"].(string)
			if msg == "" {
				msg = "the phone refused to go on: " + fatal
			}
			termCode, termErr, failedStep = fatal, msg, i
			break
		}
		if stopped, _ := m["stopped_by"].(string); stopped == outcomeUnknown || stepOut == outcomeUnknown {
			anyUnknown = true
			code, _ := m["error_code"].(string)
			if code == "" {
				code = "outcome_unknown"
			}
			msg, _ := m["error"].(string)
			if msg == "" {
				msg = unknownHint
			}
			termCode, termErr, failedStep = code, msg, i
			break
		}
		if code, _ := m["error_code"].(string); code != "" {
			if stopOnError || scriptFatalCodes[code] {
				msg, _ := m["error"].(string)
				termCode, termErr, failedStep = code, msg, i
				break
			}
		}
	}

	// 若因普通错误提前中止且缺少最终屏幕，补查一次方便定位。
	if failedStep >= 0 && wantTree && lastScreen == nil && !anyUnknown && !scriptFatalCodes[termCode] && termCode != "request_cancelled" {
		if rawTree, err := a.callPhoneRPCWithMeta(ctx, "get_tree", map[string]any{}, caller, leaseTTLMs); err == nil {
			var tm map[string]any
			if json.Unmarshal(rawTree, &tm) == nil {
				if sc, ok := tm["screen"].(map[string]any); ok {
					lastScreen = sc
				}
			}
		}
	}

	overallOutcome := outcomeNotSent
	switch {
	case anyUnknown:
		overallOutcome = outcomeUnknown
	case anySent:
		overallOutcome = outcomeSent
	}

	out := map[string]any{
		"ok":              failedStep < 0,
		"outcome":         overallOutcome,
		"calls":           len(results),
		"steps_completed": len(results),
		"steps_total":     len(parsed),
		"results":         results,
	}
	if failedStep >= 0 {
		out["error_code"] = termCode
		if termErr != "" {
			out["error"] = termErr
		}
		out["failed_step"] = failedStep
	}
	if lastScreen != nil && wantTree {
		out["screen"] = lastScreen
		if lastWindowChanged {
			out["window_changed"] = true
		}
		if lastAppChanged {
			out["app_changed"] = true
		}
	}

	text, isErr := a.renderResultMapForClient(caller.ClientID, "phone_batch", args, out)
	return textResult(id, text, isErr)
}

func sleepBatchDelay(ctx context.Context, delayMs int64) error {
	if delayMs <= 0 {
		return nil
	}
	t := time.NewTimer(time.Duration(delayMs) * time.Millisecond)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

func batchToolError(id any, outcome, code, msg string) map[string]any {
	return errorResult(id, outcome != outcomeNotSent, &phoneError{outcome, code, msg})
}

func asInt64(v any) (int64, bool) {
	switch x := v.(type) {
	case int:
		return int64(x), true
	case int64:
		return x, true
	case float64:
		if float64(int64(x)) != x {
			return 0, false
		}
		return int64(x), true
	case json.Number:
		n, err := x.Int64()
		return n, err == nil
	default:
		return 0, false
	}
}
