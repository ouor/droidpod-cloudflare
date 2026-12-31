package main

import (
	"context"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"runtime"
	"strings"
	"sync/atomic"
	"time"

	"github.com/HyunSeob/droidpod/tsfunnel/internal/cloudflare"
)

// This fork is reached through a Cloudflare Tunnel instead of Tailscale. All
// of that is in this file and in internal/cloudflare; the other files only
// have the calls listed in docs/cloudflare.md, so that a new upstream release
// can be merged. The app is told about the tunnel with the events upstream
// already has for Funnel, plus TUNNEL_ERROR.

// cloudflareOnly is a constant so that the linker leaves tsnet out.
const cloudflareOnly = true

// cloudflareHost is the public hostname once it is known.
var cloudflareHost atomic.Pointer[string]

func init() {
	// cloudflared's edge discovery keeps the *net.Resolver it finds when its
	// package is initialized, so replacing net.DefaultResolver in main does
	// not reach it. Android has no resolv.conf: without this it asks [::1].
	if runtime.GOOS == "android" {
		net.DefaultResolver.PreferGo = true
		net.DefaultResolver.Dial = androidDNS.Dial
	}
}

// publicHostname reports whether host is a name this server has on the public
// internet, which the connection check may request.
func publicHostname(host string) bool {
	if own := cloudflareHost.Load(); own != nil && *own == host {
		return true
	}
	return strings.HasSuffix(host, ".ts.net")
}

// serveCloudflare answers requests from the tunnel and does not return.
// Without a usable token it only says so: the control API keeps running, and
// the app starts a new process once the owner has entered a token.
func (a *App) serveCloudflare() {
	token := os.Getenv("TUNNEL_TOKEN")
	_ = os.Unsetenv("TUNNEL_TOKEN")

	a.takeSTUN = "stun:stun.cloudflare.com:3478"
	stats := &transportStats{}
	// The checks at the edge are gone with its last connection, not with a
	// status poll, so there is nothing for this watchdog to watch. It only
	// carries the state to /control/status.
	wd := newTSWatchdog(a.now, a.net.isOnline, nil, nil, nil)
	limited := newPublicServer(a).Handler
	announce := a.announceCloudflare(wd)

	t, err := cloudflare.New(cloudflare.Options{
		Token:      token,
		Hostname:   os.Getenv("TUNNEL_HOSTNAME"),
		HostOnline: a.net.isOnline,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			stats.request(true, r.ProtoMajor, r.URL.Path == "/mcp",
				r.URL.Path == "/health" && r.Header.Get(probeHeader) == "1")
			limited.ServeHTTP(w, r)
		}),
		OnHostname: func(host string) {
			if a.publicBase != "" {
				// Everything handed out so far names the old address. A new
				// process starts clean, and the app brings it up at once.
				log.Print("[Tunnel] the public hostname changed; restarting")
				os.Exit(0)
			}
			// Set before the first request for this host is let through.
			a.publicBase = "https://" + host
			cloudflareHost.Store(&host)
			a.transport.Store(stats)
			emit("PUBLIC_BASE=%s", a.publicBase)
			emit("MCP_URL=%s/mcp", a.publicBase)
		},
		OnState: announce,
		OnDial:  stats.accept,
		OnEdge: func(elapsed time.Duration, err error) {
			stats.handshake(handshakeTiming{}, elapsed, false, err)
		},
		KeepAlive: func(r *http.Request) bool { return r.Method == http.MethodPost && r.URL.Path == "/mcp" },
	})
	a.acceptNetworkUpdates(t)
	if err != nil {
		announce(cloudflare.State{Error: err.Error()})
		select {}
	}
	ctx := context.Background()
	go stats.report(ctx)
	go a.followNetwork(ctx, t)
	t.Run(ctx)
}

// announceCloudflare passes the tunnel's state on: to the app as events, and
// to /control/status through wd.
func (a *App) announceCloudflare(wd *tsWatchdog) func(cloudflare.State) {
	a.watchdog.Store(wd)
	var last cloudflare.State
	served := false
	return func(s cloudflare.State) {
		wd.mu.Lock()
		wd.hasSnapshot = true
		wd.health = tailscaleHealth{BackendState: "Running", Online: s.Ready}
		wd.mu.Unlock()
		switch {
		case s.Ready && !served:
			served = true
			emit("FUNNEL_LISTENING")
			emit("READY Funnel listening on %s/mcp", a.publicBase)
		case s.Ready && !last.Ready:
			emit("TS_ONLINE")
		case !s.Ready && last.Ready:
			emit("TS_OFFLINE=%s", "tunnel")
		}
		if s.Error != "" && s.Error != last.Error {
			emit("TUNNEL_ERROR=%s", s.Error)
		}
		last = s
	}
}

// acceptNetworkUpdates makes /control/network answer that the update was acted
// on. Without that answer the app keeps sending the same state again. What has
// to be replaced is up to followNetwork; here the connections that are down
// only stop waiting, since Android may have found the network usable again
// without a change of its addresses. t is nil without a usable token.
func (a *App) acceptNetworkUpdates(t *cloudflare.Tunnel) {
	a.net.setRebind(func(context.Context) error {
		if t != nil {
			t.NetworkChanged(false, nil)
		}
		return nil
	})
}

// routeCheckInterval is how often the connections are compared with the
// network in use. A check is one system call each, and nothing is sent.
const routeCheckInterval = 5 * time.Second

// followNetwork replaces the connections that did not survive a change of the
// phone's network. Android also reports changes that leave them alone, and
// those must not interrupt a request.
func (a *App) followNetwork(ctx context.Context, t *cloudflare.Tunnel) {
	iface, addrs := phoneNetwork()
	routes := time.NewTicker(routeCheckInterval)
	defer routes.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-routes.C:
			if n := t.CheckRoutes(); n > 0 {
				log.Printf("[Tunnel] the phone uses another network; replacing %d connection(s)", n)
			}
			continue
		case <-a.net.certWakeCh(): // signaled for every change, never dropped
		}
		nextIface, next := phoneNetwork()
		var removed []netip.Addr
		for ip := range addrs {
			if !next[ip] {
				removed = append(removed, ip)
			}
		}
		if n := t.NetworkChanged(nextIface != iface, removed); n > 0 {
			log.Printf("[Tunnel] the network changed; replacing %d connection(s)", n)
		}
		iface, addrs = nextIface, next
	}
}

// phoneNetwork is the default interface and the addresses Android reported last.
func phoneNetwork() (string, map[netip.Addr]bool) {
	androidIfaces.mu.RLock()
	defer androidIfaces.mu.RUnlock()
	addrs := make(map[netip.Addr]bool)
	for _, i := range androidIfaces.list {
		for _, a := range i.AltAddrs {
			if n, ok := a.(*net.IPNet); ok {
				if ip, ok := netip.AddrFromSlice(n.IP); ok {
					addrs[ip.Unmap()] = true
				}
			}
		}
	}
	return androidIfaces.defaultIface, addrs
}
