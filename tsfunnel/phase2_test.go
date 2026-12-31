package main

import (
	"encoding/json"
	"os"
	"slices"
	"strings"
	"testing"
)

var webCaller = rpcCaller{ClientID: "web"}
var bothCaller = rpcCaller{ClientID: "combined"}

func checkedRun(t *testing.T, a *App, c rpcCaller, target, task, code string) map[string]any {
	t.Helper()
	in := map[string]any{"target": target, "code": code}
	if task != "" {
		in["task_id"] = task
	}
	out, _ := callScriptTool(t, a, c, "run", in)
	return out
}

func TestCheckedRawTap(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	out := checkedRun(t, app, fullCaller, "phone", "", `phone.click("Open", {raw:false})
		return phone.click({x:90, y:130, raw:true, long_click:false, double_click:false})`)
	if out["ok"] != true || bridge.count("click") != 2 || bridge.params[1]["raw"] != true {
		t.Fatalf("out=%v calls=%v", out, bridge.params)
	}
}

func TestV1CatalogAndPreflight(t *testing.T) {
	a, b := newScriptApp(t, nil)
	resp := a.handleRPC(t.Context(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	data, err := json.Marshal(resp)
	if err != nil || len(data) > 16000 {
		t.Fatalf("catalog %d bytes: %v", len(data), err)
	}
	t.Logf("tools/list %d bytes", len(data))
	var got []string
	for _, tool := range mcpTools {
		got = append(got, tool["name"].(string))
	}
	if !slices.Equal(got, strings.Fields("run help screenshot status scripts request_control release files update")) {
		t.Fatal(got)
	}
	for _, name := range strings.Fields(`phone_request_control phone_status phone_get_tree phone_screenshot
 phone_click phone_clipboard phone_files phone_type phone_scroll phone_drag phone_pinch
 phone_key phone_wait phone_global_action phone_list_apps phone_open_app phone_open_url
 phone_release phone_notifications phone_notification_action phone_reply_notification phone_read_list phone_update
 phone_script phone_run_script phone_scripts`) {
		m, failed := callScriptTool(t, a, fullCaller, name, map[string]any{})
		if !failed || m["error_code"] != "legacy_tool" || !strings.Contains(m["hint"].(string), "Refresh tool definitions and call help") || m["calls"] != float64(0) {
			t.Fatal(m)
		}
	}
	out := checkedRun(t, a, fullCaller, "phone", "", "phone.click('OK')\nphone.clik('Last')")
	if out["ok"] != false || out["stage"] != "typecheck" || out["executed"] != false || out["outcome"] != "not_sent" || out["calls"] != float64(0) || out["mutating_calls"] != float64(0) || out["error_code"] != "type_error" {
		t.Fatal(out)
	}
	d := out["diagnostics"].([]any)[0].(map[string]any)
	if d["line"] != float64(2) || d["column"] != float64(7) {
		t.Fatal(d)
	}
	for _, tc := range []struct {
		c                  rpcCaller
		target, code, want string
	}{
		{bothCaller, "phone", "return browser.tabs()", "type_error"},
		{bothCaller, "phone", "phone.notificationAction({index:1})", "type_error"},
		{bothCaller, "phone", "phone.notificationAction({action_key:null})", "type_error"},
		{bothCaller, "browser", "phone.notificationAction({action_key:'k'})", "type_error"},
		{bothCaller, "browser", "return phone.read()", "type_error"},
		{bothCaller, "phone", "let p: DroidPod.Page", "type_error"},
	} {
		if got := checkedRun(t, a, tc.c, tc.target, "", tc.code); got["error_code"] != tc.want {
			t.Fatal(tc, got)
		}
	}
	if len(b.list()) != 0 || a.lease.snapshot("") != nil || a.browser.active != nil {
		t.Fatal("preflight left side effects", b.list())
	}
	out = checkedRun(t, a, fullCaller, "phone", "", `phone.wait("Ready"); return phone.click("OK").outcome`)
	if out["ok"] != true || out["result"] != "sent" || !slices.Equal(b.list(), []string{"wait", "click"}) {
		t.Fatal(out, b.list())
	}
}

func TestV1SharedGuide(t *testing.T) {
	a, b := newScriptApp(t, nil)
	for _, tc := range []struct {
		c                    rpcCaller
		names, topic, hidden string
	}{
		{fullCaller, "phone browser page", "browser.open", "phone_click"},
		{webCaller, "phone browser page", "phone.click", "phone_click"},
		{bothCaller, "phone browser page", "browser.open", "phone_click"},
	} {
		m, failed := callScriptTool(t, a, tc.c, "help", map[string]any{})
		if failed || testJSONV1(m["namespaces"]) != testJSONV1(strings.Fields(tc.names)) {
			t.Fatal(m)
		}
		ctx := withCaller(t.Context(), tc.c)
		help, failed := callTool(t, a, ctx, "help", map[string]any{"topic": tc.topic})
		if failed || !strings.Contains(help, "Example") {
			t.Fatal(help)
		}
		res := a.handleRPC(ctx, map[string]any{"jsonrpc": "2.0", "id": 1, "method": "resources/read", "params": map[string]any{"uri": "droidpod://script-api"}})
		ref := res["result"].(map[string]any)["contents"].([]map[string]any)[0]["text"].(string)
		if strings.Contains(ref, tc.hidden) || !strings.Contains(ref, tc.topic+"(") {
			t.Fatalf("wrong resource contents %s", tc.names)
		}
		if _, failed = callTool(t, a, ctx, "help", map[string]any{"topic": tc.hidden}); !failed {
			t.Fatal("unknown topic accepted")
		}
	}
	if len(b.list()) != 0 || a.lease.snapshot("") != nil {
		t.Fatal(b.list())
	}
}

func startWeb(t *testing.T, a *App, c rpcCaller) string {
	t.Helper()
	o := checkedRun(t, a, c, "browser", "", `const p = browser.open("https://example.org"); return p.label`)
	if o["ok"] != true || o["result"] != "p1" || o["task_id"] == nil {
		t.Fatal(o)
	}
	return o["task_id"].(string)
}

func TestBrowserDesktopOptIn(t *testing.T) {
	a, b := webApp(t)
	out := checkedRun(t, a, webCaller, "browser", "", `return browser.open("https://example.org", {mode:"desktop"}).label`)
	i := slices.Index(b.list(), "browser_open")
	if out["ok"] != true || i < 0 || b.params[i]["mode"] != "desktop" {
		t.Fatal(out, b.params)
	}
}

func TestV1BrowserPages(t *testing.T) {
	a, b := webApp(t)
	if m := checkedRun(t, a, webCaller, "browser", "", `browser.open("https://PHONE.example.com.:443/take")`); m["error_code"] != "protected_ui" || b.count("browser_open") != 0 {
		t.Fatal(m, b.list())
	}
	task := startWeb(t, a, webCaller)
	run := func(src string) map[string]any { return checkedRun(t, a, webCaller, "browser", task, src) }
	o := run(`const p=browser.page("p1"); p.snapshot(); const receipt=p.click("@1"); return [p.label, receipt.popups[0]?.label, browser.page("p2").readField({css:".total"})]`)
	if o["task_id"] != task || testJSONV1(o["result"]) != `["p1","p2","test"]` {
		t.Fatal(o)
	}
	param := func(action, key string) any {
		i := slices.Index(b.list(), action)
		if i < 0 {
			t.Fatalf("missing %s in %v", action, b.list())
		}
		return b.params[i][key]
	}
	if b.count("browser_open") != 1 || param("browser_open", "mode") != "mobile" ||
		param("browser_snapshot", "page") != "p1" || param("browser_read_field", "page") != "p2" {
		t.Fatal(b.list(), b.params)
	}
	o = run(`const p=browser.page("p1"); p.goto("https://example.org"); p.back(); p.reload(); p.find({css:"button"}); p.scroll("down"); p.wait({role:"button",name:"View"}); p.type("demo",{target:"@1"}); return browser.tabs().length`)
	if o["result"] != float64(3) {
		t.Fatal(o)
	}
	for src, code := range map[string]string{
		`browser.page("p1").click("@999")`:                          "stale_ref",
		`browser.page("p1").click("@998")`:                          "ambiguous_selector",
		`browser.page("p1").goto("https://phone.example.com/take")`: "protected_ui",
		`browser.page("p3").close()`:                                "owner_tab",
		`browser.page("p9")`:                                        "page_closed",
	} {
		if m := run(src); m["error_code"] != code || m["screen_summary"] != nil {
			t.Fatal(src, m)
		}
	}
	if b.count("get_tree") != 0 || b.count("browser_goto") != 1 || b.count("browser_close") != 0 || a.lease.snapshot("") != nil {
		t.Fatal(b.list())
	}
	args := map[string]any{"target": "browser", "task_id": task, "page": "p1"}
	resp := a.handleRPC(withCaller(t.Context(), webCaller), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": map[string]any{"name": "screenshot", "arguments": args}})
	blocks := resp["result"].(map[string]any)["content"].([]map[string]any)
	if len(blocks) != 2 || blocks[0]["type"] != "image" || strings.Contains(testJSONV1(resp), "private") {
		t.Fatal(resp)
	}
	meta := decode(t, blocks[1]["text"].(string))
	if meta["task_id"] != task || meta["page"] != "p1" || meta["target"] != "browser" || meta["reference"] == nil || meta["image_width"] != float64(1440) {
		t.Fatal(meta)
	}
	args["grid"] = true
	if _, failed := callScriptTool(t, a, webCaller, "screenshot", args); !failed || b.count("browser_screenshot") != 1 {
		t.Fatal("mixed coordinates")
	}
	delete(args, "grid")
	delete(args, "page")
	if o, failed := callScriptTool(t, a, webCaller, "release", args); failed || o["released"] != true {
		t.Fatal(o)
	}
	if run("return 1")["error_code"] != "task_lost" || b.count("browser_close") != 0 || b.count("browser_clear_profile") != 0 {
		t.Fatal("invalid release")
	}
}

func TestV1BothReservation(t *testing.T) {
	a, b := webApp(t)
	blocker, issue := a.reserveBrowser(webCaller, "")
	if issue != nil {
		t.Fatal(issue)
	}
	defer blocker.finish()
	in := map[string]any{"target": "both", "code": `phone.click("Go"); return browser.open("https://example.org").label`}
	code := in["code"]
	in["code"] = `phone.click("Go"); phone.clik("typo")`
	if out, _ := callScriptTool(t, a, bothCaller, "run", in); out["stage"] != "typecheck" {
		t.Fatal(out)
	}
	in["code"] = code
	busy := func() {
		t.Helper()
		m, _ := callScriptTool(t, a, bothCaller, "run", in)
		if m["error_code"] != "busy" || len(b.list()) != 0 {
			t.Fatal(m, b.list())
		}
	}
	busy()
	if a.lease.snapshot("") != nil {
		t.Fatal("leaked new lease")
	}
	finish, _, _ := a.lease.acquire(bothCaller, "run", screenControl)
	finish()
	busy()
	if a.lease.snapshot("") == nil {
		t.Fatal("lost pre-existing lease")
	}
	blocker.finish()
	out, _ := callScriptTool(t, a, bothCaller, "run", in)
	if out["ok"] != true || b.count("click") != 1 || b.count("browser_open") != 1 {
		t.Fatal(out, b.list())
	}
}
func testJSONV1(v any) string { b, _ := json.Marshal(v); return string(b) }

func TestV1OwnerSuspensionAndRecovery(t *testing.T) {
	a, b := webApp(t)
	task := startWeb(t, a, webCaller)
	args := map[string]any{"target": "browser", "task_id": task, "page": "p1"}
	out, failed := callScriptTool(t, a, webCaller, "request_control", args)
	if failed {
		t.Fatal(out)
	}
	key := strings.TrimPrefix(out["url"].(string), a.publicBase+"/take#")
	pending := a.take.pending[key]
	if pending.page != "p1" || pending.task != task || pending.taskClient != webCaller.ClientID || pending.generation != a.authGen.Load() || pending.client.ClientID != webCaller.ClientID || !pending.expiry.After(a.now()) {
		t.Fatal("unbound request")
	}
	status := func() map[string]any { m, _ := callScriptTool(t, a, webCaller, "status", map[string]any{}); return m }
	if m := status(); m["api_version"] != "1.0" || m["task_id"] != task || m["take_control"] != "pending" || m["screen_on"] == nil {
		t.Fatal(m)
	}
	if m := checkedRun(t, a, webCaller, "browser", task, "return browser.tabs()"); m["error_code"] != "busy" {
		t.Fatal(m)
	}
	if m := checkedRun(t, a, fullCaller, "phone", "", "return phone.click('Ready')"); m["ok"] != true {
		t.Fatal(m)
	}
	session := browserClaim(t, a, key)
	takeDo(t, a, "tab", takeMessage{Session: session.Session, Op: "open", URL: "https://shop.example.org"}, "")
	session.Page = "p2"
	before := len(b.list())
	if m := status(); len(m) != 1 || m["owner_control"] != true {
		t.Fatal(m)
	}
	if m, _ := callScriptTool(t, a, webCaller, "screenshot", args); m["error_code"] != "owner_control" {
		t.Fatal(m)
	}
	delete(args, "page")
	if m, _ := callScriptTool(t, a, webCaller, "release", args); m["error_code"] != "owner_control" {
		t.Fatal(m)
	}
	if !a.take.blocked() || len(b.list()) != before {
		t.Fatal(b.list())
	}
	takeDo(t, a, "release", session, "")
	if m := status(); m["task_id"] != task || m["page"] != "p2" || !strings.Contains(testJSONV1(m), "snapshot_required") {
		t.Fatal(m)
	}
	if m := checkedRun(t, a, webCaller, "browser", task, `browser.page("p2").click("@1")`); m["error_code"] != "snapshot_required" {
		t.Fatal(m)
	}
	if m := checkedRun(t, a, webCaller, "browser", task, `const p=browser.page("p2"); p.snapshot(); return p.click("@1")`); m["ok"] != true {
		t.Fatal(m)
	}
	if b.count("take_begin")+b.count("take_end")+b.count("take_frame") != 0 || b.count("browser_owner_begin") != 1 || b.count("browser_owner_return") != 1 {
		t.Fatal(b.list())
	}
}

func TestV1ScriptsAndMigration(t *testing.T) {
	a, b := newScriptApp(t, nil)
	const legacy = `click("legacy")`
	if _, err := a.scripts.put("legacy", "old", legacy, "old"); err != nil {
		t.Fatal(err)
	}
	original, err := os.ReadFile(a.scripts.path)
	if err != nil {
		t.Fatal(err)
	}
	a.scripts = newScriptStore(a.scripts.path, a.now)
	call := func(tool string, m map[string]any) map[string]any {
		out, _ := callScriptTool(t, a, fullCaller, tool, m)
		return out
	}
	if out := call("scripts", map[string]any{"action": "get", "name": "legacy"}); out["script"].(map[string]any)["code"] != legacy {
		t.Fatal(out)
	}
	if out := call("run", map[string]any{"name": "legacy"}); out["stage"] != "typecheck" || out["error_code"] != "legacy_script" || out["calls"] != float64(0) || !strings.Contains(testJSONV1(out), "Rewrite") {
		t.Fatal(out)
	}
	after, err := os.ReadFile(a.scripts.path)
	if err != nil || string(after) != string(original) {
		t.Fatal("legacy file changed")
	}
	save := map[string]any{"action": "save", "name": "example", "target": "phone", "code": `return args.unknown`, "args_schema": map[string]any{"value": map[string]any{"type": "string"}}}
	if out := call("scripts", save); out["error_code"] != "type_error" {
		t.Fatal(out)
	}
	save["code"] = `return phone.click(args.value).outcome`
	if out := call("scripts", save); out["saved"] != true {
		t.Fatal(out)
	}
	a.scripts = newScriptStore(a.scripts.path, a.now)
	if out := call("scripts", map[string]any{"action": "list"}); len(out["scripts"].([]any)) != 2 {
		t.Fatal(out)
	}
	if out := call("scripts", map[string]any{"action": "get", "name": "example"}); out["script"].(map[string]any)["api_version"] != "1.0" {
		t.Fatal(out)
	}
	run := map[string]any{"name": "example", "args": map[string]any{"value": 42}}
	if out := call("run", run); out["stage"] != "typecheck" || len(b.list()) != 0 || a.lease.snapshot("") != nil {
		t.Fatal(out)
	}
	run["args"] = map[string]any{"value": "secret canary"}
	if out := call("run", run); out["result"] != "sent" || b.count("click") != 1 {
		t.Fatal(out, b.list())
	}
	if out := call("scripts", map[string]any{"action": "delete", "name": "example"}); out["deleted"] != true {
		t.Fatal(out)
	}
	if entries := testJSONV1(a.activity.list()); strings.Contains(entries, "secret canary") || strings.Contains(entries, "args.value") {
		t.Fatal(entries)
	}
}

func TestV1BrowserRevocation(t *testing.T) {
	for _, op := range []string{"pause", "client", "all"} {
		t.Run(op, func(t *testing.T) {
			a, b := webApp(t)
			c := webCaller
			c.TokenHash = tokenHash("test")
			c.AuthGen = a.authGen.Load()
			a.state.Tokens[c.TokenHash] = TokenRecord{ClientID: c.ClientID}
			task := startWeb(t, a, c)
			if entries := testJSONV1(a.activity.list()); strings.Contains(entries, "example.org") || strings.Contains(entries, task) || strings.Contains(entries, `"p1"`) {
				t.Fatal(entries)
			}
			switch op {
			case "pause":
				a.setPaused(true)
			case "client":
				_, _, err := a.revokeClient(c.ClientID)
				if err != nil {
					t.Fatal(err)
				}
			case "all":
				_, _, err := a.revokeAll()
				if err != nil || a.authGen.Load() == c.AuthGen {
					t.Fatal("revoke all failed")
				}
			}
			if op != "pause" {
				if b.count("browser_revoke") != 1 {
					t.Fatal(b.list())
				}
				params := b.params[slices.Index(b.list(), "browser_revoke")]
				if op == "all" && len(params) != 0 || op == "client" && params["client_id"] != c.ClientID {
					t.Fatal(params)
				}
			}
			out := checkedRun(t, a, c, "browser", task, "return browser.tabs()")
			if out["ok"] != false || b.count("browser_tabs") != 0 || a.browser.task.started {
				t.Fatal(out, b.list())
			}
		})
	}
}

func TestV1BrowserUnavailableDoesNotStartMixedWork(t *testing.T) {
	a, b := newScriptApp(t, nil)
	for _, existing := range []bool{false, true} {
		if existing {
			f, _, _ := a.lease.acquire(bothCaller, "screenshot", screenRead)
			f()
		}
		m := checkedRun(t, a, bothCaller, "both", "", `phone.click("Ready"); browser.open("https://example.org")`)
		if m["error_code"] != "browser_unavailable" || m["outcome"] != "not_sent" || b.count("click") > 0 || b.count("browser_open") > 0 || a.browser.active != nil || a.lease.hasControl || (a.lease.snapshot("") != nil) != existing {
			t.Fatal(m, b.list(), a.lease.snapshot(""))
		}
	}
}
func TestV1HelpExamplesTypecheck(t *testing.T) {
	checker := newTSChecker()
	for _, op := range operations {
		code, target := op.example, op.receiver
		if target == "page" {
			target = "browser"
			code = `const page = browser.page("p1"); ` + code
		}
		if _, failure := checker.check(t.Context(), tsRequest{Code: code, Target: target, APIRev: scriptAPIVersion}); failure != nil {
			t.Errorf("%s.%s example: %v", op.receiver, op.name, failure)
		}
	}
}
func TestV1OwnerImageRefusedEvenInError(t *testing.T) {
	a, _, f := browserApp(t)
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_screenshot" {
			return map[string]any{"owner_control": true, "base64": "private-frame", "image_width": 10, "image_height": 10, "error_code": "owner_control"}
		}
		return nil
	}
	task := startWeb(t, a, webCaller)
	m, failed := callScriptTool(t, a, webCaller, "screenshot", map[string]any{"target": "browser", "task_id": task, "page": "p1"})
	if !failed || strings.Contains(testJSONV1(m), "private-frame") || m["error_code"] != "owner_control" {
		t.Fatal(m)
	}
}

func TestV1BrowserTaskExclusionAndHandoff(t *testing.T) {
	a, b := webApp(t)
	f, _, _ := a.lease.acquire(fullCaller, "screenshot", screenRead)
	f()
	expiry := a.lease.expiresAt
	task := startWeb(t, a, webCaller)
	if a.lease.ownerID != fullCaller.ClientID || a.lease.expiresAt != expiry || a.lease.acquired != 1 {
		t.Fatal("browser touched the phone lease")
	}
	for _, id := range []string{"", task} {
		if m := checkedRun(t, a, bothCaller, "browser", id, "return browser.tabs()"); m["error_code"] != "busy" {
			t.Fatal(m)
		}
	}
	if out := a.browserStatus(t.Context(), bothCaller); out["task"] != nil || out["error_code"] != "busy" {
		t.Fatal(out)
	}
	if out, failed := callScriptTool(t, a, webCaller, "release", map[string]any{"target": "browser", "task_id": task}); failed {
		t.Fatal(out)
	}
	if next := startWeb(t, a, bothCaller); next == task || b.count("browser_open") != 2 {
		t.Fatal("task was not replaced")
	}
}

func TestV1PhoneNeverReturnsOwnerFrames(t *testing.T) {
	a, _ := newScriptApp(t, func(req bridgeRequest) any {
		return map[string]any{"owner_control": true, "base64": "owner-image", "image_width": 100, "image_height": 200}
	})
	text, failed := callTool(t, a, withCaller(t.Context(), fullCaller), "screenshot", phoneTarget())
	if !failed || strings.Contains(text, "owner-image") {
		t.Fatal(text)
	}
}
