package main

import (
	"context"
	"encoding/json"
	"maps"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/dop251/goja"
)

var pageLabel = regexp.MustCompile(pagePattern)
var webRef = regexp.MustCompile("^@[1-9][0-9]{0,15}$")
var webKeys = []string{"Enter", "Tab", "Escape", "Backspace", "Delete", "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "Home", "End", "PageUp", "PageDown", "Space"}
var cdpMethod = regexp.MustCompile(`^[A-Z][A-Za-z]{0,49}\.[a-z][A-Za-z]{0,79}$`)

// Android measures the script, its argument and DevTools parameters too.
const maxPageScriptBytes = 64 << 10

// Match BrowserSessionManager. Only an explicit inventory or owner view
// carries all labels. Repeated task receipts stay small.
const maxBrowserTabs = 10_000
const maxSummaryTabs = 50

type browserTab struct {
	Label    string `json:"label"`
	OpenedBy string `json:"openedBy"`
	Title    string `json:"title,omitempty"`
	Opener   string `json:"opener,omitempty"`
}

// Android binds each live task to its client. The Go reservation
// serializes runs without holding a mutex over compilation, JS or RPC.
type browserCoordinator struct {
	mu        sync.Mutex
	cleanupMu sync.Mutex
	cleanup   bool
	revision  uint64
	active    *browserRun
	task      browserTask
}
type browserTask struct {
	client, id, page string
	tabs             []browserTab
	recent           []browserTab // bounded Android summary, even after browser.tabs()
	tabCount         int          // nonzero when Android truncated the summary
	pending          time.Time
	fresh            bool
	started          bool
}
type browserRun struct {
	browserTask
	b        *browserCoordinator
	newPages []string
	blocked  float64
	opening  bool
}

func (b *browserCoordinator) interrupt(client string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.revision++
	if client == "" || b.active != nil && b.active.client == client {
		b.active = nil
	}
	if client == "" || b.task.client == client {
		b.task = browserTask{}
	}
}
func (a *App) reserveBrowser(c rpcCaller, id string) (*browserRun, *phoneError) {
	b := &a.browser
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.active != nil || b.cleanup {
		return nil, &phoneError{outcomeNotSent, "busy", "Browser task in use."}
	}
	if !b.task.pending.IsZero() || b.task.id != "" && (b.task.client != c.ClientID || id == "") {
		return nil, &phoneError{outcomeNotSent, "busy", "Browser task in use or waiting for the owner. Check status."}
	}
	if c.ClientID == "" || id != b.task.id {
		return nil, &phoneError{outcomeNotSent, "task_lost", "Check status. No such live browser task."}
	}
	r := &browserRun{b: b, browserTask: b.task}
	r.tabs = slices.Clone(r.tabs)
	if id == "" {
		r.client = c.ClientID
	}
	b.revision++
	b.active = r
	return r, nil
}
func (r *browserRun) valid() bool { r.b.mu.Lock(); defer r.b.mu.Unlock(); return r.b.active == r }
func (r *browserRun) finish() {
	r.b.mu.Lock()
	defer r.b.mu.Unlock()
	if r.b.active != r {
		return
	}
	r.b.active = nil
	if r.started {
		r.b.task = r.browserTask
	} else {
		r.b.task = browserTask{}
	}
}
func (t browserTask) tab(label string) (browserTab, bool) {
	for _, v := range t.tabs {
		if v.Label == label {
			return v, true
		}
	}
	return browserTab{}, false
}
func (t browserTask) summary() map[string]any {
	state := "ready"
	if !t.pending.IsZero() {
		state = "pending"
	}
	// Owner receipts include titles, even for a pending direct takeover.
	rows := t.tabs
	if t.tabCount > 0 {
		rows = t.recent
	}
	count := max(t.tabCount, len(rows))
	if len(rows) > maxSummaryTabs {
		rows = rows[len(rows)-maxSummaryTabs:]
	}
	tabs := slices.Clone(rows)
	if active, ok := t.tab(t.page); ok && count > maxSummaryTabs && len(tabs) > 0 {
		index := slices.IndexFunc(tabs, func(tab browserTab) bool { return tab.Label == active.Label })
		if index < 0 {
			index = len(tabs) - 1
		}
		copy(tabs[1:], tabs[:index])
		tabs[0] = active
	}
	for i := range tabs {
		tabs[i].Title = ""
	}
	m := map[string]any{"task_id": t.id, "state": state, "tabs": tabs}
	if count > len(tabs) {
		m["tab_count"] = count
	}
	if t.page != "" {
		m["page"] = t.page
	}
	if t.fresh {
		m["snapshot_required"] = true
		m["returnedPage"] = t.page
	}
	return m
}
func (r *browserRun) addSummary(out map[string]any) {
	if !r.started {
		return
	}
	m := r.summary()
	if r.newPages == nil {
		r.newPages = []string{}
	}
	m["newPages"] = r.newPages
	if r.blocked > 0 {
		m["blockedPopups"] = r.blocked
	}
	out["task"] = m
	out["task_id"] = r.id
}
func (t browserTask) params(page string) map[string]any {
	p := map[string]any{}
	if t.id != "" {
		p["task_id"] = t.id
	}
	if page != "" {
		p["page"] = page
	}
	return p
}

// While phone work or local JS runs, Android sees no browser operations.
// Bind the timer to this run and this immutable task id. Passive status
// queries must neither extend idle expiry nor consume popup receipts here.
func (s *scriptRun) keepBrowserAlive(id string) {
	go func() {
		tick := time.NewTicker(3 * time.Minute)
		defer tick.Stop()
		for {
			select {
			case <-s.ctx.Done():
				return
			case <-tick.C:
				if !s.preflight("browser") {
					return
				}
				_, pe := s.a.browserCall(s.ctx, s.opts.Caller, "browser_touch", map[string]any{"task_id": id})
				if pe != nil && lostTask(pe.Code) {
					s.stop(pe.Code, pe.Msg, "browser")
					return
				}
			}
		}
	}()
}

func (s *scriptRun) browserObject(label string) (*goja.Object, error) {
	obj := s.vm.CreateObject(nil)
	receiver := "browser"
	if label != "" {
		receiver = "page"
		if err := obj.DefineDataProperty("label", s.vm.ToValue(label), goja.FLAG_FALSE, goja.FLAG_FALSE, goja.FLAG_TRUE); err != nil {
			return nil, err
		}
	}
	for _, o := range operations {
		if o.receiver != receiver {
			continue
		}
		fn := func(c goja.FunctionCall) goja.Value { return s.webCall(o, label, c) }
		if err := obj.DefineDataProperty(o.name, s.vm.ToValue(fn), goja.FLAG_FALSE, goja.FLAG_FALSE, goja.FLAG_FALSE); err != nil {
			return nil, err
		}
	}
	return obj, nil
}
func validWebTarget(v any) bool {
	switch v := v.(type) {
	case string:
		return webRef.MatchString(v)
	case map[string]any:
		if len(v) == 1 {
			if ref, ok := v["ref"].(string); ok {
				return webRef.MatchString(ref)
			}
			return optString(v, "css") != ""
		}
		return len(v) == 2 && optString(v, "role") != "" && optString(v, "name") != ""
	}
	return false
}
func (s *scriptRun) webCall(o operation, label string, c goja.FunctionCall) goja.Value {
	name := o.receiver + "." + o.name
	if !s.preflight(name) {
		return goja.Undefined()
	}
	r := s.opts.Task
	fail := func(code, msg string) { s.throw(name, code, outcomeNotSent, msg, nil) }
	invalid := func() { fail("invalid_args", "Expected "+o.method()) }
	p := r.params(label)
	minArgs, maxArgs := 0, 0
	if o.key != "" {
		minArgs, maxArgs = 1, 1
	}
	switch o.name {
	case "open", "wait", "scroll", "evaluate", "cdp":
		maxArgs = 2
	case "type":
		minArgs, maxArgs = 2, 2
	case "paste":
		minArgs = 0
	}
	if len(c.Arguments) < minArgs || len(c.Arguments) > maxArgs {
		invalid()
	}
	if o.key != "" && len(c.Arguments) > 0 {
		v := c.Argument(0)
		if o.key == "target" && !goja.IsString(v) {
			p[o.key] = s.objArg(name, o.control, v)
		} else {
			if !goja.IsString(v) {
				invalid()
			}
			p[o.key] = v.String()
		}
	}
	if o.name == "evaluate" || o.name == "cdp" {
		if msg := s.pageCode(name, p, c.Argument(1)); msg != "" {
			fail("invalid_args", msg)
		}
	} else if maxArgs == 2 {
		opts := s.objArg(name, o.control, c.Argument(1))
		for k, v := range opts {
			switch {
			case o.name == "open" && k == "mode" && (v == "desktop" || v == "mobile"):
			case (o.name == "scroll" || o.name == "type") && k == "target":
			case o.name == "type" && k == "submit":
				if _, ok := v.(bool); !ok {
					invalid()
				}
			case o.name == "wait" && k == "state" && (v == "visible" || v == "hidden"):
			case o.name == "wait" && k == "timeout_ms":
				if n, ok := wholeNumber(v); !ok || n < 0 || n > 30000 {
					invalid()
				}
			default:
				invalid()
			}
			p[k] = v
		}
	}
	if target, supplied := p["target"]; (supplied || o.name == "type") && !validWebTarget(target) {
		fail("invalid_args", webTargetGuide)
	}
	if o.name == "press" && !slices.Contains(webKeys, optString(p, "key")) {
		invalid()
	}
	if o.name == "page" && !pageLabel.MatchString(optString(p, "page")) {
		invalid()
	}
	if o.name == "scroll" && p["direction"] != "up" && p["direction"] != "down" {
		invalid()
	}
	if o.name == "open" && p["mode"] == nil {
		p["mode"] = "mobile"
	}
	if o.name == "wait" {
		if p["state"] == nil {
			p["state"] = "visible"
		}
		if p["timeout_ms"] == nil {
			p["timeout_ms"] = 10000
		}
	}
	if o.name == "resize" && p["mode"] != "desktop" && p["mode"] != "mobile" {
		invalid()
	}
	if o.key == "url" {
		if pe := s.a.checkDestination(p["url"].(string), true); pe != nil {
			if pe.Code == "protected_ui" {
				s.stop(pe.Code, pe.Msg, name)
				return goja.Undefined()
			}
			fail(pe.Code, pe.Msg)
		}
	}
	if !r.started && o.name != "open" {
		fail("task_lost", "Supply task_id or start a new task with browser.open.")
	}
	// Only Android knows whether the returned tab is asleep. Let it check
	// whether the client can replace or discard it without a snapshot.
	recoverTab := label == r.page && (o.name == "goto" || o.name == "close")
	if r.fresh && o.control && !recoverTab {
		fail("snapshot_required", "Snapshot the returned page before input.")
	}
	if label != "" {
		tab, ok := r.tab(label)
		// An older handle can fall out of the recent list. Android still
		// checks the exact task, label and owner-only close restriction.
		if !ok && r.tabCount == 0 {
			fail("page_closed", "Resolve a surviving page using browser.tabs().")
		}
		if o.name == "close" && tab.OpenedBy == "owner" {
			fail("owner_tab", "Only the owner may close this tab.")
		}
	}
	r.opening = o.name == "open" && !r.started
	selected := optString(p, "page")
	if o.action == "browser_tabs" {
		delete(p, "page")
	}
	m := s.call(name, o.action, o.control, p)
	if m == nil {
		return goja.Undefined()
	}
	bad := func() goja.Value {
		if o.control {
			s.uncertain = true
		}
		s.stop("bridge_bad_response", "Invalid browser receipt. Check status.", name)
		return goja.Undefined()
	}
	if m["ok"] != true {
		return bad()
	}
	if m["task"] != nil {
		if !r.observe(m["task"]) {
			return bad()
		}
	} else if m["outcome"] != outcomeSent || o.name == "open" {
		return bad()
	}
	if page, ok := m["page"]; ok && label != "" && page != label {
		return bad()
	}
	if tabs, ok := m["tabs"]; ok {
		if !r.updateTabs(tabs, true) {
			return bad()
		}
	}
	if popups, ok := m["popups"]; ok {
		if !r.updateTabs(popups, false) {
			return bad()
		}
	}
	if o.name == "snapshot" || o.name == "find" {
		nodes, ok := m["nodes"].([]any)
		if !ok {
			return bad()
		}
		for i, v := range nodes {
			n, ok := v.(map[string]any)
			if !ok {
				return bad()
			}
			role, hasRole := n["role"].(string)
			text, hasName := n["name"].(string)
			if !hasRole || !hasName {
				return bad()
			}
			clean := map[string]any{"role": role, "name": text}
			if ref, present := n["ref"]; present {
				value, ok := ref.(string)
				if !ok || !webRef.MatchString(value) {
					return bad()
				}
				clean["ref"] = value
			}
			for _, k := range []string{"checked", "disabled", "href", "value"} {
				if x, has := n[k]; has {
					_, flag := x.(bool)
					_, str := x.(string)
					if (k == "checked" || k == "disabled") && !flag || (k == "value" || k == "href") && !str {
						return bad()
					}
					clean[k] = x
				}
			}
			nodes[i] = clean
		}
	}
	if o.name == "page" && m["tabs"] == nil {
		return bad()
	}
	switch o.name {
	case "open", "page":
		page := selected
		if o.name == "open" {
			page = optString(m, "page")
			if _, ok := r.tab(page); !ok {
				return bad()
			}
			r.page = page
			if r.opening {
				s.keepBrowserAlive(r.id)
			}
		}
		if _, ok := r.tab(page); !ok {
			fail("page_closed", "Use browser.tabs() to find surviving labels.")
		}
		obj, err := s.browserObject(page)
		if err != nil {
			return bad()
		}
		return obj
	case "tabs":
		if m["tabs"] == nil {
			return bad()
		}
		return s.vm.ToValue(m["tabs"])
	case "close":
		r.tabs = slices.DeleteFunc(r.tabs, func(t browserTab) bool { return t.Label == label })
		if r.page == label {
			r.page = ""
			r.fresh = false
		}
	case "goto", "snapshot":
		url, hasURL := m["url"].(string)
		title, hasTitle := m["title"].(string)
		if !hasURL || !hasTitle {
			return bad()
		}
		if o.name == "goto" {
			return s.vm.ToValue(map[string]any{"url": url, "title": title})
		}
		if _, alive := r.tab(r.page); label == r.page || !alive {
			r.page = label
			r.fresh = false
		}
		return s.vm.ToValue(map[string]any{"url": url, "title": title, "nodes": m["nodes"], "page": label, "truncated": m["truncated"] == true})
	case "find":
		return s.vm.ToValue(m["nodes"])
	case "readField":
		value, ok := m["value"].(string)
		if !ok {
			return bad()
		}
		return s.vm.ToValue(value)
	case "evaluate", "cdp":
		raw, present := m["json"]
		if m["outcome"] != outcomeSent || o.name == "cdp" && !present {
			return bad()
		}
		if !present {
			return goja.Undefined()
		}
		text, ok := raw.(string)
		if !ok || len(text) > 256<<10 || o.name == "evaluate" && len(text) > maxPageScriptBytes {
			return bad()
		}
		// Parsed in the VM: plain objects with their keys in the page's order.
		value, err := s.jsonParse(goja.Undefined(), s.vm.ToValue(text))
		if err != nil {
			return bad()
		}
		return value
	case "click", "type", "press", "paste":
		if m["popups"] == nil {
			m["popups"] = []any{}
		}
		receipt := map[string]any{"popups": m["popups"]}
		if n, ok := wholeNumber(m["blockedPopups"]); ok && n > 0 {
			receipt["blockedPopups"] = n
		}
		return s.vm.ToValue(receipt)
	}
	return goja.Undefined()
}

// pageCode checks what evaluate and cdp hand to the page as it is, and adds
// the second argument to p. It returns what is wrong, never quoting any of it.
func (s *scriptRun) pageCode(name string, p map[string]any, v goja.Value) string {
	key := "arg"
	if method, ok := p["method"].(string); ok {
		key = "params"
		if !cdpMethod.MatchString(method) {
			return "method is the name of a DevTools method, like DOM.getDocument."
		}
	} else if script := optString(p, "script"); strings.TrimSpace(script) == "" || len(script) > maxPageScriptBytes {
		return "script is required, up to 64 KiB."
	}
	if goja.IsUndefined(v) {
		return ""
	}
	if key == "params" {
		e := s.newExporter(maxPageScriptBytes + maxExportEntries*24) // exact encoded size checked below
		e.jsonParams = true
		e.rejectUndefinedKeys = map[string]bool{}
		x, err := e.export(v)
		obj, ok := x.(map[string]any)
		if err != nil || !ok {
			return "params must be a plain object containing JSON data, up to 64 KiB, 4096 entries and 16 levels."
		}
		p[key] = obj
	} else {
		arg, err := s.exportJSON(v, maxPageScriptBytes)
		if err != nil || arg == nil && !goja.IsNull(v) {
			return "arg must be JSON data, up to 64 KiB, 4096 entries and 16 levels."
		}
		p[key] = arg
	}
	if len(compactJSON(p[key])) > maxPageScriptBytes {
		return key + " is up to 64 KiB."
	}
	return ""
}

func (r *browserRun) updateTabs(raw any, replace bool) bool {
	rows, ok := raw.([]any)
	if !ok || len(rows) > maxBrowserTabs {
		return false
	}
	var tabs []browserTab
	data, err := json.Marshal(raw)
	if err != nil || json.Unmarshal(data, &tabs) != nil || tabs == nil {
		return false
	}
	// Validate and merge in linear time even for the full inventory.
	previous := make(map[string]string, len(r.tabs))
	for _, t := range r.tabs {
		previous[t.Label] = t.OpenedBy
	}
	next := make([]browserTab, 0, len(tabs))
	seen := make(map[string]bool, len(tabs))
	if !replace {
		next = append(next, r.tabs...)
		for _, t := range next {
			seen[t.Label] = true
		}
	}
	for _, t := range tabs {
		if !pageLabel.MatchString(t.Label) || t.Opener != "" && !pageLabel.MatchString(t.Opener) || t.OpenedBy != "site" && t.OpenedBy != "agent" && t.OpenedBy != "owner" {
			return false
		}
		if prev, ok := previous[t.Label]; ok && prev != t.OpenedBy {
			return false
		}
		if seen[t.Label] {
			if replace {
				return false
			}
			continue
		}
		seen[t.Label] = true
		next = append(next, t)
	}
	if len(next) > maxBrowserTabs {
		return false
	}
	// Expose only documented tab fields to the VM.
	for i, t := range tabs {
		entry := map[string]any{"label": t.Label, "openedBy": t.OpenedBy}
		if t.Opener != "" {
			entry["opener"] = t.Opener
		}
		rows[i] = entry
	}
	r.tabs = next
	if _, ok := r.tab(r.page); !ok && !r.fresh {
		r.page = ""
	}
	return true
}

func (a *App) browserTool(ctx context.Context, id any, name string, args map[string]any, c rpcCaller) map[string]any {
	a.expireInvitations()
	if name == "release" && a.cancelInvitation(c.ClientID, optString(args, "task_id")) {
		a.flushInviteEnd()
		a.browser.mu.Lock()
		pending := a.browser.cleanup
		a.browser.mu.Unlock()
		if pending {
			return refused(id, "busy", "The invitation was cancelled. Check status while the browser closes.")
		}
		return scriptToolResult(id, map[string]any{"released": true, "invitation_cancelled": true})
	}
	r, pe := a.reserveBrowser(c, optString(args, "task_id"))
	if pe != nil {
		return errorResult(id, true, pe)
	}
	defer r.finish()
	page := optString(args, "page")
	if name != "release" {
		if _, ok := r.tab(page); !ok && r.tabCount == 0 && !(r.fresh && page == r.page) {
			return refused(id, "page_closed", "Choose a live page from browser.tabs().")
		}
	}
	if name == "request_control" {
		if pe := a.browserReady(ctx, c, r); pe != nil {
			return errorResult(id, true, pe)
		}
		// The pending invitation must carry a confirmed label, including
		// when it points outside the latest Android summary.
		if _, ok := r.tab(page); !ok && r.tabCount > 0 {
			all, err := a.browserCall(ctx, c, "browser_tabs", r.params(""))
			if err != nil {
				return errorResult(id, true, err)
			}
			if !r.valid() || !r.updateTabs(all["tabs"], true) {
				return refused(id, "bridge_bad_response", "Invalid tab inventory.")
			}
			if _, ok := r.tab(page); !ok {
				return refused(id, "page_closed", "Choose a live page from browser.tabs().")
			}
		}
		return a.inviteBrowser(ctx, id, c, r, page)
	}
	result, pe := a.browserCall(ctx, c, "browser_"+name, r.params(page))
	if !r.valid() {
		return ownerBusy(id, true)
	}
	if pe != nil {
		if lostTask(pe.Code) {
			r.forget()
		}
		return errorResult(id, true, pe)
	}
	if name == "release" {
		r.forget()
		return scriptToolResult(id, map[string]any{"released": true, "owner_tabs": result["owner_tabs"]})
	}
	if !r.observe(result["task"]) {
		return refused(id, "bridge_bad_response", "Invalid browser task.")
	}
	raw, _ := json.Marshal(result)
	image, meta := screenshotContent(raw)
	width, wOK := wholeNumber(meta["image_width"])
	height, hOK := wholeNumber(meta["image_height"])
	if image == nil || !wOK || width < 1 || !hOK || height < 1 || result["error_code"] != nil {
		return refused(id, "screenshot_failed", "No browser image available.")
	}
	maps.DeleteFunc(meta, func(k string, v any) bool { return k != "image_width" && k != "image_height" })
	meta["task_id"], meta["page"], meta["target"] = r.id, page, "browser"
	// A viewport reference is display-only. Never export a phone screenshot_id
	// or a transferable file handle for the browser profile.
	ref := optString(result, "screenshot_id")
	if ref == "" {
		ref = randomB64(16)
	}
	meta["reference"] = "browser_" + ref
	meta["expires_in"] = 60
	meta["note"] = `Browser viewport only. Use a page.snapshot() ref like "@5" or {ref:"@5"} for input.`
	return imageResult(id, image, marshalResult(meta))
}
