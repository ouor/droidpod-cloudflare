package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"math/big"
	"reflect"
	"runtime/metrics"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/dlclark/regexp2/v2"
	"github.com/dop251/goja"
	"github.com/dop251/goja/parser"
)

// A script is plain synchronous JavaScript run by goja, a pure-Go engine.
// It sees ECMAScript built-ins and the phone functions below, nothing else:
// no file, network, process, environment or timer. Every phone function is
// one call over the same RPC the MCP tools use, so the phone side applies
// the same guards (Sensitive App Guard, DroidPod's own screen, pause).
//
// Some failures end the script where it stands, and a try/catch in the
// script cannot stop that: the time limit, a cancelled request, pause, an
// input whose delivery is unknown, and the error codes in
// scriptFatalCodes. Anything else a phone function reports is thrown as a JS
// Error with code, outcome, hint and result, which a script may catch.

const (
	// failureReadBudget bounds the one screen read taken after a script
	// fails, when the failing step brought no screen of its own.
	failureReadBudget    = 3 * time.Second
	minFailureReadBudget = time.Second
	failureReadMaxNodes  = 60
	maxScreenSummary     = 8 << 10
	maxScriptSleep       = 5 * time.Second
	maxScriptLogLines    = 200
	maxScriptLogBytes    = 16 << 10
	maxScriptOutputs     = 100
	maxScriptResultBytes = 256 << 10
	maxScriptCallStack   = 256
	// scriptHeapGrowth is how far the heap may grow while a script runs
	// before it is stopped. The check samples, so a single huge allocation
	// can still get through; it is there for the loop that builds up.
	scriptHeapGrowth  = 96 << 20
	scriptWatchPeriod = 50 * time.Millisecond
	// scriptStepReserve is kept back from each step's phone budget so the
	// phone can still answer before the script's time is up.
	scriptStepReserve = 500 * time.Millisecond
)

// scriptRegexpTimeout bounds one regular-expression search in a script.
// goja runs every JS RegExp on regexp2, a backtracking engine that by
// default never times out, and a running search does not see vm.Interrupt.
// With this bound a catastrophic pattern ("(a+)+$" on "aaaa…b") throws a
// RangeError after at most this long per search. It is set once, before any
// script compiles a pattern (regexp2 reads it when a pattern is compiled).
const scriptRegexpTimeout = time.Second

func init() {
	regexp2.DefaultMatchTimeout = scriptRegexpTimeout
}

// scriptFatalCodes end a script whatever it catches: they mean the phone is
// not in a state where a script should go on acting.
var scriptFatalCodes = map[string]bool{
	"blocked_app":   true,
	"protected_ui":  true,
	"paused":        true,
	"server_paused": true,
	"device_locked": true,
	"revoked":       true,
	"owner_control": true,
	"task_lost":     true, "task_not_found": true, "waiting_for_owner": true,
	"browser_unavailable": true,
}

// scriptLogCodes are the error codes tsfunnel itself gives a script's end.
// The log names only these: a code a script set on an Error it threw is the
// script's text and never reaches the log (it is logged as script_error).
var scriptLogCodes = map[string]bool{
	"script_syntax_error": true, "script_error": true, "script_timeout": true,
	"script_interrupted": true, "script_memory_limit": true, "script_action_limit": true,
	"request_cancelled": true, "bridge_bad_response": true, "bridge_error": true,
	"outcome_unknown": true, "wait_timeout": true, "too_many_outputs": true,
	"output_too_large": true,
}

// scriptLogCode is what the log says about how a script ended.
func scriptLogCode(code string) string {
	if code == "" || scriptLogCodes[code] || scriptFatalCodes[code] {
		return code
	}
	return "script_error"
}

type scriptOptions struct {
	Task         *browserRun
	Admission    func() bool
	Timeout      time.Duration
	Caller       rpcCaller
	LeaseTTLMs   int64
	AcquirePhone func() (int64, bool)
	// Checked programs have already passed preflight. Browser bindings,
	// like the phone methods, are installed afresh in this run's VM.
	Checked *checkedScript
	Browser func(*goja.Runtime) (*goja.Object, error)
}

// scriptAbort is the value a script is interrupted with.
type scriptAbort struct {
	Code    string
	Message string
	Call    string
	// Thrown marks an end by an uncaught JS error (a failing step, or the
	// script's own throw), as opposed to a stop a try/catch cannot catch.
	Thrown bool
	// failure is the phone step whose Error ended the script, when the
	// uncaught value is that very Error instance (see classify).
	failure *scriptFailure
}

// scriptFailure is the last error a phone function threw: the Error object
// itself, so an end can be matched to it by identity, and the screen its
// result carried, rendered at throw time. The summary is a Go string the
// script never sees, so what the script does to e.result afterwards
// cannot change it.
type scriptFailure struct {
	err     *goja.Object
	code    string
	summary string
	hint    string
}

type scriptRun struct {
	a      *App
	opts   scriptOptions
	vm     *goja.Runtime
	ctx    context.Context
	parent context.Context
	cancel context.CancelFunc
	start  time.Time

	calls      int
	mutating   int
	delivered  int
	uncertain  bool
	failure    *scriptFailure
	editStatus map[string]any

	logs           []string
	logBytes       int
	logCut         bool
	outputs        map[string]any
	outputBytes    int
	pasteAttempted bool

	// gopd is the built-in Object.getOwnPropertyDescriptor, taken before
	// the script runs so the script cannot replace it.
	gopd goja.Callable
	// jsonParse is the built-in JSON.parse, taken at the same time.
	jsonParse                       goja.Callable
	objectPrototype, arrayPrototype *goja.Object

	mu    sync.Mutex
	abort *scriptAbort
}

// runScript runs one script and returns its structured result. It never
// panics on what the script does.
func (a *App) runScript(parent context.Context, opts scriptOptions) map[string]any {
	s := &scriptRun{a: a, opts: opts, outputs: map[string]any{}, start: time.Now()}
	s.parent = parent
	if opts.Timeout > 0 {
		s.ctx, s.cancel = context.WithTimeout(parent, opts.Timeout)
	} else {
		s.ctx, s.cancel = context.WithCancel(parent)
	}
	defer s.cancel()

	if opts.Checked == nil || opts.Checked.program == nil {
		return s.finish(nil, &scriptAbort{Code: "type_error", Message: "Missing checked program."})
	}
	prog := opts.Checked.program
	s.vm = goja.New()
	s.vm.SetParserOptions(parser.WithDisableSourceMaps)
	s.vm.SetMaxCallStackSize(maxScriptCallStack)
	if err := s.install(); err != nil {
		return s.finish(nil, &scriptAbort{Code: "script_error", Message: err.Error()})
	}

	if ab := s.checkCancellation(); ab != nil {
		return s.finish(nil, ab)
	}
	done := make(chan struct{})
	go s.watch(parent, done)
	defer close(done)

	if a.isPaused() {
		s.stop("paused", pausedMessage, "")
	}
	if task := opts.Task; task != nil && task.started && s.preflight("browser") {
		// A continued task may already be near its idle limit.
		if _, pe := a.browserCall(s.ctx, opts.Caller, "browser_touch", task.params("")); pe != nil {
			if lostTask(pe.Code) {
				task.forget()
			}
			return s.finish(nil, &scriptAbort{Code: pe.Code, Message: pe.Msg})
		}
		s.keepBrowserAlive(task.id)
	}
	val, runErr := s.runProgram(prog)
	return s.finish(val, s.classify(runErr))
}

// Source maps must be disabled even during preflight. Otherwise a
// sourceMappingURL comment can make the parser read a file on the phone.
func compileScript(js string) (*goja.Program, error) {
	tree, err := goja.Parse("script.js", js, parser.WithDisableSourceMaps)
	if err != nil {
		return nil, err
	}
	var budget foldBudget
	budget.visit(reflect.ValueOf(tree.Body), 1, 1)
	if budget.err != nil {
		return nil, budget.err
	}
	return goja.CompileAST(tree, false)
}

func (s *scriptRun) runProgram(prog *goja.Program) (val goja.Value, err error) {
	defer func() {
		// goja turns panics inside the engine into errors; this is for
		// anything that escapes it, so a script can never take the
		// process down.
		if r := recover(); r != nil {
			err = fmt.Errorf("script engine failure: %v", r)
		}
	}()
	return s.vm.RunProgram(prog)
}

// watch interrupts the script on timeout, cancellation, pause or runaway
// memory. It runs until done is closed.
func (s *scriptRun) watch(parent context.Context, done chan struct{}) {
	t := time.NewTicker(scriptWatchPeriod)
	defer t.Stop()
	sample := []metrics.Sample{{Name: "/memory/classes/heap/objects:bytes"}}
	metrics.Read(sample)
	var base uint64
	if sample[0].Value.Kind() == metrics.KindUint64 {
		base = sample[0].Value.Uint64()
	}
	for {
		select {
		case <-done:
			return
		case <-s.ctx.Done():
			s.stopForContext("")
			return
		case <-t.C:
			if s.a.isPaused() {
				s.stop("paused", pausedMessage, "")
				return
			}
			metrics.Read(sample)
			if sample[0].Value.Kind() == metrics.KindUint64 && sample[0].Value.Uint64() > base+scriptHeapGrowth {
				s.stop("script_memory_limit", "the script used too much memory", "")
				return
			}
		}
	}
}

// stop ends the script with an error a try/catch cannot catch. The first
// reason wins.
func (s *scriptRun) stop(code, msg, call string) {
	s.mu.Lock()
	if s.abort == nil {
		s.abort = &scriptAbort{Code: code, Message: msg, Call: call}
		if s.vm != nil {
			s.vm.Interrupt(s.abort)
		}
	}
	s.mu.Unlock()
	s.cancel()
}

// Compilation and a short program can finish before the watcher runs.
// Check the deadline itself in case the context timer has yet to fire.
func (s *scriptRun) checkCancellation() *scriptAbort {
	deadline, timed := s.ctx.Deadline()
	if s.ctx.Err() != nil || (timed && !time.Now().Before(deadline)) {
		s.stopForContext("")
	}
	return s.aborted()
}

// stopForContext stops the script once its context is done: access was
// revoked, the request went away, or the time limit passed.
func (s *scriptRun) stopForContext(call string) {
	if revokedContext(s.parent) {
		s.stop("revoked", errAccessRevoked.Error(), call)
	} else if errors.Is(context.Cause(s.parent), errScriptPaused) {
		s.stop("paused", pausedMessage, call)
	} else if errors.Is(context.Cause(s.parent), errOwnerStop) {
		s.stop("script_interrupted", errOwnerStop.Error(), call)
	} else if s.parent.Err() != nil {
		s.stop("request_cancelled", "the request was cancelled", call)
	} else {
		s.stop("script_timeout", fmt.Sprintf("the script ran longer than %s", s.opts.Timeout), call)
	}
}

func (s *scriptRun) aborted() *scriptAbort {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.abort
}

// classify turns what RunProgram returned into the reason the script
// stopped, or nil when it finished.
func (s *scriptRun) classify(err error) *scriptAbort {
	if ab := s.aborted(); ab != nil {
		return ab
	}
	if err == nil {
		return nil
	}
	var intr *goja.InterruptedError
	if errors.As(err, &intr) {
		if ab, ok := intr.Value().(*scriptAbort); ok {
			return ab
		}
		return &scriptAbort{Code: "script_interrupted", Message: "the script was interrupted"}
	}
	var ex *goja.Exception
	if errors.As(err, &ex) {
		ab := s.safeExceptionAbort(ex)
		ab.Thrown = true
		// Only the exact Error a phone step threw carries that step's
		// screen: a caught one is not reused for a later error, even one
		// with the same code.
		if f := s.failure; f != nil {
			if obj, ok := ex.Value().(*goja.Object); ok && obj == f.err {
				ab.failure = f
			}
		}
		return ab
	}
	return &scriptAbort{Code: "script_error", Message: clipRunes(err.Error(), 1000)}
}

// safeExceptionAbort extracts code, call and message from a JS exception
// without invoking user-defined getters or toString() methods outside the
// guarded run.
func (s *scriptRun) safeExceptionAbort(ex *goja.Exception) (ab *scriptAbort) {
	ab = &scriptAbort{Code: "script_error", Message: "script threw an error"}
	defer func() {
		if recover() != nil {
			ab = &scriptAbort{Code: "script_error", Message: "script threw an error"}
		}
	}()
	v := ex.Value()
	if v == nil || goja.IsUndefined(v) || goja.IsNull(v) {
		return ab
	}
	if obj, ok := v.(*goja.Object); ok && obj != nil {
		e := s.newExporter(4096)
		if name, ok := e.ownStringProp(obj, "name"); ok {
			if msg, ok := e.ownStringProp(obj, "message"); ok && msg != "" {
				ab.Message = clipRunes(name+": "+msg, 1000)
			} else if name != "" {
				ab.Message = clipRunes(name, 1000)
			}
		} else if msg, ok := e.ownStringProp(obj, "message"); ok && msg != "" {
			ab.Message = clipRunes(msg, 1000)
		}
		if code, ok := e.ownStringProp(obj, "code"); ok && code != "" {
			ab.Code = clipRunes(code, 128)
		}
		if call, ok := e.ownStringProp(obj, "call"); ok && call != "" {
			ab.Call = clipRunes(call, 64)
		}
		return ab
	}
	if out, err := s.newExporter(2048).export(v); err == nil {
		if str, ok := out.(string); ok && str != "" {
			ab.Message = clipRunes(str, 1000)
		} else if b, err := json.Marshal(out); err == nil {
			ab.Message = clipRunes(string(b), 1000)
		}
	}
	return ab
}

func (s *scriptRun) outcome() string {
	switch {
	case s.uncertain:
		return outcomeUnknown
	case s.delivered > 0:
		return outcomeSent
	}
	return outcomeNotSent
}

func (s *scriptRun) finish(val goja.Value, ab *scriptAbort) map[string]any {
	// The result is converted first, while the watch still runs, and the
	// counts are read only afterwards. The conversion runs no script code
	// (accessors and proxies are skipped), and if anything stopped the
	// script meanwhile, that is what the answer reports.
	var result any
	truncated := false
	if ab == nil && s.vm != nil {
		r, err := s.newExporter(maxScriptResultBytes).export(val)
		switch {
		case errors.Is(err, errExportTooLarge):
			truncated = true
		case err != nil:
			ab = &scriptAbort{Code: "script_error", Message: clipRunes(err.Error(), 1000)}
		default:
			result = r
		}
	}
	if stopped := s.checkCancellation(); stopped != nil {
		ab = stopped
	}
	out := map[string]any{
		"ok": ab == nil, "stage": "execute", "executed": true,
		"calls":          s.calls,
		"mutating_calls": s.mutating,
		"outputs":        s.outputs,
		"logs":           s.logs,
	}
	if s.logs == nil {
		out["logs"] = []string{}
	}
	out["outcome"] = s.outcome()
	if ab == nil {
		out["result"] = result
		if truncated {
			out["result_truncated"] = true
		}
	} else {
		out["error_code"] = ab.Code
		if s.opts.Task != nil && (strings.HasPrefix(ab.Call, "page.") || strings.HasPrefix(ab.Call, "browser.")) {
			switch ab.Code {
			case "sensitive_field", "busy":
				out["hint"] = hintFor(ab.Code, nil)
			case "unsupported":
				out["hint"] = "For captures use the screenshot MCP tool. For viewport changes use page.resize. Check help for supported methods."
			default:
				out["hint"] = "Inspect status and browser.tabs(), then take a fresh page snapshot. Never repeat an uncertain input."
			}
		} else if ab.failure != nil && ab.failure.hint != "" && ab.Code == "no_focused_field" {
			out["hint"] = ab.failure.hint
		} else if s.outcome() == outcomeSent && ab.Code == "invalid_args" {
			out["hint"] = "Earlier inputs in this script were sent. Check screen_summary or phone.read() before retrying, and fix the invalid arguments (see droidpod://script-api)."
		}
		if ab.Call == "type" && s.uncertain {
			for k, v := range s.editStatus {
				out[k] = v
			}
		}
		out["error"] = ab.Message
		if ab.Call != "" {
			out["failed_call"] = ab.Call
			if !strings.Contains(ab.Call, ".") {
				out["failed_call"] = "phone." + ab.Call
			}
		}
		// A step that failed (no_match, wait_timeout, a script error) is
		// easier to fix with the screen it failed on. A stop (pause,
		// revoke, a protection, the time limit) gets none.
		if ab.Thrown {
			// The script can put any code on an error it throws, so the
			// activity log gets the one the failing step itself gave.
			noteFrom(s.parent).code = "script_error"
			if ab.failure != nil {
				noteFrom(s.parent).code = ab.failure.code
			}
			if sum := s.failureScreen(ab); sum != "" {
				out["screen_summary"] = sum
			}
		}
	}
	// Measured after the failure read, which is part of the run.
	out["duration_ms"] = time.Since(s.start).Milliseconds()
	// A result too big for a tool answer is dropped, not cut into
	// something that no longer parses. The screen summary goes first, so
	// the outputs and logs stay whenever they fit without it.
	if !fitsScriptResult(out) {
		delete(out, "screen_summary")
	}
	if !fitsScriptResult(out) {
		out["result"] = nil
		out["outputs"] = map[string]any{}
		out["logs"] = []string{}
		out["result_truncated"] = true
	}
	return out
}

func fitsScriptResult(out map[string]any) bool {
	b, err := json.Marshal(out)
	return err == nil && len(b) <= maxScriptResultBytes
}

// canExposeScreen reports whether the script is still allowed to return a
// failure screen summary (neither stopped, cancelled, paused, off, nor revoked).
func (s *scriptRun) canExposeScreen() bool {
	return s.aborted() == nil && s.ctx.Err() == nil && !s.a.isPaused() &&
		!s.a.take.blocked() &&
		(s.opts.Admission == nil || s.opts.Admission()) &&
		!revokedContext(s.ctx) && !s.a.callerRevoked(s.opts.Caller)
}

// failureScreen is the screen a failed script ended on, as compact text:
// the screen the failing step's own result carried, or else one read taken
// now, while the script still holds the screen lease. It is "" when the
// script was stopped, the phone is paused, access was revoked, scripting
// was switched off, no time is left, or the read itself was refused (a
// protected app, DroidPod's own screen, a locked phone).
func (s *scriptRun) failureScreen(ab *scriptAbort) string {
	// The destination can echo the clip even if the paste reported failure.
	// Never fetch or attach a diagnostic screen after a paste in this run.
	if s.pasteAttempted {
		return ""
	}
	// The lazy acquisition hook is cleared only after we hold the lease.
	if s.opts.AcquirePhone != nil {
		return ""
	}
	// No implicit physical-screen read on a managed browser failure.
	if s.opts.Checked != nil && s.opts.Checked.target != "phone" {
		return ""
	}
	// An invalid first step needs no diagnostic RPC either.
	if ab.Code == "invalid_args" && s.calls == 0 {
		return ""
	}
	// The checks come before any screen is shown, the one the failing step
	// already brought included: a pause or revoke after it hides it too.
	if !s.canExposeScreen() {
		return ""
	}
	if f := ab.failure; f != nil && f.summary != "" {
		return f.summary
	}
	if s.vm == nil {
		return ""
	}
	left := s.stepBudget(failureReadBudget)
	if left < minFailureReadBudget {
		return ""
	}
	res, err := s.a.callPhoneRPCBudget(s.ctx, "get_tree", map[string]any{"max_nodes": failureReadMaxNodes, "settle": "fast"},
		s.opts.Caller, s.opts.LeaseTTLMs, left.Milliseconds())
	if err != nil || !s.canExposeScreen() {
		return ""
	}
	var m map[string]any
	if json.Unmarshal(res, &m) != nil || m == nil {
		return ""
	}
	if code, _ := m["error_code"].(string); code != "" || nestedFatalCode(m) != "" {
		return ""
	}
	sc, _ := m["screen"].(map[string]any)
	if sc == nil {
		return ""
	}
	return summarizeScreen(sc)
}

// summarizeScreen renders a screen the way tool results show it, cut at a
// line boundary to maxScreenSummary bytes. A screen a guard blanked
// (screen.error) carries no tree and is rendered with its note only.
func summarizeScreen(sc map[string]any) string {
	if code, _ := sc["error"].(string); scriptFatalCodes[code] && code != "blocked_app" {
		return ""
	}
	text := renderScreen(sc)
	if len(text) <= maxScreenSummary {
		return text
	}
	cut := strings.LastIndexByte(text[:maxScreenSummary], '\n')
	if cut <= 0 {
		cut = maxScreenSummary
	}
	return strings.ToValidUTF8(text[:cut], "") + "\n…"
}

// ---------------------------------------------------------------- export

// Limits on a value leaving the script (its result, an output, a log line,
// the options of a phone function). They are enforced while the value is
// walked, so a sparse array (a[1e7] = 1) or a deep or wide object is refused
// before it is expanded, not after.
const (
	maxExportDepth   = 16
	maxExportEntries = 4096
	maxExportString  = 64 << 10
)

var (
	errExportTooLarge = errors.New("the value is too large")
	proxyExportType   = reflect.TypeOf(goja.Proxy{})
)

// exporter turns a JS value into plain JSON values (nil, bool, int64,
// float64, string, []any, map[string]any), the way JSON.stringify would,
// within a budget. It never runs script code: accessor properties and
// proxies are skipped, and only an Array's own length is read.
// strictDefinedKeys are option keys whose silent omission on JS undefined
// would retarget an action (e.g. typing into the focused field instead of
// node_id, clicking anywhere instead of within, scrolling down instead of a
// swipe, or submitting without text).
var strictDefinedKeys = keySet(
	"node_id", "target", "within", "text", "editable", "clickable",
	"ref", "role", "name", "css",
	"desc", "hint", "text_regex", "res_id", "class", "index", "exact",
	"package", "text_gone", "wait_package", "until_text", "direction",
	"item_res_id", "group_selector", "stop_on_text", "stop_regex",
	"from_node_id", "from", "to_node_id", "to",
	"coord_space", "screenshot_id",
	"x", "y", "x1", "y1", "x2", "y2", "center_x", "center_y",
)

type exporter struct {
	s                   *scriptRun
	entries             int
	bytes               int
	stack               map[*goja.Object]bool
	jsonParams          bool
	rejectUndefinedKeys map[string]bool
}

type undefinedPropError struct {
	key string
}

func (e undefinedPropError) Error() string {
	return e.key + " is undefined"
}

func (s *scriptRun) newExporter(maxBytes int) *exporter {
	return &exporter{s: s, entries: maxExportEntries, bytes: maxBytes, stack: map[*goja.Object]bool{}}
}

// exportOmit marks a value JSON.stringify leaves out of an object
// (undefined, a function, an accessor).
type exportOmit struct{}

func (e *exporter) export(v goja.Value) (out any, err error) {
	defer func() {
		if r := recover(); r != nil {
			out, err = nil, fmt.Errorf("the value could not be converted: %v", r)
		}
	}()
	out, err = e.value(v, 0)
	if _, omit := out.(exportOmit); omit {
		out = nil
	}
	return out, err
}

func (e *exporter) spend(n int) error {
	e.bytes -= n
	if e.bytes < 0 {
		return errExportTooLarge
	}
	return nil
}

func (e *exporter) value(v goja.Value, depth int) (any, error) {
	if v == nil || goja.IsUndefined(v) {
		if e.jsonParams {
			return nil, errOptionObject
		}
		return exportOmit{}, nil
	}
	if goja.IsNull(v) {
		return nil, e.spend(4)
	}
	obj, isObj := v.(*goja.Object)
	if !isObj {
		switch x := v.Export().(type) {
		case bool:
			return x, e.spend(5)
		case int64:
			return x, e.spend(20)
		case float64:
			if math.IsNaN(x) || math.IsInf(x, 0) {
				if e.jsonParams {
					return nil, errOptionObject
				}
				return nil, e.spend(4)
			}
			return x, e.spend(24)
		case string:
			if len(x) > maxExportString {
				return nil, errExportTooLarge
			}
			return x, e.spend(len(x) + 2)
		case *big.Int:
			if e.rejectUndefinedKeys != nil {
				return nil, errors.New("BigInt is not a JSON option")
			}
			str := x.String()
			return str, e.spend(len(str) + 2)
		}
		if e.jsonParams {
			return nil, errOptionObject
		}
		return exportOmit{}, nil // a symbol
	}
	if depth >= maxExportDepth || e.stack[obj] {
		return nil, errExportTooLarge
	}
	// When exporting options, never convert a Map, typed array or other
	// exotic object into an empty set of options. Check proxies before
	// inspecting the prototype. Leave result and log conversion unchanged.
	if e.jsonParams && obj.ExportType() != proxyExportType && obj.ClassName() == "Array" {
		if depth == 0 || obj.Prototype() != e.s.arrayPrototype {
			return nil, errOptionObject
		}
	} else if e.rejectUndefinedKeys != nil {
		if obj.ExportType() != reflect.TypeOf(map[string]any{}) || obj.ClassName() != "Object" {
			return nil, errOptionObject
		}
		if proto := obj.Prototype(); proto != nil && proto != e.s.objectPrototype {
			return nil, errOptionObject
		}
	}
	if e.s.opts.Checked != nil && obj.ExportType() == reflect.TypeOf((*goja.Promise)(nil)) {
		return nil, errors.New("scripts are synchronous and cannot return a Promise")
	}
	if obj.ExportType() == proxyExportType {
		return exportOmit{}, nil
	}
	switch obj.ClassName() {
	case "Function", "AsyncFunction", "GeneratorFunction":
		return exportOmit{}, nil
	case "Date":
		if t, ok := obj.Export().(time.Time); ok {
			str := t.UTC().Format("2006-01-02T15:04:05.000Z")
			return str, e.spend(len(str) + 2)
		}
		return nil, e.spend(4)
	case "Array":
		e.stack[obj] = true
		defer delete(e.stack, obj)
		return e.array(obj, depth)
	case "Object", "Error":
		// A typed array or an ArrayBuffer also reports Object; its
		// elements are not walked.
		if t := obj.ExportType(); t != nil && t.Kind() != reflect.Map {
			return map[string]any{}, e.spend(2)
		}
		e.stack[obj] = true
		defer delete(e.stack, obj)
		return e.object(obj, depth)
	}
	// Map, Set, RegExp, Promise, wrappers: JSON.stringify gives {} for most.
	return map[string]any{}, e.spend(2)
}

func (e *exporter) array(obj *goja.Object, depth int) (any, error) {
	n := obj.Get("length").ToInteger()
	if n < 0 || n > int64(e.entries) {
		return nil, errExportTooLarge
	}
	if e.jsonParams && (len(obj.GetOwnPropertyNames()) != int(n)+1 || len(obj.Symbols()) != 0) {
		return nil, errOptionObject
	}
	e.entries -= int(n)
	if err := e.spend(2 + int(n)); err != nil {
		return nil, err
	}
	out := make([]any, 0, n)
	for i := int64(0); i < n; i++ {
		v, ok := e.prop(obj, strconv.FormatInt(i, 10))
		if !ok {
			if e.jsonParams {
				return nil, errOptionObject
			}
			out = append(out, nil)
			continue
		}
		x, err := e.value(v, depth+1)
		if err != nil {
			return nil, err
		}
		if _, omit := x.(exportOmit); omit {
			x = nil
		}
		out = append(out, x)
	}
	return out, nil
}

func (e *exporter) object(obj *goja.Object, depth int) (any, error) {
	keys := obj.Keys()
	if len(keys) > e.entries {
		return nil, errExportTooLarge
	}
	if e.rejectUndefinedKeys != nil && (len(obj.GetOwnPropertyNames()) != len(keys) || len(obj.Symbols()) != 0) {
		return nil, errOptionObject
	}
	e.entries -= len(keys)
	if err := e.spend(2); err != nil {
		return nil, err
	}
	out := make(map[string]any, len(keys))
	for _, k := range keys {
		v, ok := e.prop(obj, k)
		if !ok {
			if e.rejectUndefinedKeys != nil {
				return nil, errOptionObject
			}
			continue
		}
		if e.rejectUndefinedKeys[k] && (v == nil || goja.IsUndefined(v)) {
			return nil, undefinedPropError{key: k}
		}
		x, err := e.value(v, depth+1)
		if err != nil {
			return nil, err
		}
		if _, omit := x.(exportOmit); omit {
			if e.rejectUndefinedKeys != nil && !goja.IsUndefined(v) {
				return nil, undefinedPropError{key: k}
			}
			continue
		}
		if err := e.spend(len(k) + 4); err != nil {
			return nil, err
		}
		out[k] = x
	}
	return out, nil
}

// prop reads an own data property through the built-in
// Object.getOwnPropertyDescriptor. An accessor is skipped, so no getter
// runs (and no phone function can be called) while a value is converted.
// Keys on the descriptor itself are checked via desc.Keys() so getters placed
// on Object.prototype cannot fire either.
func (e *exporter) prop(obj *goja.Object, key string) (goja.Value, bool) {
	if e.s.gopd == nil {
		return nil, false
	}
	d, err := e.s.gopd(goja.Undefined(), obj, e.s.vm.ToValue(key))
	if err != nil {
		panic(err)
	}
	desc, ok := d.(*goja.Object)
	if !ok {
		return nil, false
	}
	hasValue := false
	for _, k := range desc.Keys() {
		switch k {
		case "get", "set":
			return nil, false
		case "value":
			hasValue = true
		}
	}
	if !hasValue {
		return nil, false
	}
	return desc.Get("value"), true
}

func (e *exporter) ownStringProp(obj *goja.Object, key string) (string, bool) {
	v, ok := e.prop(obj, key)
	if !ok || v == nil || goja.IsUndefined(v) || goja.IsNull(v) {
		return "", false
	}
	out, err := e.export(v)
	if err != nil {
		return "", false
	}
	str, ok := out.(string)
	return str, ok
}

// exportJSON converts v within maxBytes and returns it as plain JSON values.
func (s *scriptRun) exportJSON(v goja.Value, maxBytes int) (any, error) {
	return s.newExporter(maxBytes).export(v)
}

// ---------------------------------------------------------------- the API

func (s *scriptRun) install() error {
	vm := s.vm
	s.objectPrototype = vm.NewObject().Prototype()
	s.arrayPrototype = vm.NewArray().Prototype()
	if gopd, ok := goja.AssertFunction(vm.Get("Object").ToObject(vm).Get("getOwnPropertyDescriptor")); ok {
		s.gopd = gopd
	} else {
		return errors.New("Object.getOwnPropertyDescriptor is missing")
	}
	if parse, ok := goja.AssertFunction(vm.Get("JSON").ToObject(vm).Get("parse")); ok {
		s.jsonParse = parse
	} else {
		return errors.New("JSON.parse is missing")
	}
	script := s.opts.Checked
	if script.target != "browser" {
		receiver := vm.CreateObject(nil)
		for _, op := range operations {
			if op.receiver != "phone" || op.name == "readField" {
				continue
			}
			if err := receiver.Set(op.name, s.phoneBinding(op)); err != nil {
				return err
			}
		}
		if err := vm.Set("phone", receiver); err != nil {
			return err
		}
		if err := vm.Set("readFieldOptions", func(call goja.FunctionCall) goja.Value {
			opts := s.objArg("readField", false, call.Argument(0))
			out := vm.CreateObject(nil)
			for k, v := range opts {
				switch k {
				case "take", "regex", "flags", "index":
					if err := out.Set(k, v); err != nil {
						panic(err)
					}
				default:
					s.throw("readField", "invalid_args", "", "unknown option "+k, nil)
				}
			}
			return out
		}); err != nil {
			return err
		}
		if _, err := vm.RunString(readFieldPrelude); err != nil {
			return err
		}
	}
	if script.target != "phone" {
		var obj *goja.Object
		var err error
		if s.opts.Browser != nil {
			obj, err = s.opts.Browser(vm)
		} else if s.opts.Task != nil {
			obj, err = s.browserObject("")
		} else {
			return errors.New("managed browser unavailable")
		}
		if err != nil {
			return err
		}
		if err := vm.Set("browser", obj); err != nil {
			return err
		}
	}
	if err := vm.Set("__argsJSON", script.argsJSON); err != nil {
		return err
	}
	_, err := vm.RunString(checkedPrelude)
	return err
}

func (s *scriptRun) phoneBinding(o operation) func(goja.FunctionCall) goja.Value {
	return func(c goja.FunctionCall) goja.Value {
		name := o.name
		if !s.preflight(name) {
			return goja.Undefined()
		}
		switch name {
		case "sleep":
			return s.sleep(c)
		case "log":
			return s.log(c)
		case "output":
			return s.output(c)
		}
		maxArgs := 1
		if name == "back" {
			maxArgs = 0
		}
		if o.key != "" && name != "apps" {
			maxArgs = 2
		}
		if len(c.Arguments) > maxArgs {
			s.throw(name, "invalid_args", outcomeNotSent, fmt.Sprintf("expected at most %d arguments.", maxArgs), nil)
		}
		v := c.Argument(0)
		var p map[string]any
		if name == "back" {
			p = map[string]any{"action": "back"}
		} else if o.key == "" {
			p = s.objArg(name, o.control, v)
		} else if o.key == "scale" && goja.IsNumber(v) {
			p = map[string]any{o.key: v.ToFloat()}
		} else {
			p = s.selectorArg(name, o.control, v, o.key, name == "click" || name == "readText")
		}
		if maxArgs == 2 {
			s.mergeOpts(name, o.control, p, s.objArg(name, o.control, c.Argument(1)))
		}
		if p["return_screenshot"] == true {
			s.throw(name, "invalid_args", outcomeNotSent, "Use screenshot outside a script to return an image.", nil)
		}
		if name == "read" {
			if _, ok := p["format"]; !ok {
				p["format"] = "json"
			}
		}
		if name == "wait" {
			if _, ok := p["return_tree"]; !ok {
				p["return_tree"] = false
			}
		}
		res := s.call(name, o.action, o.control, p)
		if res == nil {
			return goja.Undefined()
		}
		if name == "read" {
			if sc, ok := res["screen"].(map[string]any); ok {
				if code, _ := sc["error"].(string); code != "" {
					s.throw(name, code, "", "Screen unavailable.", res)
				}
				if sc["format"] == "json" {
					delete(sc, "format")
				}
				return s.vm.ToValue(sc)
			}
		}
		if name == "wait" && res["matched"] != true {
			s.throw(name, "wait_timeout", "", "the condition did not hold within timeout_ms", res)
		}
		return s.vm.ToValue(res)
	}
}

// Computed names, aliases and type assertions can evade static checks.
// Close the constructors reachable through function prototypes as well as
// the globals, before any untrusted code runs in this VM.
const checkedPrelude = freezeScriptArgs + `(function(g) {
  const disabled = { value: undefined, writable: false, configurable: false };
  for (const fn of [function(){}, function*(){}, async function(){}]) {
    Object.defineProperty(Object.getPrototypeOf(fn), "constructor", disabled);
  }
  Object.defineProperty(g, "Function", disabled);
  Object.defineProperty(g, "eval", disabled);
  Object.defineProperty(g, "Promise", disabled);
})(this);`

const freezeScriptArgs = `
(function (g) {
  function deepFreeze(o) {
    if (o && typeof o === 'object' && !Object.isFrozen(o)) {
      Object.freeze(o);
      Object.keys(o).forEach(function (k) { deepFreeze(o[k]); });
    }
    return o;
  }
  g.args = deepFreeze(JSON.parse(g.__argsJSON));
  delete g.__argsJSON;
})(this);`

const readFieldPrelude = `
(function (g,readFieldOptions) {
  delete globalThis.readFieldOptions;
  g.readField = function (selector, opts) {
    if (arguments.length > 2) {
      var extra = new Error('readField: expected at most two arguments');
      extra.code = 'invalid_args'; extra.call = 'readField';
      throw extra;
    }
    opts = readFieldOptions(opts);
    var take = opts.take;
    if (take !== undefined &&
        ['text', 'desc', 'hint', 'res_id', 'class'].indexOf(take) < 0) {
      var bad = new Error('readField: take must be one of text, desc, hint, res_id, class');
      bad.code = 'invalid_args'; bad.call = 'readField';
      throw bad;
    }
    if (opts.index !== undefined &&
        (typeof opts.index !== 'number' || opts.index < 0 || opts.index > 2147483647 || Math.floor(opts.index) !== opts.index)) {
      var badIdx = new Error('readField: index must be an integer >= 0');
      badIdx.code = 'invalid_args'; badIdx.call = 'readField';
      throw badIdx;
    }
    if (opts.regex !== undefined && typeof opts.regex !== 'string') {
      var badRe = new Error('readField: regex must be a string');
      badRe.code = 'invalid_args'; badRe.call = 'readField';
      throw badRe;
    }
    if (opts.flags !== undefined && typeof opts.flags !== 'string') {
      var badFl = new Error('readField: flags must be a string');
      badFl.code = 'invalid_args'; badFl.call = 'readField';
      throw badFl;
    }
    var re;
    if (opts.flags !== undefined && opts.regex === undefined) {
      var missing = new Error('readField: flags require regex');
      missing.code = 'invalid_args'; missing.call = 'readField';
      throw missing;
    }
    if (opts.regex !== undefined) {
      try { re = new RegExp(opts.regex, opts.flags); }
      catch (err) {
        var invalid = new Error('readField: invalid regex or flags');
        invalid.code = 'invalid_args'; invalid.call = 'readField';
        throw invalid;
      }
    }
    var r = g.find(selector);
    var i = opts.index || 0;
    if (!r || !r.matches || r.matches.length <= i) {
      var e = new Error('no node matches the selector');
      e.code = 'no_match'; e.call = 'readField'; e.result = r;
      throw e;
    }
    var m = r.matches[i];
    var v = take ? (m[take] || '') : (m.text || m.desc || '');
    if (re) {
      var mm = re.exec(v);
      if (!mm) return null;
      return mm.length > 1 && mm[1] !== undefined ? mm[1] : mm[0];
    }
    return v;
  };
})(phone,readFieldOptions);
`

func mergeInto(dst, src map[string]any) {
	for k, v := range src {
		dst[k] = v
	}
}

// mergeOpts merges a second options map into dst, throwing invalid_args if any
// key is supplied in both arguments instead of silently overwriting.
func (s *scriptRun) mergeOpts(name string, mutating bool, dst, src map[string]any) {
	if len(src) == 0 {
		return
	}
	var dup []string
	for k := range src {
		if _, exists := dst[k]; exists {
			dup = append(dup, k)
		}
	}
	if len(dup) > 0 {
		sort.Strings(dup)
		outcome := ""
		if mutating {
			outcome = outcomeNotSent
		}
		s.throw(name, "invalid_args", outcome, fmt.Sprintf("duplicate argument %s in both arguments.", strings.Join(dup, ", ")), nil)
	}
	mergeInto(dst, src)
}

var errOptionObject = errors.New("pass a plain options object like {} with enumerable string keys and no getters")

// objArg reads an options object. Anything other than undefined or a
// plain JS object (such as a string, number, boolean or Array), explicit
// undefined on targeting/coordinate/text keys (strictDefinedKeys), or an object
// too large to send is thrown as invalid_args.
func (s *scriptRun) objArg(name string, mutating bool, v goja.Value) map[string]any {
	if v == nil || goja.IsUndefined(v) {
		return map[string]any{}
	}
	outcome := ""
	if mutating {
		outcome = outcomeNotSent
	}
	if _, ok := v.(*goja.Object); !ok {
		s.throw(name, "invalid_args", outcome, errOptionObject.Error(), nil)
	}
	e := s.newExporter(maxScriptResultBytes)
	e.rejectUndefinedKeys = strictDefinedKeys
	x, err := e.export(v)
	if err != nil {
		if errors.Is(err, errOptionObject) {
			s.throw(name, "invalid_args", outcome, err.Error(), nil)
		}
		var ue undefinedPropError
		if errors.As(err, &ue) {
			if ue.key == "node_id" {
				s.throw(name, "invalid_args", outcome, "node_id must not be undefined (read().nodes[] uses node_id, not id).", nil)
			}
			s.throw(name, "invalid_args", outcome, fmt.Sprintf("%s must not be undefined. Verify the intended value before retrying.", ue.key), nil)
		}
		s.throw(name, "invalid_args", outcome, "the options object is too large or cannot be sent", nil)
	}
	// A round trip through JSON gives the phone plain values only.
	b, err := json.Marshal(x)
	if err != nil {
		s.throw(name, "invalid_args", outcome, "options must be an object.", nil)
	}
	var m map[string]any
	if json.Unmarshal(b, &m) != nil || m == nil {
		s.throw(name, "invalid_args", outcome, "options must be an object.", nil)
	}
	return m
}

// selectorArg reads the first argument of a phone function: a plain object is
// taken as it is, a finite integer as node_id when allowNodeID is true, and a
// string as the value of key. Other types (such as booleans, arrays or a number
// where node_id is not accepted) are rejected as invalid_args.
func (s *scriptRun) selectorArg(name string, mutating bool, v goja.Value, key string, allowNodeID bool) map[string]any {
	if v == nil || goja.IsUndefined(v) {
		return map[string]any{}
	}
	outcome := ""
	if mutating {
		outcome = outcomeNotSent
	}
	if _, ok := v.(*goja.Object); ok {
		return s.objArg(name, mutating, v)
	}
	switch x := v.Export().(type) {
	case string:
		return map[string]any{key: x}
	case int64:
		if allowNodeID {
			return map[string]any{"node_id": x}
		}
		s.throw(name, "invalid_args", outcome, fmt.Sprintf("expected a %s string or options object, not a number.", key), nil)
	case float64:
		if allowNodeID && !math.IsNaN(x) && !math.IsInf(x, 0) && math.Trunc(x) == x && x >= math.MinInt32 && x <= math.MaxInt32 {
			return map[string]any{"node_id": int64(x)}
		}
		if allowNodeID {
			s.throw(name, "invalid_args", outcome, "node_id must be an integer.", nil)
		}
		s.throw(name, "invalid_args", outcome, fmt.Sprintf("expected a %s string or options object, not a number.", key), nil)
	}
	s.throw(name, "invalid_args", outcome, fmt.Sprintf("expected a %s string or options object.", key), nil)
	return nil
}

// Keep each RPC bounded even when the script has no deadline.
func (s *scriptRun) stepBudget(limit time.Duration) time.Duration {
	if deadline, ok := s.ctx.Deadline(); ok {
		return min(limit, time.Until(deadline)-scriptStepReserve)
	}
	return limit
}

// preflight checks cancellation, owner control, revocation and task identity
// before evaluating arguments or sending a phone RPC.
func (s *scriptRun) preflight(name string) bool {
	if s.aborted() != nil {
		return false
	}
	if s.ctx.Err() != nil {
		s.stopForContext(name)
		return false
	}
	if s.a.isPaused() {
		s.stop("paused", pausedMessage, name)
		return false
	}
	// The caller's access is checked again before every step: Revoke on
	// the phone also cancels the run, and this closes the gap in between.
	if revokedContext(s.ctx) || s.a.callerRevoked(s.opts.Caller) {
		s.stop("revoked", errAccessRevoked.Error(), name)
		return false
	}
	if s.a.take.blocked() {
		s.stop("owner_control", "The owner has control.", name)
		return false
	}
	if s.opts.Admission != nil && !s.opts.Admission() {
		s.stop("script_changed", "The saved script changed.", name)
		return false
	}
	if s.opts.Task != nil || strings.HasPrefix(name, "browser.") || strings.HasPrefix(name, "page.") {
		if s.opts.Task == nil || !s.opts.Task.valid() {
			s.stop("task_lost", "Browser task unavailable.", name)
			return false
		}
	}
	return true
}

// These actions require an explicit delivery outcome, even on success.
func browserRequiresOutcome(action string) bool {
	switch action {
	case "browser_click", "browser_type", "browser_scroll", "browser_press",
		"browser_paste", "browser_cdp", "browser_evaluate":
		return true
	}
	return false
}

// Only the refusals in android-app/BROWSER_RPC.md establish that no mutation
// occurred. A load failure (including a new, unrecognized failure) can
// follow a successful dispatch even when the bridge omitted the outcome.
func browserRefusal(code string) bool {
	switch code {
	case "invalid_args", "invalid_url", "blocked_scheme", "blocked_address", "protected_ui",
		"paused", "browser_unavailable",
		"busy", "tab_limit", "task_not_found", "task_lost", "page_not_found", "owner_tab",
		"stale_ref", "ambiguous_selector", "no_match", "snapshot_required", "page_crashed",
		"page_closed", "waiting_for_owner", "owner_control", "stale_input", "no_agent",
		"node_disabled", "not_editable", "not_visible", "obscured", "sensitive_field",
		"clipboard_empty", "clipboard_protected", "clipboard_unavailable", "invalid_state",
		"screen_off", "device_locked", "blocked_app", "accessibility_disabled",
		"no_history", "unsupported", "update_running":
		return true
	}
	return false
}

// Keep the acquisition hook pending across background calls, including
// RemoteInput replies. New phone actions require the screen by default.
func (a *App) needsPhoneScreen(action string) bool {
	switch action {
	case "reply_notification":
		return !a.backgroundReplies
	case "list_apps", "get_notifications":
		return false
	}
	return !strings.HasPrefix(action, "browser_")
}

// call runs one phone action for the script. It returns nil after it has
// stopped the script; a non-fatal failure is thrown as a JS error.
func (s *scriptRun) call(name, action string, mutating bool, params map[string]any) map[string]any {
	if !s.preflight(name) {
		return nil
	}
	if !strings.HasPrefix(action, "browser_") {
		if pe := validateActionArgs(action, name, params); pe != nil {
			outcome := ""
			if mutating {
				outcome = outcomeNotSent
			}
			m := map[string]any{"error_code": pe.Code, "error": pe.Msg}
			if mutating {
				m["outcome"] = outcomeNotSent
			}
			s.throw(name, pe.Code, outcome, pe.Msg, m)
			return nil
		}
	}
	left := s.stepBudget(time.Duration(phoneBudgetFor(action)) * time.Millisecond)
	if left < 200*time.Millisecond {
		s.stop("script_timeout", "too little time remains for another phone call", name)
		return nil
	}
	if !s.preflight(name) {
		return nil
	}
	screen := s.a.needsPhoneScreen(action)
	if screen && s.opts.AcquirePhone != nil {
		hold, ok := s.opts.AcquirePhone()
		if !ok {
			s.stop("busy", "Another client has the phone. Check status.", name)
			return nil
		}
		s.opts.LeaseTTLMs = hold
		s.opts.AcquirePhone = nil
		if !s.preflight(name) {
			return nil
		}
	}
	ttl := s.opts.LeaseTTLMs
	if !screen {
		ttl = 0
	}
	s.calls++
	if mutating {
		s.mutating++
	}
	// Only count inputs that may have reached the phone.
	notSent := func(outcome string) {
		if mutating && outcome == outcomeNotSent && s.mutating > 0 {
			s.mutating--
		}
	}
	phonePaste := action == "key" && params["key"] == "paste"
	if phonePaste {
		s.pasteAttempted = true
	}
	res, err := s.a.callPhoneRPCBudget(s.ctx, action, params, s.opts.Caller, ttl, left.Milliseconds())
	s.preflight(name)
	if ab := s.aborted(); ab != nil {
		// Stopped while the step was out: if it was an input, nobody knows
		// whether it landed.
		if mutating {
			s.uncertain = true
		}
		return nil
	}
	if err != nil {
		var pe *phoneError
		if !errors.As(err, &pe) {
			pe = &phoneError{outcomeUnknown, "bridge_error", err.Error()}
		}
		if strings.HasPrefix(action, "browser_") {
			if pe.Code == "unknown_action" {
				pe = &phoneError{outcomeNotSent, "browser_unavailable", "Managed browser unavailable."}
			}
			if lostTask(pe.Code) {
				s.opts.Task.forget()
			}
		}
		notSent(pe.Outcome)
		if pe.Outcome == outcomeUnknown {
			if mutating {
				s.uncertain = true
			}
			s.stop(pe.Code, pe.Msg, name)
			return nil
		}
		if scriptFatalCodes[pe.Code] {
			s.stop(pe.Code, pe.Msg, name)
			return nil
		}
		m := map[string]any{"error_code": pe.Code, "error": pe.Msg}
		if mutating {
			m["outcome"] = pe.Outcome
		}
		s.throw(name, pe.Code, pe.Outcome, pe.Msg, m)
		return nil
	}
	var m map[string]any
	if json.Unmarshal(res, &m) != nil || m == nil {
		if mutating {
			s.uncertain = true
		}
		s.stop("bridge_bad_response", "phone bridge sent an unreadable answer", name)
		return nil
	}
	outcome, _ := m["outcome"].(string)
	// Never treat a lost or malformed button receipt as permission to continue.
	if action == "notification_action" && outcome != outcomeSent && outcome != outcomeNotSent {
		outcome = outcomeUnknown
	}
	if action == "scroll" && m["error_code"] == "reached_end" && outcome == "" {
		outcome = outcomeNotSent
	}
	if strings.HasPrefix(action, "browser_") {
		if m["owner_control"] == true || m["error_code"] == "owner_control" {
			m["error_code"], m["error"] = "owner_control", "The owner has control."
		}
		if lostTask(optString(m, "error_code")) {
			s.opts.Task.forget()
		}
		if m["error_code"] == "unknown_action" {
			m["error_code"] = "browser_unavailable"
		}
		if mutating {
			code := optString(m, "error_code")
			switch {
			case outcome == outcomeUnknown || outcome == outcomeSent:
				// Never downgrade an explicit delivery or uncertainty.
			case code == "navigation_failed":
				outcome = outcomeSent
			case code != "" && browserRefusal(code):
				outcome = outcomeNotSent
			case code == "" && outcome == "" && m["ok"] == true && !browserRequiresOutcome(action):
				outcome = outcomeSent
			default:
				outcome = outcomeUnknown
			}
		}
	}
	notSent(outcome)
	if mutating {
		switch outcome {
		case outcomeSent:
			s.delivered++
		case outcomeUnknown:
			s.uncertain = true
		}
	}
	code, _ := m["error_code"].(string)
	// A guard can also answer inside the result: the tree a step returns
	// (screen.error), or the reason a loop stopped (stopped_by). Those end
	// the script the same way as a top-level error_code.
	if fatal := nestedFatalCode(m); fatal != "" {
		msg, _ := m["error"].(string)
		if msg == "" {
			msg = "the phone refused to go on: " + fatal
		}
		s.stop(fatal, msg, name)
		return nil
	}
	if phonePaste {
		// Older bridges may still attach the screen on success or failure.
		delete(m, "screen")
	}
	if stopped, _ := m["stopped_by"].(string); stopped == outcomeUnknown {
		if mutating {
			s.uncertain = true
		}
		s.stop("outcome_unknown", unknownHint, name)
		return nil
	}
	if outcome == outcomeUnknown {
		// Keep only verification flags from the terminal step, never the draft or its screen.
		if name == "type" && m["method"] == "ime_direct" {
			s.editStatus = map[string]any{}
			for _, k := range []string{"value_matches", "submit_sent"} {
				if v, ok := m[k]; ok && (v == nil || v == false || v == true) {
					s.editStatus[k] = v
				}
			}
		}
		if code == "" {
			code = "outcome_unknown"
		}
		msg, _ := m["error"].(string)
		if msg == "" {
			msg = unknownHint
		}
		s.stop(code, msg, name)
		return nil
	}
	if code != "" {
		msg, _ := m["error"].(string)
		if scriptFatalCodes[code] {
			if msg == "" {
				msg = code
			}
			s.stop(code, msg, name)
			return nil
		}
		s.throw(name, code, outcome, msg, m)
		return nil
	}
	return m
}

// nestedFatalCode finds a scriptFatalCodes code anywhere a phone answer can
// carry one: error_code, screen.error / screen.error_code, stopped_by.
func nestedFatalCode(m map[string]any) string {
	candidates := []any{m["error_code"], m["stopped_by"], m["screen_skipped"]}
	if sc, ok := m["screen"].(map[string]any); ok {
		candidates = append(candidates, sc["error"], sc["error_code"])
	}
	for _, c := range candidates {
		if code, _ := c.(string); scriptFatalCodes[code] {
			return code
		}
	}
	return ""
}

// throw raises a JS Error the script may catch.
func (s *scriptRun) throw(call, code, outcome, msg string, result map[string]any) {
	if msg == "" {
		msg = code
	}
	obj, err := s.vm.New(s.vm.Get("Error"), s.vm.ToValue(call+": "+msg))
	if err != nil {
		panic(s.vm.ToValue(call + ": " + msg))
	}
	_ = obj.Set("code", code)
	_ = obj.Set("call", call)
	if outcome != "" {
		_ = obj.Set("outcome", outcome)
	}
	f := &scriptFailure{err: obj, code: code}
	if code == "unsupported" && call == "page.cdp" {
		f.hint = "Use the screenshot MCP tool for captures and page.resize for viewport changes."
	} else if code == "no_focused_field" {
		f.hint, _ = result["hint"].(string)
	}
	if f.hint != "" {
		_ = obj.Set("hint", f.hint)
	} else if h := hintFor(code, result); h != "" {
		_ = obj.Set("hint", h)
	}
	if sc, ok := result["screen"].(map[string]any); ok {
		f.summary = summarizeScreen(sc)
	}
	if result != nil {
		_ = obj.Set("result", result)
	}
	s.failure = f
	panic(obj)
}

func (s *scriptRun) sleep(call goja.FunctionCall) goja.Value {
	if revokedContext(s.ctx) || s.a.callerRevoked(s.opts.Caller) {
		s.stop("revoked", errAccessRevoked.Error(), "sleep")
		return goja.Undefined()
	}
	arg := call.Argument(0)
	if _, obj := arg.(*goja.Object); obj || len(call.Arguments) != 1 {
		s.throw("sleep", "invalid_args", "", "expected one integer in milliseconds.", nil)
	}
	ms, ok := asFloat64(arg.Export())
	if !ok || ms < 0 || ms > float64(maxScriptSleep.Milliseconds()) || ms != math.Trunc(ms) {
		s.throw("sleep", "invalid_args", "", "milliseconds must be an integer from 0 to 5000.", nil)
	}
	if ms == 0 {
		return goja.Undefined()
	}
	d := time.Duration(ms) * time.Millisecond
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
	case <-s.ctx.Done():
		s.stopForContext("sleep")
	}
	return goja.Undefined()
}

func (s *scriptRun) log(call goja.FunctionCall) goja.Value {
	if s.logCut {
		return goja.Undefined()
	}
	parts := make([]string, 0, len(call.Arguments))
	for _, v := range call.Arguments {
		parts = append(parts, s.formatLogValue(v))
	}
	line := strings.Join(parts, " ")
	if len(s.logs) >= maxScriptLogLines || s.logBytes+len(line) > maxScriptLogBytes {
		s.logs = append(s.logs, "… (log truncated)")
		s.logCut = true
		return goja.Undefined()
	}
	s.logs = append(s.logs, line)
	s.logBytes += len(line)
	return goja.Undefined()
}

func (s *scriptRun) formatLogValue(v goja.Value) string {
	if v == nil || goja.IsUndefined(v) {
		return "undefined"
	}
	if goja.IsNull(v) {
		return "null"
	}
	if _, ok := v.(*goja.Object); !ok {
		str := v.String()
		if len(str) > maxScriptLogBytes {
			return str[:maxScriptLogBytes]
		}
		return str
	}
	x, err := s.exportJSON(v, maxScriptLogBytes)
	if err != nil {
		return "[value too large to log]"
	}
	if b, err := json.Marshal(x); err == nil {
		return string(b)
	}
	return "[value]"
}

func (s *scriptRun) output(call goja.FunctionCall) goja.Value {
	key := clipRunes(call.Argument(0).String(), 64)
	if _, exists := s.outputs[key]; !exists && len(s.outputs) >= maxScriptOutputs {
		s.throw("output", "too_many_outputs", "", fmt.Sprintf("at most %d outputs", maxScriptOutputs), nil)
	}
	left := maxScriptResultBytes - s.outputBytes
	x, err := s.exportJSON(call.Argument(1), left)
	var size int
	if err == nil {
		b, mErr := json.Marshal(x)
		size, err = len(b)+len(key), mErr
		if err == nil && size > left {
			err = errExportTooLarge
		}
	}
	if err != nil {
		s.throw("output", "output_too_large", "", fmt.Sprintf("outputs are limited to %d bytes in all", maxScriptResultBytes), nil)
	}
	s.outputs[key] = x
	s.outputBytes += size
	return goja.Undefined()
}
