package main

import (
	"errors"
	"io"
	"log"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// The owner approval page: /approve/<id> shows one script request and lets
// the owner decide it. It needs an owner session (the droidpod_owner cookie),
// which the browser gets by entering the pairing code: on a consent page
// (when "Remember this browser" is ticked), or on the sign-in form this page
// shows without one. A GET never changes anything, so a chat app's link
// preview cannot approve a request; every change is a POST with a CSRF token
// bound to the session.

const ownerCSS = `.card.wide{max-width:720px}
.code{margin:14px 0;padding:12px 14px;background:#0d0f12;border:1px solid #2a3038;border-radius:10px;max-height:420px;overflow:auto;font:12.5px/1.5 ui-monospace,SFMono-Regular,Menlo,monospace;color:#e6edf3;white-space:pre;tab-size:2}
.row{display:flex;gap:8px;flex-wrap:wrap}
.row button,.row select{flex:1 1 180px;width:auto}
button.secondary{background:#353d47}
button.secondary:hover{background:#2c333c}
button.danger{background:#8b2a2a}
button.danger:hover{background:#73201f}
select{margin-top:18px;min-height:48px;padding:10px;border-radius:10px;border:1px solid #353d47;background:#141619;color:#f1f3f5;font-size:14px}
.ok{margin:0 0 16px;padding:12px 14px;border-radius:10px;border:1px solid #1f5130;background:#14241a;color:#7ee2a0;font-size:13px;line-height:1.5}
.note{font-size:12px;color:#9aa4b0;margin-top:10px;line-height:1.5}
h2{font-size:15px;margin:22px 0 8px}
a{color:#58a6ff}
`

// ownerHeadHTML is the consent pages' head with the owner pages' styles and
// a wider card.
func ownerHeadHTML(cat *catalog, title string) string {
	style := strings.Replace(consentHeadStyle, "</style>", ownerCSS+"</style>", 1)
	style = strings.Replace(style, `<main class="card">`, `<main class="card wide">`, 1)
	return consentHeadPrefix + esc(cat.Lang) + consentHeadMid + esc(title) + style
}

func writeOwnerPage(w http.ResponseWriter, status int, cat *catalog, heading, body string) {
	h := w.Header()
	h.Set("Content-Type", "text/html; charset=utf-8")
	h.Set("Cache-Control", "no-store")
	h.Set("Vary", "Accept-Language, Cookie")
	h.Set("X-Frame-Options", "DENY")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src data:; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
	w.WriteHeader(status)
	page := ownerHeadHTML(cat, cat.T("owner_page_title")) + consentBrandMark + "<h1>" + esc(heading) + "</h1></div>\n" + body +
		"\n<div class=\"foot\">" + esc(cat.T("footer_owner")) + "</div>\n</main></body></html>"
	_, _ = io.WriteString(w, page)
}

func errBox(msg string) string {
	if msg == "" {
		return ""
	}
	return `<div class="err" role="alert">` + esc(msg) + "</div>\n"
}

func okBox(msg string) string {
	if msg == "" {
		return ""
	}
	return `<div class="ok" role="status">` + esc(msg) + "</div>\n"
}

// loginForm asks for the pairing code; it posts back to action.
func loginForm(cat *catalog, action, errMsg string) string {
	return "<p>" + esc(cat.T("owner_login_intro")) + "</p><br>\n" + errBox(errMsg) +
		`<form method="POST" action="` + esc(action) + `" autocomplete="off">
<input type="hidden" name="login" value="1">
<label for="pairing_code">` + esc(cat.T("label_pairing_code")) + `</label>
<input type="text" id="pairing_code" name="pairing_code" inputmode="numeric" pattern="[0-9 ]*" maxlength="7" autocomplete="one-time-code" placeholder="000 000" required autofocus>
<p class="hint">` + esc(cat.T("pairing_code_hint")) + `</p>
<button type="submit">` + esc(cat.T("owner_btn_sign_in")) + `</button></form>`
}

// readOwnerForm reads a small urlencoded form.
func (a *App) readOwnerForm(w http.ResponseWriter, r *http.Request) (url.Values, error) {
	raw, err := readBody(w, r, maxAuthorizeBody, a.bodyTimeout)
	if err != nil {
		return nil, err
	}
	return url.ParseQuery(string(raw))
}

// ownerLogin checks the pairing code from a sign-in form, with the same
// attempt limit as the consent page, and starts a session when it matches.
// It returns the status and message to show when it does not.
func (a *App) ownerLogin(w http.ResponseWriter, r *http.Request, cat *catalog, code string) (int, string) {
	gen := a.authGen.Load()
	switch res, wait := a.checkPairingCode(code); res {
	case pairingOK:
		if !a.unlessRevoked(gen, func() { a.issueOwnerSession(w, r, "owner page") }) {
			return http.StatusUnauthorized, ""
		}
		log.Printf("[Owner] signed in on an owner page")
		return 0, ""
	case pairingLocked:
		w.Header().Set("Retry-After", strconv.Itoa(int(wait/time.Second)+1))
		return http.StatusTooManyRequests, cat.Tf("err_pairing_locked", formatWaitWith(cat, wait))
	case pairingUnavailable:
		return http.StatusServiceUnavailable, cat.T("err_pairing_unavailable")
	default:
		log.Printf("[Owner] pairing code mismatch on an owner page")
		return http.StatusUnauthorized, cat.T("err_pairing_mismatch")
	}
}

func policyLabel(cat *catalog, p string) string {
	return cat.T("policy_" + p)
}

func policyOptions(cat *catalog, current string) string {
	var b strings.Builder
	for _, p := range []string{scriptPolicyOff, scriptPolicySavedOnly, scriptPolicyRunApproveSave, scriptPolicyFull} {
		sel := ""
		if p == current {
			sel = " selected"
		}
		b.WriteString(`<option value="` + p + `"` + sel + `>` + esc(policyLabel(cat, p)) + `</option>`)
	}
	return b.String()
}

func (a *App) policySummary(cat *catalog) string {
	pol := a.scriptPolicy()
	s := policyLabel(cat, pol.Policy)
	if pol.EffectivePolicy != pol.Policy {
		left := time.UnixMilli(pol.TempPolicyUntil).Sub(a.now())
		s += " · " + cat.Tf("policy_temp_active", policyLabel(cat, pol.EffectivePolicy), formatWaitWith(cat, left))
	}
	return s
}

func ownerPausedPage(w http.ResponseWriter, cat *catalog) {
	writeOwnerPage(w, http.StatusServiceUnavailable, cat, cat.T("device_paused_title"), "<p>"+esc(cat.T("err_paused"))+"</p>")
}

// ---------------------------------------------------------------- /approve/<id>

func validApprovalID(id string) bool {
	if !strings.HasPrefix(id, "ap_") || len(id) > 64 || len(id) < 8 {
		return false
	}
	for i := 3; i < len(id); i++ {
		c := id[i]
		if !(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
			return false
		}
	}
	return true
}

func approvalIntroKey(r *approvalRequest) string {
	switch r.Kind {
	case approvalSaveScript:
		return "approve_intro_save"
	case approvalDeleteScript:
		return "approve_intro_delete"
	case approvalSwitchMode:
		return "approve_intro_switch_mode"
	case approvalHighRisk:
		return "approve_intro_high_risk"
	}
	if r.ScriptName != "" {
		return "approve_intro_run_saved"
	}
	return "approve_intro_run"
}

func approvalReasonKey(reason string) string {
	switch reason {
	case "script_not_approved":
		return "approve_reason_not_approved"
	case "script_disabled":
		return "approve_reason_disabled"
	case "approval_required":
		return "approve_reason_switch_mode"
	case "confirmation_required":
		return "approve_reason_high_risk"
	}
	return "approve_reason_policy"
}

// introHTML puts the escaped client name in <strong> into an escaped template.
func introHTML(cat *catalog, key, name string) string {
	tmpl := esc(cat.T(key))
	strong := "<strong>" + esc(name) + "</strong>"
	if strings.Contains(tmpl, "%s") {
		return strings.Replace(tmpl, "%s", strong, 1)
	}
	return strong + " " + tmpl
}

func (a *App) renderApproval(w http.ResponseWriter, status int, cat *catalog, r *approvalRequest, session, flash, errMsg string) {
	var b strings.Builder
	b.WriteString(okBox(flash))
	b.WriteString(errBox(errMsg))
	b.WriteString("<p>" + introHTML(cat, approvalIntroKey(r), r.ClientName) + "</p>\n")
	if r.Status == approvalPending {
		b.WriteString(`<p class="note">` + esc(cat.T(approvalReasonKey(r.Reason))) + "</p>\n")
	}
	b.WriteString("<dl>\n")
	b.WriteString("<dt>" + esc(cat.T("label_client")) + "</dt><dd>" + esc(r.ClientName) + "</dd>\n")
	b.WriteString("<dt>" + esc(cat.T("label_action")) + "</dt><dd>" + esc(cat.T("kind_"+r.Kind)) + "</dd>\n")
	if r.ScriptName != "" {
		b.WriteString("<dt>" + esc(cat.T("label_script_name")) + "</dt><dd>" + esc(r.ScriptName) + "</dd>\n")
	}
	if r.Description != "" {
		b.WriteString("<dt>" + esc(cat.T("label_description")) + "</dt><dd>" + esc(r.Description) + "</dd>\n")
	}
	if (r.Kind == approvalRunScript || r.Kind == approvalHighRisk || r.Kind == approvalSwitchMode) && r.ArgsJSON != "" {
		// The approval holds for these args only.
		b.WriteString("<dt>" + esc(cat.T("label_args")) + `</dt><dd><code>` + esc(r.ArgsJSON) + "</code></dd>\n")
	}
	if isScriptApprovalKind(r.Kind) {
		b.WriteString("<dt>" + esc(cat.T("label_policy")) + "</dt><dd>" + esc(a.policySummary(cat)) + "</dd>\n")
	}
	if r.Status == approvalPending {
		b.WriteString("<dt>" + esc(cat.T("label_expires")) + "</dt><dd>" + esc(formatWaitWith(cat, r.ExpiresAt.Sub(a.now()))) + "</dd>\n")
	}
	b.WriteString("</dl>\n")
	if r.Code != "" {
		b.WriteString("<label>" + esc(cat.T("label_code")) + "</label>\n")
		b.WriteString(`<pre class="code"><code>` + esc(r.Code) + "</code></pre>\n")
	}
	if r.Status != approvalPending {
		b.WriteString("<p>" + esc(cat.T("approve_status_"+r.Status)) + "</p>\n")
		writeOwnerPage(w, status, cat, cat.T("approve_heading"), b.String())
		return
	}
	token := a.csrfToken(session)
	action := "/approve/" + r.ID
	b.WriteString(`<form method="POST" action="` + esc(action) + `"><input type="hidden" name="csrf" value="` + esc(token) + `">` + "\n")
	b.WriteString(`<div class="row">`)
	switch r.Kind {
	case approvalRunScript, approvalSwitchMode, approvalHighRisk:
		b.WriteString(`<button name="action" value="allow_once">` + esc(cat.T("btn_allow_once")) + `</button>`)
		if r.Kind == approvalRunScript && r.ScriptName != "" {
			b.WriteString(`<button class="secondary" name="action" value="approve_save">` + esc(cat.T("btn_approve_saved")) + `</button>`)
		}
	case approvalSaveScript:
		b.WriteString(`<button name="action" value="approve_save">` + esc(cat.T("btn_save_script")) + `</button>`)
	case approvalDeleteScript:
		b.WriteString(`<button class="danger" name="action" value="approve_save">` + esc(cat.T("btn_delete_script")) + `</button>`)
	}
	b.WriteString("</div>\n")
	if isScriptApprovalKind(r.Kind) {
		b.WriteString(`<div class="row">`)
		b.WriteString(`<button class="secondary" name="action" value="temp_full_15m">` + esc(cat.T("btn_temp_full_15")) + `</button>`)
		b.WriteString(`<button class="secondary" name="action" value="temp_full_60m">` + esc(cat.T("btn_temp_full_60")) + `</button>`)
		b.WriteString("</div>\n")
		b.WriteString(`<p class="note">` + esc(cat.T("temp_full_note")) + "</p>\n")
	}
	b.WriteString(`<div class="row"><button class="danger" name="action" value="deny">` + esc(cat.T("btn_decline")) + `</button></div>` + "\n</form>\n")

	if isScriptApprovalKind(r.Kind) {
		b.WriteString("<h2>" + esc(cat.T("label_policy")) + "</h2>\n")
		b.WriteString(`<form method="POST" action="` + esc(action) + `"><input type="hidden" name="csrf" value="` + esc(token) + `"><input type="hidden" name="action" value="set_policy">`)
		b.WriteString(`<div class="row"><select name="policy" aria-label="` + esc(cat.T("label_policy")) + `">` + policyOptions(cat, a.scriptPolicy().Policy) + `</select>`)
		b.WriteString(`<button class="secondary" type="submit">` + esc(cat.T("btn_set_policy")) + `</button></div></form>` + "\n")
		b.WriteString(`<p class="note">` + esc(cat.T("policy_help")) + "</p>\n")
	}
	writeOwnerPage(w, status, cat, cat.T("approve_heading"), b.String())
}

func (a *App) handleApprove(w http.ResponseWriter, r *http.Request) {
	cat := catalogForRequest(r)
	if r.Method != http.MethodGet && r.Method != http.MethodPost {
		writeOwnerPage(w, http.StatusMethodNotAllowed, cat, cat.T("device_err_invalid_title"), "")
		return
	}
	if a.isPaused() {
		ownerPausedPage(w, cat)
		return
	}
	id := strings.TrimPrefix(r.URL.Path, "/approve/")
	notFound := func() {
		writeOwnerPage(w, http.StatusNotFound, cat, cat.T("approve_not_found_title"), "<p>"+esc(cat.T("approve_not_found_body"))+"</p>")
	}
	if !validApprovalID(id) {
		notFound()
		return
	}
	self := "/approve/" + id
	session := a.ownerSession(r)

	if r.Method == http.MethodGet {
		req, ok := a.approval(id)
		if !ok {
			notFound()
			return
		}
		if session == "" {
			writeOwnerPage(w, http.StatusOK, cat, cat.T("owner_login_heading"), loginForm(cat, self, ""))
			return
		}
		a.renderApproval(w, http.StatusOK, cat, req, session, "", "")
		return
	}

	form, err := a.readOwnerForm(w, r)
	if err != nil {
		writeOwnerPage(w, http.StatusBadRequest, cat, cat.T("device_err_read_title"), "<p>"+esc(cat.T("device_err_try_again"))+"</p>")
		return
	}
	if form.Get("login") == "1" {
		if _, ok := a.approval(id); !ok {
			notFound()
			return
		}
		if status, msg := a.ownerLogin(w, r, cat, form.Get("pairing_code")); status != 0 {
			writeOwnerPage(w, status, cat, cat.T("owner_login_heading"), loginForm(cat, self, msg))
			return
		}
		http.Redirect(w, r, self, http.StatusSeeOther)
		return
	}
	if session == "" {
		if _, err := r.Cookie(ownerCookieName); err == nil {
			a.clearOwnerCookie(w, r)
		}
		writeOwnerPage(w, http.StatusUnauthorized, cat, cat.T("owner_login_heading"), loginForm(cat, self, ""))
		return
	}
	if !a.checkCSRF(session, form.Get("csrf")) {
		writeOwnerPage(w, http.StatusForbidden, cat, cat.T("approve_heading"), errBox(cat.T("owner_err_csrf"))+
			`<p><a href="`+esc(self)+`">`+esc(cat.T("owner_reload"))+`</a></p>`)
		return
	}
	req, ok := a.approval(id)
	if !ok {
		notFound()
		return
	}
	var flash, errMsg string
	// The session is checked again, together with the change, now that the
	// whole body is in: Revoke All while it was arriving voids the form.
	if err := a.asOwner(session, func() error {
		flash, errMsg = a.decide(cat, req, form)
		return nil
	}); err != nil {
		a.clearOwnerCookie(w, r)
		writeOwnerPage(w, http.StatusUnauthorized, cat, cat.T("owner_login_heading"), loginForm(cat, self, ""))
		return
	}
	if latest, ok := a.approval(id); ok {
		req = latest
	}
	status := http.StatusOK
	if errMsg != "" {
		status = http.StatusConflict
	}
	a.renderApproval(w, status, cat, req, session, flash, errMsg)
}

var errApprovalAction = errors.New("action not available")

// decide applies the owner's choice on a pending request. The request is
// claimed first, so a double submit applies it once; if what it asks for
// then fails, the request goes back to pending.
func (a *App) decide(cat *catalog, req *approvalRequest, form url.Values) (flash, errMsg string) {
	if req.Status != approvalPending {
		return "", cat.T("approve_already_decided")
	}
	action := form.Get("action")
	// Off is strict: while it holds, a script request can only be declined, or the
	// policy changed. Mode-switch and high-risk action gates stay independent.
	if action != "deny" && action != "set_policy" && isScriptApprovalKind(req.Kind) && a.scriptPolicy().Policy == scriptPolicyOff {
		return "", cat.T("owner_err_scripts_off")
	}
	var status string
	var apply func() error
	switch action {
	case "allow_once":
		if req.Kind != approvalRunScript && req.Kind != approvalSwitchMode && req.Kind != approvalHighRisk {
			return "", cat.T("owner_err_action")
		}
		status = approvalApprovedOnce
	case "approve_save":
		if req.Kind == approvalRunScript && req.ScriptName == "" {
			return "", cat.T("owner_err_action")
		}
		status = approvalApprovedSaved
		if req.Kind == approvalDeleteScript {
			status = approvalApprovedDelete
		}
		apply = func() error { return a.applyApproval(req) }
	case "temp_full_15m", "temp_full_60m":
		status = approvalApprovedTemp
		d := 15 * time.Minute
		if action == "temp_full_60m" {
			d = 60 * time.Minute
		}
		apply = func() error {
			prev := a.policySnapshot()
			if _, err := a.elevateScriptPolicy(d); err != nil {
				return err
			}
			// A save or a delete is carried out now; a run goes ahead on
			// the agent's retry, under the elevated policy. If the save or
			// delete fails (e.g. script_changed), undo the elevation too.
			if req.Kind != approvalRunScript {
				if err := a.applyApproval(req); err != nil {
					a.restorePolicy(prev)
					return err
				}
			}
			return nil
		}
	case "set_policy":
		p := form.Get("policy")
		if !validScriptPolicy(p) {
			return "", cat.T("owner_err_action")
		}
		status = approvalApprovedPolicy
		apply = func() error {
			_, err := a.setScriptPolicy(p, false)
			return err
		}
	case "deny":
		status = approvalDenied
	default:
		return "", cat.T("owner_err_action")
	}
	if _, ok := a.decideApproval(req.ID, status); !ok {
		return "", cat.T("approve_already_decided")
	}
	if apply != nil {
		if err := apply(); err != nil {
			a.reopenApproval(req.ID)
			log.Printf("[Owner] approval %s could not be applied: %v", req.Kind, err)
			return "", cat.Tf("owner_err_failed", err.Error())
		}
	}
	log.Printf("[Owner] script request %s decided: %s (client=%s)", req.Kind, status, req.ClientID)
	a.recordDecision(req, status, form.Get("policy"))
	return cat.T("approve_status_" + status), ""
}

// applyApproval carries out what a save, delete or saved-script run asked
// for, on exactly the version the owner read: each store change checks the
// code hash under the store's lock (errScriptChanged otherwise).
func (a *App) applyApproval(req *approvalRequest) error {
	switch req.Kind {
	case approvalSaveScript:
		_, err := a.scripts.saveIfHash(req.ScriptName, req.Description, req.Code, req.ClientName, true, true, true, req.PrevHash)
		return err
	case approvalDeleteScript:
		if err := a.scripts.deleteIfHash(req.ScriptName, req.CodeHash); err != nil && !errors.Is(err, errScriptNotFound) {
			return err
		}
		return nil
	case approvalRunScript:
		on := true
		_, err := a.scripts.setFlagsIfHash(req.ScriptName, req.CodeHash, &on, &on)
		return err
	}
	return errApprovalAction
}

func (a *App) reopenApproval(id string) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if r, ok := a.approvals[id]; ok {
		r.Status = approvalPending
	}
}
