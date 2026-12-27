package main

import (
	"net/http"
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
		!strings.Contains(page, "never in a browser on the DroidPod phone") {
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
	r := httptest.NewRequest(http.MethodPost, "/take", nil)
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
	app.devices["k"] = &deviceGrant{clientID: "client_dev", userCode: "ABCD-EFGH-IJKL", expires: app.now().Add(deviceTTL)}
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
	app.devices["k2"] = &deviceGrant{clientID: "client_dev", userCode: "MNOP-QRST-UVWX", expires: app.now().Add(deviceTTL)}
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

func TestScriptApprovalRouteRemoved(t *testing.T) {
	_, _, srv := newTestApp(t)
	c := ownerBrowser(t, srv)
	if status, _ := getPage(t, c, srv.URL+"/approve/old"); status != 404 {
		t.Fatal(status)
	}
	if status, _ := postPage(t, c, srv.URL+"/approve/old", url.Values{"action": {"allow_once"}}); status != 404 {
		t.Fatal(status)
	}
}

func (a *App) pairingStatus() controlPairing {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.pairingStatusLocked()
}

func TestOwnerLoginLockout(t *testing.T) {
	app, _, _ := newTestApp(t)
	login := func(code string) int {
		status, _ := app.ownerLogin(httptest.NewRecorder(), httptest.NewRequest("POST", "/take/auth/code", nil), defaultCatalog, code)
		return status
	}
	for i := 0; i < pairingFreeAttempts; i++ {
		login("999999")
	}
	status := login(testCode)
	if status != http.StatusTooManyRequests {
		t.Errorf("right code during lockout: %d, want 429", status)
	}
	if app.ownerSessionCount() != 0 {
		t.Error("a session was issued during lockout")
	}
}

func TestRevokeAllEndsOwnerSessions(t *testing.T) {
	app, _, srv := newTestApp(t)
	ownerBrowser(t, srv)
	if _, _, err := app.revokeAll(); err != nil {
		t.Fatal(err)
	}
	if app.ownerSessionCount() != 0 {
		t.Error("owner sessions survived Revoke All")
	}
	// And after a restart.
	re := newApp(strings.TrimSuffix(app.statePath, "/mcp-state.json"), "http://127.0.0.1:1/rpc", "secret")
	if re.ownerSessionCount() != 0 {
		t.Error("owner sessions came back from disk")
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

func TestControlScriptEndpoints(t *testing.T) {
	app, _, _ := newTestApp(t)
	app.scripts.put("job", "", "return 1;", "Agent")
	ctl := newControlServer(t, app)
	call := func(method, path, body string) (int, map[string]any) {
		return control(t, ctl, "secret", method, path, body)
	}
	hash := codeHash("return 1;")
	if s, out := call("POST", "/control/script-get", `{"name":"job"}`); s != 200 || out["script"].(map[string]any)["code"] != "return 1;" {
		t.Errorf("script-get: %d %v", s, out)
	}
	_, st := call("GET", "/control/status", "")
	if st["script_policy"] != nil || len(st["scripts"].([]any)) != 1 {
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
