package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"net/url"
	"sync/atomic"
	"syscall"
	"time"
)

// A marker for accounting only. Any peer can set it on /health.
const probeHeader = "DroidPod-Self-Check"

func (a *App) controlFunnelCheck(w http.ResponseWriter, r *http.Request) {
	if !readControlBody(w, r, &struct{}{}) {
		return
	}
	if !a.funnelMode || a.transport.Load() == nil || !publicHostname(hostOnly(a.publicBase)) ||
		!a.checkingFunnel.CompareAndSwap(false, true) {
		writeControlJSON(w, http.StatusConflict, map[string]bool{"ok": false})
		return
	}
	defer a.checkingFunnel.Store(false)
	// No proxy, cookies, credentials, connection reuse or redirects. The only
	// destination comes from tsnet.Self, never from a request or a preference.
	dialer := &net.Dialer{Timeout: 12 * time.Second, Control: publicProbeAddress}
	tr := &http.Transport{DialContext: dialer.DialContext, DisableKeepAlives: true,
		DisableCompression: true, MaxResponseHeaderBytes: 8192, TLSHandshakeTimeout: 10 * time.Second}
	target := url.URL{Scheme: "https", Host: hostOnly(a.publicBase), Path: "/health"}
	writeControlJSON(w, http.StatusOK, checkFunnel(r.Context(), tr, target.String()))
}

// Check the resolved address at the socket. A private or MagicDNS answer
// cannot demonstrate the public path.
func publicProbeAddress(_, addr string, _ syscall.RawConn) error {
	ap, err := netip.ParseAddrPort(addr)
	ip := ap.Addr().Unmap()
	if err != nil || ap.Port() != 443 || !ip.IsGlobalUnicast() || ip.IsPrivate() || isTailnetIP(ip) || blockedWebhookIP(ip) {
		return errors.New("not a public address")
	}
	return nil
}

// Milestones are offsets from the start of a fresh connection, in milliseconds.
// A missing milestone is -1, distinct from a sub-millisecond success.
type funnelResult struct {
	Result    string `json:"result"`
	Elapsed   int64  `json:"elapsed_ms"`
	Connected int64  `json:"connected_ms"`
	Secure    int64  `json:"secure_ms"`
}

func checkFunnel(parent context.Context, tr http.RoundTripper, target string) funnelResult {
	start := time.Now()
	var connected, secure atomic.Int64
	connected.Store(-1)
	secure.Store(-1)
	result := func(code string) funnelResult {
		return funnelResult{code, time.Since(start).Milliseconds(), connected.Load(), secure.Load()}
	}
	ctx, cancel := context.WithTimeout(parent, 15*time.Second)
	defer cancel()
	// The callbacks may run on transport goroutines even after cancellation.
	var stage atomic.Value
	stage.Store("dns")
	ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{
		ConnectStart:      func(_, _ string) { stage.Store("tcp") },
		TLSHandshakeStart: func() { connected.Store(time.Since(start).Milliseconds()); stage.Store("tls") },
		GotConn:           func(httptrace.GotConnInfo) { secure.Store(time.Since(start).Milliseconds()); stage.Store("http") },
	})
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return result("unavailable")
	}
	req.Header.Set(probeHeader, "1")
	resp, err := tr.RoundTrip(req)
	if err != nil {
		return result(stage.Load().(string))
	}
	defer resp.Body.Close()
	var health struct {
		OK      bool   `json:"ok"`
		Service string `json:"service"`
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1025))
	if err != nil || len(body) > 1024 || resp.StatusCode != http.StatusOK || json.Unmarshal(body, &health) != nil || !health.OK || health.Service != "droidpod" {
		return result("http")
	}
	return result("ok")
}
