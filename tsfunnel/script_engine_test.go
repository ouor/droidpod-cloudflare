package main

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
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
		case "click", "type", "scroll", "global_action", "open_app", "open_url", "reply_notification", "notification_action", "read_list":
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
	fullCaller = rpcCaller{ClientID: "client_full", ClientName: "Driver"}
	readCaller = rpcCaller{ClientID: "client_read", ClientName: "Reader"}
)

func runTestScript(t *testing.T, app *App, caller rpcCaller, code string, args map[string]any) map[string]any {
	t.Helper()
	if args == nil {
		args = map[string]any{}
	}
	// Dynamic values exercise validation at the host boundary.
	const bindings = `const {read,wait,find,readField,click,type,scroll,drag,pinch,key,globalAction,openApp,openUrl,apps,notifications,notificationAction,replyNotification,readList,sleep,log,output}=phone as any;
 `
	text, _ := callTool(t, app, withCaller(t.Context(), caller), "run", map[string]any{"target": "phone", "code": bindings + code, "args": args, "timeout_ms": 5000})
	return decode(t, text)
}

func TestFailureBeforePhoneLeaseDoesNotReadScreen(t *testing.T) {
	a, b := newScriptApp(t, nil)
	release, _, busy := a.lease.acquire(readCaller, "run", screenControl)
	if busy != nil {
		t.Fatal(busy)
	}
	defer release()
	out := runTestScript(t, a, fullCaller, `throw new Error("before phone")`, nil)
	if out["error_code"] != "script_error" || out["screen_summary"] != nil || len(b.list()) != 0 {
		t.Fatal(out, b.list())
	}
}

func TestScriptRunsStepsAndReturns(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
		var st = read();
		log("screen", st.screen_on, {a: 1});
		log("second");
		click("OK");
		output("name", args.who);
		try { (args as any).who = "x"; } catch (e:any) {}
		output("frozen", args.who);
		try { (args as any).list.push(4); } catch (e:any) {}
		try { (args as any).deep.k = "x"; } catch (e:any) {}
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
	if got := strings.Join(b.list(), ","); got != "get_tree,click" {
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
		try { click("Close"); } catch (e:any) { output("code", e.code); output("outcome", e.outcome); output("hint", !!e.hint); output("call", e.call); }
		try { wait({text: "Done", timeout_ms: 10}); } catch (e:any) { output("wait", e.code); }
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
	if out["ok"] != false || out["error_code"] != "no_match" || out["failed_call"] != "phone.click" {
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
				try { click("A"); } catch (e:any) { output("caught", true); }
				click("B");
				return "kept going";
			`, nil)
			if out["ok"] != false || out["error_code"] != code || out["failed_call"] != "phone.click" {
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
	out := runTestScript(t, app, fullCaller, `try { click("Send"); } catch (e:any) {} click("Send"); return 1;`, nil)
	if out["ok"] != false || out["outcome"] != outcomeUnknown || out["error_code"] != "action_timeout" {
		t.Fatalf("script = %v", out)
	}
	if b.count("click") != 1 {
		t.Errorf("the script went on after an unknown outcome")
	}
}

func TestScriptTimeoutInterruptsLoopsAndSleep(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	for _, code := range []string{`while (true) {}`, `try { while (true) {} } catch (e:any) { return "caught"; }`, `phone.sleep(5000); phone.sleep(5000); return 1;`} {
		start := time.Now()
		text, isError := callTool(t, app, withCaller(context.Background(), fullCaller), "run",
			map[string]any{"target": "phone", "code": code, "timeout_ms": 1000})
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
	out = runTestScript(t, app, fullCaller, `return read();`, nil)
	if out["ok"] != false || out["error_code"] != "paused" {
		t.Errorf("script while paused = %v", out)
	}
}

func TestScriptWithoutDeadlineAllowsLongInputSequence(t *testing.T) {
	app, b := newScriptApp(t, nil)
	text, failed := callTool(t, app, withCaller(context.Background(), fullCaller), "run",
		map[string]any{"target": "phone", "code": "for (var i=0; i<125; i++) phone.click('a');"})
	out := decode(t, text)
	if failed || out["mutating_calls"] != float64(125) || b.count("click") != 125 {
		t.Fatalf("script = %v", out)
	}
}

// Virtual time exercises both former cutoffs without slowing the suite.
func TestScriptRunsPastOneMinute(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	script, fail := newTSChecker().check(t.Context(), tsRequest{Target: "phone", Code: "for (var i=0; i<13; i++) phone.sleep(5000); return true;"})
	if fail != nil {
		t.Fatal(fail)
	}
	for _, timeout := range []time.Duration{0, 90 * time.Second} {
		synctest.Test(t, func(t *testing.T) {
			out := app.runScript(context.Background(), scriptOptions{
				Checked: &script,
				Timeout: timeout,
			})
			if out["ok"] != true || out["result"] != true || out["duration_ms"] != int64(65000) {
				t.Fatalf("timeout %v: %v", timeout, out)
			}
		})
	}
}

func TestScriptOptionalDeadline(t *testing.T) {
	if d, msg := scriptTimeout(nil); d != 0 || msg != "" {
		t.Fatalf("omitted timeout: %v %s", d, msg)
	}
	if d, msg := scriptTimeout(map[string]any{"timeout_ms": nil}); d != 0 || msg == "" {
		t.Fatalf("null timeout: %v %s", d, msg)
	}
	if d, msg := scriptTimeout(map[string]any{"timeout_ms": 900000}); d != 15*time.Minute || msg != "" {
		t.Fatalf("explicit timeout: %v %s", d, msg)
	}
	app, _ := newScriptApp(t, nil)
	for _, inline := range []bool{true, false} {
		for _, bad := range []any{nil, -1, 0, 1.5, 1e15, "5000"} {
			args := map[string]any{"timeout_ms": bad}
			tool := "run"
			if inline {
				args["target"] = "phone"
				args["code"] = "return 1;"
			} else {
				args["name"] = "job"
			}
			text, failed := callTool(t, app, withCaller(context.Background(), fullCaller), tool, args)
			if !failed || !strings.Contains(text, "timeout_ms") {
				t.Errorf("%s accepted %v: %s", tool, bad, text)
			}
		}
	}
}

// No watcher is running here. A fast return must still honor expiration.
func TestScriptFinishChecksDeadlineSynchronously(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), time.Millisecond)
	defer cancel()
	<-ctx.Done()
	s := &scriptRun{ctx: ctx, cancel: cancel, parent: context.Background(), start: time.Now(), opts: scriptOptions{Timeout: time.Millisecond}}
	if out := s.finish(nil, nil); out["error_code"] != "script_timeout" || out["ok"] != false {
		t.Fatal(out)
	}
}

func TestOwnerStopsOnlyRunningScripts(t *testing.T) {
	started := make(chan struct{}, 2)
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			started <- struct{}{}
		}
		return nil
	})
	other, release := app.trackRun(context.Background(), fullCaller.ClientID)
	defer release()
	ctl := newControlServer(t, app)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan string, 2)
	for range 2 {
		go func() {
			text, _ := callTool(t, app, withCaller(ctx, fullCaller), "run",
				map[string]any{"target": "phone", "code": "phone.read(); while (true) {}"})
			done <- text
		}()
		select {
		case <-started:
		case <-time.After(3 * time.Second):
			t.Fatal("script did not start")
		}
	}
	if status, _ := control(t, ctl, "secret", "GET", "/control/script-stop", ""); status != 405 {
		t.Fatalf("GET returned %d", status)
	}
	if status, out := control(t, ctl, "secret", "POST", "/control/script-stop", "{}"); status != 200 || out["stopped"] != float64(2) {
		t.Fatalf("stop: %d %v", status, out)
	}
	for range 2 {
		select {
		case text := <-done:
			if out := decode(t, text); out["error_code"] != "script_interrupted" {
				t.Fatal(out)
			}
		case <-time.After(3 * time.Second):
			t.Fatal("script kept running")
		}
	}
	if other.Err() != nil {
		t.Fatal("unrelated request cancelled")
	}
	if out := runTestScript(t, app, fullCaller, "return 1;", nil); out["ok"] != true {
		t.Fatal(out)
	}
}

func TestScriptSandboxHasNoHostAccess(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
		return [...["require","process","setTimeout","setInterval","fetch","XMLHttpRequest","Deno","module","__argsJSON"].map(k=>typeof (globalThis as any)[k])].join(",");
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
	if out["error_code"] != "type_error" || out["outcome"] != outcomeNotSent || len(b.list()) != 0 {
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
	other := rpcCaller{ClientID: "client_other", ClientName: "Other"}
	text, isError := callTool(t, app, withCaller(context.Background(), other), "run", phoneRun(`phone.click("x")`))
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
	text, _ := callTool(t, app, withCaller(context.Background(), fullCaller), "run",
		map[string]any{"target": "phone", "code": `phone.read(); phone.readList(); return 1;`, "timeout_ms": 4000})
	if out := decode(t, text); out["ok"] != true {
		t.Fatal(out)
	}
	for _, b := range budgets {
		if b <= 0 || b > 4000 {
			t.Errorf("step budget %d ms exceeds the 4s script", b)
		}
	}
	// Omitting the script deadline preserves both Android RPC budgets.
	budgets = nil
	text, _ = callTool(t, app, withCaller(context.Background(), fullCaller), "run",
		map[string]any{"target": "phone", "code": "phone.read(); phone.readList();"})
	if len(budgets) != 2 || budgets[0] != phoneBudgetMs || budgets[1] != longPhoneBudgetMs {
		t.Fatalf("unlimited script budgets = %v, result = %s", budgets, text)
	}
	// A plain read_list call gets the long budget.
	budgets = nil
	callTool(t, app, withCaller(context.Background(), fullCaller), "run", phoneRun("phone.readList()"))
	if len(budgets) != 1 || budgets[0] != longPhoneBudgetMs {
		t.Errorf("phone_read_list budget = %v, want %d", budgets, longPhoneBudgetMs)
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

// Refused inputs count as calls, but not as delivered inputs.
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
		for (var i = 0; i < 40; i++) { try { click("missing"); } catch (e:any) {} }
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
	out = runTestScript(t, app, fullCaller, `for (var i=0; i<125; i++) { try { click("busy"); } catch (e:any) {} }`, nil)
	if out["ok"] != true || out["mutating_calls"] != float64(0) {
		t.Fatalf("loop of refused inputs = %v", out)
	}
	if n := b.count("click"); n != 125 {
		t.Errorf("%d refused clicks reached the phone, want %d", n, 125)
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
	if out["ok"] != false || out["error_code"] != "no_match" || out["failed_call"] != "phone.click" {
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

// With the phone lease held and no screen in the failing step, one read
// is taken after the failure. A stop (pause, timeout) gets none.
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

	out = runTestScript(t, app, fullCaller, `find("Total"); (null as any).x; return 1;`, nil)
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
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			sc := compactScreen("")
			sc["error"] = "blocked_app"
			return map[string]any{"screen": sc}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `find("Total"); throw new Error("stop here");`, nil)
	if out["error_code"] != "script_error" || b.count("get_tree") != 1 || out["screen_summary"] != nil {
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
		try { click("Install"); } catch (e:any) {}
		var e2:any = new Error("later"); e2.code = "no_match"; e2.call = "click";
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
		try { click("Install"); } catch (e:any) {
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
		log(new Array(12001).join("y"));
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
	out := runTestScript(t, app, fullCaller, `find("Total"); throw new Error("boom");`, nil)
	if !app.isPaused() || out["screen_summary"] != nil {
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
	out := runTestScript(t, app, fullCaller, `try { type("你好",{ime_fallback:true,submit:true}); } catch (e:any) {} click("Send");`, nil)
	if out["outcome"] != outcomeUnknown || b.count("click") != 0 || b.count("type") != 1 {
		t.Fatal(out)
	}
	if v, ok := out["value_matches"]; !ok || v != nil || out["submit_sent"] != false || out["value"] != nil {
		t.Fatal(out)
	}
	addHint(out, "ime_unverified")
	if !strings.Contains(out["hint"].(string), "screenshot") {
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
	out := runTestScript(t, app, fullCaller, `try { type("hi"); } catch (e:any) { return e.hint; }`, nil)
	if out["result"] != hint {
		t.Fatal(out)
	}
	out = runTestScript(t, app, fullCaller, `try { type("hi"); } catch (e:any) { e.result.hint="tampered"; throw e; }`, nil)
	if out["hint"] != hint {
		t.Fatal(out)
	}
}

func TestScriptForwardsSettleAndOptions(t *testing.T) {
	var seen []bridgeRequest
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		switch req.Action {
		case "find":
			return map[string]any{"count": 1, "matches": []any{map[string]any{"node_id": 1001, "text": "OK"}}}
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "com.example.shop", "tree": "[1001] Button \"OK\""}}
		default:
			return map[string]any{"outcome": outcomeSent}
		}
	})
	out := runTestScript(t, app, fullCaller, `
		find("OK", {settle: "fast"});
		click("OK", {return_tree: false, settle: "fast"});
		globalAction("back", {return_tree: false, settle: "fast"});
		openApp("Shop", {return_tree: false, settle: "none"});
		openUrl("https://example.com", {return_tree: false});
		return read({settle: "none"});
	`, nil)
	if out["ok"] != true {
		t.Fatalf("script failed: %v", out)
	}
	if len(seen) != 6 {
		t.Fatalf("got %d calls, want 6: %v", len(seen), seen)
	}
	if seen[0].Action != "find" || seen[0].Params["text"] != "OK" || seen[0].Params["settle"] != "fast" {
		t.Errorf("find call = %#v", seen[0])
	}
	if seen[1].Action != "click" || seen[1].Params["return_tree"] != false || seen[1].Params["settle"] != "fast" {
		t.Errorf("click call = %#v", seen[1])
	}
	if seen[2].Action != "global_action" || seen[2].Params["action"] != "back" || seen[2].Params["return_tree"] != false || seen[2].Params["settle"] != "fast" {
		t.Errorf("global_action call = %#v", seen[2])
	}
	if seen[3].Action != "open_app" || seen[3].Params["app"] != "Shop" || seen[3].Params["return_tree"] != false || seen[3].Params["settle"] != "none" {
		t.Errorf("open_app call = %#v", seen[3])
	}
	if seen[4].Action != "open_url" || seen[4].Params["return_tree"] != false {
		t.Errorf("open_url call = %#v", seen[4])
	}
	if seen[5].Action != "get_tree" || seen[5].Params["settle"] != "none" {
		t.Errorf("read call = %#v", seen[5])
	}
}

func TestScriptFailureScreenUsesFastSettle(t *testing.T) {
	var getTreeParams map[string]any
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			getTreeParams = req.Params
			return map[string]any{"screen": map[string]any{"package": "com.example.shop", "tree": "[1] TextView \"Live\""}}
		}
		return map[string]any{"outcome": outcomeNotSent, "error_code": "no_match", "error": "missing"}
	})
	out := runTestScript(t, app, fullCaller, `click("Missing", {return_tree: false});`, nil)
	if out["ok"] != false || out["error_code"] != "no_match" {
		t.Fatalf("unexpected outcome: %v", out)
	}
	if getTreeParams == nil || getTreeParams["settle"] != "fast" {
		t.Fatalf("failureScreen get_tree params = %#v, want settle=fast", getTreeParams)
	}
}

func TestScriptCompoundGesturesAndKey(t *testing.T) {
	var seen []bridgeRequest
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		return map[string]any{"outcome": outcomeSent, "method": "ok"}
	})
	code := `
		click("Photo", {double_click: true});
		drag({x1: 10, y1: 20, x2: 10, y2: 200, hold_ms: 0});
		pinch(2.5, {center_x: 360, center_y: 800});
		pinch({scale: 0.5});
		key("backspace", {repeat: 4});
		return true;
	`
	out := runTestScript(t, app, fullCaller, code, nil)
	if out["ok"] != true || out["outcome"] != outcomeSent || len(seen) != 5 {
		t.Fatalf("out=%v seen=%v", out, seen)
	}
	if seen[0].Action != "click" || seen[0].Params["double_click"] != true {
		t.Fatalf("click: %v", seen[0])
	}
	if seen[1].Action != "drag" || seen[1].Params["hold_ms"] != float64(0) {
		t.Fatalf("drag: %v", seen[1])
	}
	if seen[2].Action != "pinch" || seen[2].Params["scale"] != float64(2.5) || seen[2].Params["center_x"] != float64(360) {
		t.Fatalf("pinch 1: %v", seen[2])
	}
	if seen[3].Action != "pinch" || seen[3].Params["scale"] != float64(0.5) {
		t.Fatalf("pinch 2: %v", seen[3])
	}
	if seen[4].Action != "key" || seen[4].Params["key"] != "backspace" || seen[4].Params["repeat"] != float64(4) {
		t.Fatalf("key: %v", seen[4])
	}
}

func TestScriptNodeStateSchemaSizeAndCompatibility(t *testing.T) {
	makeReadNodes := func(count int, rich bool) []any {
		nodes := make([]any, 0, count)
		for i := 0; i < count; i++ {
			n := map[string]any{
				"node_id":   1001 + i,
				"class":     "LinearLayout",
				"text":      fmt.Sprintf("Item %d | Detail %d", i, i),
				"res_id":    "row",
				"clickable": true,
				"enabled":   i%2 == 0,
				"bounds":    []any{0, i * 10, 1080, (i + 1) * 10},
			}
			if rich {
				n["desc"] = fmt.Sprintf("Description for item %d", i)
				n["hint"] = "Hint"
				n["checked"] = i%3 == 0
				n["selected"] = false
				n["long_clickable"] = true
			}
			nodes = append(nodes, n)
		}
		return nodes
	}
	makeFindMatches := func(count int) []any {
		matches := make([]any, 0, count)
		for i := 0; i < count; i++ {
			m := map[string]any{
				"node_id":   2001 + i,
				"text":      fmt.Sprintf("Option %d", i),
				"desc":      "",
				"hint":      "",
				"res_id":    "checkbox",
				"class":     "CheckBox",
				"bounds":    []any{0, i * 10, 1080, (i + 1) * 10},
				"clickable": true,
				"editable":  false,
				"enabled":   true,
			}
			if i%2 == 0 {
				m["checked"] = i%4 == 0
			}
			matches = append(matches, m)
		}
		return matches
	}

	var mode string
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "get_tree":
			switch mode {
			case "read120rich":
				return map[string]any{"screen": map[string]any{
					"format": "json", "package": "com.example", "node_count": 120, "truncated": false,
					"nodes": makeReadNodes(120, true),
				}}
			case "read300typical":
				return map[string]any{"screen": map[string]any{
					"format": "json", "package": "com.example", "node_count": 300, "truncated": false,
					"nodes": makeReadNodes(300, false),
				}}
			case "read300rich":
				return map[string]any{"screen": map[string]any{
					"format": "json", "package": "com.example", "node_count": 300, "truncated": false,
					"nodes": makeReadNodes(300, true),
				}}
			default:
				return map[string]any{"screen": map[string]any{
					"format": "json", "package": "com.example", "node_count": 2, "truncated": false,
					"nodes": makeReadNodes(2, false),
				}}
			}
		case "find":
			if mode == "find200" {
				return map[string]any{"package": "com.example", "count": 200, "matches": makeFindMatches(200)}
			}
			return map[string]any{"package": "com.example", "count": 4, "matches": makeFindMatches(4)}
		}
		return map[string]any{"outcome": outcomeSent}
	})

	// 1. Existing and new script patterns for read().nodes[].enabled and find().matches[].checked.
	mode = "compat"
	out := runTestScript(t, app, fullCaller, `
		var sc = read();
		var n0 = sc.nodes[0], n1 = sc.nodes[1];
		var f = find({res_id: "checkbox"});
		return {
			truthy0: !!n0.enabled,
			strictTrue0: n0.enabled === true,
			legacyNotFalse0: n0.enabled !== false,
			strictFalse1: n1.enabled === false,
			legacyNotFalse1: n1.enabled !== false,
			cb0Checked: f.matches[0].checked,
			cb1HasChecked: ("checked" in f.matches[1]),
			cb2Checked: f.matches[2].checked
		};
	`, nil)
	if out["ok"] != true {
		t.Fatalf("compat script failed: %v", out)
	}
	res := out["result"].(map[string]any)
	if res["truthy0"] != true || res["strictTrue0"] != true || res["legacyNotFalse0"] != true ||
		res["strictFalse1"] != true || res["legacyNotFalse1"] != false ||
		res["cb0Checked"] != true || res["cb1HasChecked"] != false || res["cb2Checked"] != false {
		t.Fatalf("compat result = %v", res)
	}

	// 2. Default max_nodes (120) rich JSON tree exports cleanly without truncation.
	mode = "read120rich"
	out = runTestScript(t, app, fullCaller, `return read();`, nil)
	if out["ok"] != true || out["result_truncated"] != nil {
		t.Fatalf("read(120 rich) unexpectedly truncated or failed: ok=%v truncated=%v", out["ok"], out["result_truncated"])
	}
	if sc := out["result"].(map[string]any); len(sc["nodes"].([]any)) != 120 {
		t.Fatalf("read(120 rich) nodes len = %d", len(sc["nodes"].([]any)))
	}

	// 3. Max typical 300-node tree exports cleanly without truncation.
	mode = "read300typical"
	out = runTestScript(t, app, fullCaller, `return read({max_nodes: 300});`, nil)
	if out["ok"] != true || out["result_truncated"] != nil {
		t.Fatalf("read(300 typical) unexpectedly truncated or failed: ok=%v truncated=%v", out["ok"], out["result_truncated"])
	}

	// 4. Max find() (200 checkable matches with checked field) exports cleanly without truncation.
	mode = "find200"
	out = runTestScript(t, app, fullCaller, `return find({res_id: "checkbox"}, {max: 200});`, nil)
	if out["ok"] != true || out["result_truncated"] != nil {
		t.Fatalf("find(200) unexpectedly truncated or failed: ok=%v truncated=%v", out["ok"], out["result_truncated"])
	}
	if fr := out["result"].(map[string]any); len(fr["matches"].([]any)) != 200 {
		t.Fatalf("find(200) matches len = %d", len(fr["matches"].([]any)))
	}

	// 5. Dense 300-node rich tree (many optional keys per node) safely trips exporter entry bound
	// and sets result_truncated instead of producing corrupt output.
	mode = "read300rich"
	out = runTestScript(t, app, fullCaller, `return read({max_nodes: 300});`, nil)
	if out["ok"] != true || out["result_truncated"] != true || out["result"] != nil {
		t.Fatalf("read(300 rich) expected clean result_truncated, got ok=%v truncated=%v result=%v",
			out["ok"], out["result_truncated"], out["result"] != nil)
	}
}

func TestScriptSelectorFiltersAndClickTargetAlias(t *testing.T) {
	var seen []bridgeRequest
	app, _ := newScriptApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		switch req.Action {
		case "find":
			return map[string]any{"package": "com.example", "count": 1, "matches": []any{
				map[string]any{"node_id": 1001, "text": "Weather", "desc": "", "clickable": true, "editable": false, "enabled": true},
			}}
		case "wait":
			return map[string]any{"matched": true, "waited_ms": 5}
		default:
			return map[string]any{"outcome": outcomeSent}
		}
	})

	out := runTestScript(t, app, fullCaller, `
		find("Weather", {editable: false, clickable: true});
		var lbl = readField({text: "Weather", editable: false, clickable: true});
		wait("Install", {clickable: true, timeout_ms: 100});
		wait({res_id: "search", editable: false}, {timeout_ms: 100});
		click({target: {text: "Weather", editable: false, clickable: true}}, {return_tree: false});
		click({target: "Submit", long_click: true});
		click("Weather", {editable: false, clickable: true, return_tree: false});
		return lbl;
	`, nil)
	if out["ok"] != true || out["result"] != "Weather" {
		t.Fatalf("script failed: %v", out)
	}
	if len(seen) != 7 {
		t.Fatalf("got %d bridge calls, want 7: %v", len(seen), seen)
	}
	if seen[0].Action != "find" || seen[0].Params["editable"] != false || seen[0].Params["clickable"] != true {
		t.Errorf("find params = %v", seen[0].Params)
	}
	if seen[2].Action != "wait" || seen[2].Params["clickable"] != true {
		t.Errorf("wait(clickable) params = %v", seen[2].Params)
	}
	if seen[3].Action != "wait" || seen[3].Params["editable"] != false {
		t.Errorf("wait(editable:false) params = %v", seen[3].Params)
	}
	if seen[4].Action != "click" || seen[4].Params["target"].(map[string]any)["editable"] != false || seen[4].Params["return_tree"] != false {
		t.Errorf("click({target}) params = %v", seen[4].Params)
	}
	if seen[5].Action != "click" || seen[5].Params["target"] != "Submit" || seen[5].Params["long_click"] != true {
		t.Errorf("click({target:str}) params = %v", seen[5].Params)
	}
	if seen[6].Action != "click" || seen[6].Params["text"] != "Weather" || seen[6].Params["editable"] != false || seen[6].Params["clickable"] != true {
		t.Errorf("click(text, filters) params = %v", seen[6].Params)
	}

	// Conflicting / invalid script calls are rejected before touching the bridge.
	beforeBad := len(seen)
	badOut := runTestScript(t, app, fullCaller, `
		var errs:any = {};
		function cap(k:string, fn:()=>unknown) { try { fn(); errs[k] = "ok"; } catch (e:any) { errs[k] = e.code + ":" + e.message; } }
		cap("click_text_and_target", function() { click("OK", {target: {text: "OK"}}); });
		cap("click_node_and_target", function() { click(1001, {target: {text: "OK"}}); });
		cap("click_target_and_within", function() { click({target: {text: "OK"}}, {within: "#list"}); });
		cap("click_target_and_clickable", function() { click({target: {text: "OK"}}, {clickable: true}); });
		cap("click_target_undef", function() { click({target: undefined}); });
		cap("click_target_null", function() { click({target: null}); });
		cap("click_editable_null", function() { click({text: "OK", editable: null}); });
		cap("click_editable_undef_top", function() { click({text: "Weather", editable: undefined}); });
		cap("click_clickable_undef_opt2", function() { click("Install", {clickable: undefined}); });
		cap("click_target_editable_undef", function() { click({target: {text: "Weather", editable: undefined}}); });
		cap("find_within_clickable_undef", function() { find({text: "Weather", within: {res_id: "list", clickable: undefined}}); });
		cap("wait_editable_undef_opt2", function() { wait("Install", {editable: undefined}); });
		cap("type_target_editable_false", function() { type("hi", {target: {text: "Search", editable: false}}); });
		cap("find_clickable_str", function() { find({text: "OK", clickable: "yes"}); });
		cap("wait_editable_null", function() { wait("OK", {editable: null}); });
		return errs;
	`, nil)
	if badOut["ok"] != true {
		t.Fatalf("bad script failed: %v", badOut)
	}
	for k, v := range badOut["result"].(map[string]any) {
		s, _ := v.(string)
		if !strings.HasPrefix(s, "invalid_args:") {
			t.Errorf("%s = %q, want invalid_args", k, s)
		}
	}
	if len(seen) != beforeBad {
		t.Fatalf("%d invalid script calls reached bridge", len(seen)-beforeBad)
	}
}

func TestScriptCannotOutliveBriefPause(t *testing.T) {
	for _, coalesced := range []bool{false, true} {
		var app *App
		app, b := newScriptApp(t, func(req bridgeRequest) any {
			if req.ScriptEpoch == nil || *req.ScriptEpoch != app.pauseEpoch.Load() {
				t.Errorf("missing or stale epoch on %s", req.Action)
			}
			if req.Action == "get_tree" {
				if coalesced {
					epoch := int64(1)
					app.syncPause(false, &epoch)
				} else {
					app.setPaused(true)
					app.setPaused(false)
				}
			}
			return nil
		})
		out := runTestScript(t, app, fullCaller, `read(); click("OK");`, nil)
		if out["error_code"] != "paused" || b.count("click") != 0 {
			t.Fatalf("coalesced=%v: %v, clicks=%d", coalesced, out, b.count("click"))
		}
		if out := runTestScript(t, app, fullCaller, `click("OK");`, nil); out["ok"] != true {
			t.Fatal(out)
		}
	}
}

func TestNotificationActionReceipt(t *testing.T) {
	for _, tc := range []struct {
		name    string
		receipt map[string]any
		want    string
	}{
		{"sent", map[string]any{"outcome": outcomeSent}, outcomeSent},
		{"lost", map[string]any{}, outcomeUnknown},
		{"malformed", map[string]any{"outcome": "ok"}, outcomeUnknown},
	} {
		t.Run(tc.name, func(t *testing.T) {
			app, b := newScriptApp(t, func(req bridgeRequest) any {
				if req.Action == "notification_action" {
					return tc.receipt
				}
				return nil
			})
			out := checkedRun(t, app, readCaller, "phone", "", `
				phone.notificationAction({action_key:"k"})
				return "continued"
			`)
			if out["outcome"] != tc.want || (out["result"] == "continued") != (tc.want == outcomeSent) ||
				out["mutating_calls"] != float64(1) || b.count("notification_action") != 1 {
				t.Fatal(out, b.list())
			}
		})
	}
}

func TestNotificationActionUnderControlLease(t *testing.T) {
	var app *App
	app, bridge := newScriptApp(t, func(req bridgeRequest) any {
		lease := app.lease.snapshot(req.CallerID)
		if req.CallerID != fullCaller.ClientID {
			t.Errorf("lost caller: %v", req)
		}
		if req.Action == "get_notifications" {
			if req.LeaseTTLMs != 0 || lease != nil {
				t.Errorf("listing buttons reserved the screen: %v", lease)
			}
		} else if req.LeaseTTLMs == 0 || lease == nil || !lease.InFlight {
			t.Errorf("no active screen lease for %s", req.Action)
		}
		switch req.Action {
		case "get_notifications":
			return map[string]any{"notifications": []any{map[string]any{"actions": []any{
				map[string]any{"action_key": "button", "title": "Open", "index": 1},
			}}}}
		case "notification_action":
			if req.Params["action_key"] != "button" || len(req.Params) != 1 {
				t.Errorf("unexpected button arguments: %v", req.Params)
			}
			return map[string]any{"outcome": outcomeUnknown, "error_code": "internal_error", "error": "uncertain"}
		default:
			t.Errorf("unexpected step: %s", req.Action)
			return nil
		}
	})
	out := checkedRun(t, app, fullCaller, "phone", "", `
		const button = phone.notifications().notifications[0]?.actions?.[0];
		if (!button || button.title !== "Open" || button.index !== 1) throw Error("wrong button");
		try { phone.notificationAction({action_key:button.action_key}); } catch(e) {}
		phone.click("do not continue");
	`)
	if out["outcome"] != outcomeUnknown || bridge.count("notification_action") != 1 || len(bridge.list()) != 2 {
		t.Fatalf("script continued after unknown: %v %v", out, bridge.list())
	}
}

func TestScriptDefersScreenLeaseUntilScreenAccess(t *testing.T) {
	var app *App
	app, bridge := newScriptApp(t, func(req bridgeRequest) any {
		lease := app.lease.snapshot(req.CallerID)
		if req.Action == "get_tree" {
			if lease == nil || !lease.InFlight || req.LeaseTTLMs != 30000 {
				t.Errorf("screen read without control lease: %v", lease)
			}
		} else if req.LeaseTTLMs != 0 {
			t.Errorf("%s received a display hold", req.Action)
		}
		if req.Action == "get_notifications" {
			return map[string]any{"count": 0, "notifications": []any{}}
		}
		if req.Action == "list_apps" && (lease == nil || !lease.InFlight) {
			t.Error("background step dropped the existing lease")
		}
		return nil
	})
	out := checkedRun(t, app, fullCaller, "phone", "", `
		if (phone.notifications().count) phone.click("Open")
		return phone.notifications().count
	`)
	if out["result"] != float64(0) || app.lease.snapshot("") != nil || bridge.count("click") != 0 {
		t.Fatal(out, bridge.list())
	}
	out = checkedRun(t, app, fullCaller, "phone", "", `
		phone.notifications(); phone.read(); phone.apps(); phone.read()
	`)
	lease := app.lease.snapshot(fullCaller.ClientID)
	if out["ok"] != true || bridge.count("get_tree") != 2 || lease == nil || lease.InFlight {
		t.Fatal(out, bridge.list(), lease)
	}
}

func TestBackgroundFailureDoesNotFetchScreen(t *testing.T) {
	app, bridge := newScriptApp(t, func(req bridgeRequest) any {
		return map[string]any{"error_code": "notification_listener_disabled", "error": "disabled"}
	})
	out := checkedRun(t, app, fullCaller, "phone", "", "return phone.notifications()")
	if out["error_code"] != "notification_listener_disabled" || out["screen_summary"] != nil ||
		app.lease.snapshot("") != nil || len(bridge.list()) != 1 || bridge.count("get_notifications") != 1 {
		t.Fatal(out, bridge.list())
	}
}

func TestScreenConflictAfterBackgroundSteps(t *testing.T) {
	app, bridge := newScriptApp(t, func(req bridgeRequest) any {
		if req.CallerID != fullCaller.ClientID || req.LeaseTTLMs != 0 {
			t.Errorf("unexpected caller or TTL for %s", req.Action)
		}
		return nil
	})
	finish, _, conflict := app.lease.acquire(readCaller, "run", screenControl)
	if conflict != nil {
		t.Fatal(conflict)
	}
	defer finish()
	// Older Android versions cannot tell whether a reply launches an Activity.
	const reply = `phone.replyNotification({reply_key:"mock",message:"OK"})`
	legacy := checkedRun(t, app, fullCaller, "phone", "", reply)
	if legacy["error_code"] != "busy" || len(bridge.list()) != 0 {
		t.Fatal(legacy, bridge.list())
	}
	app.backgroundReplies = true
	for _, tc := range []struct{ step, outcome string }{
		{"phone.apps()", outcomeNotSent},
		{reply, outcomeSent},
	} {
		out := checkedRun(t, app, fullCaller, "phone", "", tc.step+`
			phone.output("done", true); phone.click("Next")
		`)
		outputs, _ := out["outputs"].(map[string]any)
		if out["outcome"] != tc.outcome || out["error_code"] != "busy" || out["busy_by"] != readCaller.ClientName ||
			outputs["done"] != true || out["calls"] != float64(1) || out["failed_call"] != "phone.click" {
			t.Fatal(out, bridge.list())
		}
	}
	if bridge.count("list_apps") != 1 || bridge.count("reply_notification") != 1 || len(bridge.list()) != 2 {
		t.Fatal(bridge.list())
	}
}

func TestReadText(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "read_text" {
			return map[string]any{"text": strings.Repeat("😀", 8192), "truncated": false}
		}
		return nil
	})
	out := runTestScript(t, app, fullCaller, `
		const id = phone.find("Total").matches[0]!.node_id!
		const body = phone.readText(id, {max_text_len:8192})
		phone.readText("Note", {take:"desc", index:0})
		phone.readText({res_id:"body",within:"#row"}, {take:"hint", max_text_len:1})
		return body.truncated ? "" : body.text
	`, nil)
	if out["result"] != strings.Repeat("😀", 8192) || strings.Join(b.list(), ",") != "find,read_text,read_text,read_text" {
		t.Fatal(out, b.list())
	}
	if fmt.Sprint(b.params[1]["node_id"]) != "1001" || fmt.Sprint(b.params[1]["max_text_len"]) != "8192" ||
		b.params[2]["text"] != "Note" || b.params[2]["take"] != "desc" || b.params[3]["within"] != "#row" {
		t.Fatal(b.params)
	}
}

func TestReadTextInvalidBeforeLease(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
		const readLong = phone.readText as any
		for (const target of [null, false, "", {}, 0, 1.5, {index:1}, {node_id:1,text:"x"},
			{node_id:1,within:"x"}, {node_id:1,index:0}, {text:"x",take:"other"},
			{text:"x",take:null}, {text:"x",extra:true},
			...[null,0,false,1.5,"1",8193].map(max_text_len => ({node_id:1,max_text_len}))]) {
			try { readLong(target) } catch (e:any) { if(e.code==="invalid_args") continue; throw e }
			throw Error("accepted invalid target")
		}
		return true
	`, nil)
	if out["result"] != true || len(b.list()) != 0 || app.lease.snapshot(fullCaller.ClientID) != nil {
		t.Fatal(out, b.list())
	}
}
