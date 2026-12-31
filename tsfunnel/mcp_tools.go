package main

import "math"

// Give clients the phone-side steps while they can still reach the server.
// Some clients expose only tool descriptions.
const connectionHelp = "If reconnection keeps failing, ask the user to open Settings → Network → Connection diagnostics in DroidPod before restarting. " +
	"Suggest “Check Public Funnel” if available. They can review the report, tap “Copy diagnostics” and paste what they choose."

// mcpInstructions is sent once at initialize; keep it within 150 words.
const mcpInstructions = "Use status for device availability and owner control. Use help for the checked TypeScript API. Group known steps in run and return only what you need. Use phone.wait or page.wait for conditions. Keep browser task_id and page labels between runs. Inputs report `sent`, `not_sent` (focus may change) or `unknown`. Never replay a run blindly. Inspect fresh state after uncertainty, stale_node or owner return. Share request_control links privately with the owner. Release finished work. " + connectionHelp

type toolSpec struct {
	action   string
	mutating bool
	screen   screenUse
	local    bool
}

var toolActions = map[string]toolSpec{
	"run": {"", false, screenNone, true}, "help": {"", false, screenNone, true},
	"screenshot": {"screenshot", false, screenRead, false}, "status": {"status", false, screenNone, false},
	"scripts": {"", false, screenNone, true}, "request_control": {"", true, screenNone, true},
	"release": {"release", false, screenNone, false}, "files": {"files", true, screenNone, false},
	"update": {"update", true, screenControl, false},
}

func schema(required []string, props map[string]any) map[string]any {
	s := map[string]any{"type": "object", "properties": props, "additionalProperties": false}
	if len(required) > 0 {
		s["required"] = required
	}
	return s
}

func prop(typ, desc string) map[string]any {
	p := map[string]any{"type": typ}
	if desc != "" {
		p["description"] = desc
	}
	return p
}

func enumProp(desc string, values ...string) map[string]any {
	p := prop("string", desc)
	p["enum"] = values
	return p
}

func withDefault(p map[string]any, v any) map[string]any {
	p["default"] = v
	return p
}

func integer(min, max int64, desc string) map[string]any {
	p := prop("integer", desc)
	p["minimum"], p["maximum"] = min, max
	return p
}

func bounded(min, max, def int64, desc string) map[string]any {
	return withDefault(integer(min, max, desc), def)
}

func nonempty(desc string) map[string]any {
	p := prop("string", desc)
	p["minLength"] = 1
	return p
}

func nonblank(desc string) map[string]any {
	p := nonempty(desc)
	p["pattern"] = visiblePattern
	return p
}

func resourceIDProp() map[string]any {
	p := nonempty("Resource id. One leading # is stripped.")
	p["pattern"] = resourcePattern
	return p
}

func regexProp() map[string]any {
	p := nonempty("Android regular expression, up to 500 UTF-16 units. Complexity limits apply.")
	p["maxLength"] = 500
	return p
}

var screenshotIDProp = nonblank("JPEG id (requires coord_space:\"screenshot\").")
var returnTreeProp = withDefault(prop("boolean", ""), true)
var settleProp = enumProp("Default normal when returning a tree. Explicit settle also waits without a tree.", "normal", "fast", "none")
var returnScreenshotProp = withDefault(prop("boolean", "Attach full-screen JPEG after sent action (Android 11+). Never repeat action on screenshot_error."), false)
var coordSpaceProp = enumProp("With coordinates only. Defaults to screen.", "screen", "screenshot")
var nodeProp = integer(1, math.MaxInt32, "ID from the current tree.")
var coordProp = integer(0, math.MaxInt32, "Pixel inside the selected viewport.")
var indexProp = integer(0, math.MaxInt32, "0-based reading order.")

func selectorFields() map[string]any {
	return map[string]any{
		"text":       nonblank(""),
		"desc":       nonblank(""),
		"hint":       nonblank(""),
		"text_regex": regexProp(),
		"res_id":     resourceIDProp(),
		"class":      nonblank(""),
		"editable":   prop("boolean", "Editable state."),
		"clickable":  prop("boolean", "Node or clickable ancestor."),
	}
}

// A target can be qualified by a container and index. Containers and
// group headers themselves take only the eight matching fields.
func selectorProp(desc string, target bool) map[string]any {
	props := selectorFields()
	if target {
		props["within"] = selectorProp("Container text, #res_id or selector.", false)
		props["index"] = indexProp
	}
	p := schema(nil, props)
	p["type"] = []string{"string", "object"}
	p["description"] = desc
	p["pattern"] = visiblePattern
	if !target {
		p["pattern"] = resourcePattern
	}
	// required applies only to objects, so text shorthand remains valid.
	p["anyOf"] = selectorCondition.schema["anyOf"]
	return p
}

var withinProp = selectorProp("Container text, #res_id or selector.", false)
var scriptArgsProp = map[string]any{
	"type": "object", "additionalProperties": true, "default": map[string]any{},
	"description": "Frozen global `args`. Arbitrary JSON values, including null.",
}
var scriptTimeoutProp = integer(1, maxScriptTimeoutMS, "Positive milliseconds for the whole run. Omit timeout_ms for no deadline.")
var scriptNameProp = map[string]any{"type": "string", "pattern": scriptNamePattern.String()}
var scriptCodeProp = map[string]any{"type": "string", "minLength": 1, "pattern": codePattern, "maxLength": maxScriptCodeBytes, "description": "Non-blank TypeScript body (<= 32 KiB UTF-8)."}
var fileIDProp = map[string]any{"type": "string", "pattern": fileIDPattern, "description": "A file_id from the phone."}

func inputTargetProp() map[string]any {
	p := selectorProp("Input field text or selector.", true)
	p["properties"].(map[string]any)["editable"] = map[string]any{"type": "boolean", "const": true}
	return p
}

// These are private Android RPC options, also used to generate method types.
var phoneSchemas = map[string]map[string]any{
	"get_tree": schema(nil, map[string]any{
		"format":           withDefault(enumProp("", "compact", "json"), "compact"),
		"only_interactive": withDefault(prop("boolean", ""), true),
		"max_nodes":        bounded(10, 300, 120, ""),
		"settle":           settleProp,
	}),
	"click": schema(nil, map[string]any{
		"node_id":           nodeProp,
		"target":            selectorProp("Text or selector. Do not mix with top-level selector keys.", true),
		"text":              nonblank(""),
		"desc":              nonblank(""),
		"hint":              nonblank(""),
		"text_regex":        regexProp(),
		"res_id":            resourceIDProp(),
		"class":             nonblank(""),
		"editable":          prop("boolean", "Editable state."),
		"clickable":         prop("boolean", "Node or clickable ancestor."),
		"within":            withinProp,
		"index":             indexProp,
		"x":                 coordProp,
		"y":                 coordProp,
		"coord_space":       coordSpaceProp,
		"screenshot_id":     screenshotIDProp,
		"raw":               withDefault(prop("boolean", "Single x/y tap only. Skip the covering window check. The tap may reach another app."), false),
		"long_click":        withDefault(prop("boolean", "Do not combine with double_click."), false),
		"double_click":      withDefault(prop("boolean", "Do not combine with long_click."), false),
		"return_screenshot": returnScreenshotProp,
		"return_tree":       returnTreeProp,
		"settle":            settleProp,
	}),
	"clipboard": schema([]string{"action"}, map[string]any{
		"action": enumProp("", "read", "write"),
		"text":   prop("string", "Required for write only."),
	}),
	"type": schema(nil, map[string]any{
		"text":         prop("string", "Empty replaces with empty text. Omit only for submit:true."),
		"node_id":      nodeProp,
		"target":       inputTargetProp(),
		"append":       withDefault(prop("boolean", ""), false),
		"ime_fallback": withDefault(prop("boolean", "Android 13+ direct IME fallback for non-password text only. Inactive with node_id, target or visible editable fields."), false),
		"submit":       withDefault(prop("boolean", "Trigger IME action."), false),
		"return_tree":  returnTreeProp,
		"settle":       settleProp,
	}),
	"scroll": schema(nil, map[string]any{
		"direction":     enumProp("Directional scroll only. Defaults to down.", "down", "up", "left", "right"),
		"node_id":       nodeProp,
		"until_text":    nonblank("Scroll until visible (ignores input fields)."),
		"exact":         prop("boolean", "Requires until_text. Defaults to false."),
		"max_scrolls":   integer(1, 25, "With until_text only. Defaults to 8."),
		"x1":            coordProp,
		"y1":            coordProp,
		"x2":            coordProp,
		"y2":            coordProp,
		"duration_ms":   integer(50, 3000, "Coordinate swipe only. Defaults to 300 ms."),
		"coord_space":   coordSpaceProp,
		"screenshot_id": screenshotIDProp,
		"return_tree":   returnTreeProp,
		"settle":        settleProp,
	}),
	"drag": schema(nil, map[string]any{
		"from_node_id":      nodeProp,
		"from":              selectorProp("Start text or selector.", true),
		"x1":                coordProp,
		"y1":                coordProp,
		"to_node_id":        nodeProp,
		"to":                selectorProp("End text or selector.", true),
		"x2":                coordProp,
		"y2":                coordProp,
		"coord_space":       coordSpaceProp,
		"screenshot_id":     screenshotIDProp,
		"hold_ms":           bounded(0, 3000, 500, ""),
		"duration_ms":       bounded(50, 5000, 500, ""),
		"return_screenshot": returnScreenshotProp,
		"return_tree":       returnTreeProp,
		"settle":            settleProp,
	}),
	"pinch": schema([]string{"scale"}, map[string]any{
		"scale":             map[string]any{"type": "number", "minimum": 0.1, "maximum": 10, "not": map[string]any{"const": 1}, "description": ">1 zoom in, <1 zoom out (!= 1.0)."},
		"node_id":           nodeProp,
		"center_x":          coordProp,
		"center_y":          coordProp,
		"coord_space":       coordSpaceProp,
		"screenshot_id":     screenshotIDProp,
		"duration_ms":       bounded(100, 2000, 400, ""),
		"return_screenshot": returnScreenshotProp,
		"return_tree":       returnTreeProp,
		"settle":            settleProp,
	}),
	"key": schema([]string{"key"}, map[string]any{
		"key":         enumProp("", "enter", "backspace", "delete", "tab", "escape", "move_home", "move_end", "page_up", "page_down", "select_all", "paste", "dpad_up", "dpad_down", "dpad_left", "dpad_right", "dpad_center"),
		"repeat":      bounded(1, 20, 1, "select_all and paste cannot repeat."),
		"return_tree": returnTreeProp,
		"settle":      settleProp,
	}),
	"wait": schema(nil, map[string]any{
		"text":        nonblank(""),
		"text_gone":   nonblank(""),
		"exact":       withDefault(prop("boolean", ""), false),
		"package":     nonblank(""),
		"desc":        nonblank(""),
		"hint":        nonblank(""),
		"text_regex":  regexProp(),
		"res_id":      resourceIDProp(),
		"class":       nonblank(""),
		"editable":    prop("boolean", "Editable state (omit keeps default rule)."),
		"clickable":   prop("boolean", "Node or clickable ancestor."),
		"within":      withinProp,
		"timeout_ms":  bounded(0, 10000, 5000, "Zero checks once."),
		"return_tree": returnTreeProp,
		"settle":      settleProp,
	}),
	"global_action": schema([]string{"action"}, map[string]any{
		"action":      enumProp("", "back", "home", "recents", "notifications", "quick_settings", "dismiss_notifications", "wake", "lock"),
		"return_tree": returnTreeProp,
		"settle":      settleProp,
	}),
	"list_apps": schema(nil, map[string]any{
		"query": prop("string", ""),
	}),
	"open_app": schema([]string{"app"}, map[string]any{
		"app":         nonblank(""),
		"timeout_ms":  bounded(0, 10000, 8000, "Foreground wait in ms. Zero checks immediately."),
		"return_tree": returnTreeProp,
		"settle":      settleProp,
	}),
	"open_url": schema([]string{"url"}, map[string]any{
		"url":             nonblank(""),
		"allow_deep_link": withDefault(prop("boolean", ""), false),
		"wait_package":    nonblank("Package of the app the link should end in."),
		"timeout_ms":      integer(0, 10000, "Requires wait_package. Defaults to 8000 ms. Zero checks immediately."),
		"return_tree":     returnTreeProp,
		"settle":          settleProp,
	}),
	"get_notifications": schema(nil, map[string]any{
		"package_filter": prop("string", ""),
		"limit":          bounded(1, 100, 30, ""),
		"only_replyable": withDefault(prop("boolean", ""), false),
	}),
	"notification_action": schema([]string{"action_key"}, map[string]any{
		"action_key": nonblank("Single-use key from this client's phone.notifications(). Reuse only to check an earlier attempt."),
	}),
	"reply_notification": schema([]string{"reply_key", "message"}, map[string]any{
		"reply_key":       nonblank(""),
		"message":         nonempty(""),
		"operation_id":    nonblank("Idempotency key."),
		"allow_duplicate": withDefault(prop("boolean", ""), false),
	}),
	"read_list": schema(nil, map[string]any{
		"direction":      withDefault(enumProp("", "down", "up"), "down"),
		"max_scrolls":    bounded(0, 30, 10, "Zero reads the visible page."),
		"max_items":      bounded(1, 500, 100, ""),
		"within":         withinProp,
		"item_res_id":    resourceIDProp(),
		"stop_on_text":   nonblank(""),
		"exact":          prop("boolean", "Requires stop_on_text. Defaults to false."),
		"stop_regex":     regexProp(),
		"group_selector": selectorProp("Section header text, #res_id or selector.", false),
		"return_tree":    withDefault(prop("boolean", ""), false),
		"settle":         settleProp,
	}),
}

var targetProp = enumProp("", "phone", "browser")
var runTargetProp = enumProp("", "phone", "browser", "both")
var taskProp = map[string]any{"type": "string", "pattern": fileIDPattern}

const pagePattern = "^p[1-9][0-9]{0,9}$"

var pageProp = map[string]any{"type": "string", "pattern": pagePattern}

func tool(name, description string, input map[string]any) map[string]any {
	return map[string]any{"name": name, "description": description, "inputSchema": input}
}

var mcpTools = []map[string]any{
	tool("run", "Checked synchronous TypeScript body with target, or saved name (optional target must match). Use return. Continue browser work with task_id. Never repeat sent or uncertain steps.", schema(nil, map[string]any{
		"code": scriptCodeProp, "name": scriptNameProp, "target": runTargetProp, "task_id": taskProp, "args": scriptArgsProp, "timeout_ms": scriptTimeoutProp,
	})),
	tool("help", "List namespaces and workflow guides or inspect a topic such as phone.click, page.wait or guide:browser. No lease.", schema(nil, map[string]any{"topic": nonblank("")})),
	tool("screenshot", "One image. For browser supply task_id and page. Grid, zoom, crop and image coordinates are phone only.", schema([]string{"target"}, map[string]any{"target": targetProp, "task_id": taskProp, "page": pageProp,
		"max_width":     integer(240, 1080, "Phone default 720."),
		"quality":       integer(30, 95, "Phone default 75."),
		"grid":          prop("boolean", "Default true with grid_step, false otherwise."),
		"grid_step":     integer(10, 200, "Image pixels. Implies grid:true."),
		"center_x":      coordProp,
		"center_y":      coordProp,
		"zoom":          map[string]any{"type": "number", "minimum": 1, "maximum": 16},
		"coord_space":   coordSpaceProp,
		"screenshot_id": screenshotIDProp,
		"crop": map[string]any{
			"type":                 "object",
			"additionalProperties": false,
			"allOf":                []map[string]any{screenshotIDCondition.schema},
			"required":             []string{"x", "y", "width", "height"},
			"properties": map[string]any{
				"x":             coordProp,
				"y":             coordProp,
				"width":         integer(1, math.MaxInt32, ""),
				"height":        integer(1, math.MaxInt32, ""),
				"coord_space":   coordSpaceProp,
				"screenshot_id": screenshotIDProp,
			},
		},
	})),
	tool("status", "Check API version, device availability and owner return before resuming.", schema(nil, map[string]any{})),
	tool("scripts", "Manage named TypeScript. Save with target and optional args_schema (field name to {type, optional?, properties?, items?}, empty if omitted). Saves are typechecked. Changes apply immediately to all paired clients.", schema([]string{"action"}, map[string]any{
		"target": runTargetProp, "args_schema": contractSchema(),
		"action":      enumProp("", "list", "get", "save", "delete"),
		"name":        scriptNameProp,
		"description": map[string]any{"type": "string", "maxLength": maxScriptDescRunes, "description": "Omitted or blank uses the leading // comment."},
		"code":        scriptCodeProp,
	})),
	tool("request_control", "Invite the owner for a manual step. "+takeInvitation, schema([]string{"target"}, map[string]any{"target": targetProp, "task_id": taskProp, "page": pageProp})),
	tool("release", "Give up your phone lease or finish a browser task by task_id. Cancels your unclaimed invitation. Cannot end owner control.", schema([]string{"target"}, map[string]any{"target": targetProp, "task_id": taskProp})),
	tool("files", "Client-bound Android files. Inline up to 700 KiB, POST/GET /files up to 8 MiB. Reuse operation_id for retries.", schema([]string{"action"}, map[string]any{
		"action":       enumProp("Operation: copy, write, list, or get.", "copy", "write", "list", "get"),
		"source":       fileIDProp,
		"destination":  enumProp("For copy/write: gallery (Pictures/DroidPod, images only) or downloads (Download/DroidPod).", "gallery", "downloads"),
		"filename":     map[string]any{"type": "string", "minLength": 1, "maxLength": maxFilenameLen, "description": "Safe filename without path separators or surrounding whitespace."},
		"mime_type":    enumProp("Required for write: declared file MIME type (must match content).", "image/jpeg", "image/png", "image/webp", "application/pdf", "text/plain", "text/csv"),
		"data_base64":  nonempty("Required for write: Base64 file content (<= 700 KiB raw)."),
		"operation_id": map[string]any{"type": "string", "pattern": visiblePattern, "maxLength": 128, "description": "Idempotency key. Required for write, optional for copy."},
		"sha256":       map[string]any{"type": "string", "pattern": shaPattern},
		"location":     enumProp("For list: inbox (owner-confirmed Share Inbox, default) or handles (this client's active handles).", "inbox", "handles"),
		"query":        prop("string", "Optional for list: filename substring filter."),
		"limit":        integer(1, 50, "For list only. Defaults to 20."),
		"file_id":      fileIDProp,
		"encoding":     enumProp("Optional for get: base64 (default, <= 700 KiB) or metadata (use GET /files/{id} for binary download).", "base64", "metadata"),
	})),
	tool("update", "Start a signed update between tasks. Expect restart and about a minute offline. Check status after reconnecting.", schema(nil, map[string]any{})),
}
