package main

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func TestBrowserJSONAndKeyboard(t *testing.T) {
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	f.hook = func(req bridgeRequest) any {
		switch req.Action {
		case "browser_cdp":
			if req.Params["method"] == "DOM.setFileInputFiles" {
				return map[string]any{"error_code": "unsupported", "outcome": "not_sent"}
			}
			if !strings.Contains(testJSONV1(req.Params), `"urls":["https://example.org"]`) {
				t.Error("array lost")
			}
		case "browser_type":
			if req.Params["submit"] != true {
				t.Error("submit lost")
			}
		case "browser_press":
			if req.Params["key"] != "Enter" {
				t.Error(req.Params["key"])
			}
		}
		return nil
	}
	run := func(src string) map[string]any {
		out, _ := callScriptTool(t, a, webCaller, "run", map[string]any{
			"target": "browser", "task_id": task, "code": src, "args": map[string]any{"ref": "@1", "page": "p1"}})
		return out
	}
	got := run(`const p=browser.page(args.page); p.click(args.ref)
        p.type("날씨",{target:args.ref,submit:true}); p.press("Enter")
        p.cdp("Network.getCookies",{urls:["https://example.org"],more:[null,true,[1,{x:2}]]})
        const next=p.goto("https://example.org"); const s=p.snapshot()
        return [next.title,s.title,s.url,s.nodes[0]?.value,s.nodes[0]?.checked]`)
	if got["ok"] != true || !strings.Contains(testJSONV1(got["result"]), `"Shop","Shop"`) || b.count("browser_press") != 1 {
		t.Fatal(got)
	}
	for _, src := range []string{
		`const x:any=[];x.push(x);p.cdp("Network.getCookies",{x})`,
		`const x:any=[];Object.defineProperty(x,0,{get(){p.press("Enter");return 0}});p.cdp("Network.getCookies",{x})`,
		`p.cdp("Network.getCookies",{x:[{get y(){p.press("Enter");return 0}}]})`,
		`p.cdp("Network.getCookies",{x:[new Proxy([],{get(){p.press("Enter");return 0}})]})`,
		`p.cdp("Network.getCookies",{x:[0/0]})`, `p.cdp("Network.getCookies",{x:[undefined]})`,
		`p.cdp("Network.getCookies",{x:Array(4097)})`, `let x:any=1; for(let i=0;i<17;i++) x=[x];p.cdp("Network.getCookies",{x})`,
		`(p as any).press("F1")`, `(p as any).type("x",{target:"@1",submit:1})`,
	} {
		got = run(`const p=browser.page("p1");` + src)
		if got["error_code"] != "invalid_args" {
			t.Error(src, got)
		}
	}
	if b.count("browser_cdp") != 1 || b.count("browser_press") != 1 {
		t.Fatal(b.list())
	}
	got = run(`browser.page("p1").cdp("DOM.setFileInputFiles",{files:["x"]})`)
	if got["error_code"] != "unsupported" || !strings.Contains(testJSONV1(got["hint"]), "screenshot") {
		t.Error(got)
	}
	got = run(`browser.page("p1").click(String(args.ref))`)
	if got["error_code"] != "type_error" || !strings.Contains(testJSONV1(got["hint"]), "snapshot") {
		t.Error(got)
	}
}

func TestBrowserIdleReconciliation(t *testing.T) {
	for _, state := range []string{"idle", "owner_tabs"} {
		a, _, f := browserApp(t)
		old := startWeb(t, a, webCaller)
		f.mu.Lock()
		f.state, f.id, f.taskClient = state, "", ""
		f.mu.Unlock()
		if startWeb(t, a, bothCaller) == old {
			t.Fatal("new task reused the expired task")
		}
	}
}

func TestBrowserDeliveryContracts(t *testing.T) {
	for _, method := range []string{"evaluate", "cdp", "missing_json"} {
		a, _, f := browserApp(t)
		task := startWeb(t, a, webCaller)
		f.hook = func(req bridgeRequest) any {
			if req.Action == "browser_cdp" || req.Action == "browser_evaluate" {
				if method == "missing_json" {
					return map[string]any{"ok": true, "outcome": "sent"}
				}
				return map[string]any{"ok": true, "json": "{}"}
			}
			return nil
		}
		src := `browser.page("p1").cdp("DOM.enable")`
		if method == "evaluate" {
			src = `browser.page("p1").evaluate("1")`
		}
		got := checkedRun(t, a, webCaller, "browser", task, src)
		if got["ok"] == true || got["outcome"] != "unknown" {
			t.Error(method, got)
		}
	}
	a, _, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	f.fail["goto"] = "navigation_failed"
	got := checkedRun(t, a, webCaller, "browser", task, `try {browser.page("p1").goto("https://example.org")} catch(e:any){return e.code}`)
	if got["result"] != "navigation_failed" || got["outcome"] != "sent" {
		t.Error(got)
	}
	f.fail["click"] = "sensitive_field"
	got = checkedRun(t, a, webCaller, "browser", task, `browser.page("p1").click("@1")`)
	if !strings.Contains(testJSONV1(got["hint"]), "request_control") {
		t.Error(got)
	}
}

func TestPendingReleaseAndRevoke(t *testing.T) {
	a, b, _ := browserApp(t)
	task := startWeb(t, a, webCaller)
	key := browserLink(t, a, task)
	args := map[string]any{"target": "browser", "task_id": task}
	if _, failed := callScriptTool(t, a, bothCaller, "release", args); !failed {
		t.Fatal("foreign release")
	}
	out, failed := callScriptTool(t, a, webCaller, "release", args)
	if failed || out["released"] != true || b.count("browser_invite_end") != 1 {
		t.Fatal(out, b.list())
	}
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
	task = startWeb(t, a, webCaller)
	view := browserClaim(t, a, browserLink(t, a, task))
	args["task_id"] = task
	if _, failed = callScriptTool(t, a, webCaller, "release", args); !failed || !a.take.blocked() {
		t.Fatal("claimed viewer lost")
	}
	a.state.Clients["other"] = OAuthClient{ClientID: "other"}
	a.revokeClient("other")
	takeDo(t, a, "heartbeat", view, "")
	if _, _, err := a.revokeAll(); err != nil || a.take.blocked() {
		t.Fatal("browser hold", err)
	}
	phone := takeTestApp(t, nil)
	key = takeLink(t, phone)
	out, failed = callScriptTool(t, phone, rpcCaller{ClientID: "agent"}, "release", phoneTarget())
	if failed || out["invitation_cancelled"] != true {
		t.Fatal(out)
	}
	takeDo(t, phone, "claim", takeMessage{Request: key}, "request_expired")
	view = takeClaim(t, phone, takeLink(t, phone))
	phone.revokeClient("agent")
	takeDo(t, phone, "heartbeat", view, "")
	if _, _, err := phone.revokeAll(); err != nil || phone.take.blocked() {
		t.Fatal("phone hold", err)
	}
}

func TestBusyCommandOnlyAcknowledgesItsViewer(t *testing.T) {
	a, _, _ := browserApp(t)
	view := browserClaim(t, a, browserLink(t, a, startWeb(t, a, webCaller)))
	owner := a.take.owner
	for op, field := range map[string]string{"input": "seq", "tab": "version"} {
		if a.commandError(owner, view, op, "busy")[field] != uint64(0) || a.commandError("other", view, op, "busy")[field] != nil {
			t.Fatal("wrong viewer", op)
		}
	}
	takeDo(t, a, "end", view, "")
}

func TestMalformedFirstClaimEndsOnlyItsOwnHold(t *testing.T) {
	a, b, f := browserApp(t)
	key := browserLink(t, a, startWeb(t, a, webCaller))
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_owner_begin" {
			f.state, f.locked = "owner_active", true
			return map[string]any{"ok": true, "tabs": []browserTab{}}
		}
		return nil
	}
	takeDo(t, a, "claim", takeMessage{Request: key, Origin: testOrigin}, "bridge_bad_response")
	if a.take.blocked() || b.count("browser_owner_end") != 1 || b.count("browser_owner_disconnect") != 0 {
		t.Fatal(b.list())
	}
}

func TestStopCannotClearNewReservation(t *testing.T) {
	a, _, _ := browserApp(t)
	ctl := newControlServer(t, a)
	run, pe := a.reserveBrowser(webCaller, "")
	if pe != nil {
		t.Fatal(pe)
	}
	defer run.finish()
	status, _ := control(t, ctl, "secret", "POST", "/control/browser-ended", `{"task_id":"previous"}`)
	if status != 409 || !run.valid() {
		t.Fatal(status)
	}
}

func TestSignOutBoundToOneSession(t *testing.T) {
	a := takeTestApp(t, nil)
	raw := ownerSessionPrefix + "test-owner"
	a.state.OwnerSessions[tokenHash(raw)] = OwnerSessionRecord{ExpiresAt: a.now().Add(time.Hour).UnixMilli()}
	send := func(method, origin string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, a.publicBase+"/take/api/signout", strings.NewReader("{}"))
		req.Header.Set("Origin", origin)
		req.Header.Set("Content-Type", "application/json")
		req.AddCookie(&http.Cookie{Name: ownerCookieName, Value: raw})
		w := httptest.NewRecorder()
		a.handleTakeAPI(w, req)
		return w
	}
	if send("GET", a.publicBase).Code != 403 || send("POST", "https://elsewhere.example").Code != 403 {
		t.Fatal("CSRF")
	}
	w := send("POST", a.publicBase)
	cookies := w.Result().Cookies()
	if w.Code != 200 || len(cookies) != 1 || cookies[0].MaxAge >= 0 || send("POST", a.publicBase).Code != 401 || a.ownerSessionCount() != 2 {
		t.Fatal(w.Code)
	}
	a.state.OwnerSessions[tokenHash(raw)] = OwnerSessionRecord{ExpiresAt: a.now().Add(time.Hour).UnixMilli()}
	a.stateReadOnly = true
	if send("POST", a.publicBase).Code != 500 || send("POST", a.publicBase).Code != 401 {
		t.Fatal("failed persistence must be reported and still end the in-memory session")
	}
}

func TestFinalGrantChecks(t *testing.T) {
	for _, pause := range []bool{true, false} {
		a, _, srv := newTestApp(t)
		id := registerClient(t, srv, testRedirect)
		a.pairingCode = func() (string, error) {
			if pause {
				a.setPaused(true)
			} else {
				a.authGen.Add(1)
			}
			return testCode, nil
		}
		resp, _ := postAuthorize(t, srv, authorizeForm(id, testCode))
		if resp.StatusCode == 302 || len(a.authCodes) != 0 || ownerCookie(resp) != nil {
			t.Fatal("issued code")
		}
		a.setPaused(false)
		now := a.now()
		a.authCodes["one"] = AuthCodeRecord{ClientID: id, CodeChallenge: sha256B64(testVerifier), ExpiresAt: now.Add(time.Minute).UnixMilli()}
		a.mu.Lock()
		_, refresh := a.issueTokensLocked(id, now)
		a.mu.Unlock()
		gen := a.authGen.Load()
		if pause {
			a.setPaused(true)
		} else {
			a.authGen.Add(1)
		}
		form := url.Values{"client_id": {id}, "code": {"one"}, "code_verifier": {testVerifier}, "refresh_token": {refresh}}
		for _, exchange := range []func(http.ResponseWriter, *http.Request, url.Values, uint64){a.exchangeCode, a.exchangeRefresh} {
			w := httptest.NewRecorder()
			exchange(w, httptest.NewRequest("POST", "/oauth/token", nil), form, gen)
			if w.Code != 503 || len(a.state.Tokens) != 1 {
				t.Fatal("issued token", w.Code)
			}
		}
	}
}

func TestPhoneLeaseAndAliases(t *testing.T) {
	a, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "scroll" {
			return map[string]any{"error_code": "reached_end", "reached_end": true}
		}
		if req.Action == "global_action" && (req.Params["action"] != "back" || req.LeaseTTLMs <= 0) {
			t.Error("wrong back action")
		}
		return map[string]any{"outcome": "sent"}
	})
	out := checkedRun(t, a, fullCaller, "phone", "", "return 1")
	if out["ok"] != true || a.lease.snapshot("") != nil {
		t.Fatal(out)
	}
	src := `phone.back();try{phone.scroll("down")}catch(e:any){return e.code}`
	out = checkedRun(t, a, fullCaller, "phone", "", src)
	if out["result"] != "reached_end" || b.count("global_action") != 1 {
		t.Fatal(out)
	}
	a.scripts.saveIfHash("simple", "", "return 42", "x", false, "", scriptDefinition{"1.0", "phone", tsContract{}})
	for _, target := range []string{"phone", "browser"} {
		out, failed := callScriptTool(t, a, fullCaller, "run", map[string]any{"name": "simple", "target": target})
		if failed != (target == "browser") {
			t.Fatal(out)
		}
	}
}
