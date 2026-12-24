package main

import "math"

// Give clients the phone-side steps while they can still reach the server.
// Some clients expose only tool descriptions, including read-only clients.
const connectionHelp = "If reconnection keeps failing, ask the user to open Settings → Network → Connection diagnostics in DroidPod before restarting. " +
	"Suggest “Check Public Funnel” if available. They can review the report, tap “Copy diagnostics” and paste what they choose."

// mcpInstructions is sent once at initialize; keep it within 150 words.
const mcpInstructions = "DroidPod drives a real Android phone. " +
	"Inputs return `outcome`: `sent` (once), `not_sent` (requested input unsent, focus may change, check `error_code`/`hint` on failure) or `unknown` (check screen or `phone_status.last_actions`, never blindly resend). " +
	"Trees list `[node_id] Class \"text\" #res_id flags [l,t,r,b]`; inputs already return the settled tree (`return_tree:false` skips it; `settle:\"fast\"|\"none\"` speeds up rapid steps). " +
	"`node_id` is valid only for the latest tree (`stale_node` otherwise). " +
	"Selectors use `{text,desc,hint,text_regex,res_id,class,editable,clickable,within,index}` (nested under `target` in `phone_type`, optional `target` alias in `phone_click`); unknown/conflicting args fail with `invalid_args`. " +
	"Prefer `phone_wait` over polling, `phone_read_list` for lists, `phone_reply_notification` with a unique `operation_id`, and `phone_script`/`phone_run_script` for multi-step flows (on `approval_url`, share link and retry with `approval_id`). " +
	"Finish with `phone_release`. " + connectionHelp

type toolSpec struct {
	action   string
	mutating bool
	screen   screenUse
	// Local tools run in tsfunnel. Script steps check their own scopes.
	// An invitation requires control scope but sends no input.
	local bool
}

var toolActions = map[string]toolSpec{
	"phone_request_control":     {"", true, screenNone, true},
	"phone_status":              {"status", false, screenNone, false},
	"phone_get_tree":            {"get_tree", false, screenRead, false},
	"phone_screenshot":          {"screenshot", false, screenRead, false},
	"phone_wait":                {"wait", false, screenRead, false},
	"phone_list_apps":           {"list_apps", false, screenNone, false},
	"phone_notifications":       {"get_notifications", false, screenNone, false},
	"phone_click":               {"click", true, screenControl, false},
	"phone_clipboard":           {"clipboard", true, screenControl, false},
	"phone_files":               {"files", true, screenNone, false},
	"phone_type":                {"type", true, screenControl, false},
	"phone_scroll":              {"scroll", true, screenControl, false},
	"phone_drag":                {"drag", true, screenControl, false},
	"phone_pinch":               {"pinch", true, screenControl, false},
	"phone_key":                 {"key", true, screenControl, false},
	"phone_global_action":       {"global_action", true, screenControl, false},
	"phone_open_app":            {"open_app", true, screenControl, false},
	"phone_open_url":            {"open_url", true, screenControl, false},
	"phone_release":             {"release", false, screenNone, false},
	"phone_notification_action": {"notification_action", true, screenControl, false},
	"phone_reply_notification":  {"reply_notification", true, screenNone, false},
	"phone_read_list":           {"read_list", true, screenControl, false},
	// Touches no screen itself, but ends with a restart: whoever is using the
	// phone holds the lease and keeps others from pulling it away.
	"phone_update":     {"update", true, screenControl, false},
	"phone_script":     {"", false, screenControl, true},
	"phone_run_script": {"", false, screenControl, true},
	"phone_scripts":    {"", false, screenNone, true},
}

// readOnlyTools is the tool list for a token without the control scope.
func readOnlyTools() []map[string]any {
	var out []map[string]any
	for _, tool := range mcpTools {
		name, _ := tool["name"].(string)
		if spec, ok := toolActions[name]; ok && !spec.mutating {
			out = append(out, tool)
		}
	}
	return out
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
var scriptCodeProp = map[string]any{"type": "string", "minLength": 1, "pattern": codePattern, "maxLength": maxScriptCodeBytes, "description": "Non-blank JS body (<= 32 KiB UTF-8)."}
var fileIDProp = map[string]any{"type": "string", "pattern": fileIDPattern, "description": "A file_id from the phone."}

func inputTargetProp() map[string]any {
	p := selectorProp("Input field text or selector.", true)
	p["properties"].(map[string]any)["editable"] = map[string]any{"type": "boolean", "const": true}
	return p
}

var mcpTools = []map[string]any{
	{
		"name":        "phone_request_control",
		"description": "Ask the owner to take control for a manual step. The URL alone grants no access. " + takeInvitation,
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_status",
		"description": "During Take Control, only owner_control is reported. Otherwise phone & service state (screen/lock/IME/foreground/windows/issues/guard/lease/scripts/last_actions). Check last_actions after `unknown` before retrying. " + connectionHelp,
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_get_tree",
		"description": "Current screen tree (passwords hidden; JSON returns nodes[].node_id with boolean enabled and checked when checkable, folding row labels). Rarely needed right after an input tool.",
		"inputSchema": schema(nil, map[string]any{
			"format":           withDefault(enumProp("", "compact", "json"), "compact"),
			"only_interactive": withDefault(prop("boolean", ""), true),
			"max_nodes":        bounded(10, 300, 120, ""),
			"settle":           settleProp,
		}),
	},
	{
		"name":        "phone_screenshot",
		"description": "Visual fallback JPEG (canvas/WebView). Optional grid, centered zoom (center_x/center_y/zoom), or crop (not both). Reuse screenshot_id with coord_space:\"screenshot\" (invalidated on size/orientation/app/window change). Each capture also returns a short-lived file_id for phone_files.",
		"inputSchema": schema(nil, map[string]any{
			"max_width":     bounded(240, 1080, 720, ""),
			"quality":       bounded(30, 95, 75, ""),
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
		}),
	},
	{
		"name":        "phone_click",
		"description": "Click once by one mode only: node_id (preferred), top-level selector, target selector alias (same shape as phone_type.target; do not mix with top-level selector keys), or x/y. Multiple matches without index return ambiguous_selector with candidates[].node_id.",
		"inputSchema": schema(nil, map[string]any{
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
			"long_click":        withDefault(prop("boolean", "Do not combine with double_click."), false),
			"double_click":      withDefault(prop("boolean", "Do not combine with long_click."), false),
			"return_screenshot": returnScreenshotProp,
			"return_tree":       returnTreeProp,
			"settle":            settleProp,
		}),
	},
	{
		"name":        "phone_clipboard",
		"description": "Read or replace the phone's clipboard text only when requested. Read briefly takes focus on Android 10+ and refuses sensitive clips. Write overwrites the clipboard and may remain in keyboard history. It does not paste.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action": enumProp("", "read", "write"),
			"text":   prop("string", "Required for write only."),
		}),
	},
	{
		"name":        "phone_files",
		"description": "Transfer files between the agent and the phone (needs phone:control, no screen lease). Actions: \"copy\" saves a client-bound file_id (from phone_screenshot, return_screenshot, or POST /files) to \"gallery\" (Pictures/DroidPod, JPEG/PNG/WebP) or \"downloads\" (Download/DroidPod, images/PDF/TXT/CSV); \"write\" saves an inline Base64 file (<= 700 KiB) with unique operation_id for idempotent retries (never overwrites; upload larger files up to 8 MiB via POST /files then copy); \"list\" lists owner-confirmed Android Share Inbox files (location:\"inbox\") or this client's active handles (location:\"handles\"); \"get\" fetches an inbox file or caller handle (inline Base64 <= 700 KiB, or encoding:\"metadata\" + GET /files/{id} for larger files).",
		"inputSchema": schema([]string{"action"}, map[string]any{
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
		}),
	},
	{
		"name":        "phone_type",
		"description": "Type Unicode text into focused field, node_id, or target selector (put selector keys inside target, never top-level). Replaces unless append:true. Check value_matches; never resend if submit_sent:true; on no_ime_action click Send.",
		"inputSchema": schema(nil, map[string]any{
			"text":         prop("string", "Empty replaces with empty text. Omit only for submit:true."),
			"node_id":      nodeProp,
			"target":       inputTargetProp(),
			"append":       withDefault(prop("boolean", ""), false),
			"ime_fallback": withDefault(prop("boolean", "Android 13+ direct IME fallback for non-password text only. Inactive with node_id, target or visible editable fields."), false),
			"submit":       withDefault(prop("boolean", "Trigger IME action."), false),
			"return_tree":  returnTreeProp,
			"settle":       settleProp,
		}),
	},
	{
		"name":        "phone_scroll",
		"description": "Scroll by direction (optionally node_id or until_text -> found/match.node_id) OR swipe by x1,y1,x2,y2 — do not mix modes.",
		"inputSchema": schema(nil, map[string]any{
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
	},
	{
		"name":        "phone_drag",
		"description": "Drag from one start (from_node_id, from selector, or x1/y1) to one end (to_node_id, to selector, or x2/y2). Default hold_ms:500 for long-press drags; hold_ms:0 for sliders/canvases.",
		"inputSchema": schema(nil, map[string]any{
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
	},
	{
		"name":        "phone_pinch",
		"description": "Two-finger pinch zoom (>1 zooms in, <1 zooms out; cannot be 1.0). Centers on node_id, center_x/center_y, or usable screen center.",
		"inputSchema": schema([]string{"scale"}, map[string]any{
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
	},
	{
		"name":        "phone_key",
		"description": "Android 9–10 supports only backspace. Android 11–12 adds one enter if the field offers ACTION_IME_ENTER. Android 13+ supports all listed keys. Editor keys need an active non-password editor. dpad_* navigates editor or app focus. Guards apply. On Android 9–12, backspace reports deleted code points in sent_count (0 for no deletion). caret_restored:false means deletion succeeded but cursor restoration failed. Text without a usable cursor returns unknown_selection.",
		"inputSchema": schema([]string{"key"}, map[string]any{
			"key":         enumProp("", "enter", "backspace", "delete", "tab", "escape", "move_home", "move_end", "page_up", "page_down", "select_all", "dpad_up", "dpad_down", "dpad_left", "dpad_right", "dpad_center"),
			"repeat":      bounded(1, 20, 1, "select_all cannot repeat."),
			"return_tree": returnTreeProp,
			"settle":      settleProp,
		}),
	},
	{
		"name":        "phone_wait",
		"description": "Wait up to timeout_ms until all conditions hold (text, text_gone, package, or selector keys). When editable is omitted, plain text ignores input fields unless hint/res_id/class is given; editable:true matches fields and editable:false excludes them. text_gone is always a separate whole-screen non-input check. Timeout returns matched:false.",
		"inputSchema": schema(nil, map[string]any{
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
	},
	{
		"name":        "phone_global_action",
		"description": "System action (back, home, recents, notifications, quick_settings, dismiss_notifications, wake, lock). wake also opens a lock screen that needs no PIN; if credential_required, the user must unlock. lock turns the screen off and locks, and you may be unable to undo it: only when the user asks.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action":      enumProp("", "back", "home", "recents", "notifications", "quick_settings", "dismiss_notifications", "wake", "lock"),
			"return_tree": returnTreeProp,
			"settle":      settleProp,
		}),
	},
	{
		"name":        "phone_list_apps",
		"description": "List launchable apps (name, package), optionally filtered by query.",
		"inputSchema": schema(nil, map[string]any{
			"query": prop("string", ""),
		}),
	},
	{
		"name":        "phone_open_app",
		"description": "Launch by package or display name. With Accessibility, launched reports whether the app reached the foreground before settling. Check the returned tree for the final screen. Refuses device_locked, ambiguous_app, blocked_app.",
		"inputSchema": schema([]string{"app"}, map[string]any{
			"app":         nonblank(""),
			"timeout_ms":  bounded(0, 10000, 8000, "Foreground wait in ms. Zero checks immediately."),
			"return_tree": returnTreeProp,
			"settle":      settleProp,
		}),
	},
	{
		"name":        "phone_open_url",
		"description": "Open an HTTP(S) URL. For redirects, pass the final app as wait_package. With Accessibility, this adds launched, checked after any settling. Without wait_package, launched is omitted and the returned tree may show the browser. App schemes need allow_deep_link:true; intent:/file:/content: and DroidPod's own host are refused.",
		"inputSchema": schema([]string{"url"}, map[string]any{
			"url":             nonblank(""),
			"allow_deep_link": withDefault(prop("boolean", ""), false),
			"wait_package":    nonblank("Package of the app the link should end in."),
			"timeout_ms":      integer(0, 10000, "Requires wait_package. Defaults to 8000 ms. Zero checks immediately."),
			"return_tree":     returnTreeProp,
			"settle":          settleProp,
		}),
	},
	{
		"name":        "phone_release",
		"description": "Give up the phone screen when the task is done, so another connected client can use it at once instead of after 30 s without a call. Not needed between steps.",
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_notifications",
		"description": "Recent notifications (works screen-off; omits Sensitive App Guard apps). Replyable items carry reply_key. Active items can offer actions[] with title, index and a single-use action_key for phone_notification_action.",
		"inputSchema": schema(nil, map[string]any{
			"package_filter": prop("string", ""),
			"limit":          bounded(1, 100, 30, ""),
			"only_replyable": withDefault(prop("boolean", ""), false),
		}),
	},
	{
		"name":        "phone_notification_action",
		"description": "Send one authorized notification button without opening the shade. May open an app. Requires phone:control, the screen lease, accessibility and an unlocked, lit screen. sent means dispatched, not app success. On stale keys re-read and verify. On unknown check last_actions and app state before any new action.",
		"inputSchema": schema([]string{"action_key"}, map[string]any{
			"action_key": nonblank("Copy the chosen button's single-use action_key from this client's phone_notifications. Repeat the same key only to check an earlier attempt."),
		}),
	},
	{
		"name":        "phone_reply_notification",
		"description": "Inline reply via reply_key without opening the app. Pass a unique operation_id for idempotent retries (reusing for another message -> operation_id_conflict). Refuses notification_changed, notification_gone, duplicate_suspected.",
		"inputSchema": schema([]string{"reply_key", "message"}, map[string]any{
			"reply_key":       nonblank(""),
			"message":         nonempty(""),
			"operation_id":    nonblank("Idempotency key."),
			"allow_duplicate": withDefault(prop("boolean", ""), false),
		}),
	},
	{
		"name":        "phone_read_list",
		"description": "Scroll and merge a list in one call -> items[], count, scrolls, reached_end, stopped_by, truncated. Stops on app_changed, guards, limits, or stop conditions.",
		"inputSchema": schema(nil, map[string]any{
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
	},
	{
		"name":        "phone_update",
		"description": "Update DroidPod to its latest official release between tasks only. Returns sent with from/to when the download starts, or up_to_date. Android asks on the phone if state is waiting_for_confirmation. Expect about a minute offline during restart. Retry phone_status to check update.current or update.error_code. " + connectionHelp,
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_script",
		"description": "Run sync JS (ES5.1+, no async) in one call; `return` sets result. Globals: status, read (unwrapped JSON nodes[].node_id), find, readField, click, type (selector in target), scroll, drag, pinch, key, wait (return_tree:false; throws wait_timeout), globalAction, openApp, openUrl, apps, notifications, notificationAction, replyNotification, readList, sleep, log/console.log, output, args. Pass settle:\"fast\"|\"none\" for faster steps. Non-fatal errors throw catchable Error; timeout, pause, unknown outcome, owner stop, and guards abort immediately. `outcome` tracks inputs only (not_sent on read-only success). On approval_url, share link and retry with approval_id. Use plain JS options. Stop if a target value is undefined.",
		"inputSchema": schema([]string{"code"}, map[string]any{
			"code":        scriptCodeProp,
			"args":        scriptArgsProp,
			"timeout_ms":  scriptTimeoutProp,
			"approval_id": nonblank(""),
		}),
	},
	{
		"name":        "phone_run_script",
		"description": "Run saved script by name (same API/result as phone_script). On invalid_args, check earlier steps before retrying. Unapproved/disabled scripts return approval_url; retry with approval_id.",
		"inputSchema": schema([]string{"name"}, map[string]any{
			"name":        scriptNameProp,
			"args":        scriptArgsProp,
			"timeout_ms":  scriptTimeoutProp,
			"approval_id": nonblank(""),
		}),
	},
	{
		"name":        "phone_scripts",
		"description": "Manage saved scripts (list, get, save, delete). save/delete need phone:control and owner approval unless policy is full. Name: ^[a-z0-9][a-z0-9_-]{0,63}$.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action":      enumProp("", "list", "get", "save", "delete"),
			"name":        scriptNameProp,
			"description": map[string]any{"type": "string", "maxLength": maxScriptDescRunes, "description": "Omitted or blank uses the leading // comment."},
			"code":        scriptCodeProp,
			"approval_id": nonblank(""),
		}),
	},
}
