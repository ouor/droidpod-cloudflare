package main

import (
	"context"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"tailscale.com/ipn/ipnstate"
)

func idleFunnel(t *testing.T) *App {
	t.Helper()
	a := newApp(t.TempDir(), "", "test")
	a.funnelMode = true
	a.state.Tokens["paired"] = TokenRecord{ClientID: "c"}
	a.net.validated.Store(true)
	a.transport.Store(&transportStats{})
	wd := newTSWatchdog(time.Now, a.net.isOnline, a.net.rebind, nil, func(string) { t.Error("unexpected restart") })
	wd.observeStatus(t.Context(), &ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{Online: true}}, nil)
	a.watchdog.Store(wd)
	return a
}

func TestFunnelRecoveryWhileNodeOnline(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a := idleFunnel(t)
		var checks, rebinds atomic.Int32
		a.net.setRebind(func(context.Context) error { rebinds.Add(1); return nil })
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		go a.monitorFunnel(ctx, func(_ context.Context, allEndpoints bool) (funnelResult, bool) {
			if (checks.Add(1) > 1) != allEndpoints {
				t.Error("only confirmations should check every ingress")
			}
			return funnelResult{Result: "tls", transientTLS: true}, true
		})
		synctest.Wait()
		time.Sleep(funnelIdle)
		synctest.Wait()
		if checks.Load() != 1 || rebinds.Load() != 0 {
			t.Fatal(checks.Load(), rebinds.Load())
		}
		time.Sleep(funnelConfirm)
		synctest.Wait()
		if checks.Load() != 2 || rebinds.Load() != 1 || len(a.watchdog.Load().recheck) != 1 {
			t.Fatal(checks.Load(), rebinds.Load())
		}
		time.Sleep(funnelBackoff - time.Second)
		synctest.Wait()
		if checks.Load() != 2 || rebinds.Load() != 1 {
			t.Fatal(checks.Load(), rebinds.Load())
		}
		cancel()
		synctest.Wait()
	})
}

func TestFunnelRecoveryGuards(t *testing.T) {
	for name, change := range map[string]func(*App){
		"tailnet":     func(a *App) { a.funnelMode = false },
		"unpaired":    func(a *App) { clear(a.state.Tokens) },
		"offline":     func(a *App) { a.net.online.Store(false) },
		"unvalidated": func(a *App) { a.net.validated.Store(false) },
		"paused":      func(a *App) { a.setPaused(true) },
		"take":        func(a *App) { a.take.epoch.Store(1) },
		"busy":        func(a *App) { a.trackRun(t.Context(), "c") },
		"login": func(a *App) {
			a.watchdog.Load().observeStatus(t.Context(), &ipnstate.Status{BackendState: "NeedsLogin"}, nil)
		},
		"traffic": func(a *App) { a.transport.Load().request(false, 2, true, false) },
	} {
		t.Run(name, func(t *testing.T) {
			a := idleFunnel(t)
			change(a)
			if a.canProbeIdleFunnel() {
				t.Fatal("unexpected probe")
			}
		})
	}
}

func TestFunnelRecoveryDiscardsStaleFailures(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a := idleFunnel(t)
		a.net.setRebind(func(context.Context) error { t.Fatal("unexpected rebind"); return nil })
		for _, code := range []string{"ok", "dns", "tcp", "tls", "http", "unavailable"} {
			a.recoverFunnel(t.Context(), func(context.Context, bool) (funnelResult, bool) { return funnelResult{Result: code}, true })
		}
		for _, scenario := range []string{"ok", "partial", "manual check busy", "new route", "pause cycle", "owner cycle", "traffic during confirmation"} {
			calls := 0
			a.recoverFunnel(t.Context(), func(context.Context, bool) (funnelResult, bool) {
				calls++
				switch scenario {
				case "ok", "partial":
					if calls == 2 {
						return funnelResult{Result: scenario}, true
					}
				case "manual check busy":
					if calls == 2 {
						return funnelResult{}, false
					}
				case "new route":
					a.net.changes.Add(1)
				case "pause cycle":
					a.pauseEpoch.Add(2)
				case "owner cycle":
					a.take.epoch.Add(2)
				case "traffic during confirmation":
					if calls == 2 {
						a.transport.Load().request(false, 1, true, false)
					}
				}
				return funnelResult{Result: "tls", transientTLS: true}, true
			})
			if calls == 0 {
				t.Fatal(scenario)
			}
		}
	})
}

func TestFunnelRecoveryRebindError(t *testing.T) {
	for _, scenario := range []string{"retry succeeds", "retry fails", "path recovered", "route changed"} {
		t.Run(scenario, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a := idleFunnel(t)
				checks, attempts := 0, 0
				a.net.setRebind(func(context.Context) error {
					attempts++
					if scenario == "route changed" {
						a.net.changes.Add(1)
					}
					if attempts == 2 && scenario == "retry succeeds" {
						return nil
					}
					return context.DeadlineExceeded
				})
				backoff := a.recoverFunnel(t.Context(), func(context.Context, bool) (funnelResult, bool) {
					checks++
					if checks == 3 && scenario == "path recovered" {
						return funnelResult{Result: "ok"}, true
					}
					return funnelResult{Result: "tls", transientTLS: true}, true
				})
				wantRebinds, wantChecks := 2, 3
				if scenario == "route changed" {
					wantRebinds, wantChecks = 1, 2
				} else if scenario == "path recovered" {
					wantRebinds = 1
				}
				success := scenario == "retry succeeds"
				rechecked := len(a.watchdog.Load().recheck) != 0
				if backoff != success || attempts != wantRebinds || checks != wantChecks || rechecked != success {
					t.Fatalf("attempts=%d checks=%d backoff=%t", attempts, checks, backoff)
				}
			})
		})
	}
}
