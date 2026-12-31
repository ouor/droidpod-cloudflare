package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// funnelNet stands in for DNS and the public internet: it answers lookups with
// the addresses it was given and routes each one to a local listener. An
// address without a listener has no route.
type funnelNet struct {
	routes map[string]string
	extra  []string

	mu     sync.Mutex
	dialed []string
}

func (n *funnelNet) checker(cfg *tls.Config) *funnelChecker {
	return &funnelChecker{
		lookup: func(_ context.Context, network, _ string) ([]netip.Addr, error) {
			var out []netip.Addr
			for _, raw := range append(slices.Sorted(maps.Keys(n.routes)), n.extra...) {
				if ip := netip.MustParseAddr(raw); ip.Is4() == (network == "ip4") {
					out = append(out, ip)
				}
			}
			if len(out) == 0 {
				return nil, errors.New("no such host")
			}
			return out, nil
		},
		dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
			ap := netip.MustParseAddrPort(addr)
			n.mu.Lock()
			n.dialed = append(n.dialed, ap.Addr().String())
			n.mu.Unlock()
			if err := publicProbeAddress(network, addr, nil); err != nil {
				return nil, err
			}
			to := n.routes[ap.Addr().String()]
			if to == "" {
				return nil, syscall.ENETUNREACH
			}
			return (&net.Dialer{}).DialContext(ctx, network, to)
		},
		tls: cfg, dnsTimeout: 5 * time.Second, probeTimeout: 5 * time.Second,
	}
}

func healthyFunnel(w http.ResponseWriter, _ *http.Request) {
	io.WriteString(w, `{"ok":true,"service":"droidpod"}`)
}

// testIngress starts a healthy endpoint and returns its address and a TLS
// config that trusts its certificate for example.com.
func testIngress(t *testing.T, h http.HandlerFunc) (string, *tls.Config) {
	t.Helper()
	s := httptest.NewTLSServer(h)
	t.Cleanup(s.Close)
	return s.Listener.Addr().String(), s.Client().Transport.(*http.Transport).TLSClientConfig
}

// silentIngress accepts TCP and then either never answers or hangs up.
// When hang is true, closed receives once per accepted connection when the peer
// closes it (before test cleanup).
func silentIngress(t *testing.T, hang bool) (string, <-chan struct{}) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	closed := make(chan struct{}, 16)
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			if hang {
				t.Cleanup(func() { conn.Close() })
				go func() {
					_, _ = io.Copy(io.Discard, conn)
					closed <- struct{}{}
				}()
			} else {
				conn.Close()
			}
		}
	}()
	return ln.Addr().String(), closed
}

func TestFunnelCheckDoesNotTimeDoHAsFunnelTLS(t *testing.T) {
	ingress, cfg := testIngress(t, healthyFunnel)
	for _, tc := range []struct {
		name, want string
		code       dnsmessage.RCode
		a          []byte
	}{
		{"no such name", "dns", dnsmessage.RCodeNameError, nil},
		{"private answer", "tcp", dnsmessage.RCodeSuccess, []byte{127, 0, 0, 1}},
		{"no route", "tcp", dnsmessage.RCodeSuccess, []byte{203, 0, 113, 2}},
		{"public answer", "ok", dnsmessage.RCodeSuccess, []byte{203, 0, 113, 1}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var hits atomic.Int32
			doh := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				q, _ := io.ReadAll(r.Body)
				answer, err := buildTestDNSAnswer(q, tc.code, false, tc.a, nil)
				if err != nil {
					t.Error(err)
					return
				}
				time.Sleep(20 * time.Millisecond)
				hits.Add(1)
				w.Write(answer)
			}))
			defer doh.Close()
			resolver := newAndroidDNSResolver()
			resolver.publicDNS = nil
			resolver.dohEndpoints = []string{doh.URL}
			resolver.dohClient = doh.Client()
			public := &funnelNet{routes: map[string]string{"203.0.113.1": ingress}}
			c := public.checker(cfg)
			c.lookup = (&net.Resolver{PreferGo: true, Dial: resolver.Dial}).LookupNetIP
			got := c.check(t.Context(), "example.com")
			if hits.Load() == 0 || got.Result != tc.want {
				t.Fatalf("DoH requests %d, check %+v", hits.Load(), got)
			}
			if tc.want == "ok" {
				// The resolver's own TLS must not stand in for the endpoint's.
				if got.Connected < 20 || got.Secure < got.Connected || got.Elapsed < got.Secure {
					t.Fatalf("milestones out of order: %+v", got)
				}
			} else if got.Connected != -1 || got.Secure != -1 {
				t.Fatalf("DoH timed as the endpoint: %+v", got)
			}
		})
	}
}

func TestFunnelCheckReportsPartialIngress(t *testing.T) {
	good, cfg := testIngress(t, healthyFunnel)
	bad, _ := testIngress(t, func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusBadGateway) })
	drop, _ := silentIngress(t, false)
	all := func(n int) funnelFamily { return funnelFamily{OK: n} }
	for _, tc := range []struct {
		name   string
		v4, v6 []string
		want   string
		f4, f6 funnelFamily
	}{
		{"all healthy", []string{good, good}, []string{good, good}, "ok", all(2), all(2)},
		{"IPv4 only network", []string{good, good}, []string{"", ""}, "ok", all(2), funnelFamily{TCP: 2, Unreachable: true}},
		{"IPv6 only network", []string{"", ""}, []string{good, good}, "ok", funnelFamily{TCP: 2, Unreachable: true}, all(2)},
		{"no AAAA records", []string{good, good}, nil, "ok", all(2), funnelFamily{}},
		{"half of each family", []string{good, drop}, []string{good, drop}, "partial", funnelFamily{OK: 1, TLS: 1}, funnelFamily{OK: 1, TLS: 1}},
		{"half of IPv4 without IPv6", []string{good, drop}, []string{"", ""}, "partial", funnelFamily{OK: 1, TLS: 1}, funnelFamily{TCP: 2, Unreachable: true}},
		{"half of IPv6", []string{good, good}, []string{good, drop}, "partial", all(2), funnelFamily{OK: 1, TLS: 1}},
		{"IPv6 fails after TCP", []string{good, good}, []string{drop, drop}, "partial", all(2), funnelFamily{TLS: 2}},
		{"one TCP failure in a family", []string{good, ""}, []string{good, good}, "partial", funnelFamily{OK: 1, TCP: 1}, all(2)},
		{"one HTTP failure", []string{good, bad}, nil, "partial", funnelFamily{OK: 1, HTTP: 1}, funnelFamily{}},
		{"no TCP at all", []string{"", ""}, []string{"", ""}, "tcp", funnelFamily{TCP: 2}, funnelFamily{TCP: 2}},
		{"TLS fails without IPv6", []string{drop, drop}, []string{"", ""}, "tls", funnelFamily{TLS: 2}, funnelFamily{TCP: 2, Unreachable: true}},
		{"all HTTP failures", []string{bad}, []string{bad}, "http", funnelFamily{HTTP: 1}, funnelFamily{HTTP: 1}},
		{"furthest stage", []string{drop, bad}, []string{"", drop}, "http", funnelFamily{TLS: 1, HTTP: 1}, funnelFamily{TCP: 1, TLS: 1}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			public := &funnelNet{routes: map[string]string{}}
			for i, to := range tc.v4 {
				public.routes[fmt.Sprintf("203.0.113.%d", i+1)] = to
			}
			for i, to := range tc.v6 {
				public.routes[fmt.Sprintf("2001:db8::%d", i+1)] = to
			}
			got := public.checker(cfg).check(t.Context(), "example.com")
			if got.Result != tc.want || got.IPv4 != tc.f4 || got.IPv6 != tc.f6 || got.transientTLS != (tc.want == "tls") {
				t.Fatalf("got %+v", got)
			}
			if len(public.dialed) != len(public.routes) {
				t.Fatalf("dialed %v", public.dialed)
			}
			if hasTCP, hasTLS := tc.want != "tcp", tc.want != "tcp" && tc.want != "tls"; (got.Connected >= 0) != hasTCP || (got.Secure >= 0) != hasTLS {
				t.Fatalf("milestones: %+v", got)
			}
			b, _ := json.Marshal(got)
			if strings.Contains(string(b), "203.0.113") || strings.Contains(string(b), "2001:db8") || strings.Contains(string(b), "example") {
				t.Fatalf("address in the reply: %s", b)
			}
		})
	}
}

// The incident this check exists for: TCP opens and ClientHello gets no answer.
func TestFunnelCheckBoundsSilentIngress(t *testing.T) {
	good, cfg := testIngress(t, healthyFunnel)
	hang, closed := silentIngress(t, true)
	public := &funnelNet{routes: map[string]string{
		"203.0.113.1": hang, "203.0.113.2": good, "2001:db8::1": hang, "2001:db8::2": good}}
	c := public.checker(cfg)
	c.probeTimeout = 300 * time.Millisecond
	got := c.check(t.Context(), "example.com")
	want := funnelFamily{OK: 1, TLS: 1}
	if got.Result != "partial" || got.transientTLS || got.IPv4 != want || got.IPv6 != want {
		t.Fatalf("got %+v", got)
	}
	// In parallel, and with the milestones of an endpoint that answered.
	if got.Elapsed < 300 || got.Elapsed >= 1000 || got.Secure < 0 || got.Secure >= 300 {
		t.Fatalf("times: %+v", got)
	}
	// Both hanging sockets must be closed by the client, not leaked after check returns.
	waitClosed := func(n int) {
		t.Helper()
		deadline := time.After(time.Second)
		for range n {
			select {
			case <-closed:
			case <-deadline:
				t.Fatal("hanging TLS socket stayed open after check returned")
			}
		}
	}
	waitClosed(2)

	// Canceling the parent context early must also close hanging handshakes.
	c.probeTimeout = 5 * time.Second
	ctx, cancel := context.WithTimeout(t.Context(), 150*time.Millisecond)
	defer cancel()
	c.check(ctx, "example.com")
	waitClosed(2)
}

func TestFunnelCheckKeepsOneFamilyWhenTheOtherLookupStalls(t *testing.T) {
	good, cfg := testIngress(t, healthyFunnel)
	public := &funnelNet{routes: map[string]string{"203.0.113.1": good}}
	c := public.checker(cfg)
	c.dnsTimeout = 50 * time.Millisecond
	lookup := c.lookup
	c.lookup = func(ctx context.Context, network, host string) ([]netip.Addr, error) {
		if network == "ip6" {
			<-ctx.Done()
			return nil, ctx.Err()
		}
		return lookup(ctx, network, host)
	}
	if got := c.check(t.Context(), "example.com"); got.Result != "ok" || got.IPv4.OK != 1 {
		t.Fatalf("got %+v", got)
	}
}

func TestFunnelEndpointsArePublicUniqueAndCapped(t *testing.T) {
	parse := func(raw ...string) (out []netip.Addr) {
		for _, s := range raw {
			out = append(out, netip.MustParseAddr(s))
		}
		return out
	}
	got := funnelEndpoints(parse("203.0.113.1", "203.0.113.1", "::ffff:203.0.113.1", "2001:db8::1", "2001:db8::1",
		"127.0.0.1", "10.0.0.1", "100.90.1.2", "0.0.0.0", "::1", "fe80::1", "fd7a:115c:a1e0::1", "fc00::1", "2001:db8::2%eth0"))
	if !slices.Equal(got, parse("203.0.113.1", "2001:db8::1")) {
		t.Fatalf("got %v", got)
	}
	for _, tc := range []struct{ v4, v6, want4, want6 int }{{20, 20, 8, 8}, {20, 3, 13, 3}, {0, 40, 0, 16}, {4, 4, 4, 4}} {
		var addrs []netip.Addr
		for i := range tc.v4 {
			addrs = append(addrs, netip.AddrFrom4([4]byte{203, 0, 113, byte(i + 1)}))
		}
		for i := range tc.v6 {
			addrs = append(addrs, netip.MustParseAddr(fmt.Sprintf("2001:db8::%x", i+1)))
		}
		var n4, n6 int
		for _, ip := range funnelEndpoints(addrs) {
			if ip.Is4() {
				n4++
			} else {
				n6++
			}
		}
		if n4 != tc.want4 || n6 != tc.want6 {
			t.Errorf("%d+%d addresses: probed %d+%d", tc.v4, tc.v6, n4, n6)
		}
	}
}

func TestFunnelCheckNeverDialsPrivateAnswers(t *testing.T) {
	good, cfg := testIngress(t, healthyFunnel)
	public := &funnelNet{routes: map[string]string{}, extra: []string{"100.90.1.2", "10.0.0.1", "::1"}}
	if got := public.checker(cfg).check(t.Context(), "example.com"); got.Result != "tcp" || got.IPv4 != (funnelFamily{}) || len(public.dialed) != 0 {
		t.Fatalf("got %+v, dialed %v", got, public.dialed)
	}
	public.routes["203.0.113.1"] = good
	if got := public.checker(cfg).check(t.Context(), "example.com"); got.Result != "ok" || !slices.Equal(public.dialed, []string{"203.0.113.1"}) {
		t.Fatalf("got %+v, dialed %v", got, public.dialed)
	}
	// The dialer that ships repeats the rule at the socket.
	if conn, err := newFunnelChecker().dial(t.Context(), "tcp", good); err == nil || !strings.Contains(err.Error(), "not a public address") {
		if conn != nil {
			conn.Close()
		}
		t.Fatalf("dialed a loopback address: %v", err)
	}
}

func TestFunnelCheckFitsTheAppsTimeout(t *testing.T) {
	// Diagnostics.check waits 18 seconds.
	if funnelCheckTimeout > 15*time.Second || funnelCheckTimeout-funnelDNSTimeout < 8*time.Second || funnelDialTimeout >= funnelProbeTimeout {
		t.Fatal("check timeouts leave no room for the reply or for the probes")
	}
}

func TestTransportSampleIsLocalAndSurvivesReporting(t *testing.T) {
	app, _, _ := newTestApp(t)
	client, base, stats := testTransport(t, app, true)
	app.transport.Store(stats)
	public := &funnelNet{routes: map[string]string{"203.0.113.1": strings.TrimPrefix(base, "https://")}}
	probe := public.checker(client.Transport.(*http.Transport).TLSClientConfig.Clone())
	probe.tls.ClientSessionCache = nil
	if result := probe.check(t.Context(), "example.com"); result.Result != "ok" {
		t.Fatalf("probe: %+v", result)
	}
	first := stats.snapshot()
	if first.AcceptedAt == 0 || first.OK != 1 || first.OKAt == 0 || first.HTTPAt != 0 || first.MCPAt != 0 {
		t.Fatalf("probe counted as external: %+v", first)
	}
	resp, err := client.Get(base + "/mcp")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	stats.handshake(handshakeTiming{}, time.Second, false, context.DeadlineExceeded)
	stats.take()
	before := stats.snapshot()
	if before.HTTPAt == 0 || before.MCPAt != before.HTTPAt || before.FailedAt == 0 || before.Failed != 1 || before.Timeouts != 1 || before.OK == 0 {
		t.Fatalf("missing cumulative observations: %+v", before)
	}
	client.CloseIdleConnections() // The test listener has one slot.
	time.Sleep(2 * time.Millisecond)
	result := probe.check(t.Context(), "example.com")
	after := stats.snapshot()
	if result.Result != "ok" || after.HTTPAt != before.HTTPAt || after.MCPAt != before.MCPAt ||
		after.OK != before.OK+1 || after.Failed != before.Failed || after.Timeouts != before.Timeouts {
		t.Fatalf("self-check moved last request: %+v %+v", result, after)
	}
	status, out := control(t, newControlServer(t, app), "secret", "GET", "/control/status", "")
	b, _ := json.Marshal(out["transport"])
	var got transportSnapshot
	if status != 200 || json.Unmarshal(b, &got) != nil || got != *after {
		t.Fatalf("control snapshot %d %s", status, b)
	}
	resp, err = client.Get(base + "/health")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if strings.Contains(string(body), "transport") || strings.Contains(string(body), "mcp_at") {
		t.Fatalf("public diagnostics: %s", body)
	}
}

func TestFunnelCheckRequiresPublicListener(t *testing.T) {
	for _, tc := range []struct {
		mode, listener bool
		base           string
	}{
		{true, false, "https://node.test.ts.net"},
		{false, true, "https://node.test.ts.net"},
		{true, true, "https://invalid.example"},
	} {
		app, _, _ := newTestApp(t)
		app.funnelMode = tc.mode
		app.publicBase = tc.base
		if tc.listener {
			app.transport.Store(&transportStats{})
		}
		status, _ := control(t, newControlServer(t, app), "secret", "POST", "/control/funnel-check", `{"url":"https://example.org"}`)
		if status != 409 {
			t.Fatalf("unexpected check status %d", status)
		}
	}
	for _, addr := range []string{"127.0.0.1:443", "[::1]:443", "0.0.0.0:443", "[::ffff:127.0.0.1]:443", "10.1.2.3:443", "100.90.1.2:443", "1.1.1.1:18788"} {
		if publicProbeAddress("tcp", addr, nil) == nil {
			t.Errorf("accepted %q", addr)
		}
	}
	if publicProbeAddress("tcp", "1.1.1.1:443", nil) != nil {
		t.Fatal("public address refused")
	}
}

func TestFunnelCheckSendsOneBoundedAnonymousRequestToEach(t *testing.T) {
	var calls atomic.Int32
	serve := func(h http.HandlerFunc) (string, *tls.Config) {
		return testIngress(t, func(w http.ResponseWriter, r *http.Request) {
			calls.Add(1)
			if r.Method != "GET" || r.URL.Path != "/health" || r.Host != "example.com" || r.Header.Get(probeHeader) != "1" ||
				r.Header.Get("Authorization") != "" || r.Header.Get("Cookie") != "" || !r.Close {
				t.Error("unexpected probe")
			}
			http.SetCookie(w, &http.Cookie{Name: "a", Value: "b"})
			h(w, r)
		})
	}
	redirect, cfg := serve(func(w http.ResponseWriter, r *http.Request) { http.Redirect(w, r, "/health", http.StatusFound) })
	large, _ := serve(func(w http.ResponseWriter, _ *http.Request) {
		io.WriteString(w, `{"ok":true,"service":"droidpod"}`+strings.Repeat(" ", 1024))
	})
	wrong, _ := serve(func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, `{"ok":true,"service":"other"}`) })
	good, _ := serve(healthyFunnel)
	public := &funnelNet{routes: map[string]string{
		"203.0.113.1": redirect, "203.0.113.2": large, "203.0.113.3": wrong, "203.0.113.4": good}}
	if got := public.checker(cfg).check(t.Context(), "example.com"); got.Result != "partial" || got.IPv4 != (funnelFamily{OK: 1, HTTP: 3}) {
		t.Fatalf("got %+v", got)
	}
	if calls.Load() != 4 {
		t.Fatal("unexpected retry or redirect")
	}
	// A certificate that is not trusted, or is for another name, is a TLS failure.
	for host, cfg := range map[string]*tls.Config{"example.com": nil, "other.test": cfg} {
		if got := public.checker(cfg).check(t.Context(), host); got.Result != "tls" || got.transientTLS || got.Connected < 0 || got.Secure != -1 {
			t.Fatalf("untrusted TLS for %s: %+v", host, got)
		}
	}
	if calls.Load() != 4 {
		t.Fatal("request sent over untrusted TLS")
	}
}

func TestFunnelConfirmationRejectsMixedTLSFailures(t *testing.T) {
	drop := endpointProbe{stage: "tls", transientTLS: true, v4: true}
	cert := endpointProbe{stage: "tls"}
	for _, probes := range [][]endpointProbe{{drop, cert}, {cert, drop}} {
		if got := summarizeFunnel(probes); got.Result != "tls" || got.transientTLS {
			t.Fatalf("certificate failure should suppress automatic recovery: %+v", got)
		}
	}
}

func TestFunnelCheckTransientTLS(t *testing.T) {
	for _, err := range []error{io.EOF, io.ErrUnexpectedEOF, context.DeadlineExceeded,
		&net.OpError{Op: "read", Err: syscall.ECONNRESET}, syscall.EPIPE} {
		if !transientHandshakeError(err) {
			t.Errorf("handshake error should be transient: %v", err)
		}
	}
}
