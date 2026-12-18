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
	maxBatchSteps = 20
	maxBatchSleep = 5000
)

var batchActionSpecs = map[string]struct {
	mutating bool
	screen   screenUse
}{
	"open_app":      {true, screenControl},
	"open_url":      {true, screenControl},
	"click":         {true, screenControl},
	"type":          {true, screenControl},
	"scroll":        {true, screenControl},
	"global_action": {true, screenControl},
	"read_list":     {true, screenControl},
	"wait":          {false, screenRead},
	"get_tree":      {false, screenRead},
}

type parsedBatchStep struct {
	action  string
	sleepMs int64
	params  map[string]any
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
		parsed = append(parsed, parsedBatchStep{action: action, params: params})
	}

	if hasCaller && needControl && !scopeAllowsControl(caller.Scope) {
		return batchToolError(id, outcomeNotSent, "insufficient_scope",
			"this connection was approved for "+scopeRead+" only, so it cannot run mutating steps in phone_batch")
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

		raw, err := a.callPhoneRPCWithMeta(ctx, step.action, params, caller, leaseTTLMs)
		spec := batchActionSpecs[step.action]
		if err != nil {
			code, msg, outc := "bridge_error", err.Error(), outcomeNotSent
			var pe *phoneError
			if errors.As(err, &pe) {
				code, msg, outc = pe.Code, pe.Msg, pe.Outcome
			}
			if spec.mutating && outc == outcomeUnknown {
				anyUnknown = true
			}
			results = append(results, map[string]any{
				"step": i, "action": step.action, "outcome": outc, "error_code": code, "error": msg,
			})
			if stopOnError || outc == outcomeUnknown || scriptFatalCodes[code] {
				termCode, termErr, failedStep = code, msg, i
				break
			}
			continue
		}

		var m map[string]any
		if json.Unmarshal(raw, &m) != nil || m == nil {
			if spec.mutating {
				anyUnknown = true
			}
			termCode, termErr, failedStep = "bridge_bad_response", "phone bridge sent an unreadable answer", i
			results = append(results, map[string]any{
				"step": i, "action": step.action, "outcome": outcomeUnknown, "error_code": termCode, "error": termErr,
			})
			break
		}

		stepOut, _ := m["outcome"].(string)
		if stepOut == "" {
			stepOut = "ok"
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
