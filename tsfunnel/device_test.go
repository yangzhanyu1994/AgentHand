package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

func deviceClient(t *testing.T, s *httptest.Server, method string) OAuthClient {
	t.Helper()
	body := `{"client_name":"Test agent","grant_types":["` + deviceGrantType + `","refresh_token"],"token_endpoint_auth_method":"` + method + `"}`
	r, err := http.Post(s.URL+"/oauth/register", "application/json", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	var c OAuthClient
	if r.StatusCode != 201 || json.NewDecoder(r.Body).Decode(&c) != nil || c.ClientID == "" || len(c.RedirectURIs) != 0 {
		t.Fatal("device registration failed")
	}
	return c
}

func deviceRequest(t *testing.T, s *httptest.Server, f url.Values, want int) (url.Values, url.Values) {
	t.Helper()
	r, err := http.PostForm(s.URL+"/oauth/device", f)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	if r.StatusCode != want {
		t.Fatalf("device request: got %d want %d", r.StatusCode, want)
	}
	if want != 200 {
		return nil, nil
	}
	var d struct {
		Code     string `json:"device_code"`
		User     string `json:"user_code"`
		URL      string `json:"verification_uri_complete"`
		Interval int    `json:"interval"`
		TTL      int    `json:"expires_in"`
	}
	if json.NewDecoder(r.Body).Decode(&d) != nil || d.Code == "" || d.User == "" || d.URL != "https://"+s.Listener.Addr().String()+"/oauth/verify?user_code="+d.User || d.Interval != 5 || d.TTL != 600 || r.Header.Get("Cache-Control") != "no-store" {
		t.Fatal("invalid device response")
	}
	return url.Values{"client_id": {f.Get("client_id")}, "grant_type": {deviceGrantType}, "device_code": {d.Code}}, url.Values{"user_code": {d.User}}
}

func verifyDevice(t *testing.T, s *httptest.Server, f url.Values, post bool, want int) string {
	t.Helper()
	var r *http.Response
	var err error
	if post {
		r, err = noRedirect.PostForm(s.URL+"/oauth/verify", f)
	} else {
		r, err = noRedirect.Get(s.URL + "/oauth/verify?" + f.Encode())
	}
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	b, _ := io.ReadAll(r.Body)
	if r.StatusCode != want || r.Header.Get("Location") != "" || r.Header.Get("Cache-Control") != "no-store" {
		t.Fatalf("verification: got %d want %d", r.StatusCode, want)
	}
	return string(b)
}

func deviceError(t *testing.T, s *httptest.Server, f url.Values, want string) {
	t.Helper()
	status, out := exchange(t, s, f)
	if status < 400 || out["error"] != want || out["access_token"] != nil {
		t.Fatalf("poll: %d %v want %s", status, out["error"], want)
	}
}

func TestDeviceFlow(t *testing.T) {
	a, clock, s := newTestApp(t)
	c := deviceClient(t, s, "none")
	poll, form := deviceRequest(t, s, url.Values{"client_id": {c.ClientID}}, 200)
	if !strings.Contains(verifyDevice(t, s, nil, false, 200), "Request code") {
		t.Fatal("manual entry missing")
	}
	page := verifyDevice(t, s, form, false, 200)
	if strings.Contains(page, poll.Get("device_code")) || !strings.Contains(page, form.Get("user_code")) || !strings.Contains(page, scopeRead) || strings.Contains(page, scopeControl) {
		t.Fatal("incorrect consent page")
	}
	clock.t = clock.t.Add(deviceInterval)
	deviceError(t, s, poll, "authorization_pending")
	deviceError(t, s, poll, "slow_down")
	form.Set("pairing_code", "111111")
	verifyDevice(t, s, form, true, 401)
	form.Set("pairing_code", testCode)
	form.Set("scope", scopeFull)
	approvedPage := verifyDevice(t, s, form, true, 200)
	if !strings.Contains(approvedPage, "Request approved") || !strings.Contains(approvedPage, `href="https://github.com/yangzhanyu1994/droidpod-"`) {
		t.Fatal("approval failed or missing GitHub star link")
	}
	verifyDevice(t, s, form, true, 400)
	clock.t = clock.t.Add(2 * deviceInterval)
	poll.Set("client_id", deviceClient(t, s, "none").ClientID)
	deviceError(t, s, poll, "invalid_grant")
	poll.Set("client_id", c.ClientID)
	status, out := exchange(t, s, poll)
	if status != 200 || out["scope"] != scopeRead || mcpStatus(t, s, out["access_token"].(string)) != 200 {
		t.Fatal("device token failed")
	}
	deviceError(t, s, poll, "expired_token")
	status, out = exchange(t, s, url.Values{"grant_type": {"refresh_token"}, "client_id": {c.ClientID}, "refresh_token": {out["refresh_token"].(string)}})
	if status != 200 || out["scope"] != scopeRead {
		t.Fatal("refresh failed")
	}
	a.revokeAll()
	if mcpStatus(t, s, out["access_token"].(string)) != 401 {
		t.Fatal("revoked token accepted")
	}
}

func TestDeviceLimitsAndDecisions(t *testing.T) {
	a, clock, s := newTestApp(t)
	c := deviceClient(t, s, "client_secret_post")
	f := url.Values{"client_id": {c.ClientID}}
	deviceRequest(t, s, f, 401)
	f.Set("client_secret", c.ClientSecret)
	f.Set("scope", "unknown")
	deviceRequest(t, s, f, 400)
	f.Set("scope", scopeControl)
	poll, form := deviceRequest(t, s, f, 200)
	deviceError(t, s, poll, "invalid_client")
	poll.Set("client_secret", c.ClientSecret)
	a.setPaused(true)
	deviceRequest(t, s, f, 503)
	verifyDevice(t, s, form, false, 503)
	deviceError(t, s, poll, "temporarily_unavailable")
	a.setPaused(false)
	if !strings.Contains(verifyDevice(t, s, form, false, 200), scopeFull) {
		t.Fatal("control scope missing")
	}
	form.Set("deny", "1")
	declinedPage := verifyDevice(t, s, form, true, 200)
	if !strings.Contains(declinedPage, "Request declined") || strings.Contains(declinedPage, "github.com/HyunSeob/droidpod") {
		t.Fatal("declined page unexpected")
	}
	deviceError(t, s, poll, "access_denied")
	poll, form = deviceRequest(t, s, f, 200)
	poll.Set("client_secret", c.ClientSecret)
	clock.t = clock.t.Add(deviceTTL)
	deviceError(t, s, poll, "expired_token")
	verifyDevice(t, s, form, false, 400)
	_, form = deviceRequest(t, s, f, 200)
	form.Set("pairing_code", "111111")
	for i := 1; i < pairingFreeAttempts; i++ {
		verifyDevice(t, s, form, true, 401)
	}
	verifyDevice(t, s, form, true, 429)
	if res, _ := a.checkPairingCode(testCode); res != pairingLocked {
		t.Fatal("pairing limiter not shared")
	}
	a.unlockPairing()
	form.Set("pairing_code", testCode)
	verifyDevice(t, s, form, true, 200)
	a.revokeClient(c.ClientID)
	if len(a.devices) != 0 {
		t.Fatal("device grant survived client revocation")
	}
}

func TestDeviceRevokeDuringApproval(t *testing.T) {
	a, _, s := newTestApp(t)
	c := deviceClient(t, s, "none")
	poll, form := deviceRequest(t, s, url.Values{"client_id": {c.ClientID}}, 200)
	a.pairingCode = func() (string, error) { a.revokeAll(); return testCode, nil }
	form.Set("pairing_code", testCode)
	verifyDevice(t, s, form, true, 400)
	deviceError(t, s, poll, "invalid_client")
}

func TestDeviceCapacityAndPruning(t *testing.T) {
	a, clock, s := newTestApp(t)
	legacy := registerClient(t, s, testRedirect)
	deviceRequest(t, s, url.Values{"client_id": {legacy}}, 400)
	c := deviceClient(t, s, "none")
	f := url.Values{"client_id": {c.ClientID}}
	for i := 0; i < maxDeviceGrants; i++ {
		deviceRequest(t, s, f, 200)
	}
	deviceRequest(t, s, f, 429)
	clock.t = clock.t.Add(deviceInterval)
	for i := 0; i <= maxUnlinkedClients; i++ {
		registerClient(t, s, testRedirect)
	}
	if _, ok := a.state.Clients[c.ClientID]; !ok {
		t.Fatal("active device registration pruned")
	}
	clock.t = clock.t.Add(deviceTTL)
	deviceRequest(t, s, f, 200)
	if len(a.devices) != 1 {
		t.Fatal("expired requests retained")
	}
}

func TestDeviceFlowDownscoping(t *testing.T) {
	a, clock, s := newTestApp(t)
	c := deviceClient(t, s, "none")

	// Full request shows scope choice without initial autofocus and lets the owner narrow to read-only.
	poll, form := deviceRequest(t, s, url.Values{"client_id": {c.ClientID}, "scope": {scopeFull}}, 200)
	page := verifyDevice(t, s, form, false, 200)
	if !strings.Contains(page, `name="grant_scope"`) || !strings.Contains(page, `value="`+scopeFull+`" checked`) || strings.Contains(page, "autofocus") {
		t.Fatalf("device full consent page missing scope selector or has initial autofocus:\n%s", page)
	}
	// Duplicate or unknown grant_scope and duplicate deny fail closed with 400.
	badForm := url.Values{"user_code": {form.Get("user_code")}, "pairing_code": {testCode}, "grant_scope": {"unknown"}}
	verifyDevice(t, s, badForm, true, 400)
	dupGrant := url.Values{"user_code": {form.Get("user_code")}, "pairing_code": {testCode}, "grant_scope": {scopeRead, scopeFull}}
	verifyDevice(t, s, dupGrant, true, 400)
	dupDeny := url.Values{"user_code": {form.Get("user_code")}, "deny": {"1", "0"}}
	verifyDevice(t, s, dupDeny, true, 400)

	// Read-only selection survives both 401 mismatch and 429 lockout retries, with autofocus on retry.
	form.Set("grant_scope", scopeRead)
	form.Set("pairing_code", "111111")
	for i := 1; i < pairingFreeAttempts; i++ {
		retryPage := verifyDevice(t, s, form, true, 401)
		if !strings.Contains(retryPage, `value="`+scopeRead+`" checked`) || !strings.Contains(retryPage, "autofocus") {
			t.Fatalf("device 401 retry did not preserve read-only choice with autofocus:\n%s", retryPage)
		}
	}
	lockPage := verifyDevice(t, s, form, true, 429)
	if !strings.Contains(lockPage, `value="`+scopeRead+`" checked`) {
		t.Fatalf("device 429 retry did not preserve read-only choice:\n%s", lockPage)
	}
	a.unlockPairing()
	form.Set("pairing_code", testCode)
	if !strings.Contains(verifyDevice(t, s, form, true, 200), "Request approved") {
		t.Fatal("device downscoped approval failed")
	}
	clock.t = clock.t.Add(deviceInterval)
	status, out := exchange(t, s, poll)
	if status != 200 || out["scope"] != scopeRead {
		t.Fatalf("device downscoped token: status=%d out=%v, want %q", status, out, scopeRead)
	}
	// Verify downscoped Device Flow token is actually blocked from mutating MCP calls.
	req, _ := http.NewRequest("POST", s.URL+"/mcp", strings.NewReader(
		`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_global_action","arguments":{"action":"home"}}}`))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+out["access_token"].(string))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	bodyBytes, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if !strings.Contains(string(bodyBytes), "insufficient_scope") {
		t.Fatalf("downscoped device token allowed control: %s", string(bodyBytes))
	}
	status, refreshed := exchange(t, s, url.Values{
		"grant_type":    {"refresh_token"},
		"client_id":     {c.ClientID},
		"refresh_token": {out["refresh_token"].(string)},
		"scope":         {scopeFull},
	})
	if status != 200 || refreshed["scope"] != scopeRead {
		t.Fatalf("device downscoped refresh: status=%d out=%v, want %q", status, refreshed, scopeRead)
	}

	// A read-only device request offers no selector and rejects widening via grant_scope with 400.
	poll, form = deviceRequest(t, s, url.Values{"client_id": {c.ClientID}, "scope": {scopeRead}}, 200)
	readPage := verifyDevice(t, s, form, false, 200)
	if strings.Contains(readPage, `name="grant_scope"`) {
		t.Fatalf("read-only device consent page should not show scope selector:\n%s", readPage)
	}
	form.Set("grant_scope", scopeFull)
	form.Set("pairing_code", testCode)
	verifyDevice(t, s, form, true, 400)
	form.Del("grant_scope")
	verifyDevice(t, s, form, true, 200)
	clock.t = clock.t.Add(deviceInterval)
	status, out = exchange(t, s, poll)
	if status != 200 || out["scope"] != scopeRead {
		t.Fatalf("read-only device request was widened: status=%d out=%v", status, out)
	}
}
