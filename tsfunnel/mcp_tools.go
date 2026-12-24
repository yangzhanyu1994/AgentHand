package main

// mcpInstructions is sent once at initialize; keep it within 150 words.
const mcpInstructions = "AgentHand drives a real Android phone. " +
	"Input tools return `outcome`: `sent` (delivered once), `not_sent` (rejected before delivery; fix `error_code`/`hint`, then retry) or `unknown` (may have been delivered: check the screen or `phone_status.last_actions` first, never blindly resend). " +
	"Screens come as a compact tree, `[node_id] Class \"text\" #res_id flags [l,t,r,b]`, or an incremental `screen_diff` where unchanged nodes keep their `node_id` (pass `full:true` or call `phone_get_tree` for the full tree; stale IDs fail with `stale_node`). " +
	"Input tools return the settled screen (`return_tree:false` skips it). " +
	"Use `phone_navigate` for Amap main-screen navigation, `phone_agent` for multi-step tasks, `phone_batch` for known steps, `phone_script` for loops, `phone_wait` over polling, and `phone_read_list` for lists. " +
	"`phone_reply_notification` answers without opening the app; an `operation_id` makes retries idempotent. " +
	"Finish background tasks with `phone_close_app` to close apps and the virtual display (or `phone_global_action` home to keep them running)."

type toolSpec struct {
	action   string
	mutating bool
	screen   screenUse
	// local tools run in tsfunnel (the script tools) instead of being one
	// phone action. Their steps are checked one by one, so they are listed
	// for read-only tokens too.
	local bool
}

var toolActions = map[string]toolSpec{
	"phone_status":             {"status", false, screenNone, false},
	"phone_get_tree":           {"get_tree", false, screenRead, false},
	"phone_screenshot":         {"screenshot", false, screenRead, false},
	"phone_wait":               {"wait", false, screenRead, false},
	"phone_list_apps":          {"list_apps", false, screenNone, false},
	"phone_notifications":      {"get_notifications", false, screenNone, false},
	"phone_click":              {"click", true, screenControl, false},
	"phone_type":               {"type", true, screenControl, false},
	"phone_scroll":             {"scroll", true, screenControl, false},
	"phone_global_action":      {"global_action", true, screenControl, false},
	"phone_open_app":           {"open_app", true, screenControl, false},
	"phone_close_app":          {"close_app", true, screenNone, false},
	"phone_open_url":           {"open_url", true, screenControl, false},
	"phone_reply_notification": {"reply_notification", true, screenNone, false},
	"phone_read_list":          {"read_list", true, screenControl, false},
	"phone_script":             {"", false, screenControl, true},
	"phone_run_script":         {"", false, screenControl, true},
	"phone_scripts":            {"", false, screenNone, true},
	"phone_batch":              {"", false, screenControl, true},
	"phone_agent":              {"", false, screenControl, true},
	"phone_navigate":           {"", true, screenControl, true},
	"phone_set_execution_mode": {"", true, screenNone, true},
	"call_status":              {"call_status", false, screenNone, false},
	"call_summaries":           {"call_summaries", false, screenNone, false},
	"call_dial":                {"call_dial", true, screenNone, false},
	"call_answer":              {"call_answer", true, screenNone, false},
	"call_hangup":              {"call_hangup", true, screenNone, false},
	"call_tasks":               {"call_tasks", true, screenNone, false},
}

// readOnlyTools is the tool list for a token without the control scope.
func readOnlyTools() []map[string]any {
	var out []map[string]any
	for _, tool := range mcpTools {
		name, _ := tool["name"].(string)
		if spec, ok := toolActions[name]; ok && !spec.mutating {
			out = append(out, tool)
		}
	}
	return out
}

func schema(required []string, props map[string]any) map[string]any {
	s := map[string]any{"type": "object", "properties": props}
	if len(required) > 0 {
		s["required"] = required
	}
	return s
}

func prop(typ, desc string) map[string]any {
	p := map[string]any{"type": typ}
	if desc != "" {
		p["description"] = desc
	}
	return p
}

func enumProp(desc string, values ...string) map[string]any {
	p := prop("string", desc)
	p["enum"] = values
	return p
}

var screenshotIDProp = prop("string", "With coord_space screenshot, pass the source JPEG's screenshot_id to reject coordinates from an older capture.")
var returnTreeProp = prop("boolean", "Default true: wait for the screen to settle and return the fresh tree. false returns immediately without one.")
var fullTreeProp = prop("boolean", "Default false. true forces the full tree instead of an incremental screen_diff.")
var finishVirtualProp = prop("boolean", "Default false. Set true only when this batch is guaranteed to be the final step (no further reading or taps needed) to close the background virtual display immediately.")

// withinProp limits a selector to the inside of a container.
var withinProp = map[string]any{
	"description": "Only match inside this container: a string matched against an ancestor's text or description (or \"#res_id\"), or an object {text, desc, res_id, class}. A list row's label works too: the row holding it is searched.",
	"type":        []string{"string", "object"},
}

func selectorProp(desc string) map[string]any {
	return map[string]any{
		"type":        "object",
		"description": desc,
		"properties": map[string]any{
			"text":       prop("string", ""),
			"desc":       prop("string", ""),
			"hint":       prop("string", ""),
			"text_regex": prop("string", ""),
			"res_id":     prop("string", ""),
			"class":      prop("string", ""),
			"within":     withinProp,
			"index":      prop("integer", ""),
		},
	}
}

var scriptArgsProp = map[string]any{"type": "object", "description": "Values the script reads as the frozen global `args`."}

var mcpTools = []map[string]any{
	{
		"name":        "phone_status",
		"description": "Phone state: physical main screen state (screen_on, is_locked, main_screen_on, main_is_locked), execution_mode (virtual_display, main_screen_fallback, or main_screen), virtual_display_enabled/ready/active, can_operate_while_locked, ime_visible, screen_size, foreground_package, main_foreground_package, virtual_foreground_package, top windows, service health (accessibility_enabled, accessibility_setting_enabled, notification_listener_enabled, battery_optimization_ignored, post_notifications_granted, plus issues[] with code and user_action only when user attention is needed), sensitive_app_active, screen_lease, queue (active operation and waiting high/normal tasks), scripts, and last_actions.",
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_get_tree",
		"description": "The current screen as a compact tree, one line per node: [node_id] Class \"text\" desc=\"…\" hint=\"…\" #res_id flags [left,top,right,bottom]. Labels inside a clickable row are folded into that row's line. Password values are never shown. node_ids are valid only until the next tree is returned, and every input tool returns one, so this is rarely needed right after an input.",
		"inputSchema": schema(nil, map[string]any{
			"format":           enumProp("compact (default) or json (one object per node).", "compact", "json"),
			"only_interactive": prop("boolean", "Default true: interactive or labeled nodes only. false also lists bare containers."),
			"max_nodes":        prop("integer", "Default 120 (10-300). Over the cap, text-only nodes are dropped first and truncated=true."),
			"diff":             prop("boolean", "Default false. true returns an incremental screen_diff when possible."),
			"full":             fullTreeProp,
		}),
	},
	{
		"name":        "phone_screenshot",
		"description": "Visual fallback: a JPEG of the screen, for when the tree is empty or not enough (canvas, WebView, images). Zoom with center_x, center_y and zoom, or specify crop. Each capture replaces the previous image. For phone_click or phone_scroll, pass image pixels with coord_space:\"screenshot\" and the returned screenshot_id.",
		"inputSchema": schema(nil, map[string]any{
			"max_width":     prop("integer", "Max width in pixels (default 540, clamped to 240-1080)."),
			"quality":       prop("integer", "JPEG quality 30-95 (default 75)."),
			"grid_step":     map[string]any{"type": "integer", "minimum": 10, "maximum": 200, "description": "Grid spacing in returned image pixels (10-200). Enables the grid. Omit for automatic spacing with grid:true."},
			"center_x":      prop("integer", "Zoom center X. Supply center_y and zoom too. Do not combine with crop."),
			"center_y":      prop("integer", "Zoom center Y in the same coordinate space as center_x."),
			"zoom":          map[string]any{"type": "number", "minimum": 1, "maximum": 16, "description": "Divide the source width and height by this factor (1–16). Near edges the region shifts inward. Read the returned crop in screen pixels."},
			"coord_space":   enumProp("Zoom center in screen pixels (default) or the latest JPEG. With screenshot, zoom is relative to that image, even a crop.", "screen", "screenshot"),
			"screenshot_id": screenshotIDProp,
			"crop": map[string]any{
				"type":        "object",
				"description": "Zoom into a rectangle, scaled to max_width with height capped at 2400. Use coord_space:screenshot inside crop for the last JPEG. Click using coordinates local to the new image.",
				"required":    []string{"x", "y", "width", "height"},
				"properties": map[string]any{
					"x":             map[string]any{"type": "integer", "minimum": 0, "description": "Left edge."},
					"y":             map[string]any{"type": "integer", "minimum": 0, "description": "Top edge."},
					"width":         map[string]any{"type": "integer", "minimum": 1},
					"height":        map[string]any{"type": "integer", "minimum": 1},
					"screenshot_id": screenshotIDProp,
					"coord_space":   enumProp("Rectangle in screen pixels (default) or pixels of this client's last screenshot.", "screen", "screenshot"),
				},
			},
			"grid": prop("boolean", "Label the returned JPEG in image pixels. Default false, or true when grid_step is supplied."),
		}),
	},
	{
		"name":        "phone_click",
		"description": "Click one target, delivered exactly once. Select by node_id (preferred), x/y, or a selector: text, desc, text_regex, res_id, class, within, index (all given keys must match). When several distinct targets match and no index is given nothing is clicked: the result is not_sent / ambiguous_selector with candidates[].node_id to choose from. Returns the settled screen with window_changed and app_changed, which describe what the click led to and are not errors.",
		"inputSchema": schema(nil, map[string]any{
			"node_id":           prop("integer", "node_id from the latest tree."),
			"text":              prop("string", "Visible text or content description; an exact (case-insensitive) match wins over a substring match."),
			"desc":              prop("string", "Content description; exact match wins over substring."),
			"text_regex":        prop("string", "Java regular expression searched in the text or description."),
			"res_id":            prop("string", "Resource id, short (\"send\") or full (\"pkg:id/send\")."),
			"class":             prop("string", "Class name, short (\"EditText\") or full."),
			"within":            withinProp,
			"index":             prop("integer", "0-based index among the matches in reading order (top to bottom, then left to right)."),
			"x":                 prop("integer", ""),
			"y":                 prop("integer", ""),
			"screenshot_id":     screenshotIDProp,
			"coord_space":       enumProp("What x/y are measured in: screen pixels (default) or pixels of this client's latest image, relative to its top-left even for a crop.", "screen", "screenshot"),
			"long_click":        prop("boolean", ""),
			"return_screenshot": prop("boolean", "After a sent click, wait for settling and include a fresh full-screen JPEG (Android 11+). Use screenshot.screenshot_id for the next image action. On screenshot_error the click was sent, so never repeat it just to get an image. Default false."),
			"return_tree":       prop("boolean", "Return the settled tree (default true). Set false with return_screenshot:true for image only."),
			"full":              fullTreeProp,
		}),
	},
	{
		"name":        "phone_type",
		"description": "Set the text of the focused input field, of node_id, or of the field the target selector names (any Unicode text). Replaces text by default; append:true adds to it. Node edits report value and any prior value_before except passwords. Check value_matches (null if unverified, length only for password nodes). submit:true then triggers the field's IME action (search/go/send/done), and text may be omitted for node-based submission only. If submit_sent is true, do not repeat just because submit_effect is none_observed. A multiline chat box has no IME action: you get submit_sent:false with submit_reason:\"no_ime_action\", so click the app's send button. With no focused field the default is not_sent / no_focused_field with candidates.",
		"inputSchema": schema(nil, map[string]any{
			"text":         prop("string", "Text to enter. Required for direct IME input. Optional for submit on an editable node."),
			"node_id":      prop("integer", "Input field from the latest tree. Default: the focused field."),
			"target":       selectorProp("Selector for the input field instead of node_id: {text, desc, hint, text_regex, res_id, class, within, index}."),
			"append":       prop("boolean", "Add to the existing text instead of replacing it."),
			"ime_fallback": prop("boolean", "Opt in on Android 13+ when the keyboard is visible but there is no editable node. Omit node_id and target. Requires text and a verifiable non-password text editor. ime_direct omits values and submits only verified edits. Default false."),
			"submit":       prop("boolean", "Trigger the field's IME action after typing."),
			"return_tree":  returnTreeProp,
			"full":         fullTreeProp,
		}),
	},
	{
		"name":        "phone_scroll",
		"description": "Scroll by direction (\"down\" reveals content further down), optionally inside the scrollable node_id. With until_text it keeps scrolling until that text is visible (found:true, match.node_id), the list ends (reached_end) or max_scrolls / the 12s budget runs out (budget_exhausted); text inside input fields does not count. Or swipe with x1,y1,x2,y2 in screen pixels or the latest JPEG.",
		"inputSchema": schema(nil, map[string]any{
			"direction":     enumProp("Default down.", "down", "up", "left", "right"),
			"node_id":       prop("integer", "Scrollable node from the latest tree. Default: the largest one."),
			"until_text":    prop("string", "Stop as soon as this text (or description) is visible."),
			"exact":         prop("boolean", "With until_text: require an exact match (case-insensitive) instead of a substring match. Default false."),
			"max_scrolls":   prop("integer", "With until_text: default 8, max 25."),
			"screenshot_id": screenshotIDProp,
			"coord_space":   enumProp("Swipe endpoints in screen pixels (default) or pixels local to the latest JPEG, including crops.", "screen", "screenshot"),
			"x1":            prop("integer", "Coordinate swipe start x; use with y1, x2, y2 instead of direction."),
			"y1":            prop("integer", ""),
			"x2":            prop("integer", ""),
			"y2":            prop("integer", ""),
			"duration_ms":   prop("integer", "Coordinate swipe duration (default 300, max 3000)."),
			"return_tree":   returnTreeProp,
			"full":          fullTreeProp,
		}),
	},
	{
		"name":        "phone_wait",
		"description": "Wait up to timeout_ms until every given condition holds, then return the screen: text is visible, text_gone is no longer visible, package is the foreground app, a node matching the selector keys (desc, hint, text_regex, res_id, class, within; with text too when one is given) is visible. Set exact:true to require exact (case-insensitive) text matching instead of substring matching. matched:false with budget_exhausted:true means it timed out. Use this instead of polling phone_get_tree. Plain text inside input fields does not count; a selector key such as hint or res_id can name a field.",
		"inputSchema": schema(nil, map[string]any{
			"text":        prop("string", "Text or description that must be visible."),
			"text_gone":   prop("string", "Text or description that must have disappeared."),
			"exact":       prop("boolean", "Require an exact match (case-insensitive) for text / text_gone instead of a substring match. Default false."),
			"package":     prop("string", "Package that must be in the foreground."),
			"desc":        prop("string", ""),
			"hint":        prop("string", ""),
			"text_regex":  prop("string", ""),
			"res_id":      prop("string", ""),
			"class":       prop("string", ""),
			"within":      withinProp,
			"timeout_ms":  prop("integer", "Default 5000, max 10000."),
			"return_tree": prop("boolean", "Default true. false returns only matched / waited_ms."),
			"full":        fullTreeProp,
		}),
	},
	{
		"name":        "phone_global_action",
		"description": "System action: back, home, recents, notifications (open the shade) or wake. wake reports honestly whether the screen came on and cannot unlock a locked phone. In background virtual display mode, call action:\"home\" with return_tree:false after confirming the final result to close the virtual display immediately.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action":      enumProp("", "back", "home", "recents", "notifications", "wake"),
			"return_tree": returnTreeProp,
			"full":        fullTreeProp,
		}),
	},
	{
		"name":        "phone_list_apps",
		"description": "List installed launchable apps (name and package), optionally filtered by query.",
		"inputSchema": schema(nil, map[string]any{
			"query": prop("string", ""),
		}),
	},
	{
		"name":        "phone_open_app",
		"description": "Launch an app by package or display name (e.g. \"com.android.chrome\" or \"Chrome\") and wait for it: launched tells whether it reached the foreground. Wakes the screen first; a locked phone gives not_sent / device_locked, several matching apps give ambiguous_app with candidates, and an app covered by Sensitive App Guard gives blocked_app.",
		"inputSchema": schema([]string{"app"}, map[string]any{
			"app":            prop("string", ""),
			"on_main_screen": prop("boolean", "Default false. When true, launch directly on the phone's main screen foreground for this call only (ideal for navigation/music/displaying to the user) without changing global virtual display mode."),
			"return_tree":    returnTreeProp,
			"full":           fullTreeProp,
		}),
	},
	{
		"name":        "phone_close_app",
		"description": "Force-stop background app(s) via Shizuku/Shell helper and remove their non-main task cards to prevent idle battery drain. Pass app for one app, apps for up to 20 apps, or omit arguments (or set all_opened:true) to close all apps opened in recent background virtual-display sessions (last 10 min). Protects system/persistent apps, AgentHand, Shizuku, default launcher, IMEs, Sensitive App Guard apps, and any app currently visible on the user's main screen. Automatically finishes and closes the virtual display when closing its active app or all_opened (override with close_virtual_display).",
		"inputSchema": schema(nil, map[string]any{
			"app": prop("string", "Single app display name or package name to force-stop."),
			"apps": map[string]any{
				"type":        "array",
				"maxItems":    20,
				"description": "Up to 20 app display names or package names to force-stop.",
				"items":       map[string]any{"type": "string"},
			},
			"all_opened":            prop("boolean", "Force-stop all apps opened in recent background virtual-display sessions (default true when app and apps are omitted)."),
			"close_virtual_display": prop("boolean", "Whether to finish and close the active virtual display. Defaults to true when closing its active app or all_opened."),
		}),
	},
	{
		"name":        "phone_open_url",
		"description": "Open an http(s) URL with the phone's default handler and return the resulting screen. App schemes (e.g. geo: or spotify:) need allow_deep_link:true; intent:, file: and content: URLs are always refused.",
		"inputSchema": schema([]string{"url"}, map[string]any{
			"url":             prop("string", ""),
			"allow_deep_link": prop("boolean", "Allow a non-http(s) app scheme."),
			"on_main_screen":  prop("boolean", "Default false. When true, open directly on the phone's main screen foreground for this call only (e.g. amap navigation deep links) without changing global virtual display mode."),
			"return_tree":     returnTreeProp,
			"full":            fullTreeProp,
		}),
	},
	{
		"name":        "phone_notifications",
		"description": "Recent notifications, captured in real time even with the screen off (chat messages included). Replyable ones carry a reply_key bound to that conversation. Notifications from apps covered by Sensitive App Guard are left out.",
		"inputSchema": schema(nil, map[string]any{
			"package_filter": prop("string", ""),
			"limit":          prop("integer", "Default 30, max 100."),
			"only_replyable": prop("boolean", ""),
		}),
	},
	{
		"name":        "phone_reply_notification",
		"description": "Reply through a notification's inline reply (RemoteInput) without opening the app or the screen. If the reply_key no longer names the same conversation the result is not_sent / notification_changed or notification_gone: read phone_notifications again. The same message to the same conversation within 60s is refused (duplicate_suspected) unless allow_duplicate. Pass a unique operation_id so a retry returns the first result instead of sending twice; an id is yours alone and stands for one message, so reusing it for another message gives not_sent / operation_id_conflict. app_acknowledged tells whether the app updated its notification within 2s of delivery.",
		"inputSchema": schema([]string{"reply_key", "message"}, map[string]any{
			"reply_key":       prop("string", "From phone_notifications."),
			"message":         prop("string", ""),
			"operation_id":    prop("string", "Idempotency key chosen by the caller."),
			"allow_duplicate": prop("boolean", "Send even if this exact message just went to the same conversation."),
		}),
	},
	{
		"name":        "phone_read_list",
		"description": "Collect the rows of a scrolling list in one call: reads the visible rows, scrolls, and merges each new screen with the last one (rows already seen are not repeated, repeated short texts in new rows are kept) until the list ends, max_scrolls or max_items is reached, a stop condition matches, or the foreground app changes (stopped_by app_changed: it never scrolls another app). Returns items[] {text, desc, res_id, class, bounds, group?} in on-screen order, count, scrolls, reached_end, stopped_by and truncated. Rows of apps protected by Sensitive App Guard are never read.",
		"inputSchema": schema(nil, map[string]any{
			"direction":      enumProp("Default down.", "down", "up"),
			"max_scrolls":    prop("integer", "Default 10, 0-30."),
			"max_items":      prop("integer", "Default 100, 1-500."),
			"within":         withinProp,
			"item_res_id":    prop("string", "Only rows with this resource id; their text is the row's labels joined with \" | \"."),
			"stop_on_text":   prop("string", "Stop after the screen where a row shows this text."),
			"exact":          prop("boolean", "With stop_on_text: exact (case-insensitive) match. Default false."),
			"stop_regex":     prop("string", "Stop after the screen where a row matches this Java regular expression."),
			"group_selector": map[string]any{"type": []string{"string", "object"}, "description": "Rows matching this (a text, or {text, desc, text_regex, res_id, class}) are section headers such as dates: they are not returned as items, and the rows after one carry its text as group."},
			"return_tree":    prop("boolean", "Default false. true attaches the final screen."),
		}),
	},
	{
		"name":        "phone_script",
		"description": "Run a synchronous JavaScript (ES5.1+, no async) on the phone in one call; `return` gives result. Use it once the path is known, for multi-step flows, loops and branching; under the default run_approve_save policy it runs at once. Globals: status(), read(opts) (screen json, nodes[]), find(selector) -> {count, matches[]} (each node's own text/desc; read() folds a row's labels into 'a | b'), click(target, opts), type(text, opts), scroll(direction|opts, opts), wait(text|selector, opts), globalAction(name), openApp(app), openUrl(url, opts), apps(query), notifications(opts), replyNotification(opts), readList(opts), readField(selector, {take, regex, index}), sleep(ms <= 5000), log()/console.log(), output(key, value), args. Take screenshots outside the script with phone_screenshot or phone_click with return_screenshot:true. click and scroll accept coord_space and screenshot_id. type accepts ime_fallback. A selector is a text string or {text, desc, hint, text_regex, res_id, class, within, index}. Inputs wait for the settled tree; pass {return_tree:false} only for taps that change no screen. Return the final state (return read(), or the last click()). A failing step throws an Error with code/outcome/hint/result you may catch (e.g. optional popups). The script stops for good on timeout, pause, an unknown outcome, the input cap, or blocked_app / protected_ui / device_locked / insufficient_scope. Returns {ok, outcome, result, outputs, logs, calls, mutating_calls, duration_ms, error_code?, error?, failed_call?, screen_summary?}; outcome covers inputs only (not_sent: none was delivered, also after a successful read-only script). With phone:read only, input functions fail with insufficient_scope. The owner's script policy may answer script_policy_blocked with an approval_url for the user; retry with approval_id once they approve.",
		"inputSchema": schema([]string{"code"}, map[string]any{
			"code":        prop("string", "Script body (max 32 KiB). Top-level return is allowed."),
			"args":        scriptArgsProp,
			"timeout_ms":  prop("integer", "Default 30000, max 60000."),
			"approval_id": prop("string", "From an earlier script_policy_blocked answer, after the user approved it."),
		}),
	},
	{
		"name":        "phone_run_script",
		"description": "Run a saved script by name (see phone_scripts) with the same API and result as phone_script. It must be enabled and approved by the owner; otherwise the answer carries an approval_url for the user, and you retry with approval_id.",
		"inputSchema": schema([]string{"name"}, map[string]any{
			"name":        prop("string", ""),
			"args":        scriptArgsProp,
			"timeout_ms":  prop("integer", "Default 30000, max 60000."),
			"approval_id": prop("string", ""),
		}),
	},
	{
		"name":        "phone_scripts",
		"description": "Manage saved scripts. list and get read them (get includes code). save {name, code, description} and delete {name} need phone:control and, unless the owner's policy is full, the owner's approval: the answer then carries an approval_url for the user, and you retry with approval_id. Names match ^[a-z0-9][a-z0-9_-]{0,63}$.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action":      enumProp("", "list", "get", "save", "delete"),
			"name":        prop("string", ""),
			"description": prop("string", "Up to 500 characters; default: the code's first // comment."),
			"code":        prop("string", "For save."),
			"approval_id": prop("string", ""),
		}),
	},
	{
		"name":        "phone_batch",
		"description": "Execute up to 20 phone actions sequentially in a single round trip (no JS needed). Intermediate steps automatically skip reading the screen tree (return_tree:false) for maximum speed, returning only the settled final screen (or the screen where an error occurred).",
		"inputSchema": schema([]string{"steps"}, map[string]any{
			"steps": map[string]any{
				"type":        "array",
				"minItems":    1,
				"maxItems":    20,
				"description": "Ordered list of step objects. Each object requires `action` (open_app, close_app, open_url, click, type, scroll, wait, wait_for, global_action, get_tree, read_list, or sleep) plus that action's fields (and optional retries 0..2, retry_delay_ms 0..2000).",
				"items": map[string]any{
					"type": "object",
					"required": []string{"action"},
					"properties": map[string]any{
						"action":         prop("string", "Action name: open_app, close_app, open_url, click, type, scroll, wait, wait_for, global_action, get_tree, read_list, or sleep."),
						"retries":        map[string]any{"type": "integer", "minimum": 0, "maximum": 2, "description": "Auto-retries (0-2) on not_sent/read transient failures (never retries outcome=unknown)."},
						"retry_delay_ms": map[string]any{"type": "integer", "minimum": 0, "maximum": 2000, "description": "Wait milliseconds before retrying (default 400)."},
					},
				},
			},
			"stop_on_error":   prop("boolean", "Default true: stop immediately on the first failed step. Set false to continue past non-fatal errors (e.g. optional popup dismissals)."),
			"default_retries": map[string]any{"type": "integer", "minimum": 0, "maximum": 2, "description": "Default retry count (0-2) per step when step.retries is omitted."},
			"return_tree":     prop("boolean", "Default true: attach the settled screen from the final step."),
			"tree_mode":       enumProp("Screen tree format for this batch: diff (default incremental when available) or full (complete tree).", "diff", "full"),
			"full":            fullTreeProp,
			"finish":          finishVirtualProp,
		}),
	},
	{
		"name":        "phone_set_execution_mode",
		"description": "Switch AgentHand execution mode between virtual_display (background virtual display) and main_screen (foreground physical display). Requires one-time confirmation by the phone owner via approval_url / approval_id.",
		"inputSchema": schema([]string{"mode"}, map[string]any{
			"mode":        enumProp("Target execution mode.", "virtual_display", "main_screen"),
			"approval_id": prop("string", "One-time approval_id obtained after the phone owner confirms on approval_url."),
		}),
	},
	{
		"name":        "phone_agent",
		"description": "Run an open-ended multi-step phone task locally inside AgentHand (e.g. searching, adding multiple verified items to cart, deleting wrong items, checking logistics, or owner-authorized skill replay / navigate_and_capture) using the owner-configured fast OpenAI-compatible model. Supports structured tasks with target binding (name/spec/price/quantity), optional structured skill_intent/skill_params, idempotency ledger, post-write verification gate, runtime macros (search/add_to_cart/set_quantity/delete_item/verify_items), Dynamic Island live progress, and resume_id continuation.",
		"inputSchema": schema(nil, map[string]any{
			"goal":         prop("string", "Task goal in natural language (max 2000 chars; required unless resume_id is provided)."),
			"app":          prop("string", "Optional app name or package to launch first (required when skill_intent is specified; skipped when resuming with resume_id)."),
			"resume_id":    prop("string", "Optional resume_id returned by an earlier max_steps/timeout/stalled/unverified call to continue remaining tasks without redoing completed ones."),
			"skill_intent": enumProp("Optional structured read-only skill intent (must be paired with skill_params and app; cannot be combined with resume_id or tasks).", "navigate_and_capture", "open_readonly_page", "search_list"),
			"skill_params": map[string]any{
				"type":        "object",
				"description": "Typed parameters for skill_intent (navigate_and_capture/open_readonly_page: page_key, optional display_mode; search_list: keyword, optional limit 1-20, optional display_mode).",
				"properties": map[string]any{
					"page_key":     enumProp("Target read-only page key.", "orders_list", "inbox_list", "search_results", "readonly_detail", "catalog_home"),
					"display_mode": enumProp("Target display mode (default virtual for navigate_and_capture; main requires on_main_screen=true).", "virtual", "main"),
					"keyword":      prop("string", "Search query text for search_list (1-80 chars)."),
					"limit":        map[string]any{"type": "integer", "minimum": 1, "maximum": 20, "description": "Maximum number of list items to read for search_list (1-20)."},
				},
			},
			"tasks": map[string]any{
				"type":        "array",
				"description": "Optional structured checklist of target items with constraints and verification rules.",
				"items": map[string]any{
					"type":     "object",
					"required": []string{"name"},
					"properties": map[string]any{
						"name":        prop("string", "Target item name."),
						"spec":        prop("string", "Expected specification/weight/size (e.g. '500g')."),
						"price":       prop("string", "Expected unit price (e.g. '39.9')."),
						"quantity":    map[string]any{"type": "integer", "minimum": 1, "description": "Expected quantity (default 1)."},
						"verify_mode": enumProp("Verification mode: cart (default), screen, or text.", "cart", "screen", "text"),
					},
				},
			},
			"verify_write": prop("boolean", "Default true: enforce post-write verification (e.g. cart details) before allowing status=done."),
			"max_steps":      map[string]any{"type": "integer", "minimum": 1, "maximum": 40, "description": "Max local decision steps (default 15, range 1-40)."},
			"timeout_ms":     map[string]any{"type": "integer", "minimum": 10000, "maximum": 240000, "description": "Overall local loop timeout in ms (default 48000 to stay safely under 60s MCP client read timeouts, range 10000-240000)."},
			"on_main_screen": prop("boolean", "Default false. When true, run this task directly on the phone's main screen foreground (e.g. starting Amap navigation or playing music for the user) without changing the global background virtual display mode; leave close_app=false so the app stays visible in foreground."),
			"close_app":      prop("boolean", "Default false. When true, force-stops the opened app and closes the virtual display once done (skipped on need_user, blocked_high_risk, or resumable exits)."),
		}),
	},
	{
		"name":        "phone_navigate",
		"description": "Navigate with Amap (高德地图) using its official URI deep link fast path (0 LLM calls when direct route/POI/Start Navigation matches) and automatic fallback to local phone_agent if needed. Defaults to on_main_screen:true so the navigation stays visible in the phone foreground without changing global virtual display mode.",
		"inputSchema": schema([]string{"destination"}, map[string]any{
			"destination":       prop("string", "Destination name or address (e.g. '丰德中路9号', '海淀大悦城')."),
			"lat":               map[string]any{"type": "number", "description": "Optional GCJ-02 destination latitude (must be paired with lon for direct route/navi)."},
			"lon":               map[string]any{"type": "number", "description": "Optional GCJ-02 destination longitude (must be paired with lat for direct route/navi)."},
			"mode":              enumProp("Travel mode (default driving).", "driving", "transit", "walking", "riding"),
			"start_now":         prop("boolean", "Default true: tap Start Navigation automatically; set false to stop at route preview."),
			"on_main_screen":    prop("boolean", "Default true: launch and keep navigation on the phone's main screen foreground without changing global virtual display mode."),
			"fallback_to_agent": prop("boolean", "Default true: automatically fall back to local phone_agent if the deep link fast path does not reach navigation."),
		}),
	},
	{
		"name":        "call_status",
		"description": "Cellular call companion status: answer mode, default_sim_slot, available sim_cards, audio probe, detail (always present: empty string when ready, or missing prerequisites), active call_id, incoming_tasks, scheduled_tasks, and recent call history with transcripts.",
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "call_summaries",
		"description": "Lightweight read/ack endpoint for completed AI call summaries and transcripts without running audio probes. Each summary includes deterministic summary_brief and extracted slots (outcome, pickup_codes, times, phone_numbers). Supports persisted ack_ids (returns immediately without waiting unless wait_after_ack:true) and optional long-polling (wait_ms up to 55000).",
		"inputSchema": schema(nil, map[string]any{
			"unread_only": prop("boolean", "Default true: return only summaries not yet acknowledged via ack_ids (oldest first). Set false to return recent summaries regardless of ack state."),
			"ack_ids": map[string]any{
				"type":        "array",
				"items":       map[string]any{"type": "string"},
				"description": "Optional call IDs to mark as acknowledged (persisted on device) before listing remaining summaries.",
			},
			"limit": map[string]any{
				"type":        "integer",
				"minimum":     1,
				"maximum":     100,
				"description": "Maximum number of summaries to return (default 20, max 100).",
			},
			"wait_ms": map[string]any{
				"type":        "integer",
				"minimum":     0,
				"maximum":     55000,
				"description": "Optional long-poll wait in milliseconds (0-55000, default 0). Ignored when ack_ids is non-empty unless wait_after_ack is true; otherwise waits until a call finishes or wait_ms elapses when unread_only is true and no unread summaries exist yet.",
			},
			"wait_after_ack": prop("boolean", "Default false. Set true to still long-poll up to wait_ms after acknowledging ack_ids."),
		}),
	},
	{
		"name":        "call_dial",
		"description": "Place or schedule an outbound cellular call with optional goal/opening for the on-device Volcengine voice assistant. Accepts a phone number or a saved contact name (with homophone-tolerant unique matching; returns candidates [{name, tail}] without dialing if ambiguous or not found). Carrier charges may apply.",
		"inputSchema": schema(nil, map[string]any{
			"number":       prop("string", "E.164/local digits to dial, or a saved contact name to resolve uniquely."),
			"contact_name": prop("string", "Alternative to number: resolve a saved contact display name (supports homophone fallback)."),
			"goal":         prop("string", "What the assistant should accomplish on this call."),
			"opening":      prop("string", "Custom opening line (overrides default greeting)."),
			"schedule_at":  prop("string", "Optional local schedule phrase or ISO-style datetime for later dialing."),
			"at_ms":        prop("integer", "Optional epoch milliseconds for scheduled dial."),
			"sim_slot": map[string]any{
				"type":        "integer",
				"minimum":     0,
				"maximum":     2,
				"description": "Optional SIM slot for dialing: 0 = use device default SIM setting (default), 1 = SIM 1, 2 = SIM 2.",
			},
		}),
	},
	{
		"name":        "call_tasks",
		"description": "Manage AI incoming-call handling tasks and scheduled outbound dial tasks (synced live with the phone's Call Tasks UI). Use action='create_incoming' when the user expects an incoming call (e.g. courier pickup, delivery, callback) and wants AI to handle it with specific instructions; use action='create_dial' (or call_dial with schedule_at) to schedule a future outbound call; use list / update_incoming / toggle_incoming / delete_incoming / update_dial / toggle_dial / cancel_dial / delete_dial to inspect, pause, edit, or cancel tasks.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action": map[string]any{
				"type":        "string",
				"enum":        []string{"list", "create_incoming", "update_incoming", "toggle_incoming", "delete_incoming", "create_dial", "update_dial", "toggle_dial", "cancel_dial", "delete_dial"},
				"description": "Task operation to perform.",
			},
			"task_id":      prop("string", "Existing task ID (required for update_*, toggle_*, cancel_dial, delete_*)."),
			"title":        prop("string", "Short task label for incoming tasks (e.g. 'Courier pickup')."),
			"number":       prop("string", "Target phone number (optional for incoming tasks; leave empty to match any incoming caller)."),
			"contact_name": prop("string", "Alternative to number: resolve a saved contact display name."),
			"instruction":  prop("string", "Specific instruction AI should follow when answering an incoming task (e.g. where the package is left)."),
			"goal":         prop("string", "Goal for an outbound scheduled call (or alias of instruction for incoming tasks)."),
			"opening":      prop("string", "Optional custom opening greeting."),
			"trigger_mode": map[string]any{
				"type":        "string",
				"enum":        []string{"IMMEDIATE", "TIMEOUT"},
				"description": "For incoming tasks: IMMEDIATE answers right away (default); TIMEOUT follows ring timeout.",
			},
			"one_shot":    prop("boolean", "For incoming tasks: default true (auto-complete after answering one matching call). Set false for recurring rule."),
			"enabled":     prop("boolean", "Enable or pause the task (defaults to true on creation; toggles current state if omitted on toggle_*)."),
			"schedule_at": prop("string", "For create_dial / update_dial: local schedule phrase or ISO datetime (e.g. '2026-12-20 15:00')."),
			"at_ms":       prop("integer", "For create_dial / update_dial: epoch milliseconds for scheduled dial."),
			"sim_slot": map[string]any{
				"type":        "integer",
				"minimum":     0,
				"maximum":     2,
				"description": "For create_dial / update_dial: 0 = device default SIM (default), 1 = SIM 1, 2 = SIM 2.",
			},
		}),
	},
	{
		"name":        "call_answer",
		"description": "Answer the ringing call identified by call_id from call_status using the configured AI assistant.",
		"inputSchema": schema([]string{"call_id"}, map[string]any{
			"call_id": prop("string", "call_id from call_status for the ringing call."),
		}),
	},
	{
		"name":        "call_hangup",
		"description": "Hang up the cellular call identified by call_id from call_status.",
		"inputSchema": schema([]string{"call_id"}, map[string]any{
			"call_id": prop("string", "call_id from call_status."),
		}),
	},
}

func init() {
	// 为所有操控型工具统一注入可选排队参数与高风险确认令牌参数，避免重复定义。
	for _, tool := range mcpTools {
		name, _ := tool["name"].(string)
		spec, ok := toolActions[name]
		if !ok {
			continue
		}
		sch, _ := tool["inputSchema"].(map[string]any)
		props, _ := sch["properties"].(map[string]any)
		if props == nil {
			continue
		}
		if spec.screen == screenControl {
			props["priority"] = enumProp("Queue priority when operations contend: normal (default) or high (jumps ahead of normal).", "normal", "high")
			props["wait_ms"] = map[string]any{
				"type":        "integer",
				"minimum":     0,
				"maximum":     60000,
				"description": "Max milliseconds to wait in queue if busy (default 20000 within same client; pass >0 to wait across clients).",
			}
		}
		if (spec.mutating && spec.screen == screenControl) || name == "phone_batch" || name == "phone_reply_notification" {
			props["approval_id"] = prop("string", "One-time confirmation token from approval_url when an action requires owner confirmation.")
			props["require_confirmation"] = prop("boolean", "Force phone-owner confirmation before executing this action.")
		}
	}
}
