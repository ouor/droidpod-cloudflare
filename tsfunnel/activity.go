package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"os"
	"regexp"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode"
)

// The activity log is what the owner sees under "Recent activity" in the app:
// which client used which tool when, and how it ended, plus the changes to who
// has access. It says nothing about what was on the screen or in a call: no
// argument, text, app name, URL, notification or script code is ever put in
// an entry, and sanitizeActivity, which every entry passes on its way in and
// when the file is loaded, keeps only values from fixed lists (and a cleaned,
// clipped client name).
//
// It lives in <stateDir>/mcp-activity.jsonl, one JSON object per line, and is
// read only over the sealed control API. There is no MCP tool for it.
const (
	activityFileName = "mcp-activity.jsonl"
	// Each group of entries has a limit of its own, so that what can be
	// repeated at will never pushes out what matters more: calls that
	// changed nothing cannot evict an input, no call can evict an access
	// change, and neither can wrong pairing codes, which anyone who reaches
	// the consent page can enter.
	maxActivityInputs  = 400
	maxActivityReads   = 100
	maxActivityEvents  = 100
	maxActivityGuesses = 20
	maxActivity        = maxActivityInputs + maxActivityReads + maxActivityEvents + maxActivityGuesses
	// activityMergeWindow is how long after its last repeat an entry still
	// takes another one.
	activityMergeWindow = 10 * time.Minute

	maxActivityNameRunes = 40
	maxActivityIDLen     = 14
)

// The kinds of entries. activityCall is a tool call; the others are changes
// to who may do what.
const (
	activityCall            = "call"
	activityPaired          = "paired"
	activityPairingFailed   = "pairing_failed"
	activityPairingLocked   = "pairing_locked"
	activityPairingUnlocked = "pairing_unlocked"
	activityOwnerSignedIn   = "owner_signed_in"
	activityClientRevoked   = "client_revoked"
	activityAllRevoked      = "all_revoked"
	activityPaused          = "paused"
	activityResumed         = "resumed"
	activityScriptApproved  = "script_approved"
	activityScriptDenied    = "script_denied"
	activityScriptWithdrawn = "script_withdrawn"
	activityScriptEnabled   = "script_enabled"
	activityScriptDisabled  = "script_disabled"
	activityScriptDeleted   = "script_deleted"
	activityScriptPolicy    = "script_policy_changed"
)

// activityTempFull is the detail of a temporary elevation to full scripting.
const activityTempFull = "temp_full"

// activityDetails lists the kinds of entries and, for each, the details it
// may carry.
var activityDetails = map[string][]string{
	activityCall:            {"list", "get", "save", "delete", "copy", "write", "upload", "download"}, // scripts / files actions
	activityPaired:          {"read", "control"},
	activityPairingFailed:   nil,
	activityPairingLocked:   nil,
	activityPairingUnlocked: nil,
	activityOwnerSignedIn:   nil,
	activityClientRevoked:   nil,
	activityAllRevoked:      nil,
	activityPaused:          nil,
	activityResumed:         nil,
	activityScriptApproved:  nil,
	activityScriptDenied:    nil,
	activityScriptWithdrawn: nil,
	activityScriptEnabled:   nil,
	activityScriptDisabled:  nil,
	activityScriptDeleted:   nil,
	activityScriptPolicy:    {"off", "saved_only", "run_approve_save", "full", activityTempFull},
}

// How a call ended: the outcome of an input, or ok / failed for a call where
// delivery is not a question. A call that delivered input and failed after
// that, such as a script that threw on its second step, is sent_failed.
const (
	activityOK         = "ok"
	activityFailed     = "failed"
	activitySentFailed = "sent_failed"
)

var activityResults = map[string]bool{
	activityOK: true, activityFailed: true, activitySentFailed: true,
	outcomeSent: true, outcomeNotSent: true, outcomeUnknown: true,
}

const (
	activityUnknownTool = "unknown"
	activityOtherCode   = "other"
)

var legacyActivityTools = map[string]bool{
	"phone_request_control":     true,
	"phone_status":              true,
	"phone_get_tree":            true,
	"phone_screenshot":          true,
	"phone_wait":                true,
	"phone_list_apps":           true,
	"phone_notifications":       true,
	"phone_click":               true,
	"phone_clipboard":           true,
	"phone_files":               true,
	"phone_type":                true,
	"phone_scroll":              true,
	"phone_drag":                true,
	"phone_pinch":               true,
	"phone_key":                 true,
	"phone_global_action":       true,
	"phone_open_app":            true,
	"phone_open_url":            true,
	"phone_release":             true,
	"phone_notification_action": true,
	"phone_reply_notification":  true,
	"phone_read_list":           true,
	"phone_update":              true,
	"phone_script":              true,
	"phone_run_script":          true,
	"phone_scripts":             true,
}

// activityCodes are the error codes an entry may carry: the ones the app and
// tsfunnel give themselves. Any other, such as one a script put on an error it
// threw, is recorded as "other".
var activityCodes = func() map[string]bool {
	m := map[string]bool{}
	for _, c := range []string{
		"disabled_by_owner", "android_version", "engine_failed",
		"task_not_found", "page_crashed", "page_not_found", "snapshot_required", "sensitive_field", "blocked_address", "waiting_for_owner", "no_agent", "no_history", "navigation_failed", "navigation_timeout", "page_changed", "page_too_large", "browser_failed", "evaluate_failed", "cdp_failed",
		"type_error", "legacy_script", "legacy_tool", "task_lost", "owner_tab", "page_closed", "stale_ref", "tab_limit", "browser_unavailable", "accessibility_disabled", "action_timeout", "ambiguous_app", "ambiguous_selector", "app_not_found",
		"append_unsupported", "bad_request", "blocked_app",
		"blocked_notification", "blocked_scheme", "bridge_bad_response", "bridge_error", "bridge_interrupted",
		"bridge_timeout", "bridge_unreachable", "bridge_unverified", "busy", "checksum_mismatch", "clipboard_empty", "clipboard_protected", "clipboard_unavailable",
		"deadline_exceeded", "deep_link_not_allowed",
		"device_locked", "duplicate_suspected", "field_changed", "file_id_not_found", "file_too_large", "gallery_failed", "gesture_cancelled", "gesture_rejected", "gesture_timeout",
		"global_action_failed", "ime_action_failed", "ime_changed", "ime_password", "ime_text_incomplete",
		"ime_text_unavailable", "ime_unsupported", "ime_unverified", "in_flight", "insufficient_storage", "internal_error",
		"invalid_args", "invalid_file_type", "invalid_regex", "invalid_state", "invalid_url", "launch_failed", "no_active_window",
		"no_focused_field", "no_handler", "no_ime_action", "no_list", "no_match", "no_pinch_area", "no_screenshot",
		"no_scroll_area", "node_disabled", "not_editable", "not_replyable", "not_scrollable", "not_visible",
		"notification_changed", "notification_gone", "notification_listener_disabled",
		"notification_listener_unbound", "obscured",
		"operation_id_conflict", "out_of_bounds", "owner_control", "paused", "protected_ui", "reached_end", "request_cancelled", "revoked",
		"save_failed", "save_unconfirmed", "screen_off", "screenshot_consent", "screenshot_failed", "screenshot_timeout", "script_changed", "script_delete_failed",
		"script_not_found",
		"script_save_failed", "set_text_failed", "stale_input", "stale_node", "stale_screenshot", "storage_error", "storage_permission_required", "unknown_action", "unknown_selection", "unknown_tool",
		"unsupported", "update_agents_off", "update_cancelled", "update_check_failed", "update_not_official",
		"update_permission_missing", "update_running", "wait_timeout", "wake_failed", activityOtherCode,
	} {
		m[c] = true
	}
	for c := range scriptLogCodes {
		m[c] = true
	}
	for c := range scriptFatalCodes {
		m[c] = true
	}
	return m
}()

// activityEntry is one line of the log. Times are Unix milliseconds.
type activityEntry struct {
	ID int64 `json:"id"`
	// At is when it happened; for an entry that stands for several identical
	// ones, At is the first and LastAt the last of Count.
	At         int64  `json:"at"`
	LastAt     int64  `json:"last_at"`
	Count      int    `json:"count"`
	Kind       string `json:"kind"`
	ClientID   string `json:"client_id,omitempty"`
	ClientName string `json:"client_name,omitempty"`
	Tool       string `json:"tool,omitempty"`
	// Script is the name of a saved script; Steps is how many phone actions
	// a script run took.
	Script     string `json:"script,omitempty"`
	Steps      int    `json:"steps,omitempty"`
	Result     string `json:"result,omitempty"`
	ErrorCode  string `json:"error_code,omitempty"`
	DurationMS int64  `json:"duration_ms,omitempty"`
	Detail     string `json:"detail,omitempty"`
}

// quiet reports whether the entry stands for something that changed nothing
// on the phone or in who has access: a read, a refused input, a wrong code.
// The next identical one only raises its count.
func (e activityEntry) quiet() bool {
	if e.Kind != activityCall {
		return e.Kind == activityPairingFailed || e.Kind == activityPairingLocked
	}
	if e.Tool == "files" && (e.Detail == "list" || e.Detail == "get" || e.Detail == "download") {
		return true
	}
	switch e.Result {
	case activityFailed, outcomeNotSent:
		return true
	case activityOK:
		// A call that sent input ends as one of the outcomes below.
		return e.Detail != "save" && e.Detail != "delete"
	}
	return false
}

// same reports whether two entries differ only in when they happened.
func (e activityEntry) same(o activityEntry) bool {
	return e.Kind == o.Kind && e.ClientID == o.ClientID && e.ClientName == o.ClientName &&
		e.Tool == o.Tool && e.Script == o.Script && e.Steps == o.Steps &&
		e.Result == o.Result && e.ErrorCode == o.ErrorCode && e.Detail == o.Detail
}

// activityLink finds what reads as a link, a host or a package name.
var activityLink = regexp.MustCompile(`(?i)://|www\.|\pL[\pL\pN_-]*\.\pL{2,}`)

// activityName makes a client's name fit to keep and show: whoever registers
// a client chooses it, so line breaks, control and direction-changing
// characters are dropped and the rest is clipped. A name that holds a link is
// not kept at all; the entry then goes by the client's id.
func activityName(s string) string {
	s = strings.Join(strings.Fields(strings.Map(func(r rune) rune {
		switch {
		case unicode.IsSpace(r):
			return ' '
		case !unicode.IsGraphic(r) || r == unicode.ReplacementChar:
			return -1
		}
		return r
	}, s)), " ")
	s = clipRunes(s, maxActivityNameRunes)
	if activityLink.MatchString(s) {
		return ""
	}
	return s
}

// activityClientID keeps the start of a client id, enough to tell two clients
// of the same name apart and to match the one on the Home tab.
func activityClientID(id string) string {
	if len(id) > maxActivityIDLen {
		id = id[:maxActivityIDLen]
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-') {
			return ""
		}
	}
	return id
}

// sanitizeActivity is the only way into the log, from a caller or from the
// file. It reports false for an entry that is not one of the known kinds. The
// strings it keeps are copies: a part of a string keeps all of it in memory,
// and these are parts of what a client sent.
func sanitizeActivity(e activityEntry) (activityEntry, bool) {
	details, known := activityDetails[e.Kind]
	if !known || e.At <= 0 {
		return activityEntry{}, false
	}
	if e.ClientName == e.ClientID {
		e.ClientName = ""
	}
	e.ClientID = strings.Clone(activityClientID(e.ClientID))
	e.ClientName = strings.Clone(activityName(e.ClientName))
	if !scriptNamePattern.MatchString(e.Script) {
		e.Script = ""
	}
	e.Script = strings.Clone(e.Script)
	detail := ""
	for _, d := range details {
		if e.Detail == d {
			detail = d
		}
	}
	e.Detail = detail
	if e.Kind == activityCall {
		if _, ok := toolActions[e.Tool]; !ok && !legacyActivityTools[e.Tool] {
			e.Tool = activityUnknownTool
		}
		if !activityResults[e.Result] {
			e.Result = activityFailed
		}
		if e.ErrorCode != "" && !activityCodes[e.ErrorCode] {
			e.ErrorCode = activityOtherCode
		}
	} else {
		e.Tool, e.Result, e.ErrorCode, e.Steps, e.DurationMS = "", "", "", 0, 0
	}
	e.Steps = max(e.Steps, 0)
	e.DurationMS = max(e.DurationMS, 0)
	e.Count = max(e.Count, 1)
	e.LastAt = max(e.LastAt, e.At)
	return e, true
}

// activityGroup is one of the groups of entries with a limit of its own, the
// one that happened last at the end.
type activityGroup struct {
	entries []activityEntry
	limit   int
}

// activityLog holds the entries in memory and appends every change to the
// file. A later line with the same id replaces an earlier one, so raising a
// count is an append too; the file is rewritten, which also drops the entries
// that fell out of their group, once it has grown to twice what it can hold.
// It takes no other lock, and a failure to write never fails the call that is
// being recorded. Its methods do nothing on nil.
type activityLog struct {
	mu                             sync.Mutex
	path                           string
	now                            func() time.Time
	inputs, reads, events, guesses activityGroup
	nextID                         int64
	// loaded is false while the file is there but could not be read. It is
	// then left as it is, and read again before the next write.
	loaded bool
	// lines is how many lines the file holds. rewrite asks for a clean file
	// before anything is appended: the last one could not be read in full,
	// or a write to it failed half way.
	lines   int
	rewrite bool
	failing bool
}

func newActivityLog(path string, now func() time.Time) *activityLog {
	l := &activityLog{path: path, now: now}
	l.resetLocked()
	l.mu.Lock()
	defer l.mu.Unlock()
	if err := l.loadLocked(); err != nil {
		log.Printf("[Activity] The activity log could not be read yet; it is left as it is")
	}
	return l
}

func (l *activityLog) resetLocked() {
	l.inputs = activityGroup{limit: maxActivityInputs}
	l.reads = activityGroup{limit: maxActivityReads}
	l.events = activityGroup{limit: maxActivityEvents}
	l.guesses = activityGroup{limit: maxActivityGuesses}
	l.nextID, l.lines, l.rewrite = 1, 0, false
}

func (l *activityLog) groups() []*activityGroup {
	return []*activityGroup{&l.inputs, &l.reads, &l.events, &l.guesses}
}

func (l *activityLog) groupOf(e activityEntry) *activityGroup {
	switch {
	case e.Kind == activityCall && e.quiet():
		return &l.reads
	case e.Kind == activityCall:
		return &l.inputs
	case e.quiet():
		return &l.guesses
	}
	return &l.events
}

// put adds e as the latest of its group, which drops the oldest when full.
func (g *activityGroup) put(e activityEntry) {
	g.entries = append(g.entries, e)
	if excess := len(g.entries) - g.limit; excess > 0 {
		g.entries = append([]activityEntry(nil), g.entries[excess:]...)
	}
}

// loadLocked reads the file. Lines that cannot be used, such as one cut short
// by a power loss, are left out; the others are kept. Entries recorded while
// the file could not be read follow the ones in it.
func (l *activityLog) loadLocked() error {
	raw, err := os.ReadFile(l.path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	recorded := l.allLocked()
	l.resetLocked()
	l.loaded = true
	byID := map[int64]activityEntry{}
	skipped := 0
	for line := range bytes.SplitSeq(raw, []byte("\n")) {
		if len(bytes.TrimSpace(line)) == 0 {
			continue
		}
		l.lines++
		var e activityEntry
		ok := json.Unmarshal(line, &e) == nil && e.ID > 0
		if ok {
			e, ok = sanitizeActivity(e)
		}
		if !ok {
			skipped++
			continue
		}
		byID[e.ID] = e
		l.nextID = max(l.nextID, e.ID+1)
	}
	stored := make([]activityEntry, 0, len(byID))
	for _, e := range byID {
		stored = append(stored, e)
	}
	sortActivity(stored)
	for _, e := range stored {
		l.groupOf(e).put(e)
	}
	for _, e := range recorded {
		e.ID = l.nextID
		l.nextID++
		l.groupOf(e).put(e)
	}
	if skipped > 0 {
		log.Printf("[Activity] %d unreadable line(s) were left out of the activity log", skipped)
	}
	l.rewrite = skipped > 0 || len(recorded) > 0 || (len(raw) > 0 && raw[len(raw)-1] != '\n')
	return nil
}

// sortActivity puts the latest last.
func sortActivity(entries []activityEntry) {
	sort.Slice(entries, func(i, j int) bool {
		if entries[i].LastAt != entries[j].LastAt {
			return entries[i].LastAt < entries[j].LastAt
		}
		return entries[i].ID < entries[j].ID
	})
}

// allLocked returns a copy of every entry, the latest last.
func (l *activityLog) allLocked() []activityEntry {
	out := []activityEntry{}
	for _, g := range l.groups() {
		out = append(out, g.entries...)
	}
	sortActivity(out)
	return out
}

// add records e. A quiet entry raises the count of an identical recent one,
// so repeating reads, one or a few in turn, takes no room.
func (l *activityLog) add(e activityEntry) {
	if l == nil {
		return
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now().UnixMilli()
	if e.At <= 0 {
		e.At = now
	}
	e.LastAt, e.Count = now, 1
	e, ok := sanitizeActivity(e)
	if !ok {
		return
	}
	g := l.groupOf(e)
	if e.quiet() {
		for i := len(g.entries) - 1; i >= 0; i-- {
			prev := g.entries[i]
			if now-prev.LastAt > activityMergeWindow.Milliseconds() {
				break
			}
			if prev.same(e) {
				e.ID, e.At, e.Count = prev.ID, prev.At, prev.Count+1
				g.entries = append(g.entries[:i], g.entries[i+1:]...)
				break
			}
		}
	}
	if e.ID == 0 {
		e.ID = l.nextID
		l.nextID++
	}
	g.put(e)
	l.reportLocked(l.storeLocked(e))
}

func (l *activityLog) storeLocked(e activityEntry) error {
	if !l.loaded {
		// This takes in e and whatever else was recorded meanwhile.
		if err := l.loadLocked(); err != nil {
			return err
		}
		return l.rewriteLocked()
	}
	if l.rewrite || l.lines >= 2*maxActivity {
		return l.rewriteLocked()
	}
	line, err := json.Marshal(e)
	if err != nil {
		return err
	}
	// Until the whole line is in, the file may end in half of one.
	l.rewrite = true
	f, err := os.OpenFile(l.path, os.O_WRONLY|os.O_CREATE|os.O_APPEND, 0600)
	if err != nil {
		return err
	}
	_, err = f.Write(append(line, '\n'))
	if err == nil && e.Kind != activityCall {
		// An access change is rare and worth a sync; a tool call is not.
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	l.rewrite = false
	l.lines++
	return nil
}

func (l *activityLog) rewriteLocked() error {
	var b bytes.Buffer
	enc := json.NewEncoder(&b)
	entries := l.allLocked()
	for _, e := range entries {
		if err := enc.Encode(e); err != nil {
			return err
		}
	}
	if err := writeFileAtomic(l.path, b.Bytes()); err != nil {
		l.rewrite = true
		return err
	}
	l.rewrite = false
	l.lines = len(entries)
	return nil
}

// reportLocked logs the first of a row of failed writes.
func (l *activityLog) reportLocked(err error) {
	if err != nil && !l.failing {
		log.Printf("[Activity] The activity log could not be written: %v", err)
	}
	l.failing = err != nil
}

// list returns every entry, the latest first.
func (l *activityLog) list() []activityEntry {
	if l == nil {
		return []activityEntry{}
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	out := l.allLocked()
	slices.Reverse(out)
	return out
}

// activitySummary is what the control status says about the log.
type activitySummary struct {
	// LastAt and LastClient are the latest tool call; 0 and "" without one.
	LastAt     int64  `json:"last_at"`
	LastClient string `json:"last_client"`
}

func (l *activityLog) summary() activitySummary {
	var s activitySummary
	if l == nil {
		return s
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	for _, g := range []*activityGroup{&l.inputs, &l.reads} {
		if len(g.entries) == 0 {
			continue
		}
		if e := g.entries[len(g.entries)-1]; e.LastAt >= s.LastAt {
			s = activitySummary{LastAt: e.LastAt, LastClient: e.ClientName}
			if s.LastClient == "" {
				s.LastClient = e.ClientID
			}
		}
	}
	return s
}

// clear empties the log. The file goes first: if it cannot be emptied, the
// entries stay, so the app never says they are gone while they are on disk.
func (l *activityLog) clear() error {
	if l == nil {
		return nil
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if err := writeFileAtomic(l.path, nil); err != nil {
		return err
	}
	l.resetLocked()
	l.loaded, l.failing = true, false
	return nil
}

// recordEvent adds an access change. clientID may be "" when no client is
// involved. It writes to the disk, so it comes after whatever the change has
// to stop or cut off.
func (a *App) recordEvent(kind, clientID, clientName, script, detail string) {
	a.activity.add(activityEntry{Kind: kind, ClientID: clientID, ClientName: clientName, Script: script, Detail: detail})
}

// Keep old activity values readable, but all new pairings have full access.
func (a *App) recordPaired(clientID, clientName string) {
	a.recordEvent(activityPaired, clientID, clientName, "", "control")
}

// callNote collects, while a tools/call runs, what its answer does not say
// reliably. It travels in the call's context and is only used by that call.
type callNote struct {
	// script is the saved script the call was about, as it is saved.
	script string
	// code is why the call failed, where the answer's error_code may be one
	// a script made up (an error it threw) or is missing (a screen that
	// could not be read).
	code string
}

type callNoteKey struct{}

// noteFrom returns the note of the call ctx belongs to. Outside of one, what
// is written to it is lost.
func noteFrom(ctx context.Context) *callNote {
	if n, ok := ctx.Value(callNoteKey{}).(*callNote); ok {
		return n
	}
	return &callNote{}
}

// noteScreenError notes the error of a screen that could not be read: the
// answer of get_tree carries it inside the screen, not as its error_code.
func noteScreenError(ctx context.Context, res json.RawMessage) {
	var m struct {
		Screen struct {
			Error string `json:"error"`
		} `json:"screen"`
	}
	if json.Unmarshal(res, &m) == nil {
		noteFrom(ctx).code = m.Screen.Error
	}
}

// startCall notes a tools/call and returns the context to run it in and the
// function that records it, with its answer, once it has ended. Nothing is
// taken from args but the scripts action.
func (a *App) startCall(ctx context.Context, name string, args map[string]any) (context.Context, func(answer map[string]any)) {
	note := &callNote{}
	caller, _ := callerFromContext(ctx)
	started := a.now()
	return context.WithValue(ctx, callNoteKey{}, note), func(answer map[string]any) {
		e := activityEntry{Kind: activityCall, At: started.UnixMilli(), Tool: name, Script: note.script,
			ClientID: caller.ClientID, ClientName: caller.ClientName,
			DurationMS: a.now().Sub(started).Milliseconds()}
		e.Result, e.ErrorCode, e.Steps = callOutcome(answer)
		if note.code != "" {
			e.ErrorCode = note.code
			if e.Result == activityOK {
				e.Result = activityFailed
			}
		}
		if _, known := toolActions[name]; !known && e.ErrorCode != "legacy_tool" {
			e.ErrorCode = "unknown_tool"
		}
		if name == "scripts" || name == "files" {
			e.Detail = optString(args, "action")
		}
		a.activity.add(e)
	}
}

// callOutcome reads how a call ended from its answer. The text of a tool
// result starts with the JSON fields of the result, except when there is
// nothing but a screen to show.
func callOutcome(resp map[string]any) (result, code string, steps int) {
	res, _ := resp["result"].(map[string]any)
	if res == nil {
		return activityFailed, "", 0
	}
	var m struct {
		OK        *bool  `json:"ok"`
		Outcome   string `json:"outcome"`
		ErrorCode string `json:"error_code"`
		Calls     int    `json:"calls"`
	}
	content, _ := res["content"].([]map[string]any)
	for _, c := range content {
		if text, ok := c["text"].(string); ok {
			_ = json.NewDecoder(strings.NewReader(text)).Decode(&m)
			break
		}
	}
	isError, _ := res["isError"].(bool)
	failed := isError || m.ErrorCode != "" || m.OK != nil && !*m.OK
	switch {
	case m.Outcome == outcomeUnknown:
		result = outcomeUnknown
	case m.Outcome == outcomeSent && failed:
		result = activitySentFailed
	case m.Outcome == outcomeSent:
		result = outcomeSent
	case m.Outcome == outcomeNotSent && failed:
		result = outcomeNotSent
	case failed:
		result = activityFailed
	default:
		// Also a call that had no input to send, such as reading a list that
		// fits on the screen.
		result = activityOK
	}
	return result, m.ErrorCode, m.Calls
}

// controlActivity is GET /control/activity: the whole log, latest first.
func (a *App) controlActivity(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return
	}
	writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "entries": a.activity.list()})
}

// controlActivityClear is POST /control/activity-clear. Only the app can ask
// for it.
func (a *App) controlActivityClear(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return
	}
	if err := a.activity.clear(); err != nil {
		log.Printf("[Control] the activity log could not be cleared: %v", err)
		writeControlJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "persist_failed"})
		return
	}
	log.Printf("[Control] activity log cleared")
	writeControlJSON(w, http.StatusOK, map[string]any{"ok": true})
}
