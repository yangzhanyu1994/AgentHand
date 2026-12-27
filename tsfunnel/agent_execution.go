package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"strings"
	"time"
)

// Only explicit delivery receipts authorize a transition. A missing receipt
// (including an error without a delivery status) is never proof of non-delivery.
func agentReceipt(raw json.RawMessage, err error) (map[string]any, *phoneError) {
	if err != nil {
		var pe *phoneError
		if errors.As(err, &pe) && (pe.Outcome == outcomeNotSent || pe.Outcome == outcomeUnknown) {
			return nil, pe
		}
	} else {
		var m map[string]any
		if json.Unmarshal(raw, &m) == nil && m != nil {
			switch optString(m, "outcome") {
			case outcomeSent:
				if optString(m, "error_code") != "" {
					// A delivered action with a failing postcondition is unsafe to repeat.
					return nil, &phoneError{outcomeUnknown, optString(m, "error_code"), "Dispatched action returned an error. Verify before retrying."}
				}
				return m, nil
			case outcomeNotSent:
				if optString(m, "error_code") == "" {
					m["error_code"] = "action_failed"
				}
				return m, nil
			case outcomeUnknown:
				return nil, &phoneError{outcomeUnknown, firstNonEmpty(optString(m, "error_code"), "action_timeout"), "Action delivery is unknown"}
			}
		}
	}
	return nil, &phoneError{outcomeUnknown, "bridge_bad_response", "Missing or invalid action receipt"}
}

// A label alone cannot distinguish two products or conversations. Automatically
// rebind only navigation, and only when the original view is otherwise unchanged.
func navigationRebound(before, after map[string]any, old treeNode) (treeNode, bool) {
	switch strings.TrimSpace(old.label()) {
	case "我的", "我的淘宝", "我的京东", "我的闲鱼", "我的订单", "全部订单", "查看全部订单", "查看物流", "购物车", "订单中心", "收件箱", "搜索", "首页":
	default:
		return treeNode{}, false
	}
	truncated, _ := screenNeedsFullRefetch(after)
	previousTruncated, _ := screenNeedsFullRefetch(before)
	pkg := screenPackage(before)
	if pkg == "" || screenPackage(after) != pkg || screenFingerprint(before) != screenFingerprint(after) || truncated || previousTruncated {
		return treeNode{}, false
	}
	if state, _ := detectCaptureObstruction(after, pkg); state != "" {
		return treeNode{}, false
	}
	n, ok := findUniqueReboundNode(parseTreeNodes(screenTreeText(after)), old)
	return n, ok && n.Class == old.Class && n.ResID == old.ResID && !n.Editable && !n.Checkable && n.Clickable == old.Clickable
}

// Let Android observe the loading marker locally. Never treat its disappearance
// as success: callers still verify the returned page and the query or anchors.
func waitSkillLoading(ctx context.Context, rpc skillRPCCallFn, screen map[string]any, ms int64, meta map[string]any) (map[string]any, error) {
	marker := loadingMarker(screen)

	params := map[string]any{"text_gone": marker, "timeout_ms": ms, "only_interactive": false, "return_tree": true, "max_nodes": agentFullTreeMaxNodes, "_skill_meta": meta["_skill_meta"]}
	action := "wait"
	if marker == "" || os.Getenv("AGENTHAND_FIXED_WAIT") == "1" {
		if err := sleepBatchDelay(ctx, ms); err != nil {
			return nil, err
		}
		action = "get_tree"
		delete(params, "text_gone")
		delete(params, "timeout_ms")
	}
	raw, err := rpc(ctx, action, params, phoneBudgetFor(action))
	if err != nil {
		return nil, err
	}
	var m map[string]any
	if json.Unmarshal(raw, &m) != nil || m == nil {
		return nil, &phoneError{outcomeNotSent, "bridge_bad_response", "Missing wait response"}
	}
	if code := optString(m, "error_code"); code != "" {
		return nil, &phoneError{outcomeNotSent, code, "Cannot confirm page state"}
	}
	fresh := extractScreenFromRPC(m)
	if fresh == nil || screenPackage(fresh) == "" || screenPackage(fresh) != screenPackage(screen) {
		return nil, &phoneError{outcomeNotSent, "target_unverified", "Missing or changed page during wait"}
	}
	return fresh, nil
}

type agentTimings struct {
	VisualChecks    int   `json:"visual_checks,omitempty"`
	VisualChanges   int   `json:"visual_changes,omitempty"`
	Cycles          int   `json:"alternating_pages,omitempty"`
	OrderCandidates int   `json:"order_candidates,omitempty"`
	ReadMS          int64 `json:"read_ms"`
	WaitMS          int64 `json:"wait_ms"`
	ActionMS        int64 `json:"action_ms"`
	Rebinds         int   `json:"rebind_attempts"`
}

func (m *agentTimings) record(action string, start time.Time) {
	ms := time.Since(start).Milliseconds()
	switch action {
	case "get_tree", "screenshot", "read_list":
		m.ReadMS += ms
	case "wait":
		m.WaitMS += ms
	default:
		m.ActionMS += ms
	}
}

// This check also applies to nested macro calls. In particular a takeover
// must never turn into a model retry, automatic screenshot or app close.
func stopAgentOnRefusal(code string) bool {
	switch code {
	case "manual_takeover", "paused", "revoked", "permission", "insufficient_scope", "protected_ui", "protected_app", "blocked_app", "ime_password", "skill_revoked", "epoch_mismatch":
		return true
	}
	return false
}
