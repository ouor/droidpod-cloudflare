package main

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"strings"
	"sync/atomic"
	"time"
)

const (
	// phoneBudgetMs is the longest the Android side lets one RPC run
	// (BridgeService.MAX_BUDGET_MS). The HTTP client waits 5 seconds longer, so
	// a wait or scroll loop that runs out of budget still gets to report its
	// own structured result instead of being cut off by a transport timeout.
	phoneBudgetMs   = 15000
	phoneRPCTimeout = (phoneBudgetMs + 5000) * time.Millisecond
	// longPhoneBudgetMs is the budget of the few actions that run a loop of
	// inputs on the phone (read_list): BridgeService.LONG_BUDGET_MS.
	longPhoneBudgetMs   = 45000
	longPhoneRPCTimeout = (longPhoneBudgetMs + 5000) * time.Millisecond
)

// phoneBudgetFor is the budget tsfunnel asks the phone to keep for action.
func phoneBudgetFor(action string) int64 {
	switch action {
	case "read_list", "browser_open", "browser_goto", "browser_back", "browser_reload", "browser_wait":
		return longPhoneBudgetMs
	}
	return phoneBudgetMs
}

// The outcome contract of every tool that changes something on the phone.
const (
	outcomeSent    = "sent"     // delivered once
	outcomeNotSent = "not_sent" // rejected before delivery; safe to retry once the cause is fixed
	outcomeUnknown = "unknown"  // may have been delivered; inspect before retrying
)

// phoneError is a failed phone RPC, classified by whether the input could
// have reached the device.
type phoneError struct {
	Outcome string
	Code    string
	Msg     string
}

type extraPhoneError struct {
	phoneError
	Extra map[string]any
}

func (e *extraPhoneError) Unwrap() error { return &e.phoneError }

func (e *phoneError) Error() string { return e.Msg }

// transportError classifies a failure to reach the Android bridge. A refused
// or failed connect means the request never left; anything after that
// (timeout, EOF, cancellation) leaves the action's fate open.
func transportError(err error) *phoneError {
	var op *net.OpError
	if errors.As(err, &op) && op.Op == "dial" {
		return &phoneError{outcomeNotSent, "bridge_unreachable", "phone bridge unreachable: " + err.Error()}
	}
	code := "bridge_interrupted"
	var ne net.Error
	switch {
	case errors.Is(err, context.Canceled):
		code = "request_cancelled"
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &ne) && ne.Timeout():
		code = "bridge_timeout"
	}
	return &phoneError{outcomeUnknown, code, "phone bridge did not answer: " + err.Error()}
}

func (a *App) callPhoneRPC(ctx context.Context, action string, params map[string]any) (json.RawMessage, error) {
	return a.callPhoneRPCWithMeta(ctx, action, params, rpcCaller{}, 0)
}

// linkPhoneError classifies a failed call over the local link. Whatever
// failed before the bridge proved that it holds the link secret never
// carried the request, so it is not_sent whatever the cause.
func linkPhoneError(le *linkError) *phoneError {
	switch {
	case errors.Is(le, errLinkNotConfigured), errors.Is(le, errLinkUnverified), errors.Is(le, errLinkRefused):
		return &phoneError{outcomeNotSent, "bridge_unverified", "the phone bridge did not prove it is the DroidPod app; nothing was sent"}
	case errors.Is(le, errLinkBadAnswer):
		return &phoneError{outcomeUnknown, "bridge_bad_response", "phone bridge sent an unreadable answer"}
	}
	pe := transportError(le.err)
	if !le.sent {
		pe.Outcome = outcomeNotSent
		if pe.Code != "request_cancelled" {
			pe.Code = "bridge_unreachable"
		}
	}
	return pe
}

// callPhoneRPCWithMeta also tells the phone who is calling: the name is for
// the on-screen indicator, the id is what the phone keys a client's own
// state by (an operation_id belongs to the client that chose it).
func (a *App) callPhoneRPCWithMeta(ctx context.Context, action string, params map[string]any, caller rpcCaller, leaseTTLMs int64) (json.RawMessage, error) {
	return a.callPhoneRPCBudget(ctx, action, params, caller, leaseTTLMs, phoneBudgetFor(action))
}

func init() {
	for _, o := range operations {
		if strings.HasPrefix(o.action, "browser_") {
			knownRPCActions[o.action] = true
		}
	}
}

var knownRPCActions = map[string]bool{
	"browser_status":           true,
	"browser_touch":            true,
	"browser_release":          true,
	"browser_screenshot":       true,
	"browser_invite":           true,
	"browser_owner_status":     true,
	"browser_owner_invite":     true,
	"browser_invite_end":       true,
	"browser_owner_begin":      true,
	"browser_owner_frame":      true,
	"browser_owner_tabs":       true,
	"browser_owner_input":      true,
	"browser_owner_tab":        true,
	"browser_owner_disconnect": true,
	"browser_owner_return":     true,
	"browser_owner_end":        true,
	"browser_revoke":           true,

	"status": true, "get_tree": true, "find": true, "read_text": true, "screenshot": true, "wait": true,
	"click": true, "type": true, "clipboard": true, "scroll": true, "drag": true,
	"pinch": true, "key": true, "global_action": true, "open_app": true, "open_url": true,
	"list_apps": true, "get_notifications": true, "reply_notification": true, "notification_action": true, "read_list": true,
	"files": true, "release": true, "update": true, "pairing_code": true,
	"take_begin": true, "take_frame": true, "take_input": true, "take_end": true, "take_idle_end": true,
}

func safeRPCAction(action string) string {
	if knownRPCActions[action] {
		return action
	}
	return "other"
}

type rpcTransportTrace struct {
	start       time.Time
	connMs      atomic.Int64
	wroteMs     atomic.Int64
	firstByteMs atomic.Int64
}

func newRPCTransportTrace(ctx context.Context) (context.Context, *rpcTransportTrace) {
	t := &rpcTransportTrace{start: time.Now()}
	t.connMs.Store(-1)
	t.wroteMs.Store(-1)
	t.firstByteMs.Store(-1)
	trace := &httptrace.ClientTrace{
		GetConn: func(string) {
			t.connMs.Store(-1)
			t.wroteMs.Store(-1)
			t.firstByteMs.Store(-1)
		},
		GotConn: func(httptrace.GotConnInfo) {
			t.connMs.Store(time.Since(t.start).Milliseconds())
		},
		WroteRequest: func(httptrace.WroteRequestInfo) {
			t.wroteMs.Store(time.Since(t.start).Milliseconds())
		},
		GotFirstResponseByte: func() {
			t.firstByteMs.Store(time.Since(t.start).Milliseconds())
		},
	}
	return httptrace.WithClientTrace(ctx, trace), t
}

// callPhoneRPCBudget is callPhoneRPCWithMeta with an explicit budget, which a
// script uses to keep a step inside its own time limit.
func (a *App) callPhoneRPCBudget(ctx context.Context, action string, params map[string]any, caller rpcCaller, leaseTTLMs, budgetMs int64) (json.RawMessage, error) {
	if params == nil {
		params = map[string]any{}
	}
	// The phone's browser may hold the owner's cookie. Keep agents away
	// from DroidPod's own host, including /take and /oauth. Android checks too.
	if address, ok := rpcDestination(action, params); ok {
		if pe := a.checkDestination(address, action != "open_url"); pe != nil {
			return nil, pe
		}
	}
	if budgetMs <= 0 || budgetMs > phoneBudgetFor(action) {
		budgetMs = phoneBudgetFor(action)
	}
	reqBody := map[string]any{
		"action":      action,
		"params":      params,
		"deadline_ms": budgetMs,
	}
	if epoch, ok := ctx.Value(scriptEpochKey{}).(int64); ok {
		reqBody["script_epoch"] = epoch
	}
	if strings.HasPrefix(action, "browser_") {
		gen := caller.AuthGen
		if caller.ClientID == "" || caller.TokenHash == "" && gen == 0 {
			gen = a.authGen.Load()
		}
		reqBody["auth_gen"] = gen
		reqBody["caller_id"] = caller.ClientID
	} else if caller.ClientID != "" {
		reqBody["caller_name"] = caller.displayName()
		reqBody["caller_id"] = caller.ClientID
	}
	if leaseTTLMs > 0 {
		reqBody["lease_ttl_ms"] = leaseTTLMs
	}
	payload, _ := json.Marshal(reqBody)
	client := a.httpClient
	// The owner tab RPC still requests Android's 15 s budget. Let the
	// enclosing take operation set its transport deadline (25 s).
	if budgetMs > phoneBudgetMs || action == "browser_owner_tab" {
		client = a.longHTTPClient
	}
	inFlight := a.rpcInFlight.Add(1)
	defer a.rpcInFlight.Add(-1)
	traceCtx, trace := newRPCTransportTrace(ctx)
	_, body, lerr := a.link.call(traceCtx, client, a.localRPCURL, http.MethodPost, payload)
	if lerr != nil {
		pe := linkPhoneError(lerr)
		log.Printf("[RPC] %s action=%s elapsed_ms=%d conn_ms=%d wrote_ms=%d header_ms=%d sent=%t in_flight=%d",
			pe.Code, safeRPCAction(action), time.Since(trace.start).Milliseconds(),
			trace.connMs.Load(), trace.wroteMs.Load(), trace.firstByteMs.Load(), lerr.sent, inFlight)
		return nil, pe
	}
	var rpcResp struct {
		OK        bool            `json:"ok"`
		Result    json.RawMessage `json:"result"`
		Error     string          `json:"error"`
		ErrorCode string          `json:"error_code"`
		Update    *updateNotice   `json:"update_notice"`
	}
	if err := json.Unmarshal(body, &rpcResp); err != nil {
		return nil, &phoneError{outcomeUnknown, "bridge_bad_response", "phone bridge sent an unreadable answer"}
	}
	if !rpcResp.OK {
		// The bridge only answers ok:false for requests it refused to run.
		if rpcResp.Error == "" {
			rpcResp.Error = "phone bridge refused the request"
		}
		if rpcResp.ErrorCode == "" {
			rpcResp.ErrorCode = "bridge_error"
		}
		return nil, &phoneError{outcomeNotSent, rpcResp.ErrorCode, rpcResp.Error}
	}
	a.updates.set(rpcResp.Update)
	return rpcResp.Result, nil
}

// rpcDestination is the address an action sends the phone's or the managed
// browser to, if it is one that does.
func rpcDestination(action string, params map[string]any) (string, bool) {
	switch action {
	case "open_url", "browser_open", "browser_goto":
	case "browser_owner_tab":
		if params["url"] == nil {
			return "", false
		}
	case "browser_cdp":
		if method := params["method"]; method != "Page.navigate" && method != "Target.createTarget" {
			return "", false
		}
		params, _ = params["params"].(map[string]any)
	default:
		return "", false
	}
	return optString(params, "url"), true
}

// hostOnly is the host of a base URL such as https://phone.tailnet.ts.net.
func hostOnly(base string) string {
	u, err := url.Parse(base)
	if err != nil {
		return ""
	}
	return strings.TrimSuffix(u.Hostname(), ".")
}
