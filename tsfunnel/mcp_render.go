package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
)

// errorHints tell the agent what to do next for each error_code.
var errorHints = map[string]string{
	"ime_password":                   "Direct input is disabled for passwords. Ask the user to enter it locally.",
	"ime_unsupported":                "Use a matching editable node or ask the user to edit locally.",
	"stale_screenshot":               "Take a fresh phone_screenshot and use its image coordinates.",
	"ime_text_incomplete":            "The full text range is unavailable. Use a visible editable node or ask the user to edit locally.",
	"ime_text_unavailable":           "The editor cannot provide text for verification. Use a visible editable node or ask the user to edit locally.",
	"busy":                           "Another client or input is using the phone. Wait briefly (see retry_after_ms or phone_status), then retry.",
	"stale_node":                     "Use a node_id from the screen attached to this result.",
	"ambiguous_selector":             "Pick one of candidates[].node_id and call again with node_id.",
	"no_match":                       "Check the attached screen for the exact text, or scroll with until_text.",
	"reached_end":                    "Already at the end in this direction; scroll the other way or look elsewhere.",
	"obscured":                       "Another window covers that point. Dismiss it or wait, then retry.",
	"device_locked":                  "AgentHand cannot unlock the phone. Ask the user to unlock it.",
	"screen_off":                     "Call phone_global_action with action \"wake\" first.",
	"wake_failed":                    "Ask the user to turn the screen on.",
	"no_focused_field":               "Tap the intended field. Use a candidate node_id only if it identifies that field.",
	"no_ime_action":                  "Click the app's send or search button instead of submit.",
	"node_disabled":                  "The control is disabled; something else on screen must be completed first.",
	"notification_changed":           "Call phone_notifications again and use the new reply_key.",
	"notification_gone":              "Call phone_notifications again; open the app if the conversation has no notification.",
	"not_replyable":                  "Open the app to reply instead.",
	"duplicate_suspected":            "Pass allow_duplicate:true only if repeating the message is intended.",
	"in_flight":                      "Repeat the same call shortly to get the first call's result.",
	"ambiguous_app":                  "Call again with one of candidates[].package.",
	"app_not_found":                  "Use phone_list_apps to find the package.",
	"deep_link_not_allowed":          "Pass allow_deep_link:true if opening an app link is intended.",
	"accessibility_disabled":         "Ask the user to enable AgentHand under Settings > Accessibility.",
	"accessibility_not_bound":        "The accessibility toggle is ON, but Android unbound the service. Ask the user to toggle AgentHand OFF and back ON under Settings > Accessibility.",
	"notification_listener_disabled": "Ask the user to enable notification access for AgentHand.",
	"bridge_unreachable":             "Nothing was sent. The phone app is restarting; retry in a few seconds.",
	"insufficient_scope":             "Nothing was sent. This connection can only read. To control the phone, the user has to remove the AgentHand server from this client, add it again and approve it with the phone:control scope.",
	"bridge_unverified":              "Nothing was sent. The phone app is restarting; retry in a few seconds. If it keeps failing, ask the user to open the AgentHand app.",
	"blocked_app":                    "This app is protected by Sensitive App Guard in the AgentHand settings on the phone, so its screen is neither read nor touched. Leave it with phone_global_action home or phone_open_app; only the user can change the setting.",
	"operation_id_conflict":          "Nothing was sent. This operation_id was already used for a different reply. Use a new operation_id for each new message, and repeat an id only to retry the very same call.",
	"blocked_notification":           "A notification from an app protected by Sensitive App Guard is showing (notification shade, lock screen or a banner), so no screenshot is taken. phone_get_tree still reads this screen with that notification left out. Close the shade or wait for the banner to go, then retry.",
	"protected_ui":                   "Leave this screen with phone_global_action home or phone_open_app. Its tree can still be read with phone_get_tree; the pairing code is never included.",
	"paused":                         "AgentHand is paused on the phone. Ask the user to tap Resume in the AgentHand app.",
	"manual_takeover":                "The user is manually controlling the virtual display. Wait until they hand control back.",
	"app_in_use_on_main":             "The target app is currently open on the user's main screen. Ask the user or operate it only when not foregrounded on main.",
	"virtual_display_unavailable":    "Nothing was sent. Background virtual display is enabled, but the shell helper (Shizuku/Root/ADB) is disconnected. Ask the user to open AgentHand and reconnect it, or disable Background Virtual Display in Settings.",
	"virtual_display_not_active":     "Nothing was sent. Virtual display mode is enabled, but no virtual display session is active. Call phone_open_app first to launch an app on the virtual display, or switch execution mode to main_screen.",
	"confirmation_required":          "Nothing was sent. This high-risk action requires the phone owner's confirmation. Show approval_url to the user and retry with approval_id after they approve.",
	"approval_required":              "Nothing was sent. Switching execution mode requires the phone owner's confirmation. Show approval_url to the user and retry with approval_id after they approve.",
	"shell_required":                 "Nothing was sent. Closing background apps requires the Shizuku/Shell helper to be connected. Ask the user to start Shizuku and open AgentHand.",
	"protected_app":                  "Nothing was sent. This app is a protected system, persistent, launcher, IME, Shizuku, or AgentHand app and cannot be force-stopped.",
	"close_failed":                   "The Shell helper could not force-stop the target app. Verify Shizuku is running and retry, or check phone_status.",
	"local_agent_not_configured":     "Enable and configure Local Fast Agent (DeepSeek, MiniCPM, Ollama, etc.) in AgentHand Settings > Local Fast Agent, or use step-by-step tools instead.",
	"local_agent_llm_error":          "The configured fast model returned an error or was unreachable. Check the Base URL, model name, API key, and network connectivity in AgentHand Settings.",
	"local_agent_bad_response":       "The configured fast model did not return valid JSON actions. Try a stronger instruction-following model (e.g. deepseek-chat) or use step-by-step tools.",
	"set_text_failed":                "The field rejected direct text injection (ACTION_SET_TEXT and IME commit). For password fields, ask the user to type locally.",
	"paste_failed":                   "Both direct text injection and clipboard paste fallback failed (see paste_stage). Focus the editor manually or inspect with phone_screenshot.",
	"paste_unverified":               "Clipboard paste key was dispatched after ACTION_PASTE was rejected, but node text did not update. Inspect with phone_screenshot before retrying to avoid duplicate paste.",
}

// hiddenProtectedNote explains rows that are missing from a tree: content of a
// protected app shown outside its own windows, such as its notifications.
const hiddenProtectedNote = "content of an app protected by Sensitive App Guard (such as its notifications) is on this screen and was left out of the tree."

// blockedScreenNote replaces the tree of a screen an input led into but that
// Sensitive App Guard does not let the client see.
const blockedScreenNote = "this screen belongs to an app protected by Sensitive App Guard and is not shown. Leave it with phone_global_action home or phone_open_app."

const unknownHint = "The input may have been delivered. Check the screen and phone_status.last_actions before retrying."

// noScreenHints replace the errorHints that point at an attached screen,
// for a result that carries none (return_tree:false, a script step).
var noScreenHints = map[string]string{
	"no_match":   "Read the screen (phone_get_tree, or read() in a script) for the exact text, or scroll with until_text.",
	"stale_node": "Read the screen again (phone_get_tree, or read() / find() in a script) and use a node_id from it.",
}

// hintFor is the hint for code in a result m (which may be nil).
func hintFor(code string, m map[string]any) string {
	if h, ok := noScreenHints[code]; ok && !hasScreen(m) {
		return h
	}
	return errorHints[code]
}

func hasScreen(m map[string]any) bool {
	if _, ok := m["screen"]; ok {
		return true
	}
	_, ok := m["screen_summary"]
	return ok
}

func addHint(m map[string]any, code string) {
	if _, has := m["hint"]; has {
		return
	}
	if code == "ime_unverified" && m["outcome"] == outcomeUnknown {
		m["hint"] = "Text or selection may have changed. Inspect the field with phone_screenshot before any retry. Repeating append can duplicate text."
	} else if code == "paste_unverified" && m["outcome"] == outcomeUnknown {
		m["hint"] = errorHints["paste_unverified"]
	} else if m["outcome"] == outcomeUnknown && code != "in_flight" {
		m["hint"] = unknownHint
	} else if h := hintFor(code, m); h != "" {
		m["hint"] = h
	}
}

// compactJSON marshals without indentation or HTML escaping: tool results are
// read by a model, where every byte of padding is paid for in tokens.
func compactJSON(v any) []byte {
	var b bytes.Buffer
	enc := json.NewEncoder(&b)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return []byte("null")
	}
	return bytes.TrimRight(b.Bytes(), "\n")
}

var (
	leadKeys = []string{"outcome", "error_code", "error", "hint"}
	tailKeys = []string{"candidates", "screen", "screen_summary"}
)

// marshalResult writes the verdict first and the bulky parts last.
func marshalResult(m map[string]any) string {
	placed := map[string]bool{}
	for _, k := range leadKeys {
		placed[k] = true
	}
	for _, k := range tailKeys {
		placed[k] = true
	}
	var middle []string
	for k := range m {
		if !placed[k] {
			middle = append(middle, k)
		}
	}
	sort.Strings(middle)

	var b bytes.Buffer
	b.WriteByte('{')
	first := true
	for _, group := range [][]string{leadKeys, middle, tailKeys} {
		for _, k := range group {
			v, ok := m[k]
			if !ok {
				continue
			}
			if !first {
				b.WriteByte(',')
			}
			first = false
			b.Write(compactJSON(k))
			b.WriteByte(':')
			b.Write(compactJSON(v))
		}
	}
	b.WriteByte('}')
	return b.String()
}

func field(v any) string {
	if v == nil {
		return "?"
	}
	return fmt.Sprint(v)
}

// renderScreen prints a compact screen: one metadata line, one windows line,
// then the tree the phone already formatted, one node per line.
func renderScreen(sc map[string]any) string {
	var b strings.Builder
	fmt.Fprintf(&b, "screen: package=%s", field(sc["package"]))
	if tp, _ := sc["tree_package"].(string); tp != "" {
		fmt.Fprintf(&b, " tree_package=%s", tp)
	}
	fmt.Fprintf(&b, " screen_on=%s is_locked=%s ime_visible=%s truncated=%s nodes=%s",
		field(sc["screen_on"]), field(sc["is_locked"]), field(sc["ime_visible"]),
		field(sc["truncated"]), field(sc["node_count"]))
	if dm, _ := sc["display_mode"].(string); dm != "" {
		fmt.Fprintf(&b, " display_mode=%s", dm)
	}
	if om, ok := sc["omitted"]; ok {
		fmt.Fprintf(&b, " omitted=%s", field(om))
	}
	hidden, hasHidden := sc["hidden_protected"]
	if hasHidden {
		fmt.Fprintf(&b, " hidden_protected=%s", field(hidden))
	}
	screenErr, _ := sc["error"].(string)
	if screenErr != "" {
		fmt.Fprintf(&b, " error=%s", screenErr)
	}
	if ws, _ := sc["windows"].([]any); len(ws) > 0 {
		b.WriteString("\nwindows:")
		for i, raw := range ws {
			w, _ := raw.(map[string]any)
			if w == nil {
				continue
			}
			if i > 0 {
				b.WriteString(" |")
			}
			fmt.Fprintf(&b, " %s", field(w["type"]))
			if pkg, _ := w["package"].(string); pkg != "" {
				fmt.Fprintf(&b, " %s", pkg)
			}
			if title, _ := w["title"].(string); title != "" {
				fmt.Fprintf(&b, " %q", title)
			}
			if bounds, ok := w["bounds"]; ok {
				b.WriteByte(' ')
				b.Write(compactJSON(bounds))
			}
			if w["active"] == true {
				b.WriteString(" active")
			}
		}
	}
	if tree, _ := sc["tree"].(string); tree != "" {
		b.WriteByte('\n')
		b.WriteString(tree)
	}
	if screenErr == "blocked_app" {
		b.WriteString("\nnote: " + blockedScreenNote)
	}
	if hasHidden {
		b.WriteString("\nnote: " + hiddenProtectedNote)
	}
	return b.String()
}

// renderToolResult turns a bridge result into the tool's text. A result that
// carries an error_code is a tool error.
func renderToolResult(raw json.RawMessage) (string, bool) {
	return ((*App)(nil)).renderToolResultForClient("", "", nil, raw)
}

func renderResultMap(m map[string]any) (string, bool) {
	return ((*App)(nil)).renderResultMapForClient("", "", nil, m)
}
