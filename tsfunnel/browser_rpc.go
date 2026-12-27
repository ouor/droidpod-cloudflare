package main

import (
	"context"
	"encoding/json"
	"regexp"
	"slices"
	"time"
)

var browserID = regexp.MustCompile(fileIDPattern)

func browserError(code string) *phoneError {
	if code == "unknown_action" {
		code = "browser_unavailable"
	}
	msg := map[string]string{
		"busy":                "Another browser task is active. Wait for it to finish.",
		"browser_unavailable": "Managed browser unavailable on this phone.",
		"sensitive_field":     "Call request_control and let the owner enter sensitive information.",
		"snapshot_required":   "Take a new snapshot of the returned page before input.",
		"task_not_found":      "This browser task is gone. Inspect status before starting another.",
		"task_lost":           "No such live browser task. Inspect status before starting another.",
		"waiting_for_owner":   "Wait for the owner's decision.",
	}[code]
	if msg == "" {
		msg = "Browser request failed. Inspect status."
	}
	return &phoneError{outcomeNotSent, code, msg}
}

func (a *App) browserCall(ctx context.Context, c rpcCaller, action string, p map[string]any) (map[string]any, *phoneError) {
	raw, err := a.callPhoneRPCWithMeta(ctx, action, p, c, 0)
	if err != nil {
		if pe, ok := err.(*phoneError); ok {
			if pe.Outcome == outcomeUnknown {
				return nil, pe
			}
			return nil, browserError(pe.Code)
		}
		return nil, browserError("bridge_error")
	}
	var m map[string]any
	if json.Unmarshal(raw, &m) != nil || m == nil {
		return nil, &phoneError{outcomeUnknown, "bridge_bad_response", "Invalid browser response."}
	}
	code := optString(m, "error_code")
	if m["owner_control"] == true {
		code = "owner_control"
	}
	if m["outcome"] == outcomeUnknown {
		if code == "" {
			code = "outcome_unknown"
		}
		return nil, &phoneError{outcomeUnknown, code, unknownHint}
	}
	if code != "" {
		return nil, browserError(code)
	}
	if m["ok"] != true {
		return nil, &phoneError{outcomeUnknown, "bridge_bad_response", "Missing browser receipt."}
	}
	return m, nil
}

func lostTask(code string) bool { return code == "task_lost" || code == "task_not_found" }

func (r *browserRun) forget() {
	r.started = false
	r.b.mu.Lock()
	if r.b.active == r {
		r.b.task = browserTask{}
	}
	r.b.mu.Unlock()
}

// Android assigns ids, tab labels and refs. Never fabricate a continuation.
func (r *browserRun) observe(raw any) bool {
	task, ok := raw.(map[string]any)
	id := optString(task, "task_id")
	if !ok || !browserID.MatchString(id) || r.id != "" && r.id != id || task["state"] != "ready" {
		return false
	}
	rows, ok := task["tabs"].([]any)
	if !ok || len(rows) > maxSummaryTabs {
		return false
	}
	count := 0
	if rawCount, exists := task["tab_count"]; exists {
		n, valid := wholeNumber(rawCount)
		if !valid || n <= maxSummaryTabs || n > maxBrowserTabs || len(rows) != maxSummaryTabs {
			return false
		}
		count = int(n)
	}
	if !r.updateTabs(task["tabs"], true) {
		return false
	}
	r.tabCount, r.recent = count, nil
	if count != 0 {
		r.recent = slices.Clone(r.tabs)
		if !r.fresh {
			r.page = r.tabs[0].Label
		}
	}
	r.id, r.started = id, true
	if page := optString(task, "returnedPage"); page != "" {
		if !pageLabel.MatchString(page) {
			return false
		}
		r.fresh, r.page = true, page
	}
	if n, ok := wholeNumber(task["blockedPopups"]); ok && n > 0 {
		r.blocked += n
	}
	if pages, ok := task["newPages"].([]any); ok {
		for _, v := range pages {
			page, ok := v.(string)
			if !ok || !pageLabel.MatchString(page) {
				return false
			}
			if !slices.Contains(r.newPages, page) {
				if len(r.newPages) == maxSummaryTabs {
					r.newPages = r.newPages[1:]
				}
				r.newPages = append(r.newPages, page)
			}
		}
	}
	return true
}

func browserIssue(st map[string]any) *phoneError {
	switch {
	case st["available"] != true:
		issue := browserError("browser_unavailable")
		if st["reason"] == "disabled_by_owner" {
			issue.Msg = "The owner switched off the managed browser in DroidPod settings."
		}
		return issue
	case st["take_blocked"] == true || st["state"] == "owner_active" || st["state"] == "owner_disconnected":
		return browserError("owner_control")
	case st["busy"] == true:
		return browserError("busy")
	case st["state"] == "waiting_for_owner":
		return browserError("waiting_for_owner")
	}
	return nil
}

// A local Stop or Clear works even while the control link is unavailable.
// Reconcile an old cached id before rejecting a new task. Do no network I/O
// under the phone lease lock and never disturb a concurrent run or takeover.
func (a *App) reconcileBrowser(ctx context.Context, c rpcCaller) {
	b := &a.browser
	b.mu.Lock()
	stale := b.task.started && b.task.pending.IsZero() && b.active == nil && !b.cleanup
	revision := b.revision
	b.mu.Unlock()
	if !stale || a.take.blocked() {
		return
	}
	st, pe := a.browserCall(ctx, c, "browser_status", nil)
	if pe != nil || (st["state"] != "idle" && st["state"] != "owner_tabs") || st["task"] != nil || st["take_blocked"] == true {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.revision == revision && b.active == nil && !a.take.blocked() {
		b.task = browserTask{}
		b.revision++
	}
}

func (a *App) browserReady(ctx context.Context, c rpcCaller, r *browserRun) *phoneError {
	st, pe := a.browserCall(ctx, c, "browser_status", nil)
	if !r.valid() {
		return browserError("owner_control")
	}
	if pe != nil {
		if lostTask(pe.Code) {
			r.forget()
		}
		if pe.Code == "bridge_bad_response" {
			return browserError("browser_unavailable")
		}
		return pe
	}
	if pe = browserIssue(st); pe != nil {
		return pe
	}
	if st["task"] != nil {
		existing := r.started
		if !r.observe(st["task"]) {
			r.forget()
			return browserError("task_lost")
		}
		if !existing {
			return browserError("busy")
		}
	} else if r.started {
		r.forget()
		return browserError("task_not_found")
	}
	return nil
}

func (a *App) browserStatus(ctx context.Context, c rpcCaller) map[string]any {
	a.expireInvitations()
	b := &a.browser
	b.mu.Lock()
	before := b.task
	idle := b.active == nil
	revision := b.revision
	b.mu.Unlock()
	st, pe := a.browserCall(ctx, c, "browser_status", nil)
	b.mu.Lock()
	defer b.mu.Unlock()
	update := idle && revision == b.revision && b.active == nil && (before.client == "" || before.client == c.ClientID) && !a.take.blocked()
	if pe != nil {
		if update && lostTask(pe.Code) {
			b.task = browserTask{}
			b.revision++
		}
		return map[string]any{"available": false, "error_code": pe.Code}
	}
	result := map[string]any{"available": st["available"] == true, "state": st["state"]}
	if reason := optString(st, "reason"); reason == "android_version" || reason == "engine_failed" || reason == "disabled_by_owner" {
		result["reason"] = reason
	}
	if issue := browserIssue(st); issue != nil {
		result["error_code"], result["hint"] = issue.Code, issue.Msg
		if issue.Code == "waiting_for_owner" && before.client == c.ClientID && !before.pending.IsZero() {
			result["task"] = before.summary()
		}
		return result
	}
	if st["task"] != nil {
		if before.client != "" && before.client != c.ClientID {
			result["error_code"] = "busy"
			return result
		}
		r := browserRun{browserTask: browserTask{client: c.ClientID}}
		if before.client == c.ClientID {
			r.browserTask = before
		}
		if !r.observe(st["task"]) {
			if update {
				b.task = browserTask{}
				b.revision++
			}
			result["error_code"] = "task_lost"
			return result
		}
		r.addSummary(result)
		if update {
			b.task = r.browserTask
			b.revision++
		}
	} else if update && before.started && before.pending.IsZero() {
		b.task = browserTask{}
		b.revision++
	}
	return result
}

func (a *App) revokeBrowser(client string) {
	p := map[string]any{}
	if client != "" {
		p["client_id"] = client
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	a.browserCall(ctx, rpcCaller{}, "browser_revoke", p)
}
