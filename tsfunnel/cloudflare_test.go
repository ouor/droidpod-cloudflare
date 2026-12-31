package main

import (
	"bytes"
	"io"
	"log"
	"strings"
	"testing"

	"github.com/HyunSeob/droidpod/tsfunnel/internal/cloudflare"
)

// The app understands upstream's events; these are the sequences it gets.
func TestCloudflareStateBecomesEvents(t *testing.T) {
	a, _, _ := newTestApp(t)
	a.publicBase = "https://phone.example.com"
	var out bytes.Buffer
	log.SetOutput(&out)
	log.SetFlags(0)
	t.Cleanup(func() { log.SetOutput(processOut); log.SetFlags(log.LstdFlags) })

	wd := newTSWatchdog(a.now, nil, nil, nil, nil)
	announce := a.announceCloudflare(wd)
	step := func(s cloudflare.State, want ...string) {
		t.Helper()
		out.Reset()
		announce(s)
		got, _ := io.ReadAll(&out)
		if strings.TrimSpace(string(got)) != strings.Join(want, "\n") {
			t.Errorf("%+v: events %q, want %q", s, got, want)
		}
		if wd.health.Online != s.Ready || !wd.hasSnapshot {
			t.Errorf("%+v: /control/status says %+v", s, wd.health)
		}
	}
	step(cloudflare.State{Error: cloudflare.EdgeUnreachable}, "TUNNEL_ERROR=edge_unreachable")
	step(cloudflare.State{Ready: true}, "FUNNEL_LISTENING",
		"READY Funnel listening on https://phone.example.com/mcp")
	step(cloudflare.State{}, "TS_OFFLINE=tunnel")
	step(cloudflare.State{Ready: true}, "TS_ONLINE")
	step(cloudflare.State{Error: cloudflare.NotRouted}, "TS_OFFLINE=tunnel", "TUNNEL_ERROR=hostname_not_routed")
	step(cloudflare.State{Ready: true}, "TS_ONLINE")
}

func TestPublicHostname(t *testing.T) {
	host := "phone.example.com"
	cloudflareHost.Store(&host)
	t.Cleanup(func() { cloudflareHost.Store(nil) })
	for h, want := range map[string]bool{host: true, "x.tail1.ts.net": true, "nas.example.com": false, "": false} {
		if publicHostname(h) != want {
			t.Errorf("%q: %v", h, !want)
		}
	}
}

// The app sends its network state again until the answer says "rebound".
func TestNetworkUpdatesAreAccepted(t *testing.T) {
	a := &App{net: newNetworkManager(nil)}
	a.acceptNetworkUpdates(nil)
	rebound, err := a.net.applyUpdate(t.Context(), "", "", "", true, "test")
	if err != nil || !rebound {
		t.Fatalf("rebound = %v, %v; the app would keep retrying", rebound, err)
	}
}
