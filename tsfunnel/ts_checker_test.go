package main

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/HyunSeob/libtsgo/ast"
	"github.com/HyunSeob/libtsgo/compiler"
	"github.com/HyunSeob/libtsgo/gojalibs"
	"github.com/HyunSeob/libtsgo/tspath"
	"github.com/dop251/goja"
)

func TestTSPhoneWorkflow(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	run := func(code string) (map[string]any, bool) {
		t.Helper()
		used := false
		result := app.preflightTS(t.Context(), tsRequest{Target: "phone", Code: code}, func(script checkedScript) map[string]any {
			release, ttl, busy := app.lease.acquire(fullCaller, "run", screenControl)
			if busy != nil {
				t.Fatal(busy)
			}
			defer release()
			used = true
			return app.runScript(t.Context(), scriptOptions{
				Checked: &script, Caller: fullCaller,
				LeaseTTLMs: ttl.Milliseconds(), Timeout: 5 * time.Second,
			})
		})
		return result, used
	}
	const first = "phone.click({text: \"Send\"})\n"
	bad, used := run(first + `phone.clik({text: "Done"})`)
	if bad["stage"] != "typecheck" || bad["executed"] != false || bad["ok"] != false || bad["outcome"] != outcomeNotSent ||
		bad["error_code"] != "type_error" || bad["calls"] != 0 || bad["mutating_calls"] != 0 ||
		used || app.lease.acquired != 0 || len(bridge.list()) != 0 {
		t.Fatalf("bad=%v, used=%v, leases=%d, actions=%v", bad, used, app.lease.acquired, bridge.list())
	}
	d := bad["diagnostics"].([]tsDiagnostic)[0]
	if d.Line != 2 || d.Column != 7 || !strings.Contains(d.Message, "click") {
		t.Fatalf("diagnostic=%+v", d)
	}
	t.Logf("typo: %+v", d)
	good, used := run(first + `phone.click({text: "Done"})`)
	if good["ok"] != true || good["outcome"] != outcomeSent || good["calls"] != 2 || good["mutating_calls"] != 2 ||
		!used || app.lease.acquired != 1 || bridge.count("click") != 2 ||
		bridge.params[0]["text"] != "Send" || bridge.params[1]["text"] != "Done" {
		t.Fatalf("good=%v, used=%v, leases=%d, actions=%v", good, used, app.lease.acquired, bridge.list())
	}
}

// Interrupt an active check deterministically. A wall-clock timer races
// with the work budget, which can now reject the recursive type first.
type tsDeadlineDuringCheck struct {
	context.Context
	cancel    context.CancelCauseFunc
	remaining int
}

func (ctx *tsDeadlineDuringCheck) Err() error {
	ctx.remaining--
	if ctx.remaining == 0 {
		ctx.cancel(context.DeadlineExceeded)
	}
	return ctx.Context.Err()
}

func TestTSCancel(t *testing.T) {
	c := newTSChecker()
	sig := tsSignature{target: "phone"}
	if _, err := c.compile(t.Context(), sig, "", "return 1"); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		polls int
		code  string
	}{
		{10, "return " + strings.Repeat("a<(b=", 18) + "0" + strings.Repeat(")", 18)},
		{100, tupleScript(2)},
	} {
		ctx, cancel := context.WithCancelCause(t.Context())
		start := time.Now()
		_, err := c.compile(&tsDeadlineDuringCheck{ctx, cancel, tc.polls}, sig, "", tc.code)
		cancel(nil)
		if elapsed := time.Since(start); err["error_code"] != "script_timeout" || elapsed >= 100*time.Millisecond {
			t.Fatalf("elapsed=%s, failure=%v", elapsed, err)
		}
	}
	if _, err := c.compile(t.Context(), sig, "", "return 2"); err != nil {
		t.Fatal(err)
	}
}

// Stand in for the managed engine only. The VM and phone dispatch path are real.
func tsTestBrowser(vm *goja.Runtime) (*goja.Object, error) {
	v, err := vm.RunString(`({
		tabs(){return [{label:"p1",openedBy:"agent"}, {label:"p2",openedBy:"site",opener:"p1"}]},
		page(label){return {label,readField(){return "delivered"},
			evaluate(script){return script==="document.title"?"Shop":1},cdp(){return {root:{nodeId:7}}}}},
		open(url){return this.page("p1")}
	})`)
	if err != nil {
		return nil, err
	}
	return v.ToObject(vm), nil
}

func runTS(t *testing.T, app *App, req tsRequest) map[string]any {
	t.Helper()
	return app.preflightTS(t.Context(), req, func(script checkedScript) map[string]any {
		return app.runScript(t.Context(), scriptOptions{
			Checked: &script, Caller: fullCaller, Timeout: 5 * time.Second, Browser: tsTestBrowser,
		})
	})
}

func TestTSGoja(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	tests := []struct {
		target, code string
		args         map[string]any
		want         any
	}{
		{"phone", `phone.openApp("Notes")
			phone.wait({hint:"Note"})
			phone.type(args.message,{target:{hint:"Note"}})
			return args.message`, map[string]any{"message": "안녕"}, "안녕"},
		{"browser", `const tabs: readonly DroidPod.Tab[] = browser.tabs()
			const lines: string[] = []
			for (const {label, opener} of tabs) {
				const parent = opener?.toUpperCase() ?? "root"
				lines.push(` + "`${label}:${parent}`" + `)
			}
			return lines.join(",")`, nil, "p1:root,p2:P1"},
		{"browser", `const label: DroidPod.PageLabel = "p1"
			return browser.page(label).label`, nil, "p1"},
		{"both", `const page = browser.open(args.url,{mode:"desktop"})
			const delivery: string = page.readField({css:"[data-delivery]"})
			phone.click({text:delivery})
			return delivery`, map[string]any{"url": "https://shop.example"}, "delivered"},
		{"phone", `const {items} = args
			return items[0]?.name ?? "none"`, map[string]any{"items": []any{map[string]any{"name": "book"}}}, "book"},
		// The page's script is text to the checker: its names are the page's.
		{"browser", `const page = browser.page("p1")
			const title = page.evaluate<string>("document.title")
			const sum: number = page.evaluate("async (sel) => { const r = await fetch(sel); return eval(window.x) }", "#a")
			const {root} = page.cdp("DOM.getDocument", {depth: 1}) as {root: {nodeId: number}}
			return title.length + sum + root.nodeId`, nil, int64(12)},
		{"phone", `return "// @ts-nocheck"`, nil, "// @ts-nocheck"},
		{"phone", "return \x60${1}/* @ts-nocheck */\x60", nil, "1/* @ts-nocheck */"},
		{"phone", `return "// @ts-ignore"`, nil, "// @ts-ignore"},
		{"phone", `return Object.entries({a:1}).length`, nil, int64(1)},
		{"phone", `const f: Function = () => 1; const obj = { eval: 1, Function: 2 }; return obj.eval + obj["Function"] + f()`, nil, int64(4)},
		{"phone", `const x = { async: 1 }; return x.async`, nil, int64(1)},
		{"phone", `return (10n ** 2n + 1n).toString()`, nil, "101"},
		{"phone", `const m = /(?<a>x)/.exec("x"); return m?.groups?.a ?? "missing"`, nil, "x"},
		{"phone", `const m = /(?<a>x)/.exec("y"); return m?.groups?.a ?? "missing"`, nil, "missing"},
		{"phone", `const {a,...rest} = {a:2,b:3}; return a ** rest.b`, nil, int64(8)},
	}
	for _, test := range tests {
		out := runTS(t, app, tsRequest{Target: test.target, Code: test.code, Args: test.args})
		if out["ok"] != true || out["result"] != test.want {
			t.Errorf("%s: %s => %v (want %v)", test.target, test.code, out, test.want)
		}
	}
	if actions := strings.Join(bridge.list(), ","); actions != "open_app,wait,type,click" || bridge.params[3]["text"] != "delivered" {
		t.Fatalf("phone calls=%v", actions)
	}
}

func TestTSRejections(t *testing.T) {
	c := newTSChecker()
	for _, test := range []struct{ name, target, code, want string }{
		{"absent browser", "phone", `return browser.tabs()`, "browser"},
		{"absent phone", "browser", `phone.click({text:"x"})`, "phone"},
		{"index", "browser", `const tabs=browser.tabs(); return tabs[0].label`, "undefined"},
		{"null", "phone", `const x:string=null`, "null"},
		{"implicit any", "phone", `function f(x){return x}`, "implicitly"},
		{"args", "phone", `return args.url`, "url"},
		{"immutable", "phone", `args.count=2`, "read-only"},
		{"wrong argument", "phone", `phone.click({text:args.count})`, "number"},
		{"page label", "both", `return browser.page("tab1")`, "tab1"},
		{"Intl", "phone", `return Intl.NumberFormat()`, "Intl"},
		{"Atomics", "phone", `return Atomics.wait`, "Atomics"},
		{"SharedArrayBuffer", "phone", `return new SharedArrayBuffer(4)`, "SharedArrayBuffer"},
		{"locale", "phone", `return (1).toLocaleString("en-US")`, "arguments"},
		{"bigint power", "phone", `return 2n ** 1000000n`, "BigInt constant"},
		{"bigint shift", "phone", `return 1n << 0x1000000n`, "BigInt constant"},
		{"bigint nested", "phone", `return ((2n ** 1000n) as bigint) ** 1000n`, "BigInt constant"},
		{"bigint count", "phone", `return 2n ** (10n ** 10n)`, "BigInt constant"},
		{"async declaration", "phone", `async function main(){throw new Error("fail")}; return main()`, "synchronous"},
		{"async expression", "phone", `return (async function(){return 1})()`, "synchronous"},
		{"async arrow", "phone", `return (async () => 1)()`, "synchronous"},
		{"async method", "phone", `return ({async main(){return 1}}).main()`, "synchronous"},
		{"async generator", "phone", `return (async function*(){yield 1})()`, "synchronous"},
		{"Promise", "phone", `return Promise.resolve(1)`, "Promise"},
		{"DOM", "browser", `return fetch("https://shop.example")`, "fetch"},
		{"window", "browser", `return window.location`, "window"},
		{"evaluate result", "browser", `const n: number = browser.page("p1").evaluate<string>("document.title")`, "string"},
		{"evaluate unknown", "browser", `return browser.page("p1").evaluate("document.title").length`, "unknown"},
		{"evaluate function", "browser", `browser.page("p1").evaluate(() => 1)`, "string"},
		{"cdp result", "browser", `return browser.page("p1").cdp("DOM.getDocument").root`, "unknown"},
		{"cdp params", "browser", `browser.page("p1").cdp("DOM.getDocument", "{}")`, "Record"},
		{"cdp on browser", "browser", `(browser as DroidPod.Browser).cdp("DOM.enable")`, "cdp"},
		{"Node", "phone", `return process.env`, "process"},
		{"legacy", "phone", `click("send")`, "click"},
		{"ignore", "phone", "// @ts-ignore\nphone.clik()", "suppression"},
		{"expect", "phone", "// @ts-expect-error\nphone.clik()", "suppression"},
		{"nocheck", "both", "// @ts-nocheck\nreturn 1", "suppression"},
		{"block nocheck", "phone", "/* @ts-nocheck */\nreturn 1", "suppression"},
		{"multiline nocheck", "phone", "/* note\u2028 * @ts-nocheck */ return 1", "suppression"},
		{"after regexp", "phone", "const x = /['\"]/; // @ts-nocheck\nreturn x", "suppression"},
		{"template nocheck", "phone", "return \x60${/* @ts-nocheck */ 1}\x60", "suppression"},
		{"bigint type mismatch", "phone", "const x:string=1n; return x", "bigint"},
		{"block directive", "phone", "/* @ts-ignore */\nreturn 1", "suppression"},
		{"eval", "phone", `eval("1")`, "Dynamic"},
		{"new Function", "browser", `new Function("return 1")()`, "Dynamic"},
		{"escaped", "phone", `globalThis.\u0046unction("return 1")`, "Dynamic"},
		{"globalThis", "both", `globalThis.Function("return 1")`, "Dynamic"},
		{"bracket", "phone", `(globalThis as any)["eval"]("1")`, "Dynamic"},
		{"import", "phone", `return import("x")`, "modules"},
		{"wrapper", "phone", "}\nphone.click({text:'x'})\nfunction extra(){", "function body"},
		{"syntax", "phone", "return (", "expected"},
		{"blank", "phone", " ", "required"},
		{"too long", "phone", strings.Repeat("x", maxScriptCodeBytes+1), "larger"},
		{"bad target", "unknown", "return 1", "target"},
	} {
		t.Run(test.name, func(t *testing.T) {
			script, failure := c.check(t.Context(), tsRequest{Target: test.target, Code: test.code, Args: map[string]any{"count": 3}})
			if script.program != nil || failure["error_code"] != "type_error" || !strings.Contains(fmt.Sprint(failure["error"]), test.want) {
				t.Fatalf("got %v, want type_error containing %q", failure, test.want)
			}
		})
	}
}

func TestTSDiagnosticBounds(t *testing.T) {
	c := newTSChecker()
	_, failure := c.check(t.Context(), tsRequest{Target: "phone", Code: "// header\r\n'🧭'; phone.clik()\n" + strings.Repeat("missing();\n", 100)})
	ds := failure["diagnostics"].([]tsDiagnostic)
	if len(ds) != tsMaxDiagnostics || ds[0].Line != 2 || ds[0].Column != 13 {
		t.Fatalf("diagnostics=%+v", ds)
	}
	_, failure = c.check(t.Context(), tsRequest{Target: "phone", Code: "const a ="})
	d := failure["diagnostics"].([]tsDiagnostic)[0]
	if d.Line != 1 || d.Column != 10 {
		t.Fatalf("wrapper EOF leaked: %+v", d)
	}
}

func TestTSRuntimeIsolation(t *testing.T) {
	app, b := newScriptApp(t, nil)
	// Access indirectly through computed names to exercise the VM barrier.
	code := `const g = globalThis as any
		const fns: any[] = [g["ev"+"al"],g["Fun"+"ction"],
			(() => 1).constructor, (function*(){}).constructor,
			phone.click.constructor, Object.constructor, g.click, g.browser]
		return fns.every(f => typeof f === "undefined") && Object.isFrozen(args.nested)`
	out := runTS(t, app, tsRequest{Code: code, Target: "phone", Args: map[string]any{"nested": []any{1}}})
	if out["result"] != true {
		t.Fatal(out)
	}
	out = runTS(t, app, tsRequest{Code: `return typeof (globalThis as any).phone`, Target: "browser"})
	if out["result"] != "undefined" {
		t.Fatal(out)
	}
	out = runTS(t, app, tsRequest{Code: `throw new Error("oops")`, Target: "browser"})
	if out["ok"] != false || out["stage"] == "typecheck" || len(b.list()) != 0 {
		t.Fatalf("browser failed: %v, phone actions: %v", out, b.list())
	}
}

func TestTSBrowserRefsShareProgram(t *testing.T) {
	c := newTSChecker()
	req := tsRequest{Target: "browser", Code: `if (args.page === "p2" || args.ref === "@22") return false
		return browser.page(args.page).click(args.ref)`, Args: map[string]any{"page": "p1", "ref": "@21"}}
	first, fail := c.check(t.Context(), req)
	if fail != nil {
		t.Fatal(fail)
	}
	req.Args = map[string]any{"page": "p2", "ref": "@22"}
	second, fail := c.check(t.Context(), req)
	if fail != nil || first.program != second.program || first.argsJSON == second.argsJSON {
		t.Fatal("expected one program with separate arguments", fail)
	}
}

func TestTSContractsAndCache(t *testing.T) {
	c := newTSChecker()
	mustCheck := func(req tsRequest) checkedScript {
		t.Helper()
		s, fail := c.check(t.Context(), req)
		if fail != nil || s.program == nil {
			t.Fatalf("%v => %v", req, fail)
		}
		return s
	}
	req := tsRequest{Target: "phone", APIRev: "1", Code: `return args.a`, Args: map[string]any{"a": 1, "b": "x"}}
	first := mustCheck(req)
	req.Args = map[string]any{"b": "y", "a": 2}
	next := mustCheck(req)
	if first.program != next.program || next.argsJSON == first.argsJSON {
		t.Fatal("value change must reuse code only")
	}
	decl := c.declarations[tsAPIPath+":phone"]
	req.Code = `return args.b`
	if mustCheck(req).program == next.program || c.bases.Len() != 1 {
		t.Fatal("source change must reuse the template, not the emit")
	}
	req.Code = `return args.a`
	for _, change := range []func(){
		func() { req.Args["a"] = "a" },
		func() { req.APIRev = "2" },
		func() { req.Target = "both" },
		func() { req.Contract = tsContract{"a": {Type: "string"}, "b": {Type: "string", Optional: true}} },
	} {
		change()
		got := mustCheck(req)
		if got.program == next.program {
			t.Fatal("stale cache hit")
		}
		next = got
	}
	if decl == nil || c.declarations[tsAPIPath+":phone"] != decl || c.bases.Len() != 5 {
		t.Fatalf("declaration cache not shared, bases=%d", c.bases.Len())
	}
	delete(req.Args, "b")
	if mustCheck(req).program != next.program {
		t.Fatal("optional property changed signature")
	}
	for _, bad := range []map[string]any{nil, {"a": 2}, {"a": "ok", "unknown": 1}, {"a": "ok", "b": nil}} {
		req.Args = bad
		if _, fail := c.check(t.Context(), req); fail["error_code"] != "type_error" {
			t.Fatalf("saved args %v accepted on cache hit", bad)
		}
	}
	req = tsRequest{Code: `return browser.tabs()`, Target: "browser"}
	mustCheck(req)
	req.Target = "phone"
	if _, fail := c.check(t.Context(), req); fail == nil {
		t.Fatal("browser leaked from cached code")
	}
	req = tsRequest{Code: `return args.a.toUpperCase()`, Target: "phone", Args: map[string]any{"a": "ok"}}
	mustCheck(req)
	req.Args["a"] = 1
	if _, fail := c.check(t.Context(), req); fail == nil {
		t.Fatal("stale argument type")
	}
	for i := 0; i < 40; i++ {
		req.APIRev = fmt.Sprint(i)
		req.Code = "return 3"
		mustCheck(req)
	}
	if c.bases.Len() != c.bases.MaxEntries || c.results.Len() != c.results.MaxEntries {
		t.Fatal("unbounded caches")
	}
}

func TestTSSavedArgs(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	req := tsRequest{Code: `return args.items[0]?.label ?? "none"`, Target: "phone",
		Contract: tsContract{"items": {Type: "array", Items: &tsField{Type: "object", Properties: tsContract{"label": {Type: "string"}}}}},
		Args:     map[string]any{"items": []any{}}}
	if out := runTS(t, app, req); out["result"] != "none" {
		t.Fatal(out)
	}
	req.Args["items"] = []any{map[string]any{"label": "note"}}
	if out := runTS(t, app, req); out["result"] != "note" {
		t.Fatal(out)
	}
	req.Args["items"] = []any{map[string]any{"label": false}}
	if out := runTS(t, app, req); out["error_code"] != "type_error" {
		t.Fatal(out)
	}
}

func TestTSConcurrent(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	var wg sync.WaitGroup
	for i := range 16 {
		wg.Go(func() {
			req := tsRequest{Code: `const g=globalThis as any; g.n=(g.n??0)+1; return args.a+":"+g.n`, Target: "phone", Args: map[string]any{"a": i}}
			out := runTS(t, app, req)
			if out["result"] != fmt.Sprintf("%d:1", i) {
				t.Errorf("wrong VM state: %v", out)
			}
		})
	}
	wg.Wait()
}

func TestTSDeclarations(t *testing.T) {
	c := newTSChecker()
	if _, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: "return 1"}); fail != nil {
		t.Fatal(fail)
	}
	entries, err := gojalibs.Libraries.ReadDir(".")
	if err != nil || len(entries) != 36 {
		t.Fatalf("expected 36 ES2020 libraries, got %d: %v", len(entries), err)
	}
	vm := goja.New()
	seen := make(map[string]bool)
	for _, f := range entries {
		sf := c.declarations["/"+f.Name()]
		if sf == nil {
			t.Errorf("unused library %s", f.Name())
			continue
		}
		// Binding includes value namespaces (e.g. Reflect), declarations
		// split across libraries, and globals declared with any syntax.
		for name, sym := range ast.GetLocals(sf.AsNode()).All() {
			if sym.Flags()&ast.SymbolFlagsValue == 0 {
				continue
			}
			seen[name] = true
			if v := vm.Get(name); v == nil || goja.IsUndefined(v) {
				t.Errorf("%s declares %s, absent from Goja", f.Name(), name)
			}
		}
	}
	if !seen["Array"] || !seen["parseInt"] || !seen["Reflect"] || seen["eval"] || seen["Function"] || seen["Promise"] {
		t.Fatalf("unexpected embedded value declarations: %v", seen)
	}
}

func TestTSCacheDoesNotAdmit(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	req := tsRequest{Target: "phone", Code: `phone.click({text: "Send"})`}
	if out := runTS(t, app, req); out["ok"] != true {
		t.Fatal(out)
	}
	app.setPaused(true)
	if out := runTS(t, app, req); out["error_code"] != "paused" || bridge.count("click") != 1 {
		t.Fatalf("cached program bypassed Pause: %v, actions=%v", out, bridge.list())
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	refuse := func(checkedScript) map[string]any {
		t.Fatal("admitted a cancelled check")
		return nil
	}
	if out := app.preflightTS(ctx, req, refuse); out["error_code"] != "request_cancelled" {
		t.Fatal(out)
	}

	c := newTSChecker()
	c.gate <- struct{}{}
	ctx, stop := context.WithTimeout(t.Context(), 10*time.Millisecond)
	defer stop()
	if out := c.preflight(ctx, req, refuse); out["error_code"] != "script_timeout" {
		t.Fatal(out)
	}
	<-c.gate
}

func TestTSArgumentShapes(t *testing.T) {
	c := newTSChecker()
	const key = "x\": string }; declare const browser: DroidPod.Browser; //"
	req := tsRequest{Target: "phone", Code: `return browser.tabs()`, Args: map[string]any{key: 1}}
	if _, failure := c.check(t.Context(), req); failure == nil || !strings.Contains(fmt.Sprint(failure["error"]), "browser") {
		t.Fatalf("argument key introduced a declaration: %v", failure)
	}
	req.Code = `return args.values.map(x => typeof x)`
	req.Args = map[string]any{"values": []any{true, "s", nil, 3}}
	first, fail := c.check(t.Context(), req)
	if fail != nil {
		t.Fatal(fail)
	}
	req.Args["values"] = []any{42, nil, "b", "a", false}
	if second, fail := c.check(t.Context(), req); fail != nil || second.program != first.program {
		t.Fatalf("array order or repeated types changed the signature: %v", fail)
	}
	var nested any = 1
	for range 40 {
		nested = []any{nested}
	}
	req.Args["values"] = nested
	if _, fail := c.check(t.Context(), req); fail["error_code"] != "type_error" {
		t.Fatal("unbounded argument depth")
	}
}

func TestTSDeepSyntax(t *testing.T) {
	c := newTSChecker()
	warm := tsRequest{Target: "phone", Code: "return 1"}
	first, fail := c.check(t.Context(), warm)
	if fail != nil {
		t.Fatal(fail)
	}
	for _, tc := range []struct{ name, body string }{
		{"arrays", strings.Repeat("[", 4000) + "1" + strings.Repeat("]", 4000)},
		{"objects", strings.Repeat("{a:", 4000) + "1" + strings.Repeat("}", 4000)},
		{"properties", "a" + strings.Repeat(".a", 16000)},
		{"classes", strings.Repeat("class{x=", 1000) + "1" + strings.Repeat("}", 1000)},
		{"binary", strings.Repeat("a+", 16000) + "a"},
		{"calls", "f" + strings.Repeat("()", 16000)},
		{"blocks", "() => {" + strings.Repeat("{", 15000) + "0;" + strings.Repeat("}", 15000) + "}"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			start := time.Now()
			s, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: "return " + tc.body})
			elapsed := time.Since(start)
			t.Logf("rejected in %v", elapsed)
			if elapsed >= tsCheckTimeout/2 || s.program != nil || fail["error_code"] != "type_error" ||
				!strings.Contains(fmt.Sprint(fail["error"]), "too deep") || len(fail["diagnostics"].([]tsDiagnostic)) != 1 {
				t.Fatalf("elapsed=%v failure=%v", elapsed, fail)
			}
			if len(c.gate) != 0 || c.results.Len() != 1 {
				t.Fatal("gate held or invalid script cached")
			}
			if got, fail := c.check(t.Context(), warm); fail != nil || got.program != first.program {
				t.Fatalf("warm cache lost: %v", fail)
			}
		})
	}
}

func TestTSCacheHitSkipsGate(t *testing.T) {
	c := newTSChecker()
	req := tsRequest{Target: "phone", Code: "return args.n", Args: map[string]any{"n": 1}, Contract: tsContract{"n": {Type: "number"}}}
	first, fail := c.check(t.Context(), req)
	if fail != nil {
		t.Fatal(fail)
	}
	// Hold the gate for the entire test. Neither validation nor a hit can
	// succeed before the deadline if either waits for the compiler.
	c.gate <- struct{}{}
	defer func() { <-c.gate }()
	ctx, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
	defer cancel()
	req.Args["n"] = 2
	if got, fail := c.check(ctx, req); fail != nil || got.program != first.program || got.argsJSON != `{"n":2}` {
		t.Fatalf("hit blocked or stale: %+v, %v", got, fail)
	}
	req.Args["n"] = "wrong"
	if _, fail := c.check(ctx, req); fail["error_code"] != "type_error" {
		t.Fatalf("cache hit must still validate: %v", fail)
	}
}

func tsEnumDoubling(n int, template bool) string {
	var src strings.Builder
	src.WriteString(`const enum E { V0="x"`)
	for i := 1; i <= n; i++ {
		if template {
			fmt.Fprintf(&src, ",V%d=\x60${V%d}${V%d}\x60", i, i-1, i-1)
		} else {
			fmt.Fprintf(&src, ",V%d=V%d+V%d", i, i-1, i-1)
		}
	}
	return src.String() + "}\n"
}

func TestTSLiteralAndEmitLimits(t *testing.T) {
	c := newTSChecker()
	var src strings.Builder
	src.WriteString(`type T0 = "x";`)
	var first15 string
	for i := 1; i <= 24; i++ {
		if i == 16 {
			first15 = src.String()
		}
		fmt.Fprintf(&src, "type T%d=\x60${T%d}${T%d}\x60;", i, i-1, i-1)
	}
	var union strings.Builder
	union.WriteString("type U = never")
	for i := range 150 {
		fmt.Fprintf(&union, "|'%d'", i)
	}
	union.WriteString("; type Expanded = \x60${T15}${U}\x60; return '' as Expanded")
	for _, tc := range []struct{ name, code, want string }{
		{"union budget", first15 + union.String(), "literal expansion"},
		{"template type", src.String() + `return "" as T24`, "literal expansion"},
		{"enum plus", tsEnumDoubling(24, false) + "return E.V24", "literal expansion"},
		{"enum template", tsEnumDoubling(24, true) + "return E.V24", "literal expansion"},
		{"emit", tsEnumDoubling(16, false) + "return [" + strings.Repeat("E.V16,", 16) + "]", "512 KiB"},
		{"indentation", strings.Repeat("{", 150) + strings.Repeat("0;\n", 1000) + strings.Repeat("}", 150), "512 KiB"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: tc.code})
			if s.program != nil || fail["error_code"] != "type_error" || !strings.Contains(fmt.Sprint(fail["error"]), tc.want) {
				t.Fatalf("expected %s, got %v", tc.want, fail)
			}
			if c.results.Len() != 0 || c.bases.Len() != 1 {
				t.Fatal("failed check polluted result cache or evicted base")
			}
		})
	}
	if _, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: tsEnumDoubling(16, false) + "return E.V16"}); fail != nil {
		t.Fatalf("64 KiB literal should fit: %v", fail)
	}
}

func TestTSResultCacheBytes(t *testing.T) {
	c := newTSChecker()
	// Each small source produces just over 384 KiB. Five fit in 2 MiB.
	body := tsEnumDoubling(16, false) + "return [" + strings.Repeat("E.V16,", 6)
	check := func(i int) *goja.Program {
		t.Helper()
		s, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: fmt.Sprintf("%s%d]", body, i)})
		if fail != nil {
			t.Fatal(fail)
		}
		return s.program
	}
	first, second := check(0), check(1)
	for i := 2; i < 5; i++ {
		check(i)
	}
	if check(0) != first {
		t.Fatal("expected cache hit")
	}
	check(5)
	total := 0
	c.results.ForEach(func(_ tsKey, entry tsCompiled) { total += entry.jsBytes })
	if c.results.Len() != 5 || total > tsMaxCacheBytes || total <= 5*384<<10 || check(0) != first || check(1) == second {
		t.Fatalf("expected byte-based LRU eviction, entries=%d, bytes=%d", c.results.Len(), total)
	}
}

func TestTSLargeHomogeneousArgs(t *testing.T) {
	row := make(map[string]any)
	cols := make(tsContract)
	for i := range 14 {
		k := fmt.Sprintf("f%d", i)
		row[k] = i
		cols[k] = tsField{Type: "number"}
	}
	rows := make([]any, 300)
	for i := range rows {
		rows[i] = row
	}
	numbers := make([]int, 5000)
	args := map[string]any{"rows": rows, "numbers": numbers}
	contract := tsContract{"rows": {Type: "array", Items: &tsField{Type: "object", Properties: cols}}, "numbers": {Type: "array", Items: &tsField{Type: "number"}}}
	c := newTSChecker()
	const code = "phone.click({text: String(args.rows[0]!.f13 + args.numbers[4999]!)})"
	for _, schema := range []tsContract{nil, contract} {
		req := tsRequest{Target: "phone", Code: code, Args: args, Contract: schema}
		if _, fail := c.check(t.Context(), req); fail != nil {
			t.Fatal(fail)
		}
	}
	rows[len(rows)-1] = map[string]any{"f13": "wrong"}
	if _, err := c.check(t.Context(), tsRequest{Target: "phone", Code: code, Args: args, Contract: contract}); err["error_code"] != "type_error" {
		t.Fatal("failed to validate final row")
	}
}

func TestTSCancelCauses(t *testing.T) {
	c := newTSChecker()
	req := tsRequest{Target: "phone", Code: "return 1"}
	if _, fail := c.check(t.Context(), req); fail != nil {
		t.Fatal(fail)
	}
	for _, tc := range []struct {
		cause error
		code  string
	}{
		{errAccessRevoked, "revoked"},
		{errScriptPaused, "paused"}, {errOwnerStop, "script_interrupted"},
		{context.DeadlineExceeded, "script_timeout"}, {context.Canceled, "request_cancelled"},
	} {
		ctx, cancel := context.WithCancelCause(t.Context())
		cancel(fmt.Errorf("wrapped: %w", tc.cause))
		if got, fail := c.check(ctx, req); got.program != nil || fail["error_code"] != tc.code || fail["executed"] != false {
			t.Errorf("cause %v returned %v", tc.cause, fail)
		}
	}
}

// Simulate a failed checker operation racing with revocation.
type tsPanicOnCancel struct {
	context.Context
	cancel context.CancelCauseFunc
}

func (ctx *tsPanicOnCancel) Err() error {
	if ctx.Context.Err() == nil {
		ctx.cancel(errAccessRevoked)
		panic("interrupted compiler operation")
	}
	return ctx.Context.Err()
}

func TestTSCancelPanicKeepsBase(t *testing.T) {
	c := newTSChecker()
	sig := tsSignature{target: "phone"}
	if _, fail := c.compile(t.Context(), sig, "", "return 1"); fail != nil {
		t.Fatal(fail)
	}
	base, decl := c.bases.Get(sig), c.declarations[tsAPIPath+":phone"]
	ctx, cancel := context.WithCancelCause(t.Context())
	defer cancel(nil)
	if _, fail := c.compile(&tsPanicOnCancel{ctx, cancel}, sig, "", "return 2"); fail["error_code"] != "revoked" {
		t.Fatal(fail)
	}
	if base == nil || c.bases.Get(sig) != base || decl == nil || c.declarations[tsAPIPath+":phone"] != decl {
		t.Fatal("healthy templates lost on cancel panic")
	}
	if _, fail := c.compile(t.Context(), sig, "", "return 3"); fail != nil {
		t.Fatal(fail)
	}
}

func TestTSEmitContextAndLowering(t *testing.T) {
	c := newTSChecker()
	sig := tsSignature{target: "phone"}
	if _, fail := c.compile(t.Context(), sig, "", "return 1"); fail != nil {
		t.Fatal(fail)
	}
	body := `return /(?<a>x)/.exec("x")?.groups?.a ?? 10n`
	for _, interrupt := range []bool{false, true} {
		p, _, _, err := c.bases.Get(sig).UpdateProgram(t.Context(), tsScriptPath, c.host(t.Context(), "", body, sig.target), nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		sf := p.GetSourceFile(tsScriptPath)
		ctx, cancel := context.WithCancel(t.Context())
		if ds := tsSemanticDiagnostics(ctx, p, sf); len(ds) != 0 {
			cancel()
			t.Fatal(ds)
		}
		var js string
		p.Emit(ctx, compiler.EmitOptions{
			TargetSourceFiles: []*ast.SourceFile{sf},
			CheckOutput: func(int) {
				if interrupt {
					cancel()
				}
			},
			WriteFile: func(_ tspath.RootedFilePath, text string, _ *compiler.WriteFileData) error { js = text; return nil },
		})
		ch, done := p.GetTypeCheckerForFileExclusive(t.Context(), sf)
		stopped := ch.WasCanceled()
		done()
		cancel()
		if stopped != interrupt {
			t.Fatalf("emit did not propagate context: interrupted=%v, stopped=%v", interrupt, stopped)
		}
		if !interrupt && (strings.Contains(js, "?.") || strings.Contains(js, "??") || !strings.Contains(js, "10n") || !strings.Contains(js, "(?<a>x)")) {
			t.Fatalf("unexpected lowering: %s", js)
		}
	}
}

func TestTSSynchronousOnly(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	out := runTS(t, app, tsRequest{Target: "phone", Code: `phone.click({text:"Send"}); async function main(){throw new Error("failed")}; return main()`})
	if out["ok"] != false || out["stage"] != "typecheck" || out["executed"] != false || len(bridge.list()) != 0 {
		t.Fatal(out)
	}
	out = runTS(t, app, tsRequest{Target: "browser", Code: `return typeof (globalThis as any)["Prom"+"ise"]`})
	if out["result"] != "undefined" {
		t.Fatal(out)
	}
	// A host binding can still supply a Promise through an 'any' cast.
	out = app.preflightTS(t.Context(), tsRequest{Target: "browser", Code: `return (browser as any).pending`}, func(script checkedScript) map[string]any {
		return app.runScript(t.Context(), scriptOptions{
			Checked: &script, Caller: fullCaller, Timeout: time.Second,
			Browser: func(vm *goja.Runtime) (*goja.Object, error) {
				obj := vm.NewObject()
				promise, _, _ := vm.NewPromise()
				return obj, obj.Set("pending", promise)
			},
		})
	})
	if out["ok"] != false || out["error_code"] != "script_error" || !strings.Contains(fmt.Sprint(out["error"]), "Promise") {
		t.Fatal(out)
	}
}
