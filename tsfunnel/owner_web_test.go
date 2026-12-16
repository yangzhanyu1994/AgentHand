package main

import (
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"testing"
)

func ownerCookie(resp *http.Response) *http.Cookie {
	for _, c := range resp.Cookies() {
		if c.Name == ownerCookieName {
			return c
		}
	}
	return nil
}

// A browser that approves an OAuth client with the pairing code becomes an
// owner browser only when the owner ticks remember_owner (unticked by
// default). Only the hash of its cookie is stored.
func TestConsentApprovalIssuesOwnerCookie(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	// The consent page offers the box, unticked.
	getForm := authorizeForm(clientID, "")
	getForm.Del("pairing_code")
	_, page := getPage(t, &http.Client{}, srv.URL+"/oauth/authorize?"+getForm.Encode())
	idx := strings.Index(page, `name="remember_owner"`)
	tagStart := -1
	tagEnd := -1
	if idx >= 0 {
		tagStart = strings.LastIndexByte(page[:idx], '<')
		if rel := strings.IndexByte(page[idx:], '>'); rel >= 0 {
			tagEnd = idx + rel + 1
		}
	}
	if tagStart < 0 || tagEnd < 0 ||
		!strings.Contains(page[tagStart:tagEnd], `value="1"`) ||
		strings.Contains(page[tagStart:tagEnd], "checked") ||
		!strings.Contains(page, "never in a browser on the AgentHand phone") {
		t.Errorf("consent page lacks the unticked remember_owner box:\n%s", page)
	}
	// Without the box: approved, but no owner cookie.
	resp, body := postAuthorize(t, srv, authorizeForm(clientID, testCode))
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("approve: %d %s", resp.StatusCode, body)
	}
	if ownerCookie(resp) != nil || app.ownerSessionCount() != 0 {
		t.Fatal("an owner cookie was issued without the opt-in")
	}
	form := authorizeForm(clientID, testCode)
	form.Set("remember_owner", "1")
	resp, body = postAuthorize(t, srv, form)
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("approve: %d %s", resp.StatusCode, body)
	}
	c := ownerCookie(resp)
	if c == nil || !c.HttpOnly || c.SameSite != http.SameSiteStrictMode || c.Path != "/" || c.MaxAge != 30*86400 {
		t.Fatalf("owner cookie = %+v", c)
	}
	if c.Secure {
		t.Error("cookie marked Secure on a plain-HTTP test server")
	}
	raw, _ := os.ReadFile(app.statePath)
	if strings.Contains(string(raw), c.Value) {
		t.Error("the raw owner cookie is in the state file")
	}
	app.mu.Lock()
	_, stored := app.state.OwnerSessions[tokenHash(c.Value)]
	app.mu.Unlock()
	if !stored {
		t.Error("the session is not filed under the cookie's hash")
	}

	// A wrong code gives no cookie, even with the box ticked.
	bad := authorizeForm(clientID, "000000")
	bad.Set("remember_owner", "1")
	resp, _ = postAuthorize(t, srv, bad)
	if ownerCookie(resp) != nil {
		t.Error("a wrong pairing code got an owner cookie")
	}
}

func TestOwnerCookieSecureBehindHTTPS(t *testing.T) {
	app, _, _ := newTestApp(t)
	r := httptest.NewRequest(http.MethodPost, "/approve/ap_test1234", nil)
	r.Header.Set("X-Forwarded-Proto", "https")
	w := httptest.NewRecorder()
	app.issueOwnerSession(w, r, "test")
	if c := ownerCookie(w.Result()); c == nil || !c.Secure {
		t.Errorf("cookie over HTTPS = %+v", c)
	}
}

func TestDeviceApprovalIssuesOwnerCookie(t *testing.T) {
	app, _, srv := newTestApp(t)
	app.mu.Lock()
	app.state.Clients["client_dev"] = OAuthClient{ClientID: "client_dev", ClientName: "CLI", GrantTypes: []string{deviceGrantType}}
	app.devices["k"] = &deviceGrant{clientID: "client_dev", scope: scopeFull, userCode: "ABCD-EFGH-IJKL", expires: app.now().Add(deviceTTL)}
	app.mu.Unlock()
	// The device consent page offers the box too.
	if _, page := getPage(t, &http.Client{}, srv.URL+"/oauth/verify?user_code=ABCD-EFGH-IJKL"); !strings.Contains(page, `name="remember_owner"`) {
		t.Errorf("device consent page lacks remember_owner:\n%s", page)
	}
	resp, err := noRedirect.PostForm(srv.URL+"/oauth/verify", url.Values{"user_code": {"ABCD-EFGH-IJKL"}, "pairing_code": {testCode}, "remember_owner": {"1"}})
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK || ownerCookie(resp) == nil {
		t.Errorf("device approval: status %d, cookie %v", resp.StatusCode, ownerCookie(resp))
	}
	// Without the box, no cookie.
	app.mu.Lock()
	app.devices["k2"] = &deviceGrant{clientID: "client_dev", scope: scopeFull, userCode: "MNOP-QRST-UVWX", expires: app.now().Add(deviceTTL)}
	app.mu.Unlock()
	resp, err = noRedirect.PostForm(srv.URL+"/oauth/verify", url.Values{"user_code": {"MNOP-QRST-UVWX"}, "pairing_code": {testCode}})
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK || ownerCookie(resp) != nil {
		t.Errorf("device approval without opt-in: status %d, cookie %v", resp.StatusCode, ownerCookie(resp))
	}
}

func TestOwnerPagesNeedSignIn(t *testing.T) {
	app, _, srv := newTestApp(t)
	req := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "client_x", ClientName: "Agent",
		Code: "click('secret thing')", CodeHash: codeHash("click('secret thing')")})
	anon := &http.Client{}
	if status, _ := getPage(t, anon, srv.URL+"/manage"); status != http.StatusNotFound {
		t.Errorf("/manage should be 404, got %d", status)
	}
	status, page := getPage(t, anon, srv.URL+"/approve/"+req.ID)
	if status != http.StatusOK || !strings.Contains(page, `name="pairing_code"`) || strings.Contains(page, "secret thing") {
		t.Errorf("/approve without a session: %d\n%s", status, page)
	}
	// A POST without a session changes nothing.
	status, _ = postPage(t, anon, srv.URL+"/approve/"+req.ID, url.Values{"action": {"allow_once"}})
	if status != http.StatusUnauthorized {
		t.Errorf("POST without a session: %d", status)
	}
	if r, _ := app.approval(req.ID); r.Status != approvalPending {
		t.Errorf("status changed without a session: %s", r.Status)
	}
	// Signing in on the approval page goes through the pairing-code limiter.
	jar, _ := cookiejar.New(nil)
	browser := &http.Client{Jar: jar}
	status, page = postPage(t, browser, srv.URL+"/approve/"+req.ID, url.Values{"login": {"1"}, "pairing_code": {"111111"}})
	if status != http.StatusUnauthorized || !strings.Contains(page, "does not match") {
		t.Errorf("wrong code: %d", status)
	}
	if app.pairingStatus().Failures != 1 {
		t.Errorf("the wrong code was not counted")
	}
	status, page = postPage(t, browser, srv.URL+"/approve/"+req.ID, url.Values{"login": {"1"}, "pairing_code": {testCode}})
	if status != http.StatusOK || !strings.Contains(page, "secret thing") || !strings.Contains(page, `value="allow_once"`) {
		t.Errorf("after sign-in: %d\n%s", status, page)
	}
}

func (a *App) pairingStatus() controlPairing {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.pairingStatusLocked()
}

func TestOwnerLoginLockout(t *testing.T) {
	app, _, srv := newTestApp(t)
	req := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "client_x", ClientName: "Agent", Code: "return 1;", CodeHash: codeHash("return 1;")})
	c := &http.Client{}
	for i := 0; i < pairingFreeAttempts; i++ {
		postPage(t, c, srv.URL+"/approve/"+req.ID, url.Values{"login": {"1"}, "pairing_code": {"999999"}})
	}
	status, _ := postPage(t, c, srv.URL+"/approve/"+req.ID, url.Values{"login": {"1"}, "pairing_code": {testCode}})
	if status != http.StatusTooManyRequests {
		t.Errorf("right code during lockout: %d, want 429", status)
	}
	if app.ownerSessionCount() != 0 {
		t.Error("a session was issued during lockout")
	}
}

// A GET of the approval page never decides anything, so a link preview in
// a chat app cannot approve a request.
func TestApprovePageGetIsReadOnly(t *testing.T) {
	app, _, srv := newTestApp(t)
	owner := ownerBrowser(t, srv)
	req := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "client_x", ClientName: "Agent", Code: "return 1;", CodeHash: codeHash("return 1;")})
	for _, q := range []string{"", "?action=allow_once", "?action=temp_full_60m"} {
		if status, _ := getPage(t, owner, srv.URL+"/approve/"+req.ID+q); status != http.StatusOK {
			t.Errorf("GET %s: %d", q, status)
		}
	}
	if r, _ := app.approval(req.ID); r.Status != approvalPending {
		t.Errorf("a GET changed the request to %s", r.Status)
	}
	if p := app.scriptPolicy(); p.EffectivePolicy != scriptPolicyDefault {
		t.Errorf("a GET changed the policy: %+v", p)
	}
	if status, _ := getPage(t, owner, srv.URL+"/approve/ap_doesnotexist"); status != http.StatusNotFound {
		t.Errorf("unknown request: %d", status)
	}
}

func TestOwnerFormsNeedTheirCSRFToken(t *testing.T) {
	app, _, srv := newTestApp(t)
	owner := ownerBrowser(t, srv)
	other := ownerBrowser(t, srv)
	req := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "client_x", ClientName: "Agent", Code: "return 1;", CodeHash: codeHash("return 1;")})
	u := srv.URL + "/approve/" + req.ID
	_, otherPage := getPage(t, other, u)
	for _, token := range []string{"", "garbage", "1.2.3", csrfFrom(t, otherPage)} {
		status, _ := postPage(t, owner, u, url.Values{"csrf": {token}, "action": {"allow_once"}})
		if status != http.StatusForbidden {
			t.Errorf("csrf %q: status %d, want 403", token, status)
		}
	}
	if r, _ := app.approval(req.ID); r.Status != approvalPending {
		t.Fatalf("decided without a valid token: %s", r.Status)
	}
	_, ownerPage := getPage(t, owner, u)
	validToken := csrfFrom(t, ownerPage)
	if status, _ := postPage(t, owner, u, url.Values{"csrf": {validToken}, "action": {"allow_once"}}); status != http.StatusOK {
		t.Errorf("valid token: %d", status)
	}
	// A second decision on the same request is refused.
	// The decided page offers no buttons; a replayed form is refused.
	_, decided := getPage(t, owner, u)
	if strings.Contains(decided, `value="deny"`) {
		t.Error("a decided request still offers buttons")
	}
	if status, _ := postPage(t, owner, u, url.Values{"csrf": {validToken}, "action": {"deny"}}); status != http.StatusConflict {
		t.Errorf("second decision: %d", status)
	}
	if r, _ := app.approval(req.ID); r.Status != approvalApprovedOnce {
		t.Errorf("status = %s", r.Status)
	}
}

func TestOwnerPagesClosedWhilePaused(t *testing.T) {
	app, _, srv := newTestApp(t)
	owner := ownerBrowser(t, srv)
	app.setPaused(true)
	if status, _ := getPage(t, owner, srv.URL+"/approve/ap_abcdefgh"); status != http.StatusServiceUnavailable {
		t.Errorf("/approve while paused: %d", status)
	}
}

// Revoke All ends every owner session and pending script request, so a
// remote browser loses its say along with every client.
func TestRevokeAllEndsOwnerSessionsAndApprovals(t *testing.T) {
	app, _, srv := newTestApp(t)
	owner := ownerBrowser(t, srv)
	req := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "client_x", ClientName: "Agent", Code: "return 1;", CodeHash: codeHash("return 1;")})
	if _, _, err := app.revokeAll(); err != nil {
		t.Fatal(err)
	}
	if app.ownerSessionCount() != 0 {
		t.Error("owner sessions survived Revoke All")
	}
	if _, ok := app.approval(req.ID); ok {
		t.Error("a pending approval survived Revoke All")
	}
	nextReq := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "client_x", ClientName: "Agent", Code: "return 2;", CodeHash: codeHash("return 2;")})
	if _, page := getPage(t, owner, srv.URL+"/approve/"+nextReq.ID); !strings.Contains(page, `name="pairing_code"`) {
		t.Error("the owner cookie still works after Revoke All")
	}
	// And after a restart.
	re := newApp(strings.TrimSuffix(app.statePath, "/mcp-state.json"), "http://127.0.0.1:1/rpc", "secret")
	if re.ownerSessionCount() != 0 {
		t.Error("owner sessions came back from disk")
	}
}

func TestRevokeClientDropsItsApprovals(t *testing.T) {
	app, _, _ := newTestApp(t)
	mine := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "client_a", Code: "1", CodeHash: codeHash("1")})
	theirs := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "client_b", Code: "1", CodeHash: codeHash("1")})
	app.mu.Lock()
	app.state.Tokens[tokenHash("t")] = TokenRecord{ClientID: "client_a"}
	app.mu.Unlock()
	app.revokeClient("client_a")
	if _, ok := app.approval(mine.ID); ok {
		t.Error("the revoked client's approval survived")
	}
	if _, ok := app.approval(theirs.ID); !ok {
		t.Error("another client's approval was dropped")
	}
}

func TestOwnerSessionsCappedAndExpire(t *testing.T) {
	app, clock, _ := newTestApp(t)
	for i := 0; i < maxOwnerSessions+3; i++ {
		clock.t = clock.t.Add(1)
		app.issueOwnerSession(httptest.NewRecorder(), httptest.NewRequest("GET", "/", nil), "x")
	}
	if n := app.ownerSessionCount(); n != maxOwnerSessions {
		t.Errorf("%d sessions kept, want %d", n, maxOwnerSessions)
	}
	clock.t = clock.t.Add(ownerSessionTTL + 1)
	if n := app.ownerSessionCount(); n != 0 {
		t.Errorf("%d sessions after expiry", n)
	}
}

func TestApprovalsArePrunedAndBounded(t *testing.T) {
	app, clock, _ := newTestApp(t)
	for i := 0; i < maxPendingApproval+10; i++ {
		clock.t = clock.t.Add(1)
		app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "c", Code: string(rune('a' + i%26)), CodeHash: codeHash(strings.Repeat("x", i))})
	}
	app.mu.Lock()
	n := len(app.approvals)
	app.mu.Unlock()
	if n != maxPendingApproval {
		t.Errorf("%d pending approvals, want %d", n, maxPendingApproval)
	}
	clock.t = clock.t.Add(approvalTTL + 1)
	app.mu.Lock()
	app.pruneApprovalsLocked(clock.t)
	n = len(app.approvals)
	app.mu.Unlock()
	if n != 0 {
		t.Errorf("%d approvals after expiry", n)
	}
}

func TestControlScriptEndpoints(t *testing.T) {
	app, _, _ := newTestApp(t)
	app.scripts.put("job", "", "return 1;", "Agent", false, false)
	ctl := newControlServer(t, app)
	call := func(method, path, body string) (int, map[string]any) {
		return control(t, ctl, "secret", method, path, body)
	}
	if s, out := call("POST", "/control/script-policy", `{"policy":"full"}`); s != 200 || out["script_policy"] != "full" {
		t.Errorf("script-policy: %d %v", s, out)
	}
	if s, _ := call("POST", "/control/script-policy", `{"policy":"bogus"}`); s != 400 {
		t.Errorf("bogus policy: %d", s)
	}
	hash := codeHash("return 1;")
	if s, _ := call("POST", "/control/script-update", `{"name":"job","enabled":true,"approved":true}`); s != 400 {
		t.Errorf("script-update without code_hash: %d", s)
	}
	if s, out := call("POST", "/control/script-update", `{"name":"job","code_hash":"`+codeHash("other")+`","approved":true}`); s != 409 || out["error"] != "script_changed" {
		t.Errorf("script-update for another version: %d %v", s, out)
	}
	if s, out := call("POST", "/control/script-update", `{"name":"job","code_hash":"`+hash+`","enabled":true,"approved":true}`); s != 200 || out["script"].(map[string]any)["approved"] != true {
		t.Errorf("script-update: %d %v", s, out)
	}
	if s, out := call("POST", "/control/script-get", `{"name":"job"}`); s != 200 || out["script"].(map[string]any)["code"] != "return 1;" {
		t.Errorf("script-get: %d %v", s, out)
	}
	_, st := call("GET", "/control/status", "")
	if st["script_policy"] != "full" || len(st["scripts"].([]any)) != 1 {
		t.Errorf("status = %v", st)
	}
	if scr := st["scripts"].([]any)[0].(map[string]any); scr["code"] != nil || scr["code_hash"] != hash {
		t.Errorf("control status script = %v", scr)
	}
	if s, _ := call("POST", "/control/script-delete", `{"name":"job","code_hash":"`+codeHash("other")+`"}`); s != 409 {
		t.Errorf("script-delete for another version: %d", s)
	}
	if s, _ := call("POST", "/control/script-delete", `{"name":"job","code_hash":"`+hash+`"}`); s != 200 {
		t.Errorf("script-delete: %d", s)
	}
	if s, _ := call("POST", "/control/script-delete", `{"name":"job","code_hash":"`+hash+`"}`); s != 404 {
		t.Errorf("second delete: %d", s)
	}
}
