package main

import (
	"slices"
	"strings"
)

// Each cross-field condition supplies both its JSON Schema and the check
// for MCP calls and JS steps. Keep the error specific to the failed rule.
type condition struct {
	schema  map[string]any
	matches func(map[string]any) bool
}

func requires(keys ...string) condition {
	return condition{map[string]any{"required": keys}, func(m map[string]any) bool {
		for _, k := range keys {
			if _, ok := m[k]; !ok {
				return false
			}
		}
		return true
	}}
}

func fieldIs(k string, v any) condition {
	return condition{map[string]any{"required": []string{k}, "properties": map[string]any{k: map[string]any{"const": v}}}, func(m map[string]any) bool { return m[k] == v }}
}

// A restriction on the value of an optional property leaves omission valid.
func ifPresent(k string, value any) condition {
	return condition{map[string]any{"properties": map[string]any{k: map[string]any{"const": value}}}, func(m map[string]any) bool {
		v, present := m[k]
		if !present {
			return true
		}
		if n, ok := asFloat64(value); ok {
			got, ok := asFloat64(v)
			return ok && n == got
		}
		return v == value
	}}
}

func alternatives(keyword string, choices ...condition) condition {
	var list []map[string]any
	for _, c := range choices {
		list = append(list, c.schema)
	}
	return condition{map[string]any{keyword: list}, func(m map[string]any) bool {
		n := 0
		for _, c := range choices {
			if c.matches(m) {
				n++
			}
		}
		return n == 1 || keyword == "anyOf" && n > 0
	}}
}

func anyKey(keys ...string) condition {
	var choices []condition
	for _, k := range keys {
		choices = append(choices, requires(k))
	}
	return alternatives("anyOf", choices...)
}

var selectorCondition = anyKey("text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable")
var screenshotIDCondition = when(requires("screenshot_id"), fieldIs("coord_space", "screenshot"))

func without(keys ...string) condition {
	props := map[string]any{}
	for _, k := range keys {
		props[k] = false
	}
	return condition{map[string]any{"properties": props}, func(m map[string]any) bool {
		for _, k := range keys {
			if _, ok := m[k]; ok {
				return false
			}
		}
		return true
	}}
}

func when(test, consequence condition) condition {
	return condition{map[string]any{"if": test.schema, "then": consequence.schema}, func(m map[string]any) bool {
		return !test.matches(m) || consequence.matches(m)
	}}
}

type argumentRule struct {
	condition
	message func(map[string]any) string
}

func argumentRules(action string, props map[string]any) []argumentRule {
	var rules []argumentRule
	add := func(c condition, msg string) {
		rules = append(rules, argumentRule{c, func(map[string]any) string { return msg }})
	}
	// A different set of keys is meaningful for each operation.
	operation := func(op string, required []string, optional ...string) {
		var unused []string
		for k := range props {
			if k != "action" && !slices.Contains(required, k) && !slices.Contains(optional, k) {
				unused = append(unused, k)
			}
		}
		slices.Sort(unused)
		test := fieldIs("action", op)
		if len(required) > 0 {
			add(when(test, requires(required...)), op+" requires "+strings.Join(required, ", ")+".")
		}
		if len(unused) > 0 {
			rules = append(rules, argumentRule{when(test, without(unused...)), func(m map[string]any) string {
				var supplied []string
				for _, k := range unused {
					if _, ok := m[k]; ok {
						supplied = append(supplied, k)
					}
				}
				return op + " does not take " + strings.Join(supplied, ", ") + "."
			}})
		}
	}
	sel := selectorCondition
	modifiers := anyKey("within", "index")
	coordMods := anyKey("coord_space", "screenshot_id")
	if props["screenshot_id"] != nil {
		add(screenshotIDCondition, `screenshot_id requires coord_space "screenshot".`)
	}
	switch action {
	case "run":
		add(alternatives("oneOf", requires("code"), requires("name")), "Supply exactly one of code or name.")
		add(when(requires("code"), requires("target")), "Inline code requires target.")

		add(when(fieldIs("target", "phone"), without("task_id")), "task_id is for browser work.")
	case "release", "request_control", "screenshot":
		keys := []string{"task_id"}
		if action != "release" {
			keys = append(keys, "page")
		}
		add(when(fieldIs("target", "browser"), requires(keys...)), "Browser requires "+strings.Join(keys, ", ")+".")
		add(when(fieldIs("target", "phone"), without(keys...)), "Phone cannot take "+strings.Join(keys, ", ")+".")
		if action == "screenshot" {
			add(when(fieldIs("target", "browser"), without("max_width", "quality", "grid", "grid_step", "center_x", "center_y", "zoom", "coord_space", "screenshot_id", "crop")), "Browser screenshots do not take phone options.")
		}
	case "scripts":
		operation("list", nil)
		operation("get", []string{"name"})
		operation("save", []string{"name", "code", "target"}, "description", "args_schema")
		operation("delete", []string{"name"})
	case "files":
		operation("copy", []string{"source", "destination"}, "filename", "operation_id")
		operation("write", []string{"filename", "destination", "mime_type", "data_base64", "operation_id"}, "sha256")
		operation("list", nil, "location", "query", "limit")
		operation("get", []string{"file_id"}, "encoding")
	case "clipboard":
		operation("read", nil)
		operation("write", []string{"text"})
	}
	if action == "screenshot" {
		add(when(fieldIs("grid", false), without("grid_step")), "grid_step conflicts with grid:false.")
		add(when(anyKey("center_x", "center_y", "zoom", "coord_space", "screenshot_id"), requires("center_x", "center_y", "zoom")), "Provide center_x, center_y and zoom together. Put crop coordinates inside crop.")
		add(when(requires("crop"), without("zoom")), "Use either crop or zoom.")
	}
	switch action {
	case "click":
		add(when(requires("target"), without("text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index")), "Do not mix target with top-level selector keys.")
		add(when(modifiers, sel), "within and index require a selector key.")
		add(when(anyKey("x", "y"), requires("x", "y")), "Coordinate clicks need both x and y.")
		add(when(coordMods, requires("x", "y")), "Use coord_space and screenshot_id with x and y only.")
		add(alternatives("oneOf", requires("node_id"), requires("target"), sel, requires("x", "y")), "Provide only one target: node_id, a selector, target, or x and y.")
		add(when(fieldIs("raw", true), requires("x", "y")), "Use raw:true only with x and y.")
		add(when(fieldIs("raw", true), ifPresent("long_click", false)), "Cannot combine raw:true with long_click:true.")
		add(when(fieldIs("raw", true), ifPresent("double_click", false)), "Cannot combine raw:true with double_click:true.")
		add(when(fieldIs("long_click", true), ifPresent("double_click", false)), "Cannot combine long_click and double_click.")
	case "type":
		add(when(requires("target"), without("node_id")), "Provide either node_id or target, not both.")
		add(alternatives("anyOf", requires("text"), fieldIs("submit", true)), "text is required unless submit is true.")
		add(when(fieldIs("append", true), requires("text")), "append requires text.")
	case "scroll":
		add(when(anyKey("x1", "x2", "y1", "y2", "coord_space", "screenshot_id", "duration_ms"), requires("x1", "y1", "x2", "y2")), "Coordinate swipes need x1, y1, x2 and y2.")
		add(when(requires("x1"), without("direction", "node_id", "until_text", "exact", "max_scrolls")), "Do not mix swipe coordinates with direction, node_id, until_text, exact or max_scrolls.")
		add(when(anyKey("max_scrolls", "exact"), requires("until_text")), "max_scrolls and exact require until_text.")
	case "drag":
		for _, end := range []struct{ key, x, y string }{{"from", "x1", "y1"}, {"to", "x2", "y2"}} {
			add(when(anyKey(end.x, end.y), requires(end.x, end.y)), "Provide both "+end.x+" and "+end.y+".")
			add(alternatives("oneOf", requires(end.key+"_node_id"), requires(end.key), requires(end.x, end.y)), "Specify exactly one of "+end.key+"_node_id, "+end.key+" or "+end.x+"/"+end.y+".")
		}
		add(when(coordMods, anyKey("x1", "x2")), "coord_space and screenshot_id require coordinates.")
	case "pinch":
		add(when(anyKey("center_x", "center_y", "coord_space", "screenshot_id"), requires("center_x", "center_y")), "Provide center_x and center_y together.")
		add(when(requires("node_id"), without("center_x", "center_y")), "Do not combine node_id and center coordinates.")
	case "key":
		add(when(fieldIs("key", "paste"), ifPresent("repeat", 1)), "paste cannot be repeated.")
		add(when(fieldIs("key", "select_all"), ifPresent("repeat", 1)), "select_all cannot be repeated.")
	case "read_text":
		add(when(modifiers, sel), "within and index require a selector key.")
		add(alternatives("oneOf", requires("node_id"), sel), "Give either node_id or a selector.")
	case "find":
		add(sel, "Give a selector key, such as text or res_id.")
	case "wait":
		add(when(requires("within"), sel), "within needs a selector key.")
		add(alternatives("anyOf", sel, anyKey("text_gone", "package")), "Provide text, text_gone, package or a selector.")
	case "open_url":
		add(when(requires("timeout_ms"), requires("wait_package")), "timeout_ms needs wait_package.")
	case "read_list":
		add(when(requires("exact"), requires("stop_on_text")), "exact requires stop_on_text.")
	}
	return rules
}
