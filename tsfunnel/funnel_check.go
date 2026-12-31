package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"net/url"
	"sync"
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
	result, ok := a.probeFunnel(r.Context(), true)
	if !ok {
		writeControlJSON(w, http.StatusConflict, map[string]bool{"ok": false})
		return
	}
	writeControlJSON(w, http.StatusOK, result)
}

func (a *App) probeFunnel(ctx context.Context, allEndpoints bool) (funnelResult, bool) {
	if !a.funnelMode || a.transport.Load() == nil || !publicHostname(hostOnly(a.publicBase)) ||
		!a.checkingFunnel.CompareAndSwap(false, true) {
		return funnelResult{}, false
	}
	defer a.checkingFunnel.Store(false)
	// The only destination comes from tsnet.Self. Routine checks use one
	// connection. Manual checks and confirmations cover every public ingress.
	c := newFunnelChecker()
	host := hostOnly(a.publicBase)
	if allEndpoints {
		return c.check(ctx, host), true
	}
	p := c.probe(ctx, time.Now(), host, net.JoinHostPort(host, "443"))
	return funnelResult{Result: p.stage, transientTLS: p.transientTLS}, true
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

const (
	// DNS may advertise any number of addresses. Probe a bounded share.
	maxFunnelEndpoints = 16
	// The app gives up on the control call after 18 seconds. Lookups end early
	// enough to leave every probe at least 9 of the 15.
	funnelCheckTimeout = 15 * time.Second
	funnelDNSTimeout   = 6 * time.Second
	funnelDialTimeout  = 5 * time.Second
	funnelProbeTimeout = 10 * time.Second
)

// funnelResult holds counts and times only, never an address. Milestones are
// offsets from the start of the check, in milliseconds, for the one endpoint
// that got furthest (the fastest of them). A missing milestone is -1, distinct
// from a sub-millisecond success.
type funnelResult struct {
	Result       string       `json:"result"`
	Elapsed      int64        `json:"elapsed_ms"`
	Connected    int64        `json:"connected_ms"`
	Secure       int64        `json:"secure_ms"`
	IPv4         funnelFamily `json:"ipv4"`
	IPv6         funnelFamily `json:"ipv6"`
	transientTLS bool         // Local recovery hint, never part of the diagnostic reply.
}

// funnelFamily counts the probed endpoints of one IP family: those that
// answered, and the others by the stage that failed.
type funnelFamily struct {
	OK   int `json:"ok"`
	TCP  int `json:"tcp"`
	TLS  int `json:"tls"`
	HTTP int `json:"http"`
	// No endpoint accepted TCP while the other family's did: what a network
	// with a single IP family looks like, so not evidence of an outage.
	Unreachable bool `json:"unreachable"`
}

func (f *funnelFamily) connected() int { return f.OK + f.TLS + f.HTTP }

func (f *funnelFamily) failed() int {
	if f.Unreachable {
		return 0
	}
	return f.TCP + f.TLS + f.HTTP
}

// endpointProbe is the outcome of one endpoint. The stage is "ok" or the one
// that failed.
type endpointProbe struct {
	v4, transientTLS         bool
	stage                    string
	connected, secure, ended int64
}

var funnelStages = map[string]int{"tcp": 0, "tls": 1, "http": 2, "ok": 3}

// funnelChecker has the parts of a check that tests replace.
type funnelChecker struct {
	lookup                   func(ctx context.Context, network, host string) ([]netip.Addr, error)
	dial                     func(ctx context.Context, network, addr string) (net.Conn, error)
	tls                      *tls.Config
	dnsTimeout, probeTimeout time.Duration
}

func newFunnelChecker() *funnelChecker {
	dialer := &net.Dialer{Timeout: funnelDialTimeout, Control: publicProbeAddress}
	return &funnelChecker{
		// Read the variable at each call: Android replaces the resolver at startup.
		lookup: func(ctx context.Context, network, host string) ([]netip.Addr, error) {
			return net.DefaultResolver.LookupNetIP(ctx, network, host)
		},
		dial:         dialer.DialContext,
		dnsTimeout:   funnelDNSTimeout,
		probeTimeout: funnelProbeTimeout,
	}
}

// check resolves host once and probes every public address on its own
// connection. A single request would settle on whichever ingress accepted TCP
// first, so an outage of some of them would come and go with each check.
func (c *funnelChecker) check(parent context.Context, host string) funnelResult {
	start := time.Now()
	ctx, cancel := context.WithTimeout(parent, funnelCheckTimeout)
	defer cancel()
	done := func(res funnelResult) funnelResult {
		res.Elapsed = time.Since(start).Milliseconds()
		return res
	}
	addrs := c.resolve(ctx, host)
	if len(addrs) == 0 {
		return done(funnelResult{Result: "dns", Connected: -1, Secure: -1})
	}
	endpoints := funnelEndpoints(addrs)
	if len(endpoints) == 0 { // Only private or MagicDNS answers.
		return done(funnelResult{Result: "tcp", Connected: -1, Secure: -1})
	}
	probes := make([]endpointProbe, len(endpoints))
	var wg sync.WaitGroup
	for i, ip := range endpoints {
		wg.Go(func() {
			probes[i] = c.probe(ctx, start, host, netip.AddrPortFrom(ip, 443).String())
			probes[i].v4 = ip.Is4()
		})
	}
	wg.Wait()
	return done(summarizeFunnel(probes))
}

// resolve asks for each family separately, so that a lookup that stalls for
// one of them does not discard the answer for the other.
func (c *funnelChecker) resolve(parent context.Context, host string) []netip.Addr {
	ctx, cancel := context.WithTimeout(parent, c.dnsTimeout)
	defer cancel()
	var found [2][]netip.Addr
	var wg sync.WaitGroup
	for i, network := range []string{"ip4", "ip6"} {
		wg.Go(func() {
			if addrs, err := c.lookup(ctx, network, host); err == nil {
				found[i] = addrs
			}
		})
	}
	wg.Wait()
	return append(found[0], found[1]...)
}

// funnelEndpoints drops duplicates and addresses that cannot demonstrate the
// public path, then takes turns between the families up to the cap.
func funnelEndpoints(addrs []netip.Addr) []netip.Addr {
	seen := make(map[netip.Addr]bool)
	var v4, v6 []netip.Addr
	for _, ip := range addrs {
		ip = ip.Unmap()
		if seen[ip] || publicProbeAddress("", netip.AddrPortFrom(ip, 443).String(), nil) != nil {
			continue
		}
		seen[ip] = true
		if ip.Is4() {
			v4 = append(v4, ip)
		} else {
			v6 = append(v6, ip)
		}
	}
	var out []netip.Addr
	for i := 0; i < max(len(v4), len(v6)); i++ {
		if i < len(v4) {
			out = append(out, v4[i])
		}
		if i < len(v6) {
			out = append(out, v6[i])
		}
	}
	return out[:min(len(out), maxFunnelEndpoints)]
}

// probe sends one anonymous request to one address: no proxy, cookies,
// credentials, connection reuse or redirects. The certificate is still checked
// against host.
func (c *funnelChecker) probe(parent context.Context, start time.Time, host, address string) endpointProbe {
	ctx, cancel := context.WithTimeout(parent, c.probeTimeout)
	defer cancel()
	// The callbacks may run on transport goroutines even after cancellation.
	var connected, secure atomic.Int64
	connected.Store(-1)
	secure.Store(-1)
	result := func(ok bool) endpointProbe {
		p := endpointProbe{stage: "tcp", connected: connected.Load(), secure: secure.Load(),
			ended: time.Since(start).Milliseconds()}
		switch {
		case ok:
			p.stage = "ok"
		case p.secure >= 0:
			p.stage = "http"
		case p.connected >= 0:
			p.stage = "tls"
		}
		return p
	}
	tr := &http.Transport{
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			conn, err := c.dial(ctx, network, address)
			if err == nil {
				connected.Store(time.Since(start).Milliseconds())
			}
			return conn, err
		},
		TLSClientConfig: c.tls, TLSHandshakeTimeout: c.probeTimeout,
		DisableKeepAlives: true, DisableCompression: true, MaxResponseHeaderBytes: 8192,
	}
	defer tr.CloseIdleConnections()
	ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{
		GotConn: func(httptrace.GotConnInfo) { secure.Store(time.Since(start).Milliseconds()) },
	})
	target := url.URL{Scheme: "https", Host: host, Path: "/health"}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target.String(), nil)
	if err != nil {
		return result(false)
	}
	req.Header.Set(probeHeader, "1")
	resp, err := tr.RoundTrip(req)
	if err != nil {
		p := result(false)
		p.transientTLS = p.stage == "tls" && transientHandshakeError(err)
		return p
	}
	defer resp.Body.Close()
	var health struct {
		OK      bool   `json:"ok"`
		Service string `json:"service"`
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1025))
	return result(err == nil && len(body) <= 1024 && resp.StatusCode == http.StatusOK &&
		json.Unmarshal(body, &health) == nil && health.OK && health.Service == "droidpod")
}

func transientHandshakeError(err error) bool {
	var ne net.Error
	return (errors.As(err, &ne) && ne.Timeout()) ||
		errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) ||
		errors.Is(err, syscall.ECONNRESET) || errors.Is(err, syscall.EPIPE)
}

// summarizeFunnel reports "ok" when every endpoint this network can reach
// answered, "partial" when only some did, and otherwise the furthest stage any
// endpoint failed at.
func summarizeFunnel(probes []endpointProbe) funnelResult {
	res := funnelResult{Result: "tcp", Connected: -1, Secure: -1}
	var best *endpointProbe
	transient := 0
	for i := range probes {
		p := &probes[i]
		family := &res.IPv6
		if p.v4 {
			family = &res.IPv4
		}
		switch p.stage {
		case "ok":
			family.OK++
		case "tls":
			family.TLS++
			if p.transientTLS {
				transient++
			}
		case "http":
			family.HTTP++
		default:
			family.TCP++
		}
		if best == nil || funnelStages[p.stage] > funnelStages[best.stage] ||
			p.stage == best.stage && p.ended < best.ended {
			best = p
		}
	}
	if best == nil {
		return res
	}
	res.Result, res.Connected, res.Secure = best.stage, best.connected, best.secure
	v4, v6 := &res.IPv4, &res.IPv6
	// A healthy endpoint, an HTTP response or a certificate failure rules
	// out a uniform handshake stall, regardless of which endpoint was fastest.
	res.transientTLS = res.Result == "tls" && transient == v4.TLS+v6.TLS
	v4.Unreachable = v4.TCP > 0 && v4.connected() == 0 && v6.connected() > 0
	v6.Unreachable = v6.TCP > 0 && v6.connected() == 0 && v4.connected() > 0
	if res.Result == "ok" && v4.failed()+v6.failed() > 0 {
		res.Result = "partial"
	}
	return res
}
