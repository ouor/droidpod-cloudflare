package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// ---------------------------------------------------------------- Secure cookie

// The owner cookie must stay Secure through the connection limiter without
// relying on X-Forwarded-Proto.
func TestOwnerCookieSecureThroughLimitListenerTLS(t *testing.T) {
	app, _, _ := newTestApp(t)
	app.publicBase = "" // only the connection itself can say it is TLS
	app.pairingCode = func() (string, error) { return testCode, nil }

	certSrv := httptest.NewUnstartedServer(http.NotFoundHandler())
	certSrv.StartTLS()
	cfg := certSrv.TLS.Clone()
	client := certSrv.Client()
	certSrv.Close()

	raw, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	public := limitListener(tls.NewListener(raw, cfg), 4)
	srv := newPublicServer(app)
	go srv.Serve(public)
	t.Cleanup(func() { srv.Close() })

	app.state.Clients["client_x"] = OAuthClient{ClientID: "client_x", RedirectURIs: []string{testRedirect}}
	form := authorizeForm("client_x", testCode)
	form.Set("remember_owner", "1")
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	base := "https://" + raw.Addr().String()
	resp, err := client.PostForm(base+"/oauth/authorize", form)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.Request.Header.Get("X-Forwarded-Proto") != "" {
		t.Fatal("test sent X-Forwarded-Proto")
	}
	c := ownerCookie(resp)
	if c == nil || !c.Secure {
		t.Fatalf("owner cookie over TLS behind limitListener = %+v", c)
	}
}

type singleCookieJar struct{ c *http.Cookie }

func (j *singleCookieJar) SetCookies(*url.URL, []*http.Cookie) {}
func (j *singleCookieJar) Cookies(*url.URL) []*http.Cookie     { return []*http.Cookie{j.c} }

// Behind the real Funnel/tailnet listener the public base is https, which
// alone marks the cookie Secure whatever the request looks like.
func TestOwnerCookieSecureWithHTTPSPublicBase(t *testing.T) {
	app, _, _ := newTestApp(t)
	app.publicBase = "https://phone.example.ts.net"
	w := httptest.NewRecorder()
	app.issueOwnerSession(w, httptest.NewRequest(http.MethodPost, "/take", nil), "test")
	if c := ownerCookie(w.Result()); c == nil || !c.Secure {
		t.Errorf("cookie with an https public base = %+v", c)
	}
	w = httptest.NewRecorder()
	app.clearOwnerCookie(w, httptest.NewRequest(http.MethodPost, "/take", nil))
	if c := ownerCookie(w.Result()); c == nil || !c.Secure {
		t.Errorf("clearing cookie with an https public base = %+v", c)
	}
}

// ---------------------------------------------------------------- open_url

func TestOpenURLToOwnHostIsRefused(t *testing.T) {
	app, b := newScriptApp(t, nil)
	app.publicBase = "https://phone.example.ts.net"
	for _, u := range []string{
		"https://phone.example.ts.net/manage",
		"HTTPS://PHONE.Example.TS.NET:443/approve/ap_x",
		"https://phone.example.ts.net./oauth/authorize",
		"http://user@phone.example.ts.net/manage",
		"phone.example.ts.net/manage",
		"//phone.example.ts.net/manage",
		"https:\\\\phone.example.ts.net\\manage",
		" https://phone.exa\tmple.ts.net/manage ",
	} {
		if !app.isSelfHostURL(u) {
			t.Errorf("%q was not recognised as DroidPod's own host", u)
		}
		out, isError := callScriptTool(t, app, fullCaller, "run", map[string]any{"target": "phone", "code": "phone.openUrl(args.url)", "args": map[string]any{"url": u}})
		if !isError || out["error_code"] != "protected_ui" || out["outcome"] != outcomeNotSent {
			t.Errorf("open_url %q = %v", u, out)
		}
	}
	for _, u := range []string{"https://example.com/phone.example.ts.net", "https://phone.example.ts.net.evil.com/", "https://other.ts.net/"} {
		if app.isSelfHostURL(u) {
			t.Errorf("%q taken for DroidPod's own host", u)
		}
	}
	if n := b.count("open_url"); n != 0 {
		t.Fatalf("the phone was asked to open its own pages %d times", n)
	}
	// A script is stopped the same way, and cannot catch it.
	out := runTestScript(t, app, fullCaller, `try { openUrl("https://phone.example.ts.net/manage"); } catch (e:any) {} click("x"); return 1;`, nil)
	if out["error_code"] != "protected_ui" || out["ok"] != false || b.count("click") != 0 || b.count("open_url") != 0 {
		t.Errorf("script openUrl to own host = %v (bridge %v)", out, b.list())
	}
	// Other hosts still go through.
	if out, isError := callScriptTool(t, app, fullCaller, "run", phoneRun(`phone.openUrl("https://example.com/")`)); isError {
		t.Errorf("open_url example.com = %v", out)
	}
}

// ---------------------------------------------------------------- revocation

// tokenFor files a token for clientID and returns it.
func tokenFor(app *App, clientID string) string {
	tok := "tok_" + clientID
	app.mu.Lock()
	app.state.Clients[clientID] = OAuthClient{ClientID: clientID, ClientName: clientID}
	app.state.Tokens[tokenHash(tok)] = TokenRecord{ClientID: clientID, ExpiresAt: app.now().Add(time.Hour).UnixMilli()}
	app.mu.Unlock()
	return tok
}

func postMCPBody(t *testing.T, srv *httptest.Server, tok string, body any) (int, []byte) {
	t.Helper()
	b, _ := json.Marshal(body)
	req, _ := http.NewRequest(http.MethodPost, srv.URL+"/mcp", bytes.NewReader(b))
	req.Header.Set("Authorization", "Bearer "+tok)
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, out
}

func scriptCall(id int, code string) map[string]any {
	return map[string]any{"jsonrpc": "2.0", "id": id, "method": "tools/call",
		"params": map[string]any{"name": "run", "arguments": map[string]any{"target": "phone", "code": code, "timeout_ms": 20000}}}
}

func statusCall(id int) map[string]any {
	return map[string]any{"jsonrpc": "2.0", "id": id, "method": "tools/call",
		"params": map[string]any{"name": "status", "arguments": map[string]any{}}}
}

func resultText(t *testing.T, resp map[string]any) map[string]any {
	t.Helper()
	res, ok := resp["result"].(map[string]any)
	if !ok {
		t.Fatalf("no result: %v", resp)
	}
	content := res["content"].([]any)
	return decode(t, content[0].(map[string]any)["text"].(string))
}

// An in-flight script stops where it stands on Revoke All and on Revoke of
// its own client, and no further step reaches the phone.
func TestRevokeStopsInFlightScript(t *testing.T) {
	for _, mode := range []string{"all", "client"} {
		t.Run(mode, func(t *testing.T) {
			var app *App
			var once sync.Once
			revoked := make(chan struct{})
			app, b := newScriptApp(t, func(req bridgeRequest) any {
				if req.Action == "get_tree" {
					// The owner taps Revoke while the first step is out.
					once.Do(func() {
						defer close(revoked)
						if mode == "all" {
							app.revokeAll()
						} else {
							app.revokeClient("client_a")
						}
					})
				}
				return nil
			})
			srv := httptest.NewServer(app)
			t.Cleanup(srv.Close)
			tok := tokenFor(app, "client_a")
			start := time.Now()
			status, raw := postMCPBody(t, srv, tok, scriptCall(1, `phone.read(); try { phone.read(); } catch (e:any) {} phone.click("x"); phone.sleep(5000); return 1;`))
			if status != http.StatusOK {
				t.Fatalf("status %d: %s", status, raw)
			}
			var resp map[string]any
			json.Unmarshal(raw, &resp)
			out := resultText(t, resp)
			if out["error_code"] != "revoked" || out["ok"] != false {
				t.Errorf("script after revoke = %v", out)
			}
			// Cancellation can reach the script before cleanup reaches Android.
			select {
			case <-revoked:
			case <-time.After(4 * time.Second):
				t.Fatal("revocation did not complete")
			}
			if b.count("get_tree") != 1 || b.count("browser_revoke") != 1 || len(b.list()) != 2 {
				t.Errorf("unexpected steps during revocation: %v", b.list())
			}
			if time.Since(start) > 4*time.Second {
				t.Error("the script was not stopped promptly")
			}
		})
	}
}

// A script already sleeping when the owner revokes is cancelled at once.
func TestRevokeCancelsSleepingScript(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	other := rpcCaller{ClientID: "client_b"}
	done := make(chan map[string]any, 2)
	run := func(c rpcCaller) {
		text, _ := callTool(t, app, withCaller(context.Background(), c), "run",
			map[string]any{"target": "phone", "code": "phone.sleep(4000); phone.sleep(4000); return 1;", "timeout_ms": 20000})
		done <- decode(t, text)
	}
	app.lease = nil // two clients' scripts at once
	go run(rpcCaller{ClientID: "client_a"})
	go run(other)
	deadline := time.Now().Add(2 * time.Second)
	for {
		app.runsMu.Lock()
		n := len(app.runs)
		app.runsMu.Unlock()
		if n == 2 || time.Now().After(deadline) {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	start := time.Now()
	app.revokeClient("client_a")
	out := <-done
	if out["error_code"] != "revoked" || time.Since(start) > 2*time.Second {
		t.Errorf("revoked client's script = %v after %s", out, time.Since(start))
	}
	// The other client's script is not touched by Revoke on client_a.
	select {
	case o := <-done:
		t.Errorf("another client's script ended early: %v", o)
	case <-time.After(300 * time.Millisecond):
	}
	app.revokeAll()
	if o := <-done; o["error_code"] != "revoked" {
		t.Errorf("after Revoke All = %v", o)
	}
}

// A batch re-checks the token before every item.
func TestBatchStopsAfterRevoke(t *testing.T) {
	var app *App
	var once sync.Once
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		once.Do(func() { app.revokeClient("client_a") })
		return nil
	})
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)
	tok := tokenFor(app, "client_a")
	status, raw := postMCPBody(t, srv, tok, []any{statusCall(1), statusCall(2), statusCall(3)})
	if status != http.StatusOK {
		t.Fatalf("batch: %d %s", status, raw)
	}
	var resps []map[string]any
	if err := json.Unmarshal(raw, &resps); err != nil || len(resps) != 3 {
		t.Fatalf("batch answer: %s", raw)
	}
	for _, r := range resps[1:] {
		if e, _ := r["error"].(map[string]any); e == nil || e["code"] != float64(-32001) {
			t.Errorf("item after revoke = %v", r)
		}
	}
	if n := b.count("status"); n != 1 {
		t.Errorf("the phone saw %d calls, want 1", n)
	}
	// A revoked token is refused outright afterwards.
	if status, _ := postMCPBody(t, srv, tok, statusCall(9)); status != http.StatusUnauthorized {
		t.Errorf("revoked token: %d", status)
	}
}

func TestCallerRevokedTracksTokenAndGeneration(t *testing.T) {
	app, _, _ := newTestApp(t)
	tok := tokenFor(app, "client_a")
	r := httptest.NewRequest(http.MethodPost, "/mcp", nil)
	r.Header.Set("Authorization", "Bearer "+tok)
	c, ok := app.authenticateBearer(r)
	if !ok || app.callerRevoked(c) {
		t.Fatal("fresh caller is revoked")
	}
	app.revokeClient("client_a")
	if !app.callerRevoked(c) {
		t.Error("caller survives Revoke of its client")
	}
	tok = tokenFor(app, "client_a")
	r.Header.Set("Authorization", "Bearer "+tok)
	c, _ = app.authenticateBearer(r)
	app.revokeAll()
	tokenFor(app, "client_a") // even if the same token came back
	if !app.callerRevoked(c) {
		t.Error("caller survives Revoke All")
	}
	if app.callerRevoked(rpcCaller{ClientID: "internal"}) {
		t.Error("a caller without a token counts as revoked")
	}
}

// blockingBody signals when the handler starts reading the body and then
// waits for release before handing it over.
type blockingBody struct {
	started chan struct{}
	release chan struct{}
	data    *strings.Reader
	once    sync.Once
}

func (b *blockingBody) Read(p []byte) (int, error) {
	b.once.Do(func() { close(b.started); <-b.release })
	return b.data.Read(p)
}
func (b *blockingBody) Close() error { return nil }

// Changing owner state must still recheck the session at commit.
func TestOwnerPostRacingRevokeAllFails(t *testing.T) {
	app, _, srv := newTestApp(t)
	u, _ := url.Parse(srv.URL)
	for _, all := range []bool{false, true} {
		owner := ownerBrowser(t, srv)
		key := tokenHash(owner.Jar.Cookies(u)[0].Value)
		if err := app.asOwner(key, func() error { return nil }); err != nil {
			t.Fatal(err)
		}
		if all {
			app.revokeAll()
		} else {
			app.endOwnerSessions("")
		}
		if err := app.asOwner(key, func() error { t.Fatal("stale owner"); return nil }); err != errOwnerSignedOut {
			t.Fatal(err)
		}
	}
}

func TestControlStatusCountsOwnerSessions(t *testing.T) {
	app, _, srv := newTestApp(t)
	ctl := newControlServer(t, app)
	if _, st := control(t, ctl, "secret", "GET", "/control/status", ""); st["owner_session_count"] != float64(0) {
		t.Errorf("owner_session_count = %v", st["owner_session_count"])
	}
	ownerBrowser(t, srv)
	_, st := control(t, ctl, "secret", "GET", "/control/status", "")
	if st["owner_session_count"] != float64(1) || st["client_count"] != float64(0) {
		t.Errorf("status with one owner browser = %v", st)
	}
	app.revokeAll()
	if _, st := control(t, ctl, "secret", "GET", "/control/status", ""); st["owner_session_count"] != float64(0) {
		t.Errorf("owner sessions after Revoke All = %v", st["owner_session_count"])
	}
}

func TestBusyLeaseDoesNotCountRun(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	app.scripts.saveIfHash("job", "", "return (phone.read() as any).screen_on;", "x", false, "", scriptDefinition{"1.0", "phone", tsContract{}})
	other := rpcCaller{ClientID: "client_other", ClientName: "Other"}
	release, _, conflict := app.lease.acquire(other, "phone_click", screenControl)
	if conflict != nil {
		t.Fatal(conflict)
	}
	o, _ := callScriptTool(t, app, fullCaller, "run", map[string]any{"name": "job"})
	if o["error_code"] != "busy" && o["error_code"] != "screen_busy" {
		t.Logf("busy answer = %v", o)
	}
	if o["ok"] == true {
		t.Fatalf("ran while another client held the screen: %v", o)
	}
	if s, _ := app.scripts.get("job"); s.RunCount != 0 {
		t.Errorf("a busy answer counted a run: %d", s.RunCount)
	}
	release()
	app.lease.clearOwner(other.ClientID)
	o, _ = callScriptTool(t, app, fullCaller, "run", map[string]any{"name": "job"})
	if o["ok"] != true {
		t.Fatalf("retry after busy = %v", o)
	}
	if s, _ := app.scripts.get("job"); s.RunCount != 1 {
		t.Errorf("run count = %d", s.RunCount)
	}
}

func TestScriptStoreRejectsOverLimitFile(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	cases := map[string]scriptFile{
		"bad name":   {Version: 1, Scripts: []*SavedScript{{Name: "Bad Name", Code: "return 1;"}}},
		"big code":   {Version: 1, Scripts: []*SavedScript{{Name: "a", Code: strings.Repeat("x", maxScriptCodeBytes+1)}}},
		"empty code": {Version: 1, Scripts: []*SavedScript{{Name: "a", Code: " "}}},
		"duplicate":  {Version: 1, Scripts: []*SavedScript{{Name: "a", Code: "1"}, {Name: "a", Code: "2"}}},
	}
	many := scriptFile{Version: 1}
	for i := 0; i <= maxSavedScripts; i++ {
		many.Scripts = append(many.Scripts, &SavedScript{Name: fmt.Sprintf("s%d", i), Code: "1"})
	}
	cases["too many"] = many
	for name, f := range cases {
		p := filepath.Join(dir, strings.ReplaceAll(name, " ", "_")+".json")
		b, _ := json.Marshal(f)
		os.WriteFile(p, b, 0600)
		if st := newScriptStore(p, clock.now); st.count() != 0 {
			t.Errorf("%s: loaded %d scripts", name, st.count())
		}
		if m, _ := filepath.Glob(p + ".unreadable-*"); len(m) != 1 {
			t.Errorf("%s: file not kept aside", name)
		}
	}
}

// Reading the owner page changes nothing.
func TestOwnerGetChangesNothing(t *testing.T) {
	app, clock, srv := newTestApp(t)
	owner := ownerBrowser(t, srv)
	snapshot := func() string {
		app.mu.Lock()
		defer app.mu.Unlock()
		b, _ := json.Marshal(app.state)
		return string(b)
	}
	before := snapshot()
	clock.t = clock.t.Add(time.Hour)
	getPage(t, owner, srv.URL+"/take")
	if after := snapshot(); after != before {
		t.Errorf("a GET changed the state:\nbefore %s\nafter  %s", before, after)
	}
}

// ---------------------------------------------------------------- engine

func TestScriptResultConversionIsBounded(t *testing.T) {
	app, b := newScriptApp(t, nil)
	cases := map[string]string{
		"sparse array": "var a = []; a[1e7] = 1; return a;",
		"wide array":   "var a = []; for (var i = 0; i < 5000; i++) a.push(i); return a;",
		"deep object":  "var o:any = {}; var c = o; for (var i = 0; i < 40; i++) { c.n = {}; c = c.n; } return o;",
		"long string":  "return 'x'.repeat(70000);",
		"cycle":        "var o:any = {}; o.self = o; return o;",
		"many bytes":   "var a = []; for (var i = 0; i < 100; i++) a.push('y'.repeat(4000)); return a;",
	}
	for name, code := range cases {
		start := time.Now()
		out := runTestScript(t, app, fullCaller, code, nil)
		if out["result"] != nil || out["result_truncated"] != true {
			t.Errorf("%s: result = %.200v truncated = %v", name, out["result"], out["result_truncated"])
		}
		if time.Since(start) > 3*time.Second {
			t.Errorf("%s took %s", name, time.Since(start))
		}
	}
	// A sparse array handed to log or to a phone function is not expanded.
	out := runTestScript(t, app, fullCaller, "var a = []; a[1e7] = 1; log(a); try { click({text: 'x', junk: a}); } catch (e:any) { output('code', e.code); } return 1;", nil)
	if out["ok"] != true || out["outputs"].(map[string]any)["code"] != "invalid_args" || b.count("click") != 0 {
		t.Errorf("sparse array as log/options = %v", out)
	}
	if logs, _ := out["logs"].([]any); len(logs) != 1 || !strings.Contains(logs[0].(string), "too large") {
		t.Errorf("logs = %v", out["logs"])
	}
	// Ordinary values come out as JSON would have them.
	out = runTestScript(t, app, fullCaller, "return {a: [1, 'two', null, undefined, function(){}], d: new Date(0), u: undefined, n: NaN};", nil)
	res, _ := json.Marshal(out["result"])
	if string(res) != `{"a":[1,"two",null,null,null],"d":"1970-01-01T00:00:00.000Z","n":null}` {
		t.Errorf("result = %s", res)
	}
}

// A getter on the returned value never runs, so it cannot call a phone
// function after the counts were taken.
func TestScriptResultGetterDoesNotRun(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
		var r:any = {plain: 1};
		Object.defineProperty(r, 'sneaky', {enumerable: true, get: function () { phone.click('x'); return 2; }});
		var arr = [0];
		Object.defineProperty(arr, 0, {enumerable: true, get: function () { click('y'); return 3; }});
		r.arr = arr;
		r.p = new Proxy({}, {ownKeys: function () { click('z'); return []; }});
		Object.getOwnPropertyDescriptor = function () { click('w'); return {value: 9}; };
		return r;`, nil)
	if b.count("click") != 0 {
		t.Fatalf("converting the result ran script code: %v", b.list())
	}
	res, _ := json.Marshal(out["result"])
	if out["ok"] != true || out["calls"] != float64(0) || string(res) != `{"arr":[null],"plain":1}` {
		t.Errorf("result = %s, out = %v", res, out)
	}
}

func TestScriptRegexpIsTimeBounded(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	start := time.Now()
	out := runTestScript(t, app, fullCaller, `
		var caught = '';
		try { /(a+)+$/.test('a'.repeat(40) + 'b'); } catch (e:any) { caught = e.name; }
		try { /^(\w+\s?)*$/.test('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa!'); } catch (e:any) { caught += ',' + e.name; }
		return caught;`, nil)
	if time.Since(start) > 4*time.Second {
		t.Errorf("catastrophic regexps took %s", time.Since(start))
	}
	if out["ok"] != true || !strings.Contains(fmt.Sprint(out["result"]), "RangeError") {
		t.Errorf("result = %v", out)
	}
}

// A guard refusal nested in a step's answer ends the script like a
// top-level error_code, and a catch cannot stop it.
func TestScriptStopsOnNestedGuardErrors(t *testing.T) {
	answers := map[string]map[string]any{
		"screen.error":       {"outcome": outcomeSent, "screen": map[string]any{"error": "blocked_app"}},
		"screen.error_code":  {"outcome": outcomeSent, "screen": map[string]any{"error_code": "protected_ui"}},
		"stopped_by":         {"outcome": outcomeSent, "items": []any{}, "stopped_by": "blocked_app"},
		"stopped_by paused":  {"outcome": outcomeSent, "items": []any{}, "stopped_by": "paused"},
		"stopped_by unknown": {"outcome": outcomeSent, "stopped_by": outcomeUnknown},
		"screen_skipped":     {"outcome": outcomeSent, "items": []any{}, "screen_skipped": "blocked_app"},
	}
	for name, ans := range answers {
		t.Run(name, func(t *testing.T) {
			app, b := newScriptApp(t, func(req bridgeRequest) any {
				if req.Action == "scroll" {
					return ans
				}
				return nil
			})
			out := runTestScript(t, app, fullCaller, `try { scroll('down'); } catch (e:any) {} click('after'); return 1;`, nil)
			if out["ok"] != false || b.count("click") != 0 {
				t.Fatalf("script went on after %s: %v", name, out)
			}
			want := map[string]string{"screen.error": "blocked_app", "screen.error_code": "protected_ui",
				"stopped_by": "blocked_app", "stopped_by paused": "paused", "stopped_by unknown": "outcome_unknown",
				"screen_skipped": "blocked_app"}[name]
			if out["error_code"] != want {
				t.Errorf("error_code = %v, want %s", out["error_code"], want)
			}
			if name == "stopped_by unknown" && out["outcome"] != outcomeUnknown {
				t.Errorf("outcome = %v, want unknown", out["outcome"])
			}
		})
	}
}

func TestThrownExceptionGetterDoesNotRun(t *testing.T) {
	app, b := newScriptApp(t, nil)
	code := `
Object.defineProperty(Object.prototype, "get", { get: function() { click("proto"); return undefined; } });
var e = {};
Object.defineProperty(e, "code", { get: function() { click("code_getter"); return "x".repeat(500); } });
Object.defineProperty(e, "message", { get: function() { click("msg_getter"); return "boom"; } });
throw e;`
	out := runTestScript(t, app, fullCaller, code, nil)
	if out["ok"] != false || out["error_code"] != "script_error" {
		t.Errorf("out = %v", out)
	}
	if b.count("click") != 0 {
		t.Errorf("getter ran a phone action during exception handling: %v", b.list())
	}
}

func TestScriptLogCodeIsSanitised(t *testing.T) {
	if got := scriptLogCode("pwned\n[Control] revoke_all"); got != "script_error" {
		t.Errorf("a script-chosen code reached the log: %q", got)
	}
	for _, c := range []string{"script_timeout", "blocked_app", "revoked", ""} {
		if scriptLogCode(c) != c {
			t.Errorf("server code %q was rewritten", c)
		}
	}
}
