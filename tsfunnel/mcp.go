package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math"
	"strings"
)

const serverVersion = "1.7.18"

func textResult(id any, text string, isError bool) map[string]any {
	result := map[string]any{
		"content": []map[string]any{{"type": "text", "text": text}},
	}
	if isError {
		result["isError"] = true
	}
	return map[string]any{"jsonrpc": "2.0", "id": id, "result": result}
}

// errorResult reports an RPC that failed before the phone produced a result.
func errorResult(id any, mutating bool, err error) map[string]any {
	var pe *phoneError
	if !errors.As(err, &pe) {
		pe = &phoneError{outcomeUnknown, "bridge_error", err.Error()}
	}
	m := map[string]any{"error_code": pe.Code, "error": pe.Msg}
	if mutating {
		m["outcome"] = pe.Outcome
	}
	addHint(m, pe.Code)
	return textResult(id, marshalResult(m), true)
}

func leaseBusyResult(id any, mutating bool, c *leaseConflict) map[string]any {
	m := map[string]any{
		"error_code":     "busy",
		"error":          formatConflictMessage(c),
		"busy_by":        c.OwnerName,
		"retry_after_ms": c.RetryAfterMs,
	}
	if mutating {
		m["outcome"] = outcomeNotSent
	}
	if c.InFlight {
		m["in_flight"] = true
	}
	addHint(m, "busy")
	return textResult(id, marshalResult(m), true)
}

func injectScreenLease(raw json.RawMessage, snap *leaseSnapshot) json.RawMessage {
	if snap == nil {
		return raw
	}
	return injectField(raw, "screen_lease", snap)
}

// injectField adds one top-level field to a JSON object result.
func injectField(raw json.RawMessage, key string, value any) json.RawMessage {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		return raw
	}
	m[key] = value
	out, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return out
}

// invalidRPC answers a message that is no JSON-RPC 2.0 request or
// notification at all (no method, or an id of the wrong type) with -32600,
// or returns nil for a well-formed one. {} is not a notification.
func invalidRPC(msg map[string]any) map[string]any {
	id, hasID := msg["id"]
	switch id.(type) {
	case nil, string, float64, int, int64, json.Number:
	default:
		return map[string]any{"jsonrpc": "2.0", "id": nil,
			"error": map[string]any{"code": -32600, "message": "Invalid Request: id must be a string or a number"}}
	}
	if v, hasVer := msg["jsonrpc"]; hasVer {
		if ver, ok := v.(string); !ok || ver != "2.0" {
			if !hasID {
				id = nil
			}
			return map[string]any{"jsonrpc": "2.0", "id": id,
				"error": map[string]any{"code": -32600, "message": "Invalid Request: jsonrpc must be \"2.0\""}}
		}
	}
	method, _ := msg["method"].(string)
	if method == "" {
		if !hasID {
			id = nil
		}
		return map[string]any{"jsonrpc": "2.0", "id": id,
			"error": map[string]any{"code": -32600, "message": "Invalid Request: method must be a non-empty string"}}
	}
	return nil
}

// isNotification reports a JSON-RPC 2.0 notification (§4.1): a well-formed
// message with a method and no "id" member. An MCP "notifications/..."
// message sent with "id": null counts as one too, since an answer with
// "id": null breaks strict MCP clients. The server never answers one; the
// HTTP layer replies 202 with no body.
func isNotification(msg map[string]any) bool {
	if invalidRPC(msg) != nil {
		return false
	}
	id, hasID := msg["id"]
	if !hasID {
		return true
	}
	method, _ := msg["method"].(string)
	return id == nil && strings.HasPrefix(method, "notifications/")
}

func (a *App) handleRPC(ctx context.Context, msg map[string]any) (answer map[string]any) {
	if resp := invalidRPC(msg); resp != nil {
		return resp
	}
	// A notification gets no answer, whatever its method. Nothing is run
	// for it either, so a tools/call sent without an id never reaches the
	// phone.
	if isNotification(msg) {
		return nil
	}
	id := msg["id"]
	method, _ := msg["method"].(string)
	params, _ := msg["params"].(map[string]any)
	if params == nil {
		params = map[string]any{}
	}

	switch method {
	case "ping":
		return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{}}
	case "initialize":
		proto, _ := params["protocolVersion"].(string)
		if proto == "" {
			proto = "2025-03-26"
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result": map[string]any{
				"protocolVersion": proto,
				"capabilities":    map[string]any{"tools": map[string]any{"listChanged": false}},
				"serverInfo":      map[string]any{"name": "agenthand", "version": serverVersion},
				"instructions":    mcpInstructions,
			},
		}
	case "tools/list":
		tools := mcpTools
		if caller, ok := callerFromContext(ctx); ok && !scopeAllowsControl(caller.Scope) {
			tools = readOnlyTools()
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result":  map[string]any{"tools": tools},
		}
	case "tools/call":
		name, _ := params["name"].(string)
		args, _ := params["arguments"].(map[string]any)
		// Every call that gets this far is in the activity log, however it ends.
		ctx, record := a.startCall(ctx, name, args)
		defer func() { record(answer) }()
		spec, ok := toolActions[name]
		if !ok {
			return map[string]any{
				"jsonrpc": "2.0",
				"id":      id,
				"error":   map[string]any{"code": -32601, "message": "Unknown tool: " + name},
			}
		}
		caller, hasCaller := callerFromContext(ctx)
		if hasCaller {
			log.Printf("[MCP] tools/call %s (client=%s)", name, caller.ClientID)
		} else {
			log.Printf("[MCP] tools/call %s", name)
		}
		// A token approved for reading only never reaches a tool that changes
		// something, whatever the client lists or calls.
		if hasCaller && spec.mutating && !scopeAllowsControl(caller.Scope) {
			log.Printf("[MCP] tools/call %s rejected: read-only scope (client=%s)", name, caller.ClientID)
			return errorResult(id, true, &phoneError{outcomeNotSent, "insufficient_scope",
				"this connection was approved for " + scopeRead + " only, so it cannot use " + name})
		}
		if !hasCaller {
			caller = rpcCaller{}
		}
		if spec.local {
			if name == "phone_batch" {
				return a.handleBatchTool(ctx, id, args, caller, hasCaller)
			}
			if name == "phone_agent" {
				return a.handleAgentTool(ctx, id, args, caller, hasCaller)
			}
			if name == "phone_navigate" {
				return a.handleNavigateTool(ctx, id, args, caller, hasCaller)
			}
			if name == "phone_set_execution_mode" {
				return a.handleSetExecutionMode(ctx, id, args, caller, hasCaller)
			}
			return a.handleScriptTool(ctx, id, name, args, caller, hasCaller)
		}
		var consumeApproval func()
		if spec.mutating {
			cleanApproval, approvalID, reqConfirm, errMsg := extractApprovalArgs(args)
			if errMsg != "" {
				return errorResult(id, true, &phoneError{outcomeNotSent, "invalid_args", errMsg})
			}
			args = cleanApproval
			if riskCat, kw, hit := detectHighRiskAction(name, args, reqConfirm); hit {
				desc := fmt.Sprintf("Allow high-risk action %s (%s: %s)", name, riskCat, kw)
				c, errResp := a.checkOwnerConfirmation(
					id, caller, approvalHighRisk, "confirmation_required",
					name, desc, name+":"+riskCat+":"+kw, args, approvalID, riskCat,
				)
				if errResp != nil {
					return errResp
				}
				consumeApproval = c
			}
		}
		var leaseTTLMs int64
		if spec.screen != screenNone {
			cleanArgs, prio, waitMs, hasWait, errMsg := extractQueueOptions(args)
			if errMsg != "" {
				return errorResult(id, spec.mutating, &phoneError{outcomeNotSent, "invalid_args", errMsg})
			}
			args = cleanArgs
			release, ttl, errResp := a.acquireScreenAndQueue(
				ctx, id, caller, hasCaller, name, spec.screen, spec.mutating, prio, waitMs, hasWait,
			)
			if errResp != nil {
				log.Printf("[MCP] tools/call %s rejected: busy/queue (client=%s)", name, caller.ClientID)
				return errResp
			}
			leaseTTLMs = ttl
			defer release()
		}
		if name == "phone_click" && args["return_screenshot"] != nil {
			if _, ok := args["return_screenshot"].(bool); !ok {
				return errorResult(id, true, &phoneError{outcomeNotSent, "invalid_args", "return_screenshot must be a boolean."})
			}
		}
		if args["on_main_screen"] != nil {
			if _, ok := args["on_main_screen"].(bool); !ok {
				return errorResult(id, spec.mutating, &phoneError{outcomeNotSent, "invalid_args", "on_main_screen must be a boolean."})
			}
		}
		if errMsg := validateCallScheduleArgs(name, args); errMsg != "" {
			return errorResult(id, spec.mutating, &phoneError{outcomeNotSent, "invalid_args", errMsg})
		}
		res, err := a.callPhoneRPCWithMeta(ctx, spec.action, args, caller, leaseTTLMs)
		if err != nil {
			return errorResult(id, spec.mutating, err)
		}
		if consumeApproval != nil {
			consumeApproval()
		}
		if name == "phone_get_tree" {
			noteScreenError(ctx, res)
		}
		if name == "phone_status" {
			if a.lease != nil {
				if snap := a.lease.snapshot(caller.ClientID); snap != nil {
					res = injectScreenLease(res, snap)
				}
			}
			if a.queue != nil {
				res = injectField(res, "queue", a.queue.snapshot())
			}
			res = injectField(res, "scripts", a.scriptsStatus())
			la := a.localAgent.status()
			res = injectField(res, "local_agent", map[string]any{
				"configured": la.Configured,
				"enabled":    la.Enabled,
				"model":      la.Model,
			})
		}
		if name == "phone_screenshot" {
			if image, meta := screenshotContent(res); image != nil {
				return imageResult(id, image, string(compactJSON(meta)))
			}
		}
		if name == "phone_click" && args["return_screenshot"] == true {
			return a.clickWithScreenshot(ctx, id, res, caller, leaseTTLMs)
		}
		text, isError := a.renderToolResultForClient(caller.ClientID, name, args, res)
		return textResult(id, text, isError)
	default:
		// An MCP notification sent with an id is a request: it is
		// acknowledged with an empty result, and nothing is run.
		if strings.HasPrefix(method, "notifications/") {
			return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{}}
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"error":   map[string]any{"code": -32601, "message": "Method not found: " + method},
		}
	}
}

// validateCallScheduleArgs 校验 call_dial / call_tasks 显式传入的预约时间字段：
// 只有完全省略 schedule_at 与 at_ms 才表示立即拨号（或保留原时间）；显式传 null / 空串 / 非法类型一律在 Go 层直接拒绝。
func validateCallScheduleArgs(toolName string, args map[string]any) string {
	if toolName != "call_dial" && toolName != "call_tasks" {
		return ""
	}
	if raw, exists := args["schedule_at"]; exists {
		s, ok := raw.(string)
		if !ok || strings.TrimSpace(s) == "" {
			return "schedule_at must be a non-empty string; omit it for immediate dialing."
		}
	}
	if raw, exists := args["at_ms"]; exists {
		if raw == nil {
			return "at_ms must be a positive integer epoch timestamp; omit it for immediate dialing."
		}
		switch v := raw.(type) {
		case float64:
			if math.IsNaN(v) || math.IsInf(v, 0) || math.Trunc(v) != v || v <= 0 {
				return "at_ms must be a positive integer epoch timestamp."
			}
		case int:
			if v <= 0 {
				return "at_ms must be a positive integer epoch timestamp."
			}
		case int64:
			if v <= 0 {
				return "at_ms must be a positive integer epoch timestamp."
			}
		case json.Number:
			n, err := v.Int64()
			if err != nil || n <= 0 {
				return "at_ms must be a positive integer epoch timestamp."
			}
		default:
			return "at_ms must be a positive integer epoch timestamp."
		}
	}
	return ""
}

func imageResult(id any, image map[string]any, text string) map[string]any {
	return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{
		"content": []map[string]any{image, {"type": "text", "text": text}},
	}}
}

// Keep the JPEG out of the text block, including when it accompanies a click.
func screenshotContent(raw json.RawMessage) (image, meta map[string]any) {
	var shot map[string]any
	if json.Unmarshal(raw, &shot) != nil || shot["error_code"] != nil {
		return nil, nil
	}
	data, _ := shot["base64"].(string)
	if data == "" {
		return nil, nil
	}
	mime, _ := shot["mime_type"].(string)
	if mime == "" {
		mime = "image/jpeg"
	}
	image = map[string]any{"type": "image", "data": data, "mimeType": mime}
	meta = map[string]any{}
	for _, k := range []string{
		"screen_width", "screen_height", "image_width", "image_height",
		"screenshot_id", "grid", "grid_step", "crop",
		"capture_method", "blank_frame", "hint",
		"display_id", "ax_error", "shell_result", "wake_attempted", "wake_ok",
	} {
		if v, ok := shot[k]; ok {
			meta[k] = v
		}
	}
	note := "Use this JPEG's top-left as origin. Earlier image coordinates are invalid."
	if meta["crop"] != nil {
		note = "Crop bounds are screen pixels. " + note
	}
	meta["note"] = note + ` For clicks, swipes or another zoom, pass coord_space:"screenshot" and this screenshot_id with the image coordinates.`
	return image, meta
}

// The caller still holds the click's screen lease. A separate read uses the
// standard pixel guards and cannot turn a delivered click into a failed input.
func (a *App) clickWithScreenshot(ctx context.Context, id any, click json.RawMessage, caller rpcCaller, ttl int64) map[string]any {
	var result map[string]any
	if json.Unmarshal(click, &result) != nil || result["outcome"] != outcomeSent || result["error_code"] != nil {
		text, failed := a.renderToolResultForClient(caller.ClientID, "phone_click", nil, click)
		return textResult(id, text, failed)
	}
	skip := func(code string) map[string]any {
		result["screenshot_error"] = code
		result["hint"] = "The click was sent. Do not repeat it. Check the screen separately with phone_screenshot when available."
		text, _ := a.renderResultMapForClient(caller.ClientID, "phone_click", nil, result)
		return textResult(id, text, false)
	}
	access := func() string {
		if a.isPaused() {
			return "paused"
		}
		if revokedContext(ctx) || a.callerRevoked(caller) {
			return "revoked"
		}
		if ctx.Err() != nil {
			return "request_cancelled"
		}
		return ""
	}
	if code := access(); code != "" {
		delete(result, "screen")
		return skip(code)
	}
	if code := nestedFatalCode(result); code != "" {
		return skip(code)
	}
	raw, err := a.callPhoneRPCWithMeta(ctx, "screenshot", nil, caller, ttl)
	if code := access(); code != "" {
		delete(result, "screen")
		return skip(code)
	}
	if err != nil {
		var pe *phoneError
		if errors.As(err, &pe) {
			return skip(pe.Code)
		}
		return skip("screenshot_failed")
	}
	image, meta := screenshotContent(raw)
	if image == nil {
		var failure struct {
			Code string `json:"error_code"`
		}
		if json.Unmarshal(raw, &failure) == nil && failure.Code != "" {
			return skip(failure.Code)
		}
		return skip("screenshot_failed")
	}
	result["screenshot"] = meta
	text, _ := a.renderResultMapForClient(caller.ClientID, "phone_click", nil, result)
	return imageResult(id, image, text)
}
