package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log"
	"strings"
	"time"
)

const serverVersion = "0.14.0"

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

// releaseBudget is how long phone_release waits for the phone to answer.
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
	finish, reason := a.lease.beginRelease(caller.ClientID, "phone_release")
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
		tools := mcpTools
		if caller, ok := callerFromContext(ctx); ok && !scopeAllowsControl(caller.Scope) {
			tools = readOnlyTools()
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result":  map[string]any{"tools": tools},
		}
	case "tools/call":
		name, _ := params["name"].(string)
		rawArgs, hasArgs := params["arguments"]
		args, okArgs := rawArgs.(map[string]any)
		// Every call that gets this far is in the activity log, however it ends.
		ctx, record := a.startCall(ctx, name, args)
		defer func() {
			record(answer)
			a.addUpdateNotice(ctx, name, answer)
		}()
		spec, ok := toolActions[name]
		if !ok {
			return map[string]any{
				"jsonrpc": "2.0",
				"id":      id,
				"error":   map[string]any{"code": -32601, "message": "Unknown tool: " + name},
			}
		}
		caller, hasCaller := callerFromContext(ctx)
		if hasCaller {
			log.Printf("[MCP] tools/call %s (client=%s)", name, caller.ClientID)
		} else {
			log.Printf("[MCP] tools/call %s", name)
		}
		// A token approved for reading only never reaches a tool that changes
		// something, whatever the client lists or calls.
		if hasCaller && spec.mutating && !scopeAllowsControl(caller.Scope) {
			log.Printf("[MCP] tools/call %s rejected: read-only scope (client=%s)", name, caller.ClientID)
			return errorResult(id, true, &phoneError{outcomeNotSent, "insufficient_scope",
				"this connection was approved for " + scopeRead + " only, so it cannot use " + name})
		}
		if hasArgs && !okArgs {
			msg := "arguments must be an object."
			if rawArgs == nil {
				msg += " For a call without options, omit arguments or send {}."
			}
			return errorResult(id, spec.mutating, &phoneError{outcomeNotSent, "invalid_args", msg})
		}
		if !hasCaller {
			caller = rpcCaller{}
		}
		if a.take.blocked() || ctx.Value(takeDeniedKey{}) != nil {
			if name == "phone_status" {
				return textResult(id, marshalResult(map[string]any{"owner_control": true, "message": takeActive}), false)
			}
			return ownerBusy(id, spec.mutating)
		}
		if name == "phone_request_control" {
			if err := validateToolArgsErr(name, args); err != nil {
				return errorResult(id, true, err)
			}
			return a.requestTake(id, caller)
		}
		if spec.local {
			return a.handleScriptTool(ctx, id, name, args, caller, hasCaller)
		}
		if err := validateToolArgsErr(name, args); err != nil {
			return errorResult(id, spec.mutating, err)
		}
		if name == "phone_release" {
			return a.handleRelease(ctx, id, caller)
		}
		var leaseTTLMs int64
		if a.lease != nil && hasCaller && spec.screen != screenNone {
			release, ttl, conflict := a.lease.acquire(caller, name, spec.screen)
			if conflict != nil {
				log.Printf("[MCP] tools/call %s rejected: busy (client=%s, owner=%s)", name, caller.ClientID, conflict.OwnerID)
				return leaseBusyResult(id, spec.mutating, conflict)
			}
			leaseTTLMs = ttl.Milliseconds()
			defer release()
		}
		supportsReturnShot := name == "phone_click" || name == "phone_drag" || name == "phone_pinch"
		res, err := a.callPhoneRPCWithMeta(ctx, spec.action, args, caller, leaseTTLMs)
		if err != nil {
			return errorResult(id, spec.mutating, err)
		}
		if name == "phone_get_tree" {
			noteScreenError(ctx, res)
		}
		if name == "phone_status" {
			if hasCaller && a.take.waitingForOwner(caller.ClientID, a.now()) {
				res = injectField(res, "take_control", "pending")
			}
			if a.lease != nil {
				if snap := a.lease.snapshot(caller.ClientID); snap != nil {
					res = injectScreenLease(res, snap)
				}
			}
			res = injectField(res, "scripts", a.scriptsStatus())
			res = injectField(res, "resources", mcpResourceURIs())
		}
		if name == "phone_screenshot" {
			if image, meta := screenshotContent(res); image != nil {
				return imageResult(id, image, string(compactJSON(meta)))
			}
		}
		if supportsReturnShot && args["return_screenshot"] == true {
			return a.actionWithScreenshot(ctx, id, name, res, caller, leaseTTLMs)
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
		note += ` To keep this JPEG on the phone, pass file_id to phone_files with {"action":"copy","destination":"gallery"} while it is valid.`
	}
	meta["note"] = note
	return image, meta
}

// The caller still holds the action's screen lease. A separate read uses the
// standard pixel guards and cannot turn a delivered input into a failed input.
func (a *App) actionWithScreenshot(ctx context.Context, id any, toolName string, actionRes json.RawMessage, caller rpcCaller, ttl int64) map[string]any {
	var result map[string]any
	if json.Unmarshal(actionRes, &result) != nil || result["outcome"] != outcomeSent || result["error_code"] != nil {
		text, failed := renderToolResult(actionRes)
		return textResult(id, text, failed)
	}
	noun := "action"
	switch toolName {
	case "phone_click":
		noun = "click"
	case "phone_drag":
		noun = "drag"
	case "phone_pinch":
		noun = "pinch"
	}
	skip := func(code string) map[string]any {
		result["screenshot_error"] = code
		result["hint"] = "The " + noun + " was sent. Do not repeat it. Check the screen separately with phone_screenshot when available."
		text, _ := renderResultMap(result)
		return textResult(id, text, false)
	}
	access := func() string {
		if a.isPaused() {
			return "paused"
		}
		if revokedContext(ctx) || a.callerRevoked(caller) {
			return "revoked"
		}
		if ctx.Err() != nil {
			return "request_cancelled"
		}
		return ""
	}
	if code := access(); code != "" {
		delete(result, "screen")
		return skip(code)
	}
	if code := nestedFatalCode(result); code != "" {
		return skip(code)
	}
	raw, err := a.callPhoneRPCWithMeta(ctx, "screenshot", nil, caller, ttl)
	if code := access(); code != "" {
		delete(result, "screen")
		return skip(code)
	}
	if err != nil {
		var pe *phoneError
		if errors.As(err, &pe) {
			return skip(pe.Code)
		}
		return skip("screenshot_failed")
	}
	image, meta := screenshotContent(raw)
	if image == nil {
		var failure struct {
			Code string `json:"error_code"`
		}
		if json.Unmarshal(raw, &failure) == nil && failure.Code != "" {
			return skip(failure.Code)
		}
		return skip("screenshot_failed")
	}
	result["screenshot"] = meta
	text, _ := renderResultMap(result)
	return imageResult(id, image, text)
}
