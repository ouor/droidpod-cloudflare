package main

import (
	"context"
	"encoding/json"
	"maps"
	"os"
	"strings"
	"testing"
)

type inputFixtures struct {
	Valid   map[string][]map[string]any
	Invalid []struct {
		Name string
		Args map[string]any
	}
}

func inputExamples(t *testing.T) inputFixtures {
	t.Helper()
	raw, err := os.ReadFile("../contract/mcp-inputs.json")
	if err != nil {
		t.Fatal(err)
	}
	var examples inputFixtures
	if err := json.Unmarshal(raw, &examples); err != nil {
		t.Fatal(err)
	}
	if len(examples.Invalid) == 0 {
		t.Fatal("missing invalid examples")
	}
	return examples
}

// Start from a valid call in the right mode for each key. A test of a
// malformed optional key must not pass because some other key was missing.
func TestSchemaMatchesValidator(t *testing.T) {
	examples := inputExamples(t).Valid
	if len(examples) != len(mcpTools) {
		t.Fatal("update fixtures for every tool")
	}
	for _, tool := range mcpTools {
		name := tool["name"].(string)
		t.Run(name, func(t *testing.T) {
			check := func(args map[string]any, valid bool) {
				t.Helper()
				pe := validateToolArgs(name, args)
				if valid && pe != nil || !valid && (pe == nil || pe.Code != "invalid_args") {
					t.Errorf("valid=%v args=%v: %v", valid, args, pe)
				}
			}
			schema := tool["inputSchema"].(map[string]any)
			for _, keyword := range []string{"allOf", "anyOf", "oneOf"} {
				if _, present := schema[keyword]; present {
					t.Errorf("host-incompatible top-level %s", keyword)
				}
			}
			seen := map[string]bool{}
			if len(examples[name]) == 0 {
				t.Fatal("missing valid example")
			}
			for _, args := range examples[name] {
				check(args, true)
				exerciseOptions(t, schema, args, check)
				for k := range args {
					seen[k] = true
				}
			}
			for k := range schema["properties"].(map[string]any) {
				if !seen[k] {
					t.Errorf("no valid example for %s", k)
				}
			}
		})
	}
}

func exerciseOptions(t *testing.T, s, m map[string]any, check func(map[string]any, bool)) {
	t.Helper()
	props, ok := s["properties"].(map[string]any)
	if !ok {
		return // arbitrary script args
	}
	if s["additionalProperties"] != false {
		t.Fatal("open options schema")
	}
	// Clients sometimes populate all annotated defaults before sending.
	filled := maps.Clone(m)
	for k, prop := range props {
		if _, present := m[k]; !present {
			if value, ok := prop.(map[string]any)["default"]; ok {
				filled[k] = value
			}
		}
	}
	check(filled, true)
	bad := maps.Clone(m)
	bad["unexpected"] = nil
	check(bad, false)
	required, _ := s["required"].([]string)
	for _, k := range required {
		bad := maps.Clone(m)
		delete(bad, k)
		check(bad, false)
	}
	for k, v := range m {
		p := props[k].(map[string]any)
		try := func(value any, valid bool) { n := maps.Clone(m); n[k] = value; check(n, valid) }
		try(nil, false)
		try([]any{}, false)
		if _, ok := p["enum"]; ok {
			try("__bad_enum__", false)
		}
		if _, ok := p["minLength"]; ok {
			try("", false)
		}
		if p["pattern"] == visiblePattern || p["pattern"] == resourcePattern {
			try(" \u200b", false)
		}
		if p["type"] == "integer" || p["type"] == "number" {
			lo, ok1 := asFloat64(p["minimum"])
			hi, ok2 := asFloat64(p["maximum"])
			if !ok1 || !ok2 {
				t.Fatalf("%s needs bounds", k)
			}
			try(lo, true)
			try(hi, true)
			try(lo-1, false)
			try(hi+1, false)
			if p["type"] == "integer" {
				try(lo+0.5, false)
			}
		}
		if child, ok := v.(map[string]any); ok {
			exerciseOptions(t, p, child, func(next map[string]any, valid bool) { try(next, valid) })
		}
	}
}

func TestUnexpectedActionOptions(t *testing.T) {
	pe := validateToolArgs("files", map[string]any{"action": "get", "file_id": "file_a", "location": "inbox", "limit": 20})
	if pe == nil || pe.Msg != "get does not take limit, location." {
		t.Fatalf("expected only the supplied conflicting options, got %v", pe)
	}
}

func TestMalformedCallsNeverDispatch(t *testing.T) {
	app, b := newScriptApp(t, nil)
	ctx := withCaller(context.Background(), fullCaller)
	for name := range toolActions {
		for _, args := range []any{nil, false, 0, "", []any{}, map[string]any{"extra": nil}} {
			resp := app.handleRPC(ctx, map[string]any{"id": 1, "method": "tools/call", "params": map[string]any{"name": name, "arguments": args}})
			if args == nil {
				body, _ := json.Marshal(resp)
				if !strings.Contains(string(body), "omit arguments or send {}") {
					t.Errorf("%s missing correction for arguments:null", name)
				}
			}
			if resp["result"].(map[string]any)["isError"] != true {
				t.Errorf("%s(%v): %v", name, args, resp)
			}
		}
	}
	for _, tc := range inputExamples(t).Invalid {
		text, failed := callTool(t, app, ctx, tc.Name, tc.Args)
		if !failed || decode(t, text)["error_code"] != "invalid_args" {
			t.Errorf("%s %v: %s", tc.Name, tc.Args, text)
		}
	}
	if len(b.list()) != 0 || app.lease.snapshot(fullCaller.ClientID) != nil {
		t.Fatalf("invalid call reached phone or lease: %v", b.list())
	}
}

func TestScriptOptionContract(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
 var calls=[
 ()=>read({max_nodes:9}),()=>find("x",{max:201}),()=>find({text:"x",index:null}),
 ()=>click({target:{text:"x",within:{desc:null}}}),()=>type(null,{submit:true}),
 ()=>scroll(null),()=>drag({from:"a",to:"b",hold_ms:null}),()=>pinch(null,{scale:2}),
 ()=>key("enter",{repeat:0}),()=>wait("ok",{timeout_ms:null}),()=>globalAction("back",null),
 ()=>openApp("app",{timeout_ms:10001}),()=>openUrl("https://example.org",{wait_package:null}),
 ()=>notificationAction(),()=>notificationAction({}),()=>notificationAction({action_key:1}),
 ()=>notificationAction({action_key:" "}),()=>notificationAction({action_key:"k",index:0}),
 ()=>notificationAction({action_key:null}),()=>notificationAction({action_key:"k"},{}),
 ()=>apps(null),()=>notifications({limit:0}),()=>replyNotification({message:"hi",reply_key:"k",operation_id:null}),
 ()=>readList({group_selector:null}),()=>readField("x",null),()=>readField("x",{index:null}),
 ()=>readField("x",{regex:"["}),()=>readField("x",{flags:"i"}),()=>readField("x",{take:null}),
 ()=>sleep(null),()=>sleep(5001),()=>read({}, {bogus:true}),()=>click(2147483648),
 ()=>click({text:"ok",get index(){throw Error("must not execute")}})
 ];
 for (var i=0;i<calls.length;i++){try{calls[i]!()}catch (e:any){if(e.code==="invalid_args")continue;throw e}throw Error("accepted "+i)}
 sleep(0);
 return args;
 `, map[string]any{"timeout_ms": nil, "custom": []any{nil, false, "", 0}})
	data, _ := json.Marshal(out["result"])
	if out["ok"] != true || string(data) != `{"custom":[null,false,"",0],"timeout_ms":null}` || len(b.list()) != 0 {
		t.Fatalf("result=%v, calls=%v", out, b.list())
	}
}

func TestInputStringLimits(t *testing.T) {
	args := map[string]any{"target": "phone", "action": "save", "name": strings.Repeat("a", 64), "code": strings.Repeat("é", 16384), "description": strings.Repeat("😀", 500)}
	if pe := validateToolArgs("scripts", args); pe != nil {
		t.Fatal(pe)
	}
	for k, v := range args {
		bad := maps.Clone(args)
		bad[k] = v.(string) + "a"
		if validateToolArgs("scripts", bad) == nil {
			t.Errorf("oversize %s", k)
		}
	}
	for _, n := range []int{250, 251} {
		if (validateToolArgs("wait", map[string]any{"text_regex": strings.Repeat("😀", n)}) == nil) != (n == 250) {
			t.Errorf("UTF-16 length %d", 2*n)
		}
	}
}

func TestWireIntegerPrecision(t *testing.T) {
	for _, tc := range []struct {
		literal string
		valid   bool
	}{
		{"1.0", true}, {"10e-1", true}, {"0.01E+2", true}, {"-0", true}, {"1.00000000000000001", false}, {"1e-99999", false}, {"3.4", false},
	} {
		var args map[string]any
		if err := decodeMCP([]byte(`{"text":"A","timeout_ms":`+tc.literal+`}`), &args); err != nil {
			t.Fatal(err)
		}
		if (validateToolArgs("wait", args) == nil) != tc.valid {
			t.Errorf("timeout_ms = %s", tc.literal)
		}
	}
	var batch []map[string]any
	if err := decodeMCP([]byte(`[{"node_id":1001.00000000000001}]`), &batch); err != nil || validateToolArgs("click", batch[0]) == nil {
		t.Fatalf("rounded node: %v %v", batch, err)
	}
	if decodeMCP([]byte(`[] {}`), &batch) == nil {
		t.Error("accepted trailing data")
	}
}

func TestPhoneAndScriptDefaults(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
 read();wait("Ready");read({format:"compact",only_interactive:false});
 wait("Ready",{timeout_ms:0,return_tree:true});type("",{append:false});
 `, nil)
	if out["ok"] != true {
		t.Fatal(out)
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	p := b.params
	if len(p) != 5 || p[0]["format"] != "json" || p[1]["return_tree"] != false ||
		p[2]["format"] != "compact" || p[2]["only_interactive"] != false || p[3]["timeout_ms"] != float64(0) ||
		p[3]["return_tree"] != true || p[4]["text"] != "" || p[4]["append"] != false {
		t.Fatalf("omission or explicit options changed: %v", p)
	}
}

// Dropping an undefined selector or converting an exotic object to {} can
// dispatch an input against a different target or scroll the wrong screen.
func TestScriptInvalidOptionsNeverReachPhone(t *testing.T) {
	app, b := newScriptApp(t, nil)
	for _, expr := range []string{
		`click({text:"Send",res_id:undefined})`, `click("Send",{index:undefined})`,
		`click("Send",{desc:undefined})`, `click("Send",{class:undefined})`,
		`click("Send",{text_regex:undefined})`, `click("Send",{hint:undefined})`,
		`type("draft",{target:{editable:true,res_id:undefined}})`,
		`click({x:1,y:2,coord_space:undefined})`,
		`click({x:1,y:2,coord_space:"screenshot",screenshot_id:undefined})`,
		`scroll({until_text:undefined})`, `scroll({direction:undefined})`,
		`readList({stop_on_text:undefined})`, `readList({item_res_id:undefined})`,
		`readList({stop_regex:undefined})`, `readList({group_selector:undefined})`,
		`wait("Ready",{text_gone:undefined})`, `wait("Ready",{package:undefined})`,
		`wait("Ready",{exact:undefined})`, `openUrl("https://example.org",{wait_package:undefined})`,
		`scroll(new Uint8Array([1]))`, `scroll(new ArrayBuffer(3))`, `scroll(new Map())`,
		`scroll(Object.create({direction:"up"}))`, `scroll(new (class Options {})())`,
		`scroll({[Symbol()]:1})`, `click({target:Object.assign(new Map(),{text:"Send"})})`,
		`readField("x",new Date(0))`, `readField("x",new Map())`, `readField("x",new Set())`,
		`readField("x",new Uint8Array(0))`, `readField("x",{index:undefined})`,
		`readField("x",{get index(){click("unexpected");return 0}})`,
		`readField("x",Object.defineProperty({},"index",{get(){click("unexpected")}}))`,
		`readField("x",new Proxy({},{getPrototypeOf(){click("unexpected"); return null}}))`,
	} {
		t.Run(expr, func(t *testing.T) {
			out := runTestScript(t, app, fullCaller, expr, nil)
			if out["error_code"] != "invalid_args" || out["outcome"] != outcomeNotSent || len(b.list()) != 0 {
				t.Fatalf("result=%v, calls=%v", out, b.list())
			}
		})
	}
}

func TestScriptPlainOptions(t *testing.T) {
	app, b := newScriptApp(t, nil)
	out := runTestScript(t, app, fullCaller, `
		const target = Object.create(null);
		target.text = "Send";
		click({target, return_tree:false});
		scroll(Object.freeze({direction:"up"}));
		return readField("Total", args.options);
	`, map[string]any{"options": map[string]any{"take": "class", "index": 0}})
	if out["ok"] != true || out["result"] != "TextView" || strings.Join(b.list(), ",") != "click,scroll,find" {
		t.Fatalf("result=%v, calls=%v", out, b.list())
	}
}

// Some clients expose tool descriptions and errors but no MCP resources.
func TestInputCorrectionsWithoutResources(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	ctx := withCaller(context.Background(), fullCaller)
	for _, tc := range []struct {
		name string
		args map[string]any
		want string
	}{
		{"run", map[string]any{"code": "return 1", "timeout_ms": nil}, "timeout_ms does not accept null. Omit it to run without a deadline."},
		{"run", map[string]any{"name": "sync", "timeout_ms": nil}, "timeout_ms does not accept null. Omit it to run without a deadline."},
		{"run", map[string]any{"code": "return 1", "args": nil}, "Omit args for an empty object."},
		{"wait", map[string]any{"text": "Ready", "timeout_ms": nil}, "timeout_ms must be an integer. If unused, omit this key"},
		{"click", map[string]any{"target": map[string]any{"text": "Next", "index": nil}}, "target.index must be an integer. If unused, omit this key"},
		{"run", map[string]any{"code": nil}, "code must be a string. If unused"},
		{"run", map[string]any{"code": "return 1", "timeout_ms": 0}, "integer range 1 to"},
		{"status", map[string]any{"extra": true}, "Unknown argument"},
	} {
		msg, failed := callAction(t, app, ctx, tc.name, tc.args)
		reply := decode(t, msg)
		hint, _ := reply["hint"].(string)
		if !failed || reply["error_code"] != "invalid_args" || !strings.Contains(msg, tc.want) ||
			strings.Contains(hint, "null") || strings.Contains(hint, "migration") ||
			strings.Contains(msg, "without a deadline") != strings.Contains(tc.want, "without a deadline") ||
			strings.Contains(msg, "If unused") != strings.Contains(tc.want, "If unused") {
			t.Errorf("%s %v: %s", tc.name, tc.args, msg)
		}
	}
	if len(bridge.list()) != 0 {
		t.Fatal("invalid call reached the phone")
	}
	msg, failed := callTool(t, app, ctx, "status", map[string]any{})
	if failed || strings.Contains(msg, "migration") || strings.Contains(msg, "Omit unused") {
		t.Fatalf("unexpected status response: %s", msg)
	}
}
