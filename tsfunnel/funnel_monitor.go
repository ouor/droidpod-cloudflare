package main

import (
	"context"
	"time"
)

const (
	funnelIdle    = 5 * time.Minute
	funnelConfirm = 30 * time.Second
	funnelBackoff = 30 * time.Minute
)

// The control connection can stay up while the Funnel ingress path stalls.
// Only our own fresh TLS probes count. Public handshake failures and missing
// client requests alone never trigger a rebind or a process restart.
func (a *App) monitorFunnel(ctx context.Context, probe func(context.Context, bool) (funnelResult, bool)) {
	timer := time.NewTimer(funnelIdle)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		delay := funnelIdle
		if a.recoverFunnel(ctx, probe) {
			delay = funnelBackoff
		}
		timer.Reset(delay)
	}
}

func (a *App) canProbeIdleFunnel() bool {
	if !a.funnelMode || !a.net.isOnline() || !a.net.validated.Load() || a.isPaused() || a.take.blocked() {
		return false
	}
	wd, stats := a.watchdog.Load(), a.transport.Load()
	if wd == nil || stats == nil {
		return false
	}
	h := wd.snapshot()
	if h == nil || h.BackendState != "Running" || !h.Online || h.KeyExpired || h.AuthURL != "" {
		return false
	}
	if at := stats.snapshot().HTTPAt; at != 0 && a.now().Sub(time.UnixMilli(at)) < funnelIdle {
		return false
	}
	a.mu.Lock()
	paired := len(a.state.Tokens) > 0
	a.mu.Unlock()
	a.runsMu.Lock()
	busy := len(a.runs) > 0
	a.runsMu.Unlock()
	return paired && !busy
}

// Keep probes off the node watchdog's poll loop. Discard both observations
// if the network, pause state or owner turn changed while we waited.
func (a *App) recoverFunnel(ctx context.Context, probe func(context.Context, bool) (funnelResult, bool)) bool {
	network, pause, owner := a.net.changes.Load(), a.pauseEpoch.Load(), a.take.epoch.Load()
	eligible := func() bool {
		return ctx.Err() == nil && a.canProbeIdleFunnel() && network == a.net.changes.Load() &&
			pause == a.pauseEpoch.Load() && owner == a.take.epoch.Load()
	}
	failedTLS := func(allEndpoints bool) bool {
		if !eligible() {
			return false
		}
		result, ok := probe(ctx, allEndpoints)
		return ok && result.transientTLS
	}
	if !failedTLS(false) {
		return false
	}
	// Rebind reports whether it ran even when it failed. Allow one retry
	// only after a fresh confirmation. Only success earns the long backoff.
	for range 2 {
		select {
		case <-ctx.Done():
			return false
		case <-time.After(funnelConfirm):
		}
		if !failedTLS(true) || !eligible() {
			return false
		}
		rctx, cancel := context.WithTimeout(ctx, 10*time.Second)
		ran, err := a.net.rebind(rctx, "funnel_tls")
		cancel()
		if err != nil {
			continue
		}
		if ran {
			a.watchdog.Load().recheckSoon()
		}
		return ran
	}
	return false
}
