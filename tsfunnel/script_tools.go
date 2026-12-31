package main

import (
	"context"
	"encoding/json"
	"errors"
	"math"
	"strings"
	"time"
)

func init() {
	errorHints["script_not_found"] = "Use scripts with action \"list\" to see the saved scripts."
	errorHints["script_timeout"] = "The script hit its time limit. Inputs it sent may have landed: check the screen before running it again."
	errorHints["script_interrupted"] = "The script was interrupted. Check the phone before resuming and wait for the owner to ask."
	errorHints["script_syntax_error"] = "Fix the synchronous TypeScript body. See droidpod://script-api."
	errorHints["script_error"] = "The script threw an error. Check error, logs and failed_call (see droidpod://script-api)."
	errorHints["revoked"] = "The user revoked this connection's access on the phone. Stop; do not retry."
	errorHints["script_changed"] = "The saved script changed after the request was made. Read it again with scripts get, then retry."
	errorHints["output_too_large"] = "Return less data from the script, or split it into several runs."
}

func scriptToolResult(id any, m map[string]any) map[string]any {
	isError := false
	if code, _ := m["error_code"].(string); code != "" {
		isError = true
		addHint(m, code)
	}
	if ok, has := m["ok"].(bool); has && !ok {
		isError = true
	}
	return textResult(id, marshalResult(m), isError)
}

func scriptArgError(id any, msg string) map[string]any {
	return scriptToolResult(id, map[string]any{"outcome": outcomeNotSent, "error_code": "invalid_args", "error": msg})
}

func optString(args map[string]any, key string) string {
	s, _ := args[key].(string)
	return strings.TrimSpace(s)
}

const maxScriptTimeoutMS = math.MaxInt64 / int64(time.Millisecond)

// Zero means the caller omitted the deadline. Validate before converting
// milliseconds so a large number cannot wrap into an unlimited run.
func scriptTimeout(args map[string]any) (time.Duration, string) {
	if _, present := args["timeout_ms"]; !present {
		return 0, ""
	}
	ms, ok := wholeNumber(args["timeout_ms"])
	if !ok || ms < 1 || ms > float64(maxScriptTimeoutMS) {
		return 0, "timeout_ms must be a positive whole number of milliseconds within the duration range."
	}
	return time.Duration(ms) * time.Millisecond, ""
}

func scriptArgs(args map[string]any) (map[string]any, bool) {
	raw, has := args["args"]
	if !has {
		return map[string]any{}, true
	}
	m, ok := raw.(map[string]any)
	if !ok || m == nil {
		return nil, false
	}
	// Keep the same JSON number semantics for the JS global as before decodeMCP began preserving option number literals.
	data, err := json.Marshal(m)
	if err != nil {
		return nil, false
	}
	var argsObject map[string]any
	if json.Unmarshal(data, &argsObject) != nil {
		return nil, false
	}
	return argsObject, true
}

func refused(id any, code, msg string) map[string]any {
	return scriptToolResult(id, map[string]any{"error_code": code, "error": msg, "ok": false, "executed": false, "calls": 0, "mutating_calls": 0, "outcome": outcomeNotSent})
}
func (a *App) checkAccess(ctx context.Context, id any, c rpcCaller) map[string]any {
	if a.take.blocked() {
		return ownerBusy(id, true)
	}
	if a.isPaused() {
		return refused(id, "paused", pausedMessage)
	}
	if a.callerRevoked(c) || revokedContext(ctx) {
		return refused(id, "revoked", errAccessRevoked.Error())
	}
	if ctx.Err() != nil {
		return scriptToolResult(id, tsCanceled(ctx))
	}
	return nil
}

// Every public run enters this path, even a named run or a cache hit.
func (a *App) runTool(ctx context.Context, id any, args map[string]any, c rpcCaller) map[string]any {
	ctx, done := a.trackScript(ctx, c.ClientID)
	defer done()
	if failure := a.checkAccess(ctx, id, c); failure != nil {
		return failure
	}
	name, taskID := optString(args, "name"), optString(args, "task_id")
	code, _ := args["code"].(string)
	d := scriptDefinition{APIVersion: scriptAPIVersion, Target: optString(args, "target")}
	var saved *SavedScript
	if name != "" {
		var ok bool
		saved, ok = a.scripts.get(name)
		if !ok {
			return refused(id, "script_not_found", "No saved script with that name.")
		}
		noteFrom(ctx).script = saved.Name
		if saved.APIVersion != scriptAPIVersion {
			hint := "Retrieve the 0.x JavaScript with scripts get. Rewrite it using help and namespaced TypeScript, then save with target and args_schema."
			failure := tsFailure("legacy_script", hint)
			failure["hint"] = hint
			return scriptToolResult(id, failure)
		}
		if d.Target != "" && d.Target != saved.Target {
			return scriptArgError(id, "target does not match this saved script.")
		}
		d, code = saved.scriptDefinition, saved.Code
	}
	if taskID != "" && d.Target == "phone" {
		return scriptArgError(id, "Phone scripts do not accept task_id.")
	}
	values, ok := scriptArgs(args)
	if !ok {
		return scriptArgError(id, "args must be a JSON object.")
	}
	timeout, _ := scriptTimeout(args)
	if timeout > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, timeout)
		defer cancel()
	}
	version := d.versionHash(code)
	unchanged := func() bool {
		if saved == nil {
			return true
		}
		now, ok := a.scripts.get(name)
		return ok && now.version() == version
	}
	checked := a.preflightTS(ctx, tsRequest{Code: code, Target: d.Target, Args: values, Contract: d.Contract, APIRev: d.APIVersion}, func(script checkedScript) map[string]any {
		if failure := a.checkAccess(ctx, id, c); failure != nil {
			return failure
		}
		if !unchanged() {
			return refused(id, "script_changed", errScriptChanged.Error())
		}
		if d.Target != "phone" {
			a.expireInvitations()
			if taskID == "" {
				a.reconcileBrowser(ctx, c)
			}
		}
		var task *browserRun
		var issue *phoneError
		if d.Target != "phone" {
			task, issue = a.reserveBrowser(c, taskID)
		}
		var releasePhone func()
		var blocked *leaseConflict
		defer func() {
			if releasePhone != nil {
				releasePhone()
			}
		}()
		acquirePhone := func() (int64, bool) {
			if c.ClientID == "" || a.lease == nil {
				return 0, true
			}
			finish, hold, conflict := a.lease.acquire(c, "run", screenControl)
			if conflict != nil {
				blocked = conflict
				return 0, false
			}
			releasePhone = finish
			return hold.Milliseconds(), true
		}
		if issue != nil {
			return errorResult(id, true, issue)
		}
		if task != nil {
			defer task.finish()
		}
		if failure := a.checkAccess(ctx, id, c); failure != nil {
			return failure
		}
		if task != nil {
			// Availability is a non-starting check. Do not send the first phone
			// input if the other target cannot be reserved.
			if pe := a.browserReady(ctx, c, task); pe != nil {
				return errorResult(id, true, pe)
			}
			if failure := a.checkAccess(ctx, id, c); failure != nil {
				return failure
			}
		}
		if !unchanged() {
			return refused(id, "script_changed", errScriptChanged.Error())
		}

		result := a.runScript(ctx, scriptOptions{Checked: &script, Caller: c, AcquirePhone: acquirePhone, Task: task, Admission: unchanged, Timeout: timeout})
		// A prior background step may have produced outputs or sent a reply.
		// Keep its execution result if the first screen step hits a conflict.
		if blocked != nil && result["calls"] == 0 && task == nil {
			return leaseBusyResult(id, true, blocked)
		}
		if saved != nil {
			a.scripts.recordRun(name)
		}
		if task != nil && task.valid() {
			// A lost first receipt may hide a new task. A renderer deadline
			// may have closed a tab. Refresh without replaying the input.
			lostOpen := task.opening && !task.started && result["outcome"] == outcomeUnknown
			timedOut := result["error_code"] == "deadline_exceeded" &&
				(result["failed_call"] == "page.evaluate" || result["failed_call"] == "page.cdp")
			if (lostOpen || timedOut) && a.checkAccess(ctx, id, c) == nil {
				probe, cancel := context.WithTimeout(ctx, 2*time.Second)
				st, pe := a.browserCall(probe, c, "browser_status", nil)
				cancel()
				if pe != nil || browserIssue(st) != nil || !task.valid() || !task.observe(st["task"]) {
					// If the status read also failed, do not advertise stale tabs.
					if timedOut {
						task.forget()
					}
				}
			}
			task.addSummary(result)
		}
		if name != "" {
			result["name"] = name
		}
		if !unchanged() || task != nil && !task.valid() || a.callerRevoked(c) || ctx.Err() != nil || a.isPaused() {
			for _, k := range []string{"result", "logs", "outputs", "screen_summary", "task", "task_id", "error", "failed_call", "hint"} {
				delete(result, k)
			}
			result["ok"] = false
			if ctx.Err() != nil {
				failure := tsCanceled(ctx)
				result["error_code"] = failure["error_code"]
				result["error"] = "Execution stopped. Inspect the target before continuing."
			} else if a.isPaused() {
				result["error_code"] = "paused"
			} else if a.callerRevoked(c) {
				result["error_code"] = "revoked"
			} else if task != nil && !task.valid() {
				result["error_code"] = "task_lost"
			} else {
				result["error_code"] = "script_changed"
			}
		} else if blocked != nil && result["error_code"] == "busy" {
			blocked.addDetails(result)
		}
		return scriptToolResult(id, result)
	})
	if checked["stage"] == "typecheck" {
		return scriptToolResult(id, checked)
	}
	return checked
}

func (a *App) toolScripts(ctx context.Context, id any, args map[string]any, c rpcCaller) map[string]any {
	action, name := optString(args, "action"), optString(args, "name")
	if failure := a.checkAccess(ctx, id, c); failure != nil {
		return failure
	}
	if action == "list" {
		return scriptToolResult(id, map[string]any{"scripts": a.scripts.list()})
	}
	prev, exists := a.scripts.get(name)
	var prevHash string
	if exists {
		noteFrom(ctx).script = prev.Name
		prevHash = prev.version()
	} else if action != "save" {
		return refused(id, "script_not_found", "No saved script with that name.")
	}
	switch action {
	case "get":
		return scriptToolResult(id, map[string]any{"script": prev})
	case "save":
		contract, err := parseContract(args["args_schema"])
		if err != nil {
			return scriptArgError(id, err.Error())
		}
		d := scriptDefinition{scriptAPIVersion, optString(args, "target"), contract}
		code := optString(args, "code")
		ctx, done := a.trackScript(ctx, c.ClientID)
		defer done()
		req := tsRequest{Code: code, Target: d.Target, Contract: d.Contract, APIRev: scriptAPIVersion, Saving: true}
		failure := a.preflightTS(ctx, req, func(checkedScript) map[string]any { return a.checkAccess(ctx, id, c) })
		if failure != nil {
			if failure["stage"] == "typecheck" {
				return scriptToolResult(id, failure)
			}
			return failure
		}
		if failure := a.checkAccess(ctx, id, c); failure != nil {
			return failure
		}
		s, err := a.scripts.saveIfHash(name, optString(args, "description"), code, c.displayName(), true, prevHash, d)
		if errors.Is(err, errScriptChanged) {
			return refused(id, "script_changed", err.Error())
		}
		if err != nil {
			return refused(id, "script_save_failed", err.Error())
		}
		noteFrom(ctx).script = s.Name
		return scriptToolResult(id, map[string]any{"saved": true, "script": s.summary()})
	case "delete":
	default:
		return scriptArgError(id, "Unknown scripts action.")
	}
	if err := a.scripts.deleteIfHash(name, prevHash); err != nil {
		if errors.Is(err, errScriptChanged) {
			return refused(id, "script_changed", err.Error())
		}
		return refused(id, "script_delete_failed", err.Error())
	}
	return scriptToolResult(id, map[string]any{"deleted": true, "name": name})
}
