package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"maps"
	"strings"
	"time"
)

const serverVersion = "1.1.0"

func textResult(id any, text string, isError bool) map[string]any {
	result := map[string]any{
		"content": []map[string]any{{"type": "text", "text": text}},
	}
	if isError {
		result["isError"] = true
	}
	return map[string]any{"jsonrpc": "2.0", "id": id, "result": result}
}

// errorResult reports an RPC that failed before the phone produced a result.
func errorResult(id any, mutating bool, err error) map[string]any {
	var pe *phoneError
	if !errors.As(err, &pe) {
		pe = &phoneError{outcomeUnknown, "bridge_error", err.Error()}
	}
	m := map[string]any{"error_code": pe.Code, "error": pe.Msg}
	var epe *extraPhoneError
	if errors.As(err, &epe) {
		for k, v := range epe.Extra {
			m[k] = v
		}
	}
	if mutating {
		m["outcome"] = pe.Outcome
	}
	addHint(m, pe.Code)
	return textResult(id, marshalResult(m), true)
}

func leaseBusyResult(id any, mutating bool, c *leaseConflict) map[string]any {
	m := map[string]any{
		"error_code":     "busy",
		"error":          formatConflictMessage(c),
		"busy_by":        c.OwnerName,
		"retry_after_ms": c.RetryAfterMs,
	}
	if mutating {
		m["outcome"] = outcomeNotSent
	}
	if c.InFlight {
		m["in_flight"] = true
	}
	addHint(m, "busy")
	return textResult(id, marshalResult(m), true)
}

// releaseBudget is how long release waits for the phone to answer.
const releaseBudget = 3 * time.Second

// handleRelease gives up the caller's screen lease before it expires, so
// another client can start at once. The phone has to agree: an input goes on
// there when its client hangs up, and the next client must not meet it. When
// the phone does not answer, the lease ends by itself as before.
func (a *App) handleRelease(ctx context.Context, id any, caller rpcCaller) map[string]any {
	notReleased := func(reason string) map[string]any {
		return textResult(id, marshalResult(map[string]any{"released": false, "reason": reason}), false)
	}
	if a.lease == nil {
		return notReleased(releaseNotHeld)
	}
	finish, reason := a.lease.beginRelease(caller.ClientID, "release")
	if finish == nil {
		return notReleased(reason)
	}
	res, err := a.releaseOnPhone(ctx, caller)
	if err != nil {
		finish(false)
		return errorResult(id, false, err)
	}
	var answer struct {
		Released  bool   `json:"released"`
		ErrorCode string `json:"error_code"`
	}
	_ = json.Unmarshal(res, &answer)
	if finish(answer.Released) {
		return textResult(id, marshalResult(map[string]any{"released": true}), false)
	}
	if !answer.Released && answer.ErrorCode != "busy" {
		text, isError := renderToolResult(res)
		return textResult(id, text, isError)
	}
	return notReleased(releaseInFlight)
}

func (a *App) releaseOnPhone(ctx context.Context, caller rpcCaller) (json.RawMessage, error) {
	ctx, cancel := context.WithTimeout(ctx, releaseBudget)
	defer cancel()
	return a.callPhoneRPCBudget(ctx, "release", nil, caller, 0, releaseBudget.Milliseconds())
}

func injectScreenLease(raw json.RawMessage, snap *leaseSnapshot) json.RawMessage {
	if snap == nil {
		return raw
	}
	return injectField(raw, "screen_lease", snap)
}

// injectField adds one top-level field to a JSON object result.
func injectField(raw json.RawMessage, key string, value any) json.RawMessage {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		return raw
	}
	m[key] = value
	out, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return out
}

// invalidRPC answers a message that is no JSON-RPC 2.0 request or
// notification at all (no method, or an id of the wrong type) with -32600,
// or returns nil for a well-formed one. {} is not a notification.
func invalidRPC(msg map[string]any) map[string]any {
	id, hasID := msg["id"]
	switch id.(type) {
	case nil, string, float64, int, int64, json.Number:
	default:
		return map[string]any{"jsonrpc": "2.0", "id": nil,
			"error": map[string]any{"code": -32600, "message": "Invalid Request: id must be a string or a number"}}
	}
	if v, hasVer := msg["jsonrpc"]; hasVer {
		if ver, ok := v.(string); !ok || ver != "2.0" {
			if !hasID {
				id = nil
			}
			return map[string]any{"jsonrpc": "2.0", "id": id,
				"error": map[string]any{"code": -32600, "message": "Invalid Request: jsonrpc must be \"2.0\""}}
		}
	}
	method, _ := msg["method"].(string)
	if method == "" {
		if !hasID {
			id = nil
		}
		return map[string]any{"jsonrpc": "2.0", "id": id,
			"error": map[string]any{"code": -32600, "message": "Invalid Request: method must be a non-empty string"}}
	}
	return nil
}

// isNotification reports a JSON-RPC 2.0 notification (§4.1): a well-formed
// message with a method and no "id" member. An MCP "notifications/..."
// message sent with "id": null counts as one too, since an answer with
// "id": null breaks strict MCP clients. The server never answers one; the
// HTTP layer replies 202 with no body.
func isNotification(msg map[string]any) bool {
	if invalidRPC(msg) != nil {
		return false
	}
	id, hasID := msg["id"]
	if !hasID {
		return true
	}
	method, _ := msg["method"].(string)
	return id == nil && strings.HasPrefix(method, "notifications/")
}

func (a *App) handleRPC(ctx context.Context, msg map[string]any) (answer map[string]any) {
	if resp := invalidRPC(msg); resp != nil {
		return resp
	}
	// A notification gets no answer, whatever its method. Nothing is run
	// for it either, so a tools/call sent without an id never reaches the
	// phone.
	if isNotification(msg) {
		return nil
	}
	id := msg["id"]
	method, _ := msg["method"].(string)
	params, _ := msg["params"].(map[string]any)
	if params == nil {
		params = map[string]any{}
	}

	switch method {
	case "ping":
		return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{}}
	case "initialize":
		proto, _ := params["protocolVersion"].(string)
		if proto == "" {
			proto = "2025-03-26"
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result": map[string]any{
				"protocolVersion": proto,
				"capabilities": map[string]any{
					"tools":     map[string]any{"listChanged": false},
					"resources": map[string]any{"subscribe": false, "listChanged": false},
				},
				"serverInfo": map[string]any{
					"name":        "droidpod",
					"title":       serverTitle,
					"version":     serverVersion,
					"description": serverDescription,
					"websiteUrl":  serverWebsiteURL,
					"icons":       a.serverIcons(ctx),
				},
				"instructions": mcpInstructions,
			},
		}
	case "resources/list":
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result":  map[string]any{"resources": mcpResourceList()},
		}
	case "resources/templates/list":
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result":  map[string]any{"resourceTemplates": []map[string]any{}},
		}
	case "resources/read":
		caller, hasCaller := callerFromContext(ctx)
		return readMCPResource(id, params, caller, hasCaller)
	case "tools/list":
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result":  map[string]any{"tools": mcpTools},
		}
	case "tools/call":
		name, _ := params["name"].(string)
		rawArgs, hasArgs := params["arguments"]
		args, okArgs := rawArgs.(map[string]any)
		// Every call that gets this far is in the activity log, however it ends.
		ctx, record := a.startCall(ctx, name, args)
		caller, _ := callerFromContext(ctx)
		epoch := a.take.epoch.Load()
		defer func() {
			if epoch != a.take.epoch.Load() {
				answer = takeInterrupted(id)
			} else if name != "run" && !a.take.blocked() {
				// Avoid returning a late image, file, script body or status after revocation.
				result, _ := answer["result"].(map[string]any)
				if a.callerRevoked(caller) {
					answer = errorResult(id, true, &phoneError{outcomeUnknown, "revoked", errAccessRevoked.Error()})
				} else if a.isPaused() && result != nil && result["isError"] != true {
					answer = errorResult(id, true, &phoneError{outcomeUnknown, "paused", pausedMessage})
				}
			}
			record(answer)
			if epoch == a.take.epoch.Load() && !a.take.blocked() && !a.isPaused() && !a.callerRevoked(caller) {
				a.addUpdateNotice(ctx, name, answer)
			}
		}()
		if a.take.blocked() || ctx.Value(takeDeniedKey{}) != nil {
			if name == "status" {
				return textResult(id, `{"owner_control":true}`, false)
			}
			return ownerBusy(id, true)
		}
		spec, ok := toolActions[name]
		if !ok {
			if strings.HasPrefix(name, "phone_") {
				hint := "DroidPod 1.0 uses run, help, screenshot, status, scripts, request_control, release, files, update. Refresh tool definitions and call help."
				switch old := strings.TrimPrefix(name, "phone_"); old {
				case "script":
					hint += " Use run with target phone and checked TypeScript code."
				case "run_script":
					hint += " Use run with name after migrating the saved script through scripts."
				case "status", "files", "update", "scripts":
					hint += " Use " + old + "."
				case "release", "screenshot", "request_control":
					hint += " Use " + old + " with target phone."
				}
				for _, o := range operations {
					if o.receiver == "phone" && o.name != "back" && o.action != "" && (name == "phone_"+o.action || name == "phone_notifications" && o.name == "notifications") {
						hint += " Use run with target phone and phone." + o.name + "(...)."
						break
					}
				}
				return scriptToolResult(id, map[string]any{"ok": false, "stage": "preflight", "executed": false, "calls": 0, "mutating_calls": 0, "outcome": outcomeNotSent, "error_code": "legacy_tool", "error": "Removed 0.x tool.", "hint": hint})
			}
			return map[string]any{"jsonrpc": "2.0", "id": id, "error": map[string]any{"code": -32601, "message": "Unknown tool"}}
		}
		if hasArgs && !okArgs {
			return scriptArgError(id, "arguments must be an object. For a call without options, omit arguments or send {}.")
		}
		if a.isPaused() {
			return refused(id, "paused", pausedMessage)
		}
		if a.callerRevoked(caller) {
			return refused(id, "revoked", errAccessRevoked.Error())
		}
		if err := validateToolArgsErr(name, args); err != nil {
			return errorResult(id, true, err)
		}
		switch name {
		case "help":
			return helpResult(id, optString(args, "topic"))
		case "run":
			return a.runTool(ctx, id, args, caller)
		case "scripts":
			return a.toolScripts(ctx, id, args, caller)
		case "status":
			return a.statusTool(ctx, id, caller)
		case "files", "update":
		default:
			target := optString(args, "target")
			if target == "browser" {
				return a.browserTool(ctx, id, name, args, caller)
			}
			if name == "request_control" {
				return a.requestTakeFor(id, caller, nil, "")
			}
			if name == "release" {
				if a.cancelInvitation(caller.ClientID, "") {
					if a.lease.snapshot(caller.ClientID) == nil {
						return scriptToolResult(id, map[string]any{"released": true, "invitation_cancelled": true})
					}
				}
				return a.handleRelease(ctx, id, caller)
			}
			args = maps.Clone(args)
			delete(args, "target")
		}
		var ttl int64
		if a.lease != nil && spec.screen != screenNone {
			release, hold, conflict := a.lease.acquire(caller, name, spec.screen)
			if conflict != nil {
				return leaseBusyResult(id, spec.mutating, conflict)
			}
			defer release()
			ttl = hold.Milliseconds()
		}
		res, err := a.callPhoneRPCWithMeta(ctx, spec.action, args, caller, ttl)
		if err != nil {
			return errorResult(id, spec.mutating, err)
		}
		if name == "screenshot" {
			var guard struct {
				Owner  bool   `json:"owner_control"`
				Code   string `json:"error_code"`
				Target string `json:"target"`
			}
			if json.Unmarshal(res, &guard) != nil || guard.Owner || guard.Code == "owner_control" || guard.Target != "" && guard.Target != "phone" {
				return refused(id, "screenshot_failed", "Phone image unavailable.")
			}
			if guard.Code != "" {
				return errorResult(id, false, &phoneError{outcomeNotSent, guard.Code, "Phone capture refused."})
			}
			if image, meta := screenshotContent(res); image != nil {
				meta["target"] = "phone"
				return imageResult(id, image, string(compactJSON(meta)))
			}
		}
		text, isError := renderToolResult(res)
		return textResult(id, text, isError)
	default:
		// An MCP notification sent with an id is a request: it is
		// acknowledged with an empty result, and nothing is run.
		if strings.HasPrefix(method, "notifications/") {
			return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{}}
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"error":   map[string]any{"code": -32601, "message": "Method not found: " + method},
		}
	}
}

func imageResult(id any, image map[string]any, text string) map[string]any {
	return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{
		"content": []map[string]any{image, {"type": "text", "text": text}},
	}}
}

// Keep the JPEG out of the text block, including when it accompanies a click.
func screenshotContent(raw json.RawMessage) (image, meta map[string]any) {
	var shot map[string]any
	if json.Unmarshal(raw, &shot) != nil || shot["error_code"] != nil {
		return nil, nil
	}
	data, _ := shot["base64"].(string)
	if data == "" {
		return nil, nil
	}
	mime, _ := shot["mime_type"].(string)
	if mime == "" {
		mime = "image/jpeg"
	}
	image = map[string]any{"type": "image", "data": data, "mimeType": mime}
	meta = map[string]any{}
	for _, k := range []string{"screen_width", "screen_height", "image_width", "image_height", "screenshot_id", "rotation", "package", "grid", "grid_step", "crop", "file_id", "file_id_ttl_seconds"} {
		if v, ok := shot[k]; ok {
			meta[k] = v
		}
	}
	note := "Use this JPEG's top-left as origin. Earlier image coordinates are invalid."
	if meta["crop"] != nil {
		note = "Crop bounds are screen pixels. " + note
	}
	note += ` For clicks, swipes, drags, pinches or another zoom, pass coord_space:"screenshot" and this screenshot_id with the image coordinates.`
	if meta["file_id"] != nil {
		note += ` To keep this JPEG on the phone, pass file_id to files with {"action":"copy","destination":"gallery"} while it is valid.`
	}
	meta["note"] = note
	return image, meta
}

func (a *App) statusTool(ctx context.Context, id any, c rpcCaller) map[string]any {
	raw, err := a.callPhoneRPCWithMeta(ctx, "status", nil, c, 0)
	if err != nil {
		return errorResult(id, false, err)
	}
	if snap := a.lease.snapshot(c.ClientID); snap != nil {
		raw = injectScreenLease(raw, snap)
	}
	web := a.browserStatus(ctx, c)
	raw = injectField(raw, "browser", web)
	if task, ok := web["task"].(map[string]any); ok {
		raw = injectField(raw, "task_id", task["task_id"])
		if task["page"] != nil {
			raw = injectField(raw, "page", task["page"])
		}
	}
	raw = injectField(raw, "api_version", scriptAPIVersion)
	raw = injectField(raw, "scripts", map[string]any{"saved_count": a.scripts.count()})
	raw = injectField(raw, "resources", mcpResourceURIs())
	if a.take.waitingForOwner(c.ClientID, a.now()) {
		raw = injectField(raw, "take_control", "pending")
	}
	text, failed := renderToolResult(raw)
	return textResult(id, text, failed)
}
