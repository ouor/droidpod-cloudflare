package main

import (
	"context"
	"errors"
)

// errAccessRevoked is the cause an in-flight request or script is cancelled
// with when the owner taps Revoke All, or Revoke on its client.
var errAccessRevoked = errors.New("access was revoked on the phone")

type scriptEpochKey struct{}

var errScriptPaused = errors.New(pausedMessage)
var errOwnerStop = errors.New("the owner stopped running scripts on the phone")

type activeRun struct {
	script   bool
	clientID string
	cancel   context.CancelCauseFunc
}

// trackRun derives a context from ctx that Revoke All, or Revoke on
// clientID, cancels with errAccessRevoked. The returned func untracks it and
// releases the context.
func (a *App) trackRun(ctx context.Context, clientID string) (context.Context, func()) {
	return a.trackOperation(ctx, clientID, false)
}

func (a *App) trackScript(ctx context.Context, clientID string) (context.Context, func()) {
	return a.trackOperation(ctx, clientID, true)
}

func (a *App) trackOperation(ctx context.Context, clientID string, script bool) (context.Context, func()) {
	ctx, cancel := context.WithCancelCause(ctx)
	a.runsMu.Lock()
	if script {
		ctx = context.WithValue(ctx, scriptEpochKey{}, a.pauseEpoch.Load())
		if a.isPaused() {
			cancel(errScriptPaused)
		}
	}
	a.runSeq++
	id := a.runSeq
	a.runs[id] = activeRun{script: script, clientID: clientID, cancel: cancel}
	a.runsMu.Unlock()
	return ctx, func() {
		a.runsMu.Lock()
		delete(a.runs, id)
		a.runsMu.Unlock()
		cancel(nil)
	}
}

// cancelRuns stops every tracked run of clientID, or every run when
// clientID is "".
func (a *App) cancelRuns(clientID string) int {
	return a.cancelRunsWithCause(clientID, errAccessRevoked)
}

func (a *App) cancelRunsWithCause(clientID string, cause error) int {
	a.runsMu.Lock()
	defer a.runsMu.Unlock()
	return a.cancelRunsLocked(clientID, cause)
}

func (a *App) cancelRunsLocked(clientID string, cause error) int {
	n := 0
	for _, r := range a.runs {
		if (cause == errOwnerStop || cause == errScriptPaused) && !r.script {
			continue
		}
		if clientID == "" || r.clientID == clientID {
			r.cancel(cause)
			n++
		}
	}
	return n
}

// revokedContext reports whether ctx ended because access was revoked.
func revokedContext(ctx context.Context) bool {
	return errors.Is(context.Cause(ctx), errAccessRevoked)
}

// callerRevoked reports whether a caller that was authenticated earlier has
// lost its access since: Revoke All ran (another generation), or the token it
// came with is gone (Revoke on its client) or has expired. A caller that did
// not come with a token (an internal call, a test) is never revoked here.
func (a *App) callerRevoked(c rpcCaller) bool {
	if c.TokenHash == "" {
		return false
	}
	if c.AuthGen != a.authGen.Load() {
		return true
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	rec, ok := a.state.Tokens[c.TokenHash]
	if !ok || rec.ClientID != c.ClientID {
		return true
	}
	return rec.ExpiresAt > 0 && a.now().UnixMilli() > rec.ExpiresAt
}
