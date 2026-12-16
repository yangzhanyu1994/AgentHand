package main

import (
	"context"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"
)

// ownerServer serves app over HTTP with the test pairing code.
func ownerServer(t *testing.T, app *App) *httptest.Server {
	t.Helper()
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)
	return srv
}

// ownerBrowser is a browser that opted in to an owner cookie via OAuth consent.
func ownerBrowser(t *testing.T, srv *httptest.Server) *http.Client {
	t.Helper()
	clientID := registerClient(t, srv, testRedirect)
	form := authorizeForm(clientID, testCode)
	form.Set("remember_owner", "1")
	jar, _ := cookiejar.New(nil)
	c := &http.Client{
		Jar: jar,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	resp, err := c.PostForm(srv.URL+"/oauth/authorize", form)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusFound || ownerCookie(resp) == nil {
		t.Fatalf("owner sign-in via consent: status %d\n%s", resp.StatusCode, body)
	}
	c.CheckRedirect = nil
	return c
}

func getPage(t *testing.T, c *http.Client, u string) (int, string) {
	t.Helper()
	resp, err := c.Get(u)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(b)
}

func postPage(t *testing.T, c *http.Client, u string, form url.Values) (int, string) {
	t.Helper()
	resp, err := c.PostForm(u, form)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(b)
}

var csrfPattern = regexp.MustCompile(`name="csrf" value="([^"]+)"`)

func csrfFrom(t *testing.T, page string) string {
	t.Helper()
	m := csrfPattern.FindStringSubmatch(page)
	if m == nil {
		t.Fatalf("no CSRF token on the page:\n%s", page)
	}
	return m[1]
}

// decideOnPage opens the approval page as the owner and posts action.
func decideOnPage(t *testing.T, c *http.Client, approvalURL string, extra url.Values) (int, string) {
	t.Helper()
	status, page := getPage(t, c, approvalURL)
	if status != http.StatusOK {
		t.Fatalf("approval page: %d\n%s", status, page)
	}
	form := url.Values{"csrf": {csrfFrom(t, page)}}
	for k, v := range extra {
		form[k] = v
	}
	return postPage(t, c, approvalURL, form)
}

func callScriptTool(t *testing.T, app *App, caller rpcCaller, name string, args map[string]any) (map[string]any, bool) {
	t.Helper()
	text, isError := callTool(t, app, withCaller(context.Background(), caller), name, args)
	return decode(t, text), isError
}

// localURL turns an approval_url (built on the public base) into one on srv.
func localURL(srv *httptest.Server, approvalURL string) string {
	u, _ := url.Parse(approvalURL)
	return srv.URL + u.Path
}

func TestScriptPolicyDefaultsAndValidation(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	if p := app.scriptPolicy(); p.Policy != scriptPolicyRunApproveSave || p.EffectivePolicy != scriptPolicyRunApproveSave {
		t.Errorf("default policy = %+v", p)
	}
	app.mu.Lock()
	app.state.ScriptPolicy = "anything-goes"
	app.normalizeScriptPolicyLocked()
	got := app.state.ScriptPolicy
	app.mu.Unlock()
	if got != scriptPolicyOff {
		t.Errorf("unknown stored policy became %q, want off", got)
	}
}

func TestScriptPolicyOffBlocksRunsAndSaves(t *testing.T) {
	app, b := newScriptApp(t, nil)
	if _, err := app.scripts.put("hello", "", "return 1;", "Owner", true, true); err != nil {
		t.Fatal(err)
	}
	if _, err := app.setScriptPolicy(scriptPolicyOff, false); err != nil {
		t.Fatal(err)
	}
	for _, call := range []struct {
		tool string
		args map[string]any
	}{
		{"phone_script", map[string]any{"code": "return status();"}},
		{"phone_run_script", map[string]any{"name": "hello"}},
		{"phone_scripts", map[string]any{"action": "save", "name": "x", "code": "return 1;"}},
		{"phone_scripts", map[string]any{"action": "delete", "name": "hello"}},
	} {
		out, isError := callScriptTool(t, app, fullCaller, call.tool, call.args)
		if !isError || out["error_code"] != "script_policy_blocked" || out["outcome"] != outcomeNotSent {
			t.Errorf("%s %v under off = %v", call.tool, call.args, out)
		}
		// Off is strict: no approval can be asked for.
		if out["approval_url"] != nil || out["approval_id"] != nil {
			t.Errorf("%s: off filed an approval request: %v", call.tool, out)
		}
		if out["current_policy"] != scriptPolicyOff || out["required_permission"] == nil || out["manage_url"] != nil {
			t.Errorf("%s: unexpected policy details in %v", call.tool, out)
		}
		if h, _ := out["hint"].(string); !strings.Contains(h, "AgentHand app") {
			t.Errorf("%s: hint %q does not point to the AgentHand app", call.tool, h)
		}
	}
	app.mu.Lock()
	n := len(app.approvals)
	app.mu.Unlock()
	if n != 0 {
		t.Errorf("%d approval requests filed under off", n)
	}
	if len(b.list()) != 0 {
		t.Errorf("a blocked script reached the phone: %v", b.list())
	}
	// Listing and reading stay open so the agent knows what exists.
	if out, isError := callScriptTool(t, app, fullCaller, "phone_scripts", map[string]any{"action": "list"}); isError || len(out["scripts"].([]any)) != 1 {
		t.Errorf("list under off = %v", out)
	}
	if out, isError := callScriptTool(t, app, readCaller, "phone_scripts", map[string]any{"action": "get", "name": "hello"}); isError || out["script"].(map[string]any)["code"] != "return 1;" {
		t.Errorf("get under off = %v", out)
	}
	if _, ok := app.scripts.get("hello"); !ok {
		t.Error("delete under off removed the script")
	}
}

func TestSavedOnlyAllowOnceIsSingleUseAndBound(t *testing.T) {
	app, b := newScriptApp(t, nil)
	srv := ownerServer(t, app)
	owner := ownerBrowser(t, srv)
	app.setScriptPolicy(scriptPolicySavedOnly, false)

	args := map[string]any{"code": "return status().screen_on;"}
	out, _ := callScriptTool(t, app, fullCaller, "phone_script", args)
	id, _ := out["approval_id"].(string)
	if out["error_code"] != "script_policy_blocked" || id == "" {
		t.Fatalf("ad-hoc under saved_only = %v", out)
	}
	// Asking again before a decision gives the same pending request.
	args["approval_id"] = id
	again, _ := callScriptTool(t, app, fullCaller, "phone_script", args)
	if again["approval_id"] != id || again["error_code"] != "approval_pending" {
		t.Errorf("retry before the decision = %v", again)
	}

	status, page := decideOnPage(t, owner, localURL(srv, out["approval_url"].(string)), url.Values{"action": {"allow_once"}})
	if status != http.StatusOK || !strings.Contains(page, "Allowed once") {
		t.Fatalf("allow_once: %d\n%s", status, page)
	}
	// Another client cannot use the approval.
	other := rpcCaller{ClientID: "client_other", ClientName: "Other", Scope: scopeFull}
	if o, _ := callScriptTool(t, app, other, "phone_script", args); o["ok"] == true {
		t.Errorf("another client used the approval: %v", o)
	}
	// Different code cannot use it either.
	if o, _ := callScriptTool(t, app, fullCaller, "phone_script", map[string]any{"code": "click('x'); return 1;", "approval_id": id}); o["ok"] == true {
		t.Errorf("other code used the approval: %v", o)
	}
	ran, isError := callScriptTool(t, app, fullCaller, "phone_script", args)
	if isError || ran["ok"] != true || ran["result"] != true {
		t.Fatalf("approved run = %v", ran)
	}
	if o, _ := callScriptTool(t, app, fullCaller, "phone_script", args); o["ok"] == true {
		t.Errorf("an allow_once approval ran twice: %v", o)
	}
	if n := b.count("status"); n != 1 {
		t.Errorf("the phone saw %d runs, want 1", n)
	}
}

func TestSaveNeedsApprovalThenRetrySucceeds(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	srv := ownerServer(t, app)
	owner := ownerBrowser(t, srv)
	code := "// Reads the balance\nreturn readField('Total');"
	args := map[string]any{"action": "save", "name": "balance", "code": code}
	out, _ := callScriptTool(t, app, fullCaller, "phone_scripts", args)
	if out["error_code"] != "script_policy_blocked" {
		t.Fatalf("save under the default policy = %v", out)
	}
	if _, ok := app.scripts.get("balance"); ok {
		t.Fatal("the script was saved before the owner approved it")
	}
	// The page shows the code, escaped, and offers to save it.
	u := localURL(srv, out["approval_url"].(string))
	_, page := getPage(t, owner, u)
	if !strings.Contains(page, "return readField(&#39;Total&#39;);") || !strings.Contains(page, `value="approve_save"`) {
		t.Errorf("approval page does not show the escaped code:\n%s", page)
	}
	if _, page := decideOnPage(t, owner, u, url.Values{"action": {"approve_save"}}); !strings.Contains(page, "Approved") {
		t.Fatalf("approve_save:\n%s", page)
	}
	s, ok := app.scripts.get("balance")
	if !ok || !s.Approved || !s.Enabled || s.Description != "Reads the balance" || s.CreatedBy != "Driver" {
		t.Fatalf("saved script = %+v", s)
	}
	args["approval_id"] = out["approval_id"]
	if o, isError := callScriptTool(t, app, fullCaller, "phone_scripts", args); isError || o["saved"] != true {
		t.Errorf("retry after approval = %v", o)
	}
	if o, isError := callScriptTool(t, app, fullCaller, "phone_run_script", map[string]any{"name": "balance"}); isError || o["result"] != "Total: 12,300 won" {
		t.Errorf("run saved = %v", o)
	}
	if s, _ := app.scripts.get("balance"); s.RunCount != 1 || s.LastRunAt == 0 {
		t.Errorf("run not recorded: %+v", s)
	}
}

func TestFullPolicySavesDirectlyAndReadOnlyCannotSave(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	app.setScriptPolicy(scriptPolicyFull, false)
	if o, _ := callScriptTool(t, app, readCaller, "phone_scripts", map[string]any{"action": "save", "name": "a", "code": "return 1;"}); o["error_code"] != "insufficient_scope" {
		t.Errorf("read-only save = %v", o)
	}
	if o, isError := callScriptTool(t, app, fullCaller, "phone_scripts", map[string]any{"action": "save", "name": "a", "code": "return 1;", "description": "one"}); isError || o["saved"] != true {
		t.Fatalf("save under full = %v", o)
	}
	if s, _ := app.scripts.get("a"); !s.Approved || !s.Enabled {
		t.Errorf("saved under full = %+v", s)
	}
	for _, bad := range []map[string]any{
		{"action": "save", "name": "Bad Name", "code": "return 1;"},
		{"action": "save", "name": "ok", "code": strings.Repeat("x", maxScriptCodeBytes+1)},
		{"action": "save", "name": "ok", "code": "  "},
	} {
		if o, _ := callScriptTool(t, app, fullCaller, "phone_scripts", bad); o["error_code"] != "invalid_args" {
			t.Errorf("save %v = %v", bad["name"], o["error_code"])
		}
	}
	if o, isError := callScriptTool(t, app, fullCaller, "phone_scripts", map[string]any{"action": "delete", "name": "a"}); isError || o["deleted"] != true {
		t.Errorf("delete under full = %v", o)
	}
}

func TestRunScriptNeedsApprovedAndEnabled(t *testing.T) {
	app, b := newScriptApp(t, nil)
	srv := ownerServer(t, app)
	owner := ownerBrowser(t, srv)
	app.scripts.put("draft", "", "return status().screen_on;", "Agent", false, true)
	out, _ := callScriptTool(t, app, fullCaller, "phone_run_script", map[string]any{"name": "draft"})
	if out["error_code"] != "script_not_approved" {
		t.Fatalf("unapproved = %v", out)
	}
	decideOnPage(t, owner, localURL(srv, out["approval_url"].(string)), url.Values{"action": {"approve_save"}})
	if s, _ := app.scripts.get("draft"); !s.Approved {
		t.Fatal("approve_save did not approve the saved script")
	}
	if o, _ := callScriptTool(t, app, fullCaller, "phone_run_script", map[string]any{"name": "draft"}); o["ok"] != true {
		t.Errorf("approved run = %v", o)
	}
	off := false
	app.scripts.setFlags("draft", nil, &off)
	if o, _ := callScriptTool(t, app, fullCaller, "phone_run_script", map[string]any{"name": "draft"}); o["error_code"] != "script_disabled" {
		t.Errorf("disabled = %v", o)
	}
	// Disabled stays off even under full.
	app.setScriptPolicy(scriptPolicyFull, false)
	if o, _ := callScriptTool(t, app, fullCaller, "phone_run_script", map[string]any{"name": "draft"}); o["error_code"] != "script_disabled" {
		t.Errorf("disabled under full = %v", o)
	}
	if o, _ := callScriptTool(t, app, fullCaller, "phone_run_script", map[string]any{"name": "nope"}); o["error_code"] != "script_not_found" {
		t.Errorf("missing = %v", o)
	}
	if n := b.count("status"); n != 1 {
		t.Errorf("phone saw %d runs, want 1", n)
	}
}

func TestTemporaryElevationExpires(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	srv := ownerServer(t, app)
	owner := ownerBrowser(t, srv)
	out, _ := callScriptTool(t, app, fullCaller, "phone_scripts", map[string]any{"action": "save", "name": "temp", "code": "return 1;"})
	if _, page := decideOnPage(t, owner, localURL(srv, out["approval_url"].(string)), url.Values{"action": {"temp_full_15m"}}); !strings.Contains(page, "All scripts are allowed") {
		t.Fatalf("temp_full_15m:\n%s", page)
	}
	if _, ok := app.scripts.get("temp"); !ok {
		t.Error("temp elevation did not carry out the pending save")
	}
	p := app.scriptPolicy()
	if p.Policy != scriptPolicyRunApproveSave || p.EffectivePolicy != scriptPolicyFull || p.TempPolicyUntil != clock.t.Add(15*time.Minute).UnixMilli() {
		t.Fatalf("policy during elevation = %+v", p)
	}
	if o, _ := callScriptTool(t, app, fullCaller, "phone_scripts", map[string]any{"action": "save", "name": "direct", "code": "return 2;"}); o["saved"] != true {
		t.Errorf("save during elevation = %v", o)
	}
	clock.t = clock.t.Add(16 * time.Minute)
	if p := app.scriptPolicy(); p.EffectivePolicy != scriptPolicyRunApproveSave || p.TempPolicyUntil != 0 {
		t.Errorf("policy after expiry = %+v", p)
	}
	if o, _ := callScriptTool(t, app, fullCaller, "phone_scripts", map[string]any{"action": "save", "name": "late", "code": "return 3;"}); o["error_code"] != "script_policy_blocked" {
		t.Errorf("save after expiry = %v", o)
	}
	// An elevation in the file longer than the cap is cut back on load.
	app.mu.Lock()
	app.state.TempScriptPolicy = scriptPolicyFull
	app.state.TempScriptPolicyUntil = clock.t.Add(24 * time.Hour).UnixMilli()
	app.normalizeScriptPolicyLocked()
	until := app.state.TempScriptPolicyUntil
	app.mu.Unlock()
	if until > clock.t.Add(maxTempElevation).UnixMilli() {
		t.Errorf("stored elevation outlives the cap")
	}
}

func TestDenyIsFinal(t *testing.T) {
	app, b := newScriptApp(t, nil)
	srv := ownerServer(t, app)
	owner := ownerBrowser(t, srv)
	app.setScriptPolicy(scriptPolicySavedOnly, false)
	args := map[string]any{"code": "return status();"}
	out, _ := callScriptTool(t, app, fullCaller, "phone_script", args)
	decideOnPage(t, owner, localURL(srv, out["approval_url"].(string)), url.Values{"action": {"deny"}})
	args["approval_id"] = out["approval_id"]
	if o, _ := callScriptTool(t, app, fullCaller, "phone_script", args); o["error_code"] != "approval_denied" || o["approval_url"] != nil {
		t.Errorf("retry after deny = %v", o)
	}
	if len(b.list()) != 0 {
		t.Error("a denied script reached the phone")
	}
}

func TestPhoneStatusReportsScripts(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	app.scripts.put("one", "", "return 1;", "x", true, true)
	text, _ := callTool(t, app, withCaller(context.Background(), fullCaller), "phone_status", nil)
	sc, _ := decode(t, text)["scripts"].(map[string]any)
	if sc["policy"] != scriptPolicyRunApproveSave || sc["saved_count"] != float64(1) || sc["manage_url"] != nil {
		t.Errorf("phone_status.scripts = %v", sc)
	}
}

func TestScriptStoreFileAndLimits(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	st := newScriptStore(filepath.Join(dir, scriptsFileName), clock.now)
	if _, err := st.put("a", "", "// first line\nreturn 1;", "client", false, true); err != nil {
		t.Fatal(err)
	}
	fi, err := os.Stat(filepath.Join(dir, scriptsFileName))
	if err != nil || fi.Mode().Perm() != 0600 {
		t.Fatalf("scripts.json mode = %v (%v)", fi, err)
	}
	re := newScriptStore(filepath.Join(dir, scriptsFileName), clock.now)
	s, ok := re.get("a")
	if !ok || s.Description != "first line" || s.CreatedBy != "client" || s.Approved {
		t.Fatalf("reloaded = %+v", s)
	}
	// Replacing the code withdraws the approval; history stays.
	re.setFlags("a", ptrTrue(), nil)
	re.recordRun("a")
	clock.t = clock.t.Add(time.Minute)
	s, _ = re.put("a", "new", "return 2;", "client", false, true)
	if s.Approved || s.RunCount != 1 || s.CreatedAt == s.UpdatedAt {
		t.Errorf("replaced = %+v", s)
	}
	for i := 1; i < maxSavedScripts; i++ {
		if _, err := re.put("s"+strconv.Itoa(i), "", "return 1;", "c", true, true); err != nil {
			t.Fatalf("put %d: %v", i, err)
		}
	}
	if _, err := re.put("overflow", "", "return 1;", "c", true, true); err == nil {
		t.Error("the store took more than its cap")
	}
	if long := scriptDescription(strings.Repeat("é", 600), ""); len([]rune(long)) != maxScriptDescRunes {
		t.Errorf("description not cut: %d runes", len([]rune(long)))
	}
	// A damaged file is kept aside and the store starts empty.
	bad := filepath.Join(dir, "bad.json")
	os.WriteFile(bad, []byte("{not json"), 0600)
	if st := newScriptStore(bad, clock.now); st.count() != 0 {
		t.Error("damaged file loaded")
	}
	if m, _ := filepath.Glob(bad + ".unreadable-*"); len(m) != 1 {
		t.Error("damaged file not kept aside")
	}
}

func ptrTrue() *bool { b := true; return &b }
