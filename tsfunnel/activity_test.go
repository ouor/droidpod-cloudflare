package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"testing"
	"time"
)

func newTestActivity(t *testing.T) (*activityLog, *fakeClock) {
	t.Helper()
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	return newActivityLog(filepath.Join(t.TempDir(), activityFileName), clock.now), clock
}

func activityKinds(entries []activityEntry) []string {
	var out []string
	for _, e := range entries {
		out = append(out, e.Kind)
	}
	return out
}

func click(client string) activityEntry {
	return activityEntry{Kind: activityCall, ClientID: client, ClientName: client, Tool: "run", Result: outcomeSent}
}

func read(tool string) activityEntry {
	return activityEntry{Kind: activityCall, ClientID: "c", ClientName: "c", Tool: tool, Result: activityOK}
}

// What a client sends, what is on the phone and what a script contains must
// not be anywhere in the file, whichever way a call ends.
func TestActivityHoldsNothingSensitive(t *testing.T) {
	const secret = "s3cr3t-canary"
	app := newBridgeApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "type":
			return map[string]any{"outcome": "not_sent", "error_code": secret, "error": "typed " + secret, "package": secret}
		case "screenshot":
			return map[string]any{"base64": secret, "screen_width": 1}
		case "get_notifications":
			return map[string]any{"notifications": []any{map[string]any{"text": secret}}}
		}
		return map[string]any{"outcome": "sent", "package": secret,
			"screen": map[string]any{"package": secret, "tree": "[1] Text \"" + secret + "\""}}
	})
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "client_0123456789abcdef", ClientName: "Claude"})
	callTool(t, app, ctx, "run", map[string]any{"target": "phone", "code": "phone.type(args)", "args": map[string]any{"text": secret}})
	callTool(t, app, ctx, "run", map[string]any{"target": "phone", "code": "phone.click(args)", "args": map[string]any{"text": secret}})
	callTool(t, app, ctx, "run", map[string]any{"target": "phone", "code": "phone.openUrl(args)", "args": map[string]any{"url": "https://example.com/" + secret}})
	callTool(t, app, ctx, "screenshot", phoneTarget())
	callTool(t, app, ctx, "run", phoneRun("phone.notifications()"))
	callTool(t, app, ctx, "run", map[string]any{"target": "phone", "code": `const e:any = new Error("` + secret + `"); e.code = "` + secret + `"; throw e`, "args": map[string]any{"a": secret}})
	callTool(t, app, ctx, "run", map[string]any{"name": secret})
	callTool(t, app, ctx, "scripts", map[string]any{"action": secret})
	app.handleRPC(ctx, map[string]any{"id": 1, "method": "tools/call", "params": map[string]any{"name": secret}})

	raw, err := os.ReadFile(app.activity.path)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), secret) {
		t.Errorf("the activity log holds text of a call:\n%s", raw)
	}
	if got := len(app.activity.list()); got != 9 {
		t.Errorf("%d entries, want 9:\n%s", got, raw)
	}
	if strings.Contains(string(raw), "0123456789abcdef") {
		t.Errorf("the whole client id was stored:\n%s", raw)
	}
	fi, err := os.Stat(app.activity.path)
	if err != nil || fi.Mode().Perm() != 0o600 {
		t.Errorf("mode %v, want 0600 (err=%v)", fi.Mode(), err)
	}
}

func TestActivityRecordsHowCallsEnd(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "click":
			return map[string]any{"outcome": "sent"}
		case "type":
			return map[string]any{"outcome": "unknown", "error_code": "action_timeout", "error": "x"}
		case "get_tree":
			if req.Params["only_interactive"] == true {
				return map[string]any{"screen": map[string]any{"error": "no_active_window"}}
			}
			return map[string]any{"screen": map[string]any{"package": "a", "tree": "[1] X"}}
		case "wait":
			return map[string]any{"error_code": "wait_timeout", "error": "x"}
		case "read_list":
			return map[string]any{"outcome": "not_sent", "items": []any{}}
		case "scroll":
			return map[string]any{"outcome": "sent", "error_code": "blocked_app", "error": "x"}
		}
		return map[string]any{}
	})
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Claude"})
	for _, c := range []struct {
		ctx  context.Context
		tool string
		args map[string]any
		want activityEntry
	}{
		{ctx, "run", map[string]any{"target": "phone", "code": "phone.click(args)", "args": map[string]any{"text": "OK"}}, activityEntry{Steps: 1, Result: "sent"}},
		{ctx, "run", map[string]any{"target": "phone", "code": "phone.type(args)", "args": map[string]any{"text": "hi"}}, activityEntry{Steps: 1, Result: "unknown", ErrorCode: "action_timeout"}},
		{ctx, "run", phoneRun("phone.read()"), activityEntry{Steps: 1, Result: "ok"}},
		{ctx, "run", map[string]any{"target": "phone", "code": "phone.read(args)", "args": map[string]any{"only_interactive": true}}, activityEntry{Steps: 1, Result: "not_sent", ErrorCode: "no_active_window"}},
		{ctx, "run", map[string]any{"target": "phone", "code": "phone.wait(args)", "args": map[string]any{"text": "Done"}}, activityEntry{Steps: 1, Result: "not_sent", ErrorCode: "wait_timeout"}},
		{ctx, "run", phoneRun("phone.clik(1)"), activityEntry{Result: "not_sent", ErrorCode: "type_error"}},
		{ctx, "scripts", map[string]any{"action": "save", "target": "phone", "name": "job", "code": "phone.click('a'); phone.click('b')"},
			activityEntry{Result: "ok", Detail: "save", Script: "job"}},
		{ctx, "run", map[string]any{"name": "job"}, activityEntry{Result: "sent", Script: "job", Steps: 2}},
		{ctx, "run", map[string]any{"target": "phone", "code": "return 1"}, activityEntry{Result: "ok"}},
		{ctx, "run", map[string]any{"target": "phone", "code": "phone.click('a'); throw new Error('x')"},
			activityEntry{Result: "sent_failed", ErrorCode: "script_error", Steps: 1}},
		{ctx, "run", map[string]any{"target": "phone", "code": "phone.wait({text: 'a'})"},
			activityEntry{Result: "not_sent", ErrorCode: "wait_timeout", Steps: 1}},
		{ctx, "run", phoneRun("phone.readList()"), activityEntry{Steps: 1, Result: "ok"}},
		{ctx, "run", phoneRun("phone.scroll()"), activityEntry{Steps: 1, Result: "sent_failed", ErrorCode: "blocked_app"}},
		{ctx, "scripts", map[string]any{"action": "delete", "name": "job"}, activityEntry{Result: "ok", Detail: "delete", Script: "job"}},
	} {
		text, _ := callTool(t, app, c.ctx, c.tool, c.args)
		clock.t = clock.t.Add(time.Second)
		got := app.activity.list()[0]
		want := c.want
		want.Kind, want.ClientID, want.ClientName, want.Tool = activityCall, "c1", "Claude", c.tool
		if !got.same(want) {
			t.Errorf("%s: recorded %+v, want %+v\nanswer: %s", c.tool, got, want, text)
		}
	}
}

// Repeating calls that change nothing, one or several in turn, must not push
// an input out of the log.
func TestActivityMergesRepeatedReads(t *testing.T) {
	l, clock := newTestActivity(t)
	l.add(click("c"))
	const n = 1500
	for i := range n {
		clock.t = clock.t.Add(time.Second)
		l.add(read([]string{"status", "help", "screenshot"}[i%3]))
	}
	got := l.list()
	if len(got) != 4 || got[3].Tool != "run" {
		t.Fatalf("%d entries: %+v", len(got), got)
	}
	if got[0].Count != n/3 || got[0].LastAt != clock.t.UnixMilli() || got[0].At >= got[0].LastAt {
		t.Errorf("merged entry %+v", got[0])
	}
	if s := l.summary(); s.LastAt != clock.t.UnixMilli() || s.LastClient != "c" {
		t.Errorf("summary %+v", s)
	}

	// A long pause starts a new entry; inputs are never merged.
	l.add(click("c"))
	l.add(click("c"))
	l.add(read("status"))
	clock.t = clock.t.Add(activityMergeWindow + time.Second)
	l.add(read("status"))
	if got := len(l.list()); got != 7 {
		t.Errorf("%d entries, want 7", got)
	}

	// The counts survive a restart, although the file holds many lines more.
	re := newActivityLog(l.path, clock.now)
	if fmt.Sprint(re.list()) != fmt.Sprint(l.list()) {
		t.Errorf("after a restart:\n%+v\nwant\n%+v", re.list(), l.list())
	}
}

// Each group has a limit of its own: whatever can be repeated at will leaves
// the groups that matter more alone, in memory and after a restart.
func TestActivityIsBoundedByGroup(t *testing.T) {
	l, clock := newTestActivity(t)
	step := func(e activityEntry) {
		clock.t = clock.t.Add(activityMergeWindow + time.Second)
		l.add(e)
	}
	step(activityEntry{Kind: activityPaired, ClientID: "c", ClientName: "Claude", Detail: "read"})
	step(click("first"))
	for i := range 3 * maxActivityReads {
		// Reads that differ are not merged: saved scripts that send nothing.
		step(activityEntry{Kind: activityCall, ClientID: "c", Tool: "run", Script: fmt.Sprintf("s%d", i), Result: activityOK})
	}
	// A list that fits on the screen is read without any input.
	for range 5 * maxActivityReads {
		step(activityEntry{Kind: activityCall, ClientID: "c", Tool: "run", Result: activityOK})
	}
	for range 5 * maxActivityGuesses {
		step(activityEntry{Kind: activityPairingLocked})
	}
	check := func(what string, inputs, reads, events, guesses int) {
		t.Helper()
		for _, log := range []*activityLog{l, newActivityLog(l.path, clock.now)} {
			got := [4]int{len(log.inputs.entries), len(log.reads.entries), len(log.events.entries), len(log.guesses.entries)}
			if want := [4]int{inputs, reads, events, guesses}; got != want {
				t.Errorf("%s: inputs, reads, events, guesses = %v, want %v", what, got, want)
			}
		}
	}
	check("reads and wrong codes", 1, maxActivityReads, 1, maxActivityGuesses)
	for range 5 * maxActivityInputs {
		step(click("c"))
	}
	check("inputs", maxActivityInputs, maxActivityReads, 1, maxActivityGuesses)
	for range 3 * maxActivityEvents {
		step(activityEntry{Kind: activityPaused})
	}
	check("access changes", maxActivityInputs, maxActivityReads, maxActivityEvents, maxActivityGuesses)
	raw, _ := os.ReadFile(l.path)
	if n := strings.Count(string(raw), "\n"); n > 2*maxActivity+1 {
		t.Errorf("the file grew to %d lines", n)
	}
}

// A file that cannot be read is not replaced: what is in it and what was
// recorded meanwhile are both there once it can be read again.
func TestActivityKeepsAFileItCannotRead(t *testing.T) {
	l, clock := newTestActivity(t)
	l.add(click("one"))
	if err := os.Chmod(l.path, 0); err != nil {
		t.Fatal(err)
	}
	if _, err := os.ReadFile(l.path); err == nil {
		t.Skip("running as a user that can read anything")
	}
	re := newActivityLog(l.path, clock.now)
	re.add(click("two"))
	if err := os.Chmod(l.path, 0o600); err != nil {
		t.Fatal(err)
	}
	re.add(click("three"))
	for _, log := range []*activityLog{re, newActivityLog(l.path, clock.now)} {
		var got []string
		for _, e := range log.list() {
			got = append(got, e.ClientID)
		}
		if strings.Join(got, " ") != "three two one" {
			t.Errorf("entries of %v, want three two one", got)
		}
	}
}

// An entry keeps copies of the few characters it needs, not the request they
// came in.
func TestActivityDoesNotHoldOnToRequests(t *testing.T) {
	l, _ := newTestActivity(t)
	big := strings.Repeat(" ", 1<<20)
	heap := func() uint64 {
		runtime.GC()
		var m runtime.MemStats
		runtime.ReadMemStats(&m)
		return m.HeapAlloc
	}
	before := heap()
	for i := range 32 {
		padded := big + fmt.Sprintf("job%d", i)
		l.add(activityEntry{Kind: activityCall, Tool: "run", Result: outcomeSent,
			Script: strings.TrimSpace(padded), ClientName: strings.TrimSpace(padded)})
	}
	if grown := int64(heap()) - int64(before); grown > 4<<20 {
		t.Errorf("32 entries hold %d bytes", grown)
	}
	runtime.KeepAlive(l)
}

func TestActivityNameKeepsNoLinks(t *testing.T) {
	for in, want := range map[string]string{
		"Claude":                       "Claude",
		"mcp-remote v0.1.2 (Dr. Kim)":  "mcp-remote v0.1.2 (Dr. Kim)",
		"https://example.com/a?b=c":    "",
		"see www.example.com":          "",
		"example.com/secret":           "",
		"com.kakao.talk":               "",
		"go to e\u200bxample.com":      "",
		strings.Repeat("a", 50) + " x": strings.Repeat("a", maxActivityNameRunes),
	} {
		if got := activityName(in); got != want {
			t.Errorf("activityName(%q) = %q, want %q", in, got, want)
		}
	}
}

// Only the name of a script that is saved, and only a reason the phone or
// tsfunnel gave, is recorded, whatever the call or the script says.
func TestActivityTakesNamesAndCodesFromTheSource(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	if _, err := app.scripts.put("job", "", "return 1", "c"); err != nil {
		t.Fatal(err)
	}
	last := func() activityEntry { return app.activity.list()[0] }
	callScriptTool(t, app, fullCaller, "run", map[string]any{"target": "phone", "code": "return 1", "name": "job"})
	if e := last(); e.Script != "" {
		t.Errorf("an ad-hoc script was recorded as %q", e.Script)
	}
	callScriptTool(t, app, fullCaller, "scripts", map[string]any{"action": "list", "name": "job"})
	if e := last(); e.Script != "" {
		t.Errorf("a list was recorded as about %q", e.Script)
	}
	callScriptTool(t, app, fullCaller, "run", map[string]any{"target": "phone", "code": `const e:any = new Error("x"); e.code = "revoked"; throw e`})
	if e := last(); e.ErrorCode != "script_error" {
		t.Errorf("a script's own code was recorded: %+v", e)
	}

	callScriptTool(t, app, fullCaller, "scripts", map[string]any{"action": "save", "target": "phone", "name": "canary", "code": "phone.typo()"})
	if e := last(); e.Script != "" || e.Detail != "save" {
		t.Errorf("a save that was not allowed: %+v", e)
	}
}

// Changes the owner makes to saved scripts are recorded when they change
// something.
func TestActivityRecordsChangesToScripts(t *testing.T) {
	app, _, _ := newTestApp(t)
	ctl := newControlServer(t, app)
	hash := codeHash("return 1")
	if _, err := app.scripts.put("job", "", "return 1", "c"); err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct{ path, body, want string }{
		{"script-delete", `"x":0`, "script_deleted"},
	} {
		if err := app.activity.clear(); err != nil {
			t.Fatal(err)
		}
		if status, out := control(t, ctl, "secret", "POST", "/control/"+c.path, `{"name":"job","code_hash":"`+hash+`",`+c.body+`}`); status != http.StatusOK {
			t.Fatalf("%s %s: %d %v", c.path, c.body, status, out)
		}
		got := app.activity.list()
		if strings.Join(activityKinds(got), " ") != c.want || len(got) == 1 && got[0].Script != "job" {
			t.Errorf("%s %s: recorded %+v, want %s", c.path, c.body, got, c.want)
		}
	}
}

// Whatever the state of the log, revoking stops what is running first.
func TestRevokingDoesNotWaitForTheActivityLog(t *testing.T) {
	for name, revoke := range map[string]func(*App){
		"all":    func(a *App) { _, _, _ = a.revokeAll() },
		"client": func(a *App) { _, _, _ = a.revokeClient("c1") },
	} {
		app, _, _ := newTestApp(t)
		app.state.Clients["c1"] = OAuthClient{ClientID: "c1"}
		ctx, untrack := app.trackRun(context.Background(), "c1")
		app.activity.mu.Lock()
		// The app asks for the status every second.
		polled := make(chan struct{})
		go func() { defer close(polled); app.controlStatus() }()
		time.Sleep(20 * time.Millisecond)
		done := make(chan struct{})
		go func() { defer close(done); revoke(app) }()
		select {
		case <-ctx.Done():
		case <-time.After(5 * time.Second):
			t.Errorf("revoke %s: the run goes on while the log is busy", name)
		}
		app.activity.mu.Unlock()
		<-done
		<-polled
		untrack()
	}
}

// Revoke All while an approval is on its way: nothing it would have given is
// left, and the log does not say that a client was paired after it.
func TestRevokeAllDuringAnApproval(t *testing.T) {
	app, _, srv := newTestApp(t)
	id := registerClient(t, srv, testRedirect)
	code := app.pairingCode
	app.pairingCode = func() (string, error) {
		_, _, _ = app.revokeAll()
		return code()
	}
	form := authorizeForm(id, testCode)
	form.Set("remember_owner", "1")
	resp, err := noRedirect.PostForm(srv.URL+"/oauth/authorize", form)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest || ownerCookie(resp) != nil || len(app.authCodes) != 0 {
		t.Errorf("consent page: %d, cookie %v, %d codes", resp.StatusCode, ownerCookie(resp), len(app.authCodes))
	}
	w := httptest.NewRecorder()
	if status, _ := app.ownerLogin(w, httptest.NewRequest("POST", "/take/auth/code", nil), defaultCatalog, testCode); status != http.StatusUnauthorized || ownerCookie(w.Result()) != nil {
		t.Errorf("owner page: %d, cookie %v", status, ownerCookie(w.Result()))
	}
	if n := app.ownerSessionCount(); n != 0 {
		t.Errorf("%d owner sessions left", n)
	}
	if got := strings.Join(activityKinds(app.activity.list()), " "); got != "all_revoked all_revoked" {
		t.Errorf("recorded %s", got)
	}
}

// The device page approves first and signs the browser in after that, so
// Revoke All can come in between.
func TestRevokeAllAfterADeviceApproval(t *testing.T) {
	app, _, _ := newTestApp(t)
	gen := app.authGen.Load()
	_, _, _ = app.revokeAll()
	if app.unlessRevoked(gen, func() { t.Error("ran after Revoke All") }) {
		t.Error("reported as done")
	}
	if !app.unlessRevoked(app.authGen.Load(), func() {}) {
		t.Error("refused without a Revoke All")
	}
}

// A file cut short or tampered with costs only the damaged lines, and the
// next entry does not end up on the same line as half of another.
func TestActivitySurvivesADamagedFile(t *testing.T) {
	l, clock := newTestActivity(t)
	l.add(click("one"))
	l.add(click("two"))
	raw, _ := os.ReadFile(l.path)
	raw = append(raw, []byte(`{"id":7,"at":1,"kind":"invented"}`+"\n"+`{"id":8,"at":1,"kind":"call","tool":"rm -rf","result":"x","error_code":"y","client_name":"a‮b\nc"}`+"\n"+`{"id":9,"at":`)...)
	if err := os.WriteFile(l.path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	re := newActivityLog(l.path, clock.now)
	if got := len(re.list()); got != 3 {
		t.Fatalf("%d entries, want 3: %+v", got, re.list())
	}
	for _, e := range re.list() {
		if e.ID == 8 && (e.Tool != activityUnknownTool || e.Result != activityFailed || e.ErrorCode != activityOtherCode || e.ClientName != "ab c") {
			t.Errorf("a line from the file was trusted: %+v", e)
		}
	}
	re.add(click("three"))
	again := newActivityLog(l.path, clock.now)
	if got := len(again.list()); got != 4 || again.rewrite {
		t.Errorf("%d entries after the repair, want 4 (rewrite=%v)", got, again.rewrite)
	}
}

func TestActivityNeverFailsACall(t *testing.T) {
	app := newBridgeApp(t, func(bridgeRequest) any { return map[string]any{"outcome": "sent"} })
	// A directory in the way: neither an append nor a rewrite can work.
	app.activity.path = filepath.Join(t.TempDir(), "missing", "x")
	if text, isErr := callTool(t, app, context.Background(), "run", map[string]any{"target": "phone", "code": "phone.click(args)", "args": map[string]any{"text": "OK"}}); isErr {
		t.Errorf("the call failed: %s", text)
	}
	if err := app.activity.clear(); err == nil || len(app.activity.list()) != 1 {
		t.Errorf("clear: err=%v with %d entries left; it must fail and keep them", err, len(app.activity.list()))
	}
	// Once writing works again, nothing recorded meanwhile is missing.
	app.activity.path = filepath.Join(t.TempDir(), activityFileName)
	callTool(t, app, context.Background(), "run", map[string]any{"target": "phone", "code": "phone.click(args)", "args": map[string]any{"text": "OK"}})
	if got := len(newActivityLog(app.activity.path, app.now).list()); got != 2 {
		t.Errorf("%d entries on disk, want 2", got)
	}
}

// Pairing, wrong codes, pause and revoking are recorded, and revoking keeps
// what the client did. Only activity-clear empties the log.
func TestActivityRecordsAccessChanges(t *testing.T) {
	app, _, srv := newTestApp(t)
	ctl := newControlServer(t, app)
	id := registerClient(t, srv, testRedirect)
	post := func(code string) {
		resp, err := noRedirect.PostForm(srv.URL+"/oauth/authorize", authorizeForm(id, code))
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
	}
	post("000000")
	post("000001")
	post(testCode)
	app.activity.add(activityEntry{Kind: activityCall, ClientID: id, ClientName: "Test Client", Tool: "status", Result: activityOK})
	for _, c := range [][2]string{
		{"pause", `{"paused":true}`}, {"pause", `{"paused":true}`}, {"pause", `{"paused":false}`},
		{"pairing_unlock", `{}`},
		{"revoke", `{"client_id":"` + id + `"}`}, {"revoke_all", `{}`},
	} {
		if status, out := control(t, ctl, "secret", "POST", "/control/"+c[0], c[1]); status != http.StatusOK {
			t.Fatalf("%s: %d %v", c[0], status, out)
		}
	}

	entries := newActivityLog(app.activity.path, app.now).list()
	want := []string{"all_revoked", "client_revoked", "pairing_unlocked", "resumed", "paused", "call", "paired", "pairing_failed"}
	if got := activityKinds(entries); strings.Join(got, " ") != strings.Join(want, " ") {
		t.Fatalf("recorded %v\nwant     %v", got, want)
	}
	if e := entries[1]; e.ClientName != "Test Client" || e.ClientID != id[:maxActivityIDLen] {
		t.Errorf("revoked client: %+v", e)
	}
	if e := entries[6]; e.Detail != "control" || e.ClientName != "Test Client" {
		t.Errorf("paired client: %+v", e)
	}
	if e := entries[7]; e.Count != 2 || e.ClientName != "" {
		t.Errorf("wrong codes: %+v", e)
	}

	status, out := control(t, ctl, "secret", "GET", "/control/activity", "")
	if list, _ := out["entries"].([]any); status != http.StatusOK || len(list) != len(want) {
		t.Errorf("GET /control/activity: %d %v", status, out)
	}
	_, st := control(t, ctl, "secret", "GET", "/control/status", "")
	if act, _ := st["activity"].(map[string]any); act["last_client"] != "Test Client" || act["last_at"] == float64(0) {
		t.Errorf("status activity: %v", st["activity"])
	}
	if s, _ := control(t, ctl, "secret", "GET", "/control/activity-clear", ""); s != http.StatusMethodNotAllowed {
		t.Errorf("GET activity-clear: %d", s)
	}
	if s, _ := control(t, ctl, "wrong", "POST", "/control/activity-clear", "{}"); s != http.StatusUnauthorized || len(app.activity.list()) == 0 {
		t.Errorf("activity-clear without the link secret: %d", s)
	}
	if s, _ := control(t, ctl, "secret", "POST", "/control/activity-clear", "{}"); s != http.StatusOK {
		t.Errorf("activity-clear: %d", s)
	}
	if n, m := len(app.activity.list()), len(newActivityLog(app.activity.path, app.now).list()); n != 0 || m != 0 {
		t.Errorf("after clearing: %d in memory, %d on disk", n, m)
	}
}

// Pausing at launch repeats the stored setting; it is not a change.
func TestActivityIgnoresThePauseAtLaunch(t *testing.T) {
	app, _, _ := newTestApp(t)
	app.setPaused(true)
	if got := app.activity.list(); len(got) != 0 {
		t.Errorf("recorded %+v", got)
	}
}

// A locked-out guesser keeps getting the same answer; only guesses that were
// counted are recorded.
func TestActivityIsNotFloodedByPairingGuesses(t *testing.T) {
	app, clock, _ := newTestApp(t)
	for range 200 {
		app.checkPairingCode("000000")
		clock.t = clock.t.Add(time.Second)
	}
	if got := len(app.activity.list()); got > 4 {
		t.Errorf("%d entries for a row of wrong codes", got)
	}
}

// Nothing in the MCP surface reads or clears the log, and the Funnel handler
// does not serve it.
func TestActivityIsNotReachableRemotely(t *testing.T) {
	_, _, srv := newTestApp(t)
	for _, p := range []string{"/control/activity", "/control/activity-clear"} {
		resp, err := http.Post(srv.URL+p, "application/json", strings.NewReader("{}"))
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusNotFound {
			t.Errorf("%s through the Funnel: %d", p, resp.StatusCode)
		}
	}
	tools, _ := json.Marshal(mcpTools)
	if strings.Contains(string(tools), "activity log") {
		t.Error("a tool mentions the activity log")
	}
}

// Every code the app can answer with has to be in activityCodes, or the owner
// sees "other" instead of the reason.
func TestActivityKnowsTheAppsErrorCodes(t *testing.T) {
	root := filepath.Join("..", "android-app", "src", "me", "hyunseob", "droidpod")
	var files []string
	for _, dir := range []string{root, filepath.Join(root, "browser")} {
		sources, err := filepath.Glob(filepath.Join(dir, "*.java"))
		if err != nil || len(sources) == 0 {
			t.Fatalf("no app sources in %s: %v", dir, err)
		}
		files = append(files, sources...)
	}
	pattern := regexp.MustCompile(`(?:Bridge|Browser)Exception\s*\.\s*(?:notSent|unknown|failed|guarded)\(\s*"([a-z_]+)"`)
	seen := 0
	for _, f := range files {
		src, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range pattern.FindAllSubmatch(src, -1) {
			seen++
			if !activityCodes[string(m[1])] {
				t.Errorf("%s: %s is not in activityCodes", filepath.Base(f), m[1])
			}
		}
	}
	if seen < 30 {
		t.Errorf("found only %d error codes; has BridgeException changed?", seen)
	}
	for code := range errorHints {
		if !activityCodes[code] {
			t.Errorf("%s has a hint but is not in activityCodes", code)
		}
	}
}
