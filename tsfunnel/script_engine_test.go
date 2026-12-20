package main

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"testing"
	"time"
)

// scriptBridge records the actions a script sends and answers each with
// answer(action, params).
type scriptBridge struct {
	mu      sync.Mutex
	actions []string
	params  []map[string]any
}

func (b *scriptBridge) record(req bridgeRequest) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.actions = append(b.actions, req.Action)
	b.params = append(b.params, req.Params)
}

func (b *scriptBridge) list() []string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return append([]string(nil), b.actions...)
}

func (b *scriptBridge) count(action string) int {
	n := 0
	for _, a := range b.list() {
		if a == action {
			n++
		}
	}
	return n
}

func newScriptApp(t *testing.T, answer func(req bridgeRequest) any) (*App, *scriptBridge) {
	t.Helper()
	b := &scriptBridge{}
	app := newBridgeApp(t, func(req bridgeRequest) any {
		b.record(req)
		if answer != nil {
			if out := answer(req); out != nil {
				return out
			}
		}
		switch req.Action {
		case "click", "type", "scroll", "global_action", "open_app", "open_url", "reply_notification", "read_list":
			return map[string]any{"outcome": outcomeSent}
		case "find":
			return map[string]any{"package": "com.example", "count": 1, "matches": []any{
				map[string]any{"node_id": 1001, "text": "Total: 12,300 won", "desc": "", "class": "TextView"},
			}}
		case "wait":
			return map[string]any{"matched": true}
		}
		return map[string]any{"screen_on": true}
	})
	return app, b
}

var (
	fullCaller = rpcCaller{ClientID: "client_full", ClientName: "Driver", Scope: scopeFull}
	readCaller = rpcCaller{ClientID: "client_read", ClientName: "Reader", Scope: scopeRead}
)

func runTestScript(t *testing.T, app *App, caller rpcCaller, code string, args map[string]any) map[string]any {
	t.Helper()
	text, _ := callTool(t, app, withCaller(context.Background(), caller), "phone_script",
		map[string]any{"code": code, "args": args, "timeout_ms": 5000})
	return decode(t, text)
}

func TestScriptRunsStepsAndReturns(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
		var st = status();
		log("screen", st.screen_on, {a: 1});
		console.log("second");
		click("OK");
		output("name", args.who);
		try { args.who = "x"; } catch (e) {}
		output("frozen", args.who);
		try { args.list.push(4); } catch (e) {}
		try { args.deep.k = "x"; } catch (e) {}
		output("deep", args.list.length + ":" + args.deep.k + ":" + Object.isFrozen(args.deep));
		return {done: true, n: 2};
	`, map[string]any{"who": "kim", "list": []any{1, 2, 3}, "deep": map[string]any{"k": "v"}})
	if out["ok"] != true || out["outcome"] != outcomeSent {
		t.Fatalf("script = %v", out)
	}
	if res, _ := out["result"].(map[string]any); res["done"] != true {
		t.Errorf("result = %v", out["result"])
	}
	if out["calls"] != float64(2) || out["mutating_calls"] != float64(1) {
		t.Errorf("calls = %v / %v, want 2 / 1", out["calls"], out["mutating_calls"])
	}
	outputs := out["outputs"].(map[string]any)
	if outputs["name"] != "kim" || outputs["frozen"] != "kim" || outputs["deep"] != "3:v:true" {
		t.Errorf("outputs = %v; args must be readable and frozen", outputs)
	}
	logs := out["logs"].([]any)
	if len(logs) != 2 || logs[0] != `screen true {"a":1}` || logs[1] != "second" {
		t.Errorf("logs = %v", logs)
	}
	if got := strings.Join(b.list(), ","); got != "status,click" {
		t.Errorf("bridge actions = %s", got)
	}
	if b.params[1]["text"] != "OK" {
		t.Errorf("click params = %v", b.params[1])
	}
}

func TestScriptReadOnlyStepsGiveNotSentOutcome(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `return readField({text_regex: "Total"}, {regex: "([0-9,]+) won"});`, nil)
	if out["ok"] != true || out["outcome"] != outcomeNotSent || out["result"] != "12,300" {
		t.Fatalf("readField script = %v", out)
	}
}

func TestScriptCatchesNonFatalErrors(t *testing.T) {
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "nothing matches"}
		}
		if req.Action == "wait" {
			return map[string]any{"matched": false, "budget_exhausted": true}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `
		try { click("Close"); } catch (e) { output("code", e.code); output("outcome", e.outcome); output("hint", !!e.hint); output("call", e.call); }
		try { wait({text: "Done", timeout_ms: 10}); } catch (e) { output("wait", e.code); }
		return "after";
	`, nil)
	if out["ok"] != true || out["result"] != "after" {
		t.Fatalf("script = %v", out)
	}
	o := out["outputs"].(map[string]any)
	if o["code"] != "no_match" || o["outcome"] != outcomeNotSent || o["hint"] != true || o["call"] != "click" || o["wait"] != "wait_timeout" {
		t.Errorf("caught error = %v", o)
	}
	if out["outcome"] != outcomeNotSent {
		t.Errorf("outcome = %v: no input was delivered", out["outcome"])
	}

	// Uncaught, the same error ends the script with its code.
	out = runTestScript(t, app, fullCaller, `click("Close"); return 1;`, nil)
	if out["ok"] != false || out["error_code"] != "no_match" || out["failed_call"] != "click" {
		t.Errorf("uncaught error = %v", out)
	}
}

func TestScriptFatalCodesCannotBeCaught(t *testing.T) {
	for _, code := range []string{"blocked_app", "protected_ui", "paused", "device_locked"} {
		t.Run(code, func(t *testing.T) {
			app, b := newScriptApp(t, func(req bridgeRequest) any {
				if req.Action == "click" {
					return map[string]any{"outcome": outcomeNotSent, "error_code": code, "error": "refused"}
				}
				return nil
			})
			out := runTestScript(t, app, fullCaller, `
				try { click("A"); } catch (e) { output("caught", true); }
				click("B");
				return "kept going";
			`, nil)
			if out["ok"] != false || out["error_code"] != code || out["failed_call"] != "click" {
				t.Fatalf("script = %v", out)
			}
			if len(out["outputs"].(map[string]any)) != 0 {
				t.Errorf("a try/catch caught %s: %v", code, out["outputs"])
			}
			if n := b.count("click"); n != 1 {
				t.Errorf("%d clicks reached the phone, want 1", n)
			}
		})
	}
}

func TestScriptStopsOnUnknownOutcome(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			return map[string]any{"outcome": outcomeUnknown, "error_code": "action_timeout", "error": "slow"}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `try { click("Send"); } catch (e) {} click("Send"); return 1;`, nil)
	if out["ok"] != false || out["outcome"] != outcomeUnknown || out["error_code"] != "action_timeout" {
		t.Fatalf("script = %v", out)
	}
	if b.count("click") != 1 {
		t.Errorf("the script went on after an unknown outcome")
	}
}

func TestScriptTimeoutInterruptsLoopsAndSleep(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	for _, code := range []string{`while (true) {}`, `try { while (true) {} } catch (e) { return "caught"; }`, `sleep(5000); sleep(5000); return 1;`} {
		start := time.Now()
		text, isError := callTool(t, app, withCaller(context.Background(), fullCaller), "phone_script",
			map[string]any{"code": code, "timeout_ms": 1000})
		out := decode(t, text)
		if !isError || out["error_code"] != "script_timeout" {
			t.Errorf("%s: %v", code, out)
		}
		if took := time.Since(start); took > 3*time.Second {
			t.Errorf("%s: stopped after %s, want about 1s", code, took)
		}
	}
}

func TestScriptStopsWhenPaused(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	go func() {
		time.Sleep(200 * time.Millisecond)
		app.setPaused(true)
	}()
	out := runTestScript(t, app, fullCaller, `while (true) {}`, nil)
	if out["error_code"] != "paused" {
		t.Fatalf("script = %v", out)
	}
	// While paused nothing starts at all.
	out = runTestScript(t, app, fullCaller, `return status();`, nil)
	if out["ok"] != false || out["error_code"] != "paused" {
		t.Errorf("script while paused = %v", out)
	}
}

func TestScriptCapsInputs(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `for (;;) { try { click("a"); } catch (e) {} }`, nil)
	if out["error_code"] != "script_action_limit" || out["mutating_calls"] != float64(defaultScriptMutating) {
		t.Fatalf("script = %v", out)
	}
	if n := b.count("click"); n != defaultScriptMutating {
		t.Errorf("%d clicks reached the phone, want %d", n, defaultScriptMutating)
	}
}

func TestScriptReadOnlyScopeCannotSendInputs(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, readCaller, `
		var st = status();
		output("read", st.screen_on);
		try { click("OK"); } catch (e) { output("caught", true); }
		return 1;
	`, nil)
	if out["ok"] != false || out["error_code"] != "insufficient_scope" || out["outcome"] != outcomeNotSent {
		t.Fatalf("script = %v", out)
	}
	if o := out["outputs"].(map[string]any); o["read"] != true || o["caught"] != nil {
		t.Errorf("outputs = %v", o)
	}
	if b.count("click") != 0 {
		t.Error("a read-only script reached the phone with an input")
	}
	for _, fn := range []string{`type("x")`, `scroll("down")`, `globalAction("home")`, `openApp("Chrome")`,
		`openUrl("https://example.com")`, `replyNotification({reply_key: "k", message: "m"})`, `readList()`} {
		out := runTestScript(t, app, readCaller, fn+"; return 1;", nil)
		if out["error_code"] != "insufficient_scope" {
			t.Errorf("%s with phone:read: %v", fn, out)
		}
	}
	if n := len(b.list()); n != 1 {
		t.Errorf("bridge saw %v, want only the status read", b.list())
	}
}

func TestScriptSandboxHasNoHostAccess(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
		return [typeof require, typeof process, typeof setTimeout, typeof setInterval, typeof fetch,
			typeof XMLHttpRequest, typeof Deno, typeof module, typeof __argsJSON].join(",");
	`, nil)
	if out["result"] != "undefined,undefined,undefined,undefined,undefined,undefined,undefined,undefined,undefined" {
		t.Errorf("globals = %v", out)
	}
	out = runTestScript(t, app, fullCaller, `function f(){ return f(); } return f();`, nil)
	if out["ok"] != false {
		t.Errorf("unbounded recursion = %v", out)
	}
}

func TestScriptSyntaxErrorSendsNothing(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `click("a"`, nil)
	if out["error_code"] != "script_syntax_error" || out["outcome"] != outcomeNotSent || len(b.list()) != 0 {
		t.Fatalf("script = %v, bridge = %v", out, b.list())
	}
}

func TestScriptHoldsTheScreenLease(t *testing.T) {
	inClick := make(chan struct{})
	release := make(chan struct{})
	var once sync.Once
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "click" && req.CallerID == fullCaller.ClientID {
			once.Do(func() { close(inClick) })
			<-release
		}
		return nil
	})
	done := make(chan map[string]any)
	go func() {
		done <- runTestScript(t, app, fullCaller, `click("a"); sleep(50); click("b"); return 1;`, nil)
	}()
	<-inClick
	other := rpcCaller{ClientID: "client_other", ClientName: "Other", Scope: scopeFull}
	text, isError := callTool(t, app, withCaller(context.Background(), other), "phone_click", map[string]any{"text": "x"})
	if out := decode(t, text); !isError || out["error_code"] != "busy" {
		t.Errorf("another client during a script = %v", out)
	}
	close(release)
	if out := <-done; out["ok"] != true {
		t.Errorf("script = %v", out)
	}
}

func TestScriptBudgetFitsTheScriptTimeout(t *testing.T) {
	var budgets []int
	var mu sync.Mutex
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		mu.Lock()
		budgets = append(budgets, req.DeadlineMs)
		mu.Unlock()
		return nil
	})
	text, _ := callTool(t, app, withCaller(context.Background(), fullCaller), "phone_script",
		map[string]any{"code": `status(); readList(); return 1;`, "timeout_ms": 4000})
	if out := decode(t, text); out["ok"] != true {
		t.Fatal(out)
	}
	for _, b := range budgets {
		if b <= 0 || b > 4000 {
			t.Errorf("step budget %d ms exceeds the 4s script", b)
		}
	}
	// A plain read_list call gets the long budget.
	budgets = nil
	callTool(t, app, withCaller(context.Background(), fullCaller), "phone_read_list", map[string]any{})
	if len(budgets) != 1 || budgets[0] != longPhoneBudgetMs {
		t.Errorf("phone_read_list budget = %v, want %d", budgets, longPhoneBudgetMs)
	}
	// call_summaries supports up to 55s long-poll and must also receive the long budget.
	budgets = nil
	callTool(t, app, withCaller(context.Background(), fullCaller), "call_summaries", map[string]any{"unread_only": true, "wait_ms": 55000})
	if len(budgets) != 1 || budgets[0] != longPhoneBudgetMs {
		t.Errorf("call_summaries budget = %v, want %d", budgets, longPhoneBudgetMs)
	}
}

func TestScriptResultIsBounded(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `var s = "x"; while (s.length < 400000) s += s; return s;`, nil)
	if out["result_truncated"] != true || out["result"] != nil {
		t.Errorf("oversized result kept: %v", out["result_truncated"])
	}
	out = runTestScript(t, app, fullCaller, `for (var i = 0; i < 1000; i++) log("line " + i); return 1;`, nil)
	if n := len(out["logs"].([]any)); n > maxScriptLogLines+1 {
		t.Errorf("%d log lines kept", n)
	}
}

func compactScreen(tree string) map[string]any {
	return map[string]any{"format": "compact", "package": "com.example", "screen_on": true, "is_locked": false,
		"ime_visible": false, "truncated": false, "node_count": 1, "tree": tree}
}

// An input the phone refused (not_sent) reached nothing: it does not use up
// the input cap, but a loop of refused inputs still ends.
func TestScriptNotSentInputsDoNotCountAsInputs(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			if req.Params["text"] == "missing" {
				return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "nothing matches"}
			}
			if req.Params["text"] == "busy" {
				return map[string]any{"outcome": outcomeNotSent, "error_code": "node_disabled", "error": "disabled"}
			}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `
		for (var i = 0; i < 40; i++) { try { click("missing"); } catch (e) {} }
		click("OK");
		return 1;
	`, nil)
	if out["ok"] != true || out["mutating_calls"] != float64(1) || out["outcome"] != outcomeSent {
		t.Fatalf("script = %v", out)
	}
	if out["calls"] != float64(41) {
		t.Errorf("calls = %v, want 41", out["calls"])
	}

	b.mu.Lock()
	b.actions = nil
	b.mu.Unlock()
	out = runTestScript(t, app, fullCaller, `for (;;) { try { click("busy"); } catch (e) {} }`, nil)
	if out["error_code"] != "script_action_limit" || out["mutating_calls"] != float64(0) {
		t.Fatalf("loop of refused inputs = %v", out)
	}
	if n := b.count("click"); n != maxScriptInputAttempts {
		t.Errorf("%d refused clicks reached the phone, want %d", n, maxScriptInputAttempts)
	}
}

// A script that fails on a step keeps what it output and shows the screen
// it failed on: the failing step's own screen when it brought one.
func TestScriptFailureKeepsOutputsAndScreen(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "nothing matches",
				"screen": compactScreen(`[7001] Button "Later" click [0,0,10,10]`)}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `output("step", 1); click("Install"); return 2;`, nil)
	if out["ok"] != false || out["error_code"] != "no_match" || out["failed_call"] != "click" {
		t.Fatalf("script = %v", out)
	}
	if o, _ := out["outputs"].(map[string]any); o["step"] != float64(1) {
		t.Errorf("outputs = %v, want the output made before the failure", out["outputs"])
	}
	sum, _ := out["screen_summary"].(string)
	if !strings.Contains(sum, `[7001] Button "Later"`) || !strings.HasPrefix(sum, "screen: package=com.example") {
		t.Errorf("screen_summary = %q", sum)
	}
	if h, _ := out["hint"].(string); !strings.Contains(h, "attached screen") {
		t.Errorf("hint = %q", h)
	}
	if b.count("get_tree") != 0 {
		t.Error("the step's own screen was there; no extra read is needed")
	}
}

// With no screen in the failing step (a wait, a script error), one read is
// taken after the failure. A stop (pause, timeout) gets none.
func TestScriptFailureReadsTheScreenOnce(t *testing.T) {
	var paused bool
	var app *App
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "wait":
			if paused {
				app.setPaused(true)
			}
			return map[string]any{"matched": false, "budget_exhausted": true}
		case "get_tree":
			return map[string]any{"screen": compactScreen(`[7002] TextView "Loading"`)}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `wait("Done", {timeout_ms: 10}); return 1;`, nil)
	if out["error_code"] != "wait_timeout" || !strings.Contains(out["screen_summary"].(string), `"Loading"`) {
		t.Fatalf("script = %v", out)
	}
	if b.count("get_tree") != 1 {
		t.Errorf("get_tree reads = %d, want 1", b.count("get_tree"))
	}
	b.mu.Lock()
	waitParams := b.params[0]
	b.mu.Unlock()
	if waitParams["text"] != "Done" || waitParams["timeout_ms"] != float64(10) || waitParams["return_tree"] != false {
		t.Errorf("wait(\"Done\", opts) sent %v", waitParams)
	}

	out = runTestScript(t, app, fullCaller, `null.x; return 1;`, nil)
	if out["error_code"] != "script_error" || !strings.Contains(out["screen_summary"].(string), `"Loading"`) {
		t.Errorf("script error = %v", out)
	}
	if h, _ := out["hint"].(string); strings.Contains(h, "attached screen") {
		t.Errorf("hint = %q", h)
	}

	// Paused during the step: nothing is read after the failure.
	paused = true
	before := b.count("get_tree")
	out = runTestScript(t, app, fullCaller, `wait("Done", {timeout_ms: 10}); return 1;`, nil)
	if (out["error_code"] != "paused" && out["error_code"] != "wait_timeout") || out["screen_summary"] != nil {
		t.Errorf("paused script = %v", out)
	}
	if b.count("get_tree") != before {
		t.Error("a paused phone was read after the script stopped")
	}
}

// A guard refusing the read after a failure leaves the summary out.
func TestScriptFailureScreenRespectsGuards(t *testing.T) {
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			sc := compactScreen("")
			sc["error"] = "blocked_app"
			return map[string]any{"screen": sc}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `throw new Error("stop here");`, nil)
	if out["error_code"] != "script_error" || out["screen_summary"] != nil {
		t.Errorf("script = %v", out)
	}
	// The hint for a failure without a screen does not point at one.
	m := map[string]any{"error_code": "no_match"}
	addHint(m, "no_match")
	if strings.Contains(m["hint"].(string), "attached screen") {
		t.Errorf("no_match hint without a screen = %q", m["hint"])
	}
}

func TestReadFieldRejectsUnknownTake(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `return readField({text: "Total"}, {take: "content"});`, nil)
	if out["ok"] != false || out["error_code"] != "invalid_args" || !strings.Contains(out["error"].(string), "text, desc, hint, res_id, class") {
		t.Fatalf("script = %v", out)
	}
	if b.count("find") != 0 {
		t.Error("readField looked at the phone with a take it cannot use")
	}
	out = runTestScript(t, app, fullCaller, `return readField({text: "Total"}, {take: "class"});`, nil)
	if out["ok"] != true || out["result"] != "TextView" {
		t.Errorf("take class = %v", out)
	}
}

// A pause after the failing step hides the screen that step brought too:
// the checks come before any cached screen is shown.
func TestScriptFailureScreenHiddenOncePaused(t *testing.T) {
	var app *App
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			app.setPaused(true)
			return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "nothing matches",
				"screen": compactScreen(`[7101] Button "Secret" click [0,0,10,10]`)}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `click("Install"); return 1;`, nil)
	if out["ok"] != false || out["screen_summary"] != nil {
		t.Errorf("paused script = %v, want no screen_summary", out)
	}
	if b.count("get_tree") != 0 {
		t.Error("a paused phone was read after the script failed")
	}
}

// A caught step error's screen belongs to that Error only: a later error
// with the same code gets a fresh read, and changing e.result in the
// script does not change what is shown for the Error it came with.
func TestScriptFailureScreenBoundToItsError(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "click":
			return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "nothing matches",
				"screen": compactScreen(`[7201] Button "Old" click [0,0,10,10]`)}
		case "get_tree":
			time.Sleep(60 * time.Millisecond)
			return map[string]any{"screen": compactScreen(`[7202] TextView "Fresh"`)}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `
		try { click("Install"); } catch (e) {}
		var e2 = new Error("later"); e2.code = "no_match"; e2.call = "click";
		throw e2;
	`, nil)
	sum, _ := out["screen_summary"].(string)
	if out["error_code"] != "no_match" || strings.Contains(sum, `"Old"`) || !strings.Contains(sum, `"Fresh"`) {
		t.Fatalf("later error = %v, want the fresh screen, not the caught one", out)
	}
	if b.count("get_tree") != 1 {
		t.Errorf("get_tree reads = %d, want 1", b.count("get_tree"))
	}
	// duration_ms covers the read taken after the failure.
	if d, _ := out["duration_ms"].(float64); d < 60 {
		t.Errorf("duration_ms = %v, want the failure read counted", out["duration_ms"])
	}

	out = runTestScript(t, app, fullCaller, `
		try { click("Install"); } catch (e) {
			e.result.screen.tree = '[1] TextView "Forged"';
			throw e;
		}
	`, nil)
	sum, _ = out["screen_summary"].(string)
	if !strings.Contains(sum, `"Old"`) || strings.Contains(sum, "Forged") {
		t.Errorf("rethrown error summary = %q, want the screen the step brought", sum)
	}
	if b.count("get_tree") != 1 {
		t.Error("a rethrown step error read the screen again")
	}
}

// A result over the size limit loses its screen summary first; the outputs
// and logs stay when they fit without it.
func TestScriptOversizedFailureDropsSummaryFirst(t *testing.T) {
	var lines []string
	for i := 0; i < 400; i++ {
		lines = append(lines, fmt.Sprintf(`[%d] TextView "row %03d with some padding text"`, 8000+i, i))
	}
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "nothing matches",
				"screen": compactScreen(strings.Join(lines, "\n"))}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `
		for (var i = 0; i < 4; i++) output("big" + i, new Array(62001).join("x"));
		console.log(new Array(12001).join("y"));
		click("Install");
	`, nil)
	if out["error_code"] != "no_match" || out["screen_summary"] != nil || out["result_truncated"] != nil {
		t.Fatalf("script = error_code %v, screen_summary set %v, result_truncated %v",
			out["error_code"], out["screen_summary"] != nil, out["result_truncated"])
	}
	if o, _ := out["outputs"].(map[string]any); len(o) != 4 || len(o["big3"].(string)) != 62000 {
		t.Error("the outputs were dropped although they fit without the screen summary")
	}
	if logs, _ := out["logs"].([]any); len(logs) != 1 || len(logs[0].(string)) != 12000 {
		t.Errorf("%d log lines kept, want 1", len(logs))
	}
}

// Every stop hides a screen the failing step already brought, not only the
// pause: the cached summary is shown only when nothing ended the access.
func TestScriptCachedFailureScreenObeysEveryStop(t *testing.T) {
	for _, tc := range []struct {
		name string
		stop func(app *App, s *scriptRun)
		want string
	}{
		{"nothing stopped it", func(*App, *scriptRun) {}, "cached"},
		{"paused", func(app *App, _ *scriptRun) { app.setPaused(true) }, ""},
		{"token revoked", func(_ *App, s *scriptRun) { s.opts.Caller = rpcCaller{ClientID: "gone", TokenHash: "gone"} }, ""},
		{"request revoked", func(_ *App, s *scriptRun) {
			ctx, cancel := context.WithCancelCause(context.Background())
			cancel(errAccessRevoked)
			s.ctx = ctx
		}, ""},
		{"script stopped", func(_ *App, s *scriptRun) { s.abort = &scriptAbort{Code: "revoked"} }, ""},
	} {
		app, _ := newScriptApp(t, nil)
		s := &scriptRun{a: app, ctx: context.Background(), opts: scriptOptions{Caller: fullCaller}}
		tc.stop(app, s)
		if got := s.failureScreen(&scriptAbort{Thrown: true, failure: &scriptFailure{summary: "cached"}}); got != tc.want {
			t.Errorf("%s: failureScreen = %q, want %q", tc.name, got, tc.want)
		}
	}
}

// Pausing while the post-failure get_tree RPC is in flight must suppress
// screen_summary even if the response arrives before the watch ticker runs.
func TestScriptFailureReadPausedMidFlightIsHidden(t *testing.T) {
	var app *App
	app, _ = newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			app.setPaused(true)
			return map[string]any{"screen": compactScreen(`[1] TextView "Secret after pause"`)}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `throw new Error("boom");`, nil)
	if out["screen_summary"] != nil {
		t.Errorf("screen_summary leaked after mid-flight pause: %v", out["screen_summary"])
	}
}

// A custom Error.prototype.result setter must not be able to mutate the
// screen before the server captures its failure summary.
func TestScriptFailureSummaryCapturedBeforeResultSetter(t *testing.T) {
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "click" {
			return map[string]any{
				"outcome": outcomeNotSent, "error_code": "no_match", "error": "nothing matches",
				"screen": compactScreen(`[1] TextView "Genuine"`),
			}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `
		Object.defineProperty(Error.prototype, "result", {
			set: function(v) { if (v && v.screen) v.screen.tree = '[1] TextView "Tampered"'; },
			configurable: true
		});
		click("Missing");
	`, nil)
	sum, _ := out["screen_summary"].(string)
	if !strings.Contains(sum, `"Genuine"`) || strings.Contains(sum, "Tampered") {
		t.Errorf("screen_summary = %q, want Genuine without Tampered", sum)
	}
}

func TestScriptImeFallbackStopsOnUnverifiedEdit(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action != "type" || req.Params["ime_fallback"] != true {
			t.Errorf("unexpected call: %v", req)
		}
		return map[string]any{"outcome": outcomeUnknown, "error_code": "ime_unverified", "method": "ime_direct", "value_matches": nil, "submit_sent": false, "value": "secret"}
	})
	out := runTestScript(t, app, fullCaller, `try { type("你好",{ime_fallback:true,submit:true}); } catch(e) {} click("Send");`, nil)
	if out["outcome"] != outcomeUnknown || b.count("click") != 0 || b.count("type") != 1 {
		t.Fatal(out)
	}
	if v, ok := out["value_matches"]; !ok || v != nil || out["submit_sent"] != false || out["value"] != nil {
		t.Fatal(out)
	}
	addHint(out, "ime_unverified")
	if !strings.Contains(out["hint"].(string), "phone_screenshot") {
		t.Fatal(out)
	}
}

func TestScriptFocusHintSurvivesCaughtAndUncaughtFailure(t *testing.T) {
	const hint = "Confirm the field before trying ime_fallback:true."
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "type" {
			return map[string]any{"outcome": outcomeNotSent, "error_code": "no_focused_field", "hint": hint}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `try { type("hi"); } catch(e) { return e.hint; }`, nil)
	if out["result"] != hint {
		t.Fatal(out)
	}
	out = runTestScript(t, app, fullCaller, `try { type("hi"); } catch(e) { e.result.hint="tampered"; throw e; }`, nil)
	if out["hint"] != hint {
		t.Fatal(out)
	}
}

func TestScriptCloseAppRoutesToCloseApp(t *testing.T) {
	var gotAction string
	var gotApp any
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		gotAction = req.Action
		gotApp = req.Params["app"]
		return map[string]any{"outcome": outcomeSent, "closed": true}
	})
	out := runTestScript(t, app, fullCaller, `return closeApp("com.example.app");`, nil)
	if out["ok"] != true || gotAction != "close_app" || gotApp != "com.example.app" {
		t.Fatalf("closeApp routed poorly: ok=%v action=%q app=%v out=%v", out["ok"], gotAction, gotApp, out)
	}
}
