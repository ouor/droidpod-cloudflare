package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strconv"
	"time"
)

// An Android invitation is unique and browser_invite_end takes no id.
// Fence new invitations until the previous end has been acknowledged.
func (a *App) queueInviteEnd() {
	b := &a.browser
	b.mu.Lock()
	defer b.mu.Unlock()
	b.task = browserTask{}
	b.revision++
	b.cleanup = true
}

func (a *App) flushInviteEnd() {
	b := &a.browser
	b.cleanupMu.Lock()
	defer b.cleanupMu.Unlock()
	b.mu.Lock()
	pending := b.cleanup
	b.mu.Unlock()
	if !pending {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	_, pe := a.browserCall(ctx, rpcCaller{}, "browser_invite_end", nil)
	if pe != nil && !lostTask(pe.Code) {
		time.AfterFunc(5*time.Second, a.flushInviteEnd)
		return
	}
	b.mu.Lock()
	b.cleanup = false
	b.mu.Unlock()
}

// t.mu is held. Keep only the invitation that is being claimed.
func (a *App) dropInvitationsLocked(keep string, expiredOnly bool) bool {
	dirty := false
	for k, p := range a.take.pending {
		if expiredOnly && a.now().Before(p.expiry) {
			continue
		}
		delete(a.take.pending, k)
		if p.browser && k != keep {
			a.queueInviteEnd()
			dirty = true
		}
	}
	return dirty
}
func (a *App) expireInvitations() {
	t := &a.take
	t.mu.Lock()
	dirty := a.dropInvitationsLocked("", true)
	t.mu.Unlock()
	if dirty {
		a.flushInviteEnd()
	}
}

func (a *App) inviteBrowser(ctx context.Context, id any, c rpcCaller, r *browserRun, page string) map[string]any {
	t := &a.take
	if !t.op.TryLock() {
		return refused(id, "busy", "Owner operation in progress.")
	}
	defer t.op.Unlock()
	if t.blocked() || a.publicBase == "" || !r.valid() || a.callerRevoked(c) {
		return ownerBusy(id, true)
	}
	out, pe := a.browserCall(ctx, c, "browser_invite", r.params(page))
	if pe != nil {
		if lostTask(pe.Code) {
			r.forget()
		}
		if pe.Outcome == outcomeUnknown {
			r.forget()
			a.queueInviteEnd()
			a.flushInviteEnd()
		}
		return errorResult(id, true, pe)
	}
	if out["state"] != "waiting_for_owner" {
		r.forget()
		a.queueInviteEnd()
		a.flushInviteEnd()
		return refused(id, "bridge_bad_response", "Check browser status.")
	}
	result := a.requestTakeFor(id, c, r, page)
	if r.pending.IsZero() {
		r.forget()
		a.queueInviteEnd()
		a.flushInviteEnd()
	}
	return result
}

// Only use metadata for the selected label. Keep origins out of agent tab lists.
func ownerPageOrigin(st map[string]any, page string) string {
	if optString(st, "page") == page {
		if origin := optString(st, "origin"); origin != "" {
			return origin
		}
	}
	tabs, _ := st["tabs"].([]any)
	for _, row := range tabs {
		tab, _ := row.(map[string]any)
		if optString(tab, "label") == page {
			return optString(tab, "origin")
		}
	}
	return ""
}

// An explicit click on the owner page suspends an existing task. A bare
// status POST never suspends anything. Discover the client and the actual
// origin on Android, never from the URL fragment or agent arguments.
func (a *App) prepareBrowser(ctx context.Context, owner string) (any, string) {
	t, b := &a.take, &a.browser
	var code, key string
	var generation uint64
	if a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		generation = t.generation
		if t.blocked() || a.isPaused() {
			code = "busy"
			return nil
		}
		for k, p := range t.pending {
			if p.browser {
				key = k
			}
		}
		b.mu.Lock()
		if b.cleanup {
			code = "busy"
		}
		b.mu.Unlock()
		return nil
	}) != nil {
		return nil, "unauthorized"
	}
	if code != "" {
		return nil, code
	}
	if key != "" {
		return map[string]string{"request": key}, ""
	}
	st, pe := a.browserCall(ctx, rpcCaller{}, "browser_owner_status", nil)
	if pe != nil {
		return nil, pe.Code
	}
	if st["available"] != true {
		return nil, "browser_unavailable"
	}
	state := optString(st, "state")
	if state != "ready" && state != "owner_tabs" && state != "waiting_for_owner" {
		return nil, "task_not_found"
	}
	page := optString(st, "page")
	if !pageLabel.MatchString(page) {
		return nil, "page_closed"
	}
	// Confirm the active label Android reported, never an inventory position.
	if state == "ready" || state == "owner_tabs" {
		if a.asOwner(owner, func() error { return nil }) != nil {
			return nil, "unauthorized"
		}
		invite, pe := a.browserCall(ctx, rpcCaller{}, "browser_owner_invite", map[string]any{"page": page})
		if pe == nil {
			st = invite
		} else if pe.Outcome == outcomeUnknown {
			a.queueInviteEnd()
			a.flushInviteEnd()
			return nil, pe.Code
		} else {
			return nil, pe.Code
		}
	}
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.blocked() || generation != t.generation || a.isPaused() {
			code = "disconnected"
			return nil
		}
		taskClient, id := optString(st, "client_id"), optString(st, "task_id")
		var c rpcCaller
		if id != "" {
			a.mu.Lock()
			name := a.state.Clients[taskClient].ClientName
			a.mu.Unlock()
			c = rpcCaller{ClientID: taskClient, ClientName: name}
		}
		req := takeRequest{direct: true, client: c, taskClient: taskClient, task: id, prepare: optString(st, "prepare_token"), page: page, browser: true, generation: a.authGen.Load(), expiry: a.now().Add(takeRequestTTL)}
		req.origin = ownerPageOrigin(st, page)
		r := browserRun{browserTask: browserTask{client: taskClient, id: id, started: id != "", pending: req.expiry}}
		if !r.updateTabs(st["tabs"], true) {
			code = "bridge_bad_response"
			return nil
		}
		if _, ok := r.tab(page); !ok {
			code = "page_closed"
			return nil
		}
		b.mu.Lock()
		b.active = nil
		b.task = r.browserTask
		b.revision++
		b.mu.Unlock()
		key = randomB64(24)
		if t.pending == nil {
			t.pending = make(map[string]takeRequest)
		}
		t.pending[key] = req
		time.AfterFunc(takeRequestTTL, a.expireInvitations)
		return nil
	})
	if err != nil {
		code = "unauthorized"
	}
	if code != "" {
		a.queueInviteEnd()
		a.flushInviteEnd()
		return nil, code
	}
	return map[string]string{"request": key}, ""
}

func (a *App) browserTakeStatus(ctx context.Context, owner string, info map[string]any, req takeRequest, key string, generation uint64) (any, string) {
	st, pe := a.browserCall(ctx, rpcCaller{}, "browser_owner_status", nil)
	if a.asOwner(owner, func() error { return nil }) != nil {
		return nil, "unauthorized"
	}
	if pe != nil {
		if info["state"] == "disconnected" {
			// A failed status read says nothing about the lifetime of the
			// task. Refresh the confirmation before trying to reconnect.
			info["lost"] = pe.Code == "task_not_found"
			info["retry"] = pe.Code != "task_not_found"
			return info, ""
		}
		return nil, pe.Code
	}
	// Keep the confirmation on the server. A late status reply must
	// never overwrite the preparation for a later turn.
	if req.browser && (req.task != optString(st, "task_id") || req.taskClient != optString(st, "client_id")) {
		if info["state"] == "pending" {
			return nil, "request_expired"
		}
		info["lost"] = true
		return info, ""
	}
	if token := optString(st, "prepare_token"); token != "" {
		t := &a.take
		t.mu.Lock()
		defer t.mu.Unlock()
		if generation != t.generation || t.viewer != "" {
			return nil, "disconnected"
		}
		if info["state"] == "pending" {
			p, ok := t.pending[key]
			if !ok || t.blocked() {
				return nil, "request_expired"
			}
			p.prepare = token
			t.pending[key] = p
		} else if t.blocked() {
			// A restart preserves the barrier but no return address.
			// Bind recovery to the displayed task without restoring a client.
			if !t.bound.browser {
				t.bound.browser = true
				t.bound.task = optString(st, "task_id")
				t.bound.taskClient = optString(st, "client_id")
			}
			t.bound.prepare = token
		}
	}
	page := optString(st, "page")
	if page == "" {
		page = req.page
	}
	origin := ownerPageOrigin(st, page)
	if origin == "" && page == req.page && st["state"] != "idle" {
		origin = req.origin
	}
	info["page"], info["origin"] = page, origin
	info["lost"] = st["state"] == "idle"
	return info, ""
}

func viewerArgs(session string, takeover uint64) map[string]any {
	p := map[string]any{}
	if session != "" {
		p["session"] = session
		if takeover != 0 {
			p["takeover"] = takeover
		}
	}
	return p
}

func (a *App) disconnectBrowser(session string, takeover uint64) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	a.browserCall(ctx, rpcCaller{}, "browser_owner_disconnect", viewerArgs(session, takeover))
}

func browserInput(m takeMessage) (map[string]any, string) {
	p := map[string]any{"session": m.Session, "page": m.Page, "document": m.Document, "seq": m.Seq, "kind": m.Kind}
	switch m.Kind {
	case "touch", "mouse":
		if m.Phase != "down" && m.Phase != "move" && m.Phase != "up" && m.Phase != "cancel" {
			return nil, "invalid_args"
		}
		p["phase"], p["x"], p["y"] = m.Phase, m.X, m.Y
		if m.Kind == "touch" {
			p["pointer"] = m.Pointer
		}
	case "wheel":
		p["x"], p["y"], p["dx"], p["dy"] = m.X, m.Y, m.DX, m.DY
	case "compose", "commit":
		p["text"] = m.Text
	case "finish_composing", "cancel_composing":
	case "key":
		p["key"] = m.Key
	default:
		return nil, "invalid_args"
	}
	return p, ""
}

func (a *App) browserTakeRPC(ctx context.Context, op string, m takeMessage, bound takeRequest) (*takeFrame, string) {
	args := map[string]any{"session": m.Session}
	var action string
	switch op {
	case "claim":
		action = "begin"
		if bound.task != "" {
			args["task_id"] = bound.task
		}
		if bound.prepare != "" {
			args["prepare_token"] = bound.prepare
		}
		if bound.page != "" {
			args["page"] = bound.page
		}
	case "release":
		action = "return"
		args = viewerArgs(m.Session, bound.takeover)
		if bound.task == "" || bound.client.ClientID == "" {
			return nil, "no_agent"
		}
		if m.Page != bound.page || m.Page == "" {
			return nil, "stale_input"
		}
		args["page"] = m.Page
	case "end":
		action = "end"
		args = viewerArgs(m.Session, bound.takeover)
	case "tabs":
		action = "tabs"
		args["offset"] = m.Offset
	case "frame":
		action = "frame"
		args["after"], args["wait_ms"] = m.After, 100
	case "input":
		action = "input"
		var code string
		args, code = browserInput(m)
		if code != "" {
			return nil, code
		}
	case "tab":
		action = "tab"
		args["op"] = m.Op
		if m.Op != "open" {
			args["page"] = m.Page
		}
		switch m.Op {
		case "select", "back", "reload", "close":
		case "goto", "open":
			args["url"] = m.URL
			if m.Op == "open" && m.Mode != "" {
				args["mode"] = m.Mode
			}
		case "resize":
			args["mode"] = m.Mode
		default:
			return nil, "invalid_args"
		}
	default:
		return nil, "invalid_args"
	}
	// Decode the sealed reply once. A frame can hold several MiB of pixels.
	raw, err := a.callPhoneRPC(ctx, "browser_owner_"+action, args)
	if err != nil {
		if pe, ok := err.(*phoneError); ok && pe.Outcome != outcomeUnknown {
			return nil, pe.Code
		}
		return nil, "unknown"
	}
	var result struct {
		takeFrame
		Tabs     *[]browserTab `json:"tabs"`
		Offset   int           `json:"offset"`
		OK       bool          `json:"ok"`
		Code     string        `json:"error_code"`
		Outcome  string        `json:"outcome"`
		Client   string        `json:"client_id"`
		Task     string        `json:"task_id"`
		State    string        `json:"state"`
		Locked   *bool         `json:"locked"`
		Takeover uint64        `json:"takeover"`
	}
	if json.Unmarshal(raw, &result) != nil {
		return nil, "unknown"
	}
	// A failed navigation may still have changed the tab. A fresh frame
	// is authoritative. Never replay the navigation or an uncertain input.
	if op == "tab" && (result.Code == "navigation_failed" || result.Code == "navigation_timeout") {
		return nil, result.Code
	}
	if result.Outcome == outcomeUnknown {
		return nil, "unknown"
	}
	if result.Code != "" {
		return nil, result.Code
	}
	if !result.OK || op == "input" && result.Outcome != outcomeSent {
		return nil, "unknown"
	}
	frame := result.takeFrame
	if frame.TabCount < 0 || frame.TabCount > maxBrowserTabs {
		return nil, "bridge_bad_response"
	}
	if op == "release" || op == "tabs" {
		if result.Tabs == nil || len(*result.Tabs) > maxBrowserTabs {
			return nil, "bridge_bad_response"
		}
		frame.Tabs, frame.Offset = result.Tabs, result.Offset
		if op == "tabs" {
			if frame.TabsVersion == 0 || frame.Offset < 0 || frame.Offset > frame.TabCount ||
				len(*frame.Tabs) != min(200, frame.TabCount-frame.Offset) {
				return nil, "bridge_bad_response"
			}
			for i, tab := range *frame.Tabs {
				if !pageLabel.MatchString(tab.Label) {
					return nil, "bridge_bad_response"
				}
				if title := []rune(tab.Title); len(title) > 32 {
					(*frame.Tabs)[i].Title = string(title[:32])
				}
			}
		}
	}
	if op == "end" && result.State != "idle" {
		return nil, "bridge_bad_response"
	}
	if op == "frame" && !frame.Unchanged {
		if frame.ID <= m.After || !pageLabel.MatchString(frame.Page) || frame.Document == 0 || frame.Image == "" || frame.Width <= 0 || frame.Height <= 0 || (frame.Mime != "image/jpeg" && frame.Mime != "image/png") {
			return nil, "screenshot_failed"
		}
		frame.ScreenshotID = strconv.FormatUint(frame.ID, 10)
	}
	if op == "claim" && (result.State != "owner_active" || result.Locked == nil || !*result.Locked) {
		return nil, "bridge_bad_response"
	}
	if op == "claim" {
		frame.takeover = result.Takeover
		mismatch := bound.task != "" && bound.task != result.Task || bound.taskClient != "" && bound.taskClient != result.Client ||
			bound.page != "" && bound.page != frame.Page
		if mismatch {
			return nil, "page_changed"
		}
		if frame.Origin != m.Origin {
			return nil, "confirm_origin"
		}
	}
	if op == "release" {
		if result.State != "ready" || result.Task != bound.task || result.Client != bound.taskClient || result.Locked == nil || *result.Locked {
			return nil, "task_lost"
		}
		frame.Page = m.Page // Android clears the viewed page on return.
	}
	return &frame, ""
}

// t.op serializes a new claim with other changes of viewer. Never undo a
// disconnected owner's existing turn. A lost end receipt stays fail-closed.
func (a *App) abortBrowserClaim(generation uint64, session string) {
	t := &a.take
	t.mu.Lock()
	current := generation == t.generation && t.browser && t.blocked() && t.viewer == ""
	t.mu.Unlock()
	if !current {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	st, pe := a.browserCall(ctx, rpcCaller{}, "browser_owner_status", nil)
	if pe != nil {
		return
	}
	if st["state"] == "waiting_for_owner" {
		st, pe = a.browserCall(ctx, rpcCaller{}, "browser_invite_end", nil)
		if pe != nil && lostTask(pe.Code) {
			// A timed-out begin may have won the transition lock after
			// the status read. The invitation is gone in that case too.
			st, pe = a.browserCall(ctx, rpcCaller{}, "browser_owner_status", nil)
		}
		if pe != nil {
			return
		}
	}
	if st["state"] == "owner_active" {
		st, pe = a.browserCall(ctx, rpcCaller{}, "browser_owner_end", map[string]any{"session": session})
		if pe != nil || st["state"] != "idle" {
			return
		}
	}
	if st["locked"] != false || (st["state"] != "idle" && st["state"] != "owner_tabs" && st["state"] != "ready") {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.generation == generation && t.viewer == "" && t.browser {
		a.finishTakeLocked(nil)
	}
}

// Only an explicit local Stop, Clear or disable sends this sealed notification.
// Verify the browser is still idle before retiring a viewer. In particular,
// an idle status during recovery must never release a hold by itself.
func (a *App) controlBrowserEnded(w http.ResponseWriter, r *http.Request) {
	var ended struct {
		Task string `json:"task_id"`
	}
	if !readControlBody(w, r, &ended) {
		return
	}
	t, b := &a.take, &a.browser
	t.op.Lock()
	defer t.op.Unlock()
	b.mu.Lock()
	revision := b.revision
	b.mu.Unlock()
	st, pe := a.browserCall(r.Context(), rpcCaller{}, "browser_owner_status", nil)
	if pe != nil || st["state"] != "idle" || st["locked"] != false {
		writeControlJSON(w, 409, map[string]bool{"ok": false})
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	b.mu.Lock()
	if revision != b.revision || b.active != nil && (ended.Task == "" || b.task.id != ended.Task) ||
		b.task.id != "" && b.task.id != ended.Task || t.browser && t.bound.task != "" && ended.Task != t.bound.task {
		b.mu.Unlock()
		writeControlJSON(w, 409, map[string]bool{"ok": false})
		return
	}
	b.revision++
	b.task, b.active = browserTask{}, nil
	b.mu.Unlock()
	for key, p := range t.pending {
		if p.browser {
			delete(t.pending, key)
		}
	}
	if t.blocked() && t.browser {
		// Android already ended the viewer. Do not send a delayed disconnect.
		t.disconnect = nil
		if a.finishTakeLocked(nil) != "" {
			t.freezeLocked()
			writeControlJSON(w, 500, map[string]bool{"ok": false})
			return
		}
	}
	writeControlJSON(w, 200, map[string]bool{"ok": true})
}

// Only the private activity can initiate these transitions. Android has already
// committed its barrier. Verify the receipt against the live turn under the
// same operation lock as /take, including after a lost acknowledgement.
func (a *App) controlBrowserLocal(w http.ResponseWriter, r *http.Request) {
	var change struct {
		Op    string `json:"op"`
		Task  string `json:"task_id"`
		Token string `json:"prepare_token"`
		Page  string `json:"page"`
	}
	if !readControlBody(w, r, &change) {
		return
	}
	conflict := func() { writeControlJSON(w, 409, map[string]bool{"ok": false}) }
	t, b := &a.take, &a.browser
	t.op.Lock()
	defer t.op.Unlock()
	t.mu.Lock()
	generation := t.generation
	t.mu.Unlock()
	st, pe := a.browserCall(r.Context(), rpcCaller{}, "browser_owner_status", nil)
	if pe != nil || change.Token == "" || change.Token != optString(st, "prepare_token") ||
		change.Task != optString(st, "task_id") {
		conflict()
		return
	}
	client := optString(st, "client_id")
	current := browserRun{browserTask: browserTask{id: change.Task, client: client, started: change.Task != ""}}
	if !current.updateTabs(st["tabs"], true) || (change.Task == "") != (client == "") {
		conflict()
		return
	}
	for i := range current.tabs {
		current.tabs[i].Title = ""
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.generation != generation || t.viewer != "" || t.blocked() && !t.browser || a.isPaused() {
		conflict()
		return
	}
	switch change.Op {
	case "claim":
		if st["state"] != "owner_active" || st["locked"] != true || st["local"] != true {
			conflict()
			return
		}
		previous := t.browser
		t.browser = true
		if a.setTakeBlockedLocked(true) != nil {
			t.browser = previous
			conflict()
			return
		}
		// Keep the invitation key for status, never its authority to claim.
		for k, p := range t.pending {
			if p.browser && p.task == change.Task {
				t.request = k
			}
		}
		clear(t.pending)
		t.freezeLocked()
		t.localBrowser = true
		t.client = rpcCaller{ClientID: client}
		t.bound = takeRequest{browser: true, task: change.Task, taskClient: client, client: t.client}
		b.mu.Lock()
		b.revision++
		b.active, b.task = nil, current.browserTask
		b.mu.Unlock()
		a.cancelRuns("")
		a.lease.clear()
	case "return":
		if change.Task == "" || st["state"] != "ready" || st["locked"] != false || !pageLabel.MatchString(change.Page) ||
			t.blocked() && t.bound.task != "" && (t.bound.task != change.Task || t.bound.taskClient != client) {
			conflict()
			return
		}
		// A repeated receipt after the barrier opened must not reset a later run.
		if t.blocked() {
			t.bound.task, t.bound.taskClient, t.client = change.Task, client, rpcCaller{ClientID: client}
			b.mu.Lock()
			b.active, b.task = nil, current.browserTask
			b.mu.Unlock()
			if a.finishTakeLocked(&takeFrame{Page: change.Page, Tabs: &current.tabs}) != "" {
				conflict()
				return
			}
		}
	default:
		conflict()
		return
	}
	writeControlJSON(w, 200, map[string]bool{"ok": true})
}
