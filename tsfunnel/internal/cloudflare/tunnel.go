// Package cloudflare is the connector of a Cloudflare Tunnel: it dials
// Cloudflare's edge, registers with the owner's tunnel token and answers the
// requests that come back over those connections with a handler of this
// process. It knows nothing about the rest of DroidPod.
//
// It uses cloudflared's own packages for everything the edge has to agree
// with (discovery, certificates, registration, header encoding), but not its
// proxy: a request goes straight to the handler. So there is no local port
// that another app on the phone could connect to or take, and the service
// address in the Cloudflare dashboard is never used.
package cloudflare

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log"
	"math/rand/v2"
	"net"
	"net/http"
	"net/netip"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/cloudflare/cloudflared/connection"
	"github.com/cloudflare/cloudflared/edgediscovery"
	"github.com/cloudflare/cloudflared/edgediscovery/allregions"
	"github.com/cloudflare/cloudflared/tlsconfig"
	"github.com/cloudflare/cloudflared/tunnelrpc"
	"github.com/cloudflare/cloudflared/tunnelrpc/pogs"
	"github.com/google/uuid"
	"github.com/rs/zerolog"
	"golang.org/x/net/http2"
)

const (
	// tunnelConns is how many connections to the edge are kept, each to a
	// different region. One may drop without the phone going offline.
	// cloudflared keeps four; each costs a phone battery.
	tunnelConns = 2
	// cloudflaredVersion is the release the packages come from (go.mod). The
	// edge and the dashboard see it as the version of this connector.
	cloudflaredVersion = "2026.12.2"

	edgeDialTimeout     = 15 * time.Second
	edgeRegisterTimeout = 15 * time.Second
	// A network without IPv6 may swallow the attempt instead of refusing it.
	// The next attempt takes an address of the other family.
	edgeConnectTimeout = 5 * time.Second
	// An idle connection is checked this often, so that one the network
	// dropped silently is replaced.
	edgeIdleCheck   = 60 * time.Second
	edgePingTimeout = 15 * time.Second

	tunnelBackoffMin = time.Second
	tunnelBackoffMax = time.Minute
	// A refusal does not go away by itself, only when the owner changes
	// something at Cloudflare.
	tunnelRefusedMin = 30 * time.Second
	tunnelRefusedMax = 5 * time.Minute
	// tunnelStable is how long a connection must have lasted for the next
	// failure to start from the shortest wait again.
	tunnelStable = time.Minute
	// tunnelOfflineGrace hides the short gap while a connection is replaced.
	tunnelOfflineGrace = 5 * time.Second
	// tunnelConfigWait is how long the edge gets to send the tunnel's
	// configuration before a missing hostname is reported.
	tunnelConfigWait = 10 * time.Second

	maxTunnelConfig = 1 << 20
	// maxHeader bounds the request line and headers together.
	maxHeader = 32 << 10
)

// What keeps the tunnel from working, as fixed codes for the app. Text from
// Cloudflare or a library never reaches the app or the log.
const (
	NoToken         = "token_missing"
	BadToken        = "token_invalid"
	TokenRejected   = "token_rejected"
	NotFound        = "tunnel_not_found"
	ConnectionLimit = "connection_limit"
	RegisterFailed  = "register_failed"
	DNSFailed       = "dns_failed"
	EdgeUnreachable = "edge_unreachable"
	NoHostname      = "hostname_missing"
	ManyHostnames   = "hostname_ambiguous"
	NotRouted       = "hostname_not_routed"
)

var errTunnelToken = errors.New("not a tunnel token")

// parseToken decodes the token of a tunnel. The error never repeats it.
func parseToken(raw string) (connection.Credentials, error) {
	raw = strings.TrimSpace(raw)
	if len(raw) > 4096 {
		return connection.Credentials{}, errTunnelToken
	}
	data, err := base64.StdEncoding.DecodeString(raw)
	if err != nil {
		if data, err = base64.RawStdEncoding.DecodeString(strings.TrimRight(raw, "=")); err != nil {
			return connection.Credentials{}, errTunnelToken
		}
	}
	var t connection.TunnelToken
	if json.Unmarshal(data, &t) != nil || t.AccountTag == "" || len(t.TunnelSecret) == 0 || t.TunnelID == uuid.Nil {
		return connection.Credentials{}, errTunnelToken
	}
	return t.Credentials(), nil
}

// cleanHostname returns a full DNS name in lower case, or "" for anything
// else: an address, a single label, a URL.
func cleanHostname(raw string) string {
	host := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(raw), "."))
	if host == "" || len(host) > 253 || !strings.Contains(host, ".") {
		return ""
	}
	if _, err := netip.ParseAddr(host); err == nil {
		return ""
	}
	for _, label := range strings.Split(host, ".") {
		if label == "" || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return ""
		}
		for _, c := range label {
			if c != '-' && (c < '0' || c > '9') && (c < 'a' || c > 'z') {
				return ""
			}
		}
	}
	return host
}

// State is what the tunnel can do at the moment.
type State struct {
	// Ready is whether requests for the hostname reach the handler.
	Ready bool
	// Error is one of the codes above, or empty.
	Error string
}

// Options describe a tunnel. Every function is optional and must not block.
type Options struct {
	// Token is the token of a tunnel, as the Cloudflare dashboard shows it.
	Token string
	// Hostname is the public name the owner chose. Empty means the only one
	// in the tunnel's configuration.
	Hostname string
	Handler  http.Handler
	// HostOnline reports whether the phone itself has a network.
	HostOnline func() bool
	// OnHostname is called with the public hostname before any request for it
	// is let through, and again if the tunnel moves to another one.
	OnHostname func(host string)
	OnState    func(State)
	// OnDial and OnEdge report each attempt to connect to the edge.
	OnDial func(at time.Time)
	OnEdge func(elapsed time.Duration, err error)
	// KeepAlive reports whether the answer to a request is JSON that may take
	// longer than the edge waits (see keepAliveAfter).
	KeepAlive func(*http.Request) bool
}

// edgeConn is a connection to the edge and the address it went to.
type edgeConn struct {
	net.Conn
	ip net.IP
}

// Tunnel keeps the connections of one tunnel. Create it with New.
type Tunnel struct {
	Options
	creds connection.Credentials

	connector uuid.UUID
	log       zerolog.Logger
	observer  *connection.Observer

	// Tests replace these; everything else runs as on the phone.
	dial     func(ctx context.Context, slot int, avoid bool) (*edgeConn, error)
	register func(context.Context, io.ReadWriteCloser, time.Duration) tunnelrpc.RegistrationClient
	source   func(remote netip.Addr) netip.Addr

	edgeMu sync.Mutex
	edge   *edgediscovery.Edge

	mu sync.Mutex
	// ownHost is the hostname the owner typed in; empty means it is taken
	// from the tunnel's configuration.
	ownHost string
	host    string // the published one
	// routed are the hostnames of the tunnel's configuration, once received.
	routed       []string
	configured   bool
	configWaited bool
	conns        [tunnelConns]*liveConn
	wake         chan struct{} // closed and replaced to end every wait
	failure      string        // why there is no connection
	offlineSince time.Time
	state        State
	graceTimer   *time.Timer
	configTimer  *time.Timer
}

// liveConn is a connection that is being served.
type liveConn struct {
	local      netip.Addr
	remote     netip.Addr
	strayed    bool // CheckRoutes found it on another network once
	cancel     context.CancelFunc
	registered bool
}

// New checks the token. The error is one of the codes and never repeats it.
func New(o Options) (*Tunnel, error) {
	if strings.TrimSpace(o.Token) == "" {
		return nil, tunnelError{NoToken, true}
	}
	creds, err := parseToken(o.Token)
	if err != nil {
		return nil, tunnelError{BadToken, true}
	}
	o.Token = ""
	if o.HostOnline == nil {
		o.HostOnline = func() bool { return true }
	}
	if o.OnHostname == nil {
		o.OnHostname = func(string) {}
	}
	if o.OnState == nil {
		o.OnState = func(State) {}
	}
	if o.OnDial == nil {
		o.OnDial = func(time.Time) {}
	}
	if o.OnEdge == nil {
		o.OnEdge = func(time.Duration, error) {}
	}
	if o.KeepAlive == nil {
		o.KeepAlive = func(*http.Request) bool { return false }
	}
	t := &Tunnel{
		Options:   o,
		creds:     creds,
		ownHost:   cleanHostname(o.Hostname),
		connector: uuid.New(),
		log:       zerolog.Nop(),
		wake:      make(chan struct{}),
	}
	t.observer = connection.NewObserver(&t.log)
	t.dial = t.dialEdge
	t.source = sourceAddr
	return t, nil
}

// Run keeps the connections up until ctx ends.
func (t *Tunnel) Run(ctx context.Context) {
	var wg sync.WaitGroup
	for slot := range tunnelConns {
		wg.Go(func() { t.keep(ctx, slot) })
	}
	wg.Wait()
}

// keep holds one of the connections, replacing it whenever it ends.
func (t *Tunnel) keep(ctx context.Context, slot int) {
	backoff, avoid := tunnelBackoffMin, false
	for ctx.Err() == nil {
		// The first connection finds out whether the token works at all; the
		// others follow once there is one.
		wake := t.wakeCh()
		if (slot > 0 && !t.connected()) || !t.HostOnline() {
			waitTunnel(ctx, wake, tunnelBackoffMax)
			continue
		}
		start := time.Now()
		code, refused := t.serveOnce(ctx, slot, avoid)
		if ctx.Err() != nil {
			return
		}
		avoid = code != ""
		if code == "" || time.Since(start) >= tunnelStable {
			backoff = tunnelBackoffMin
		}
		lowest, highest := tunnelBackoffMin, tunnelBackoffMax
		if refused {
			lowest, highest = tunnelRefusedMin, tunnelRefusedMax
		}
		backoff = min(max(backoff, lowest), highest)
		// Spread the attempts of many phones after an outage of the edge.
		if waitTunnel(ctx, wake, backoff/2+rand.N(backoff/2+1)) {
			backoff = tunnelBackoffMin
		} else {
			backoff *= 2
		}
	}
}

// waitTunnel waits for d and reports true if it was woken before that.
func waitTunnel(ctx context.Context, wake <-chan struct{}, d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
	case <-timer.C:
	case <-wake:
		return true
	}
	return false
}

func (t *Tunnel) wakeCh() <-chan struct{} {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.wake
}

func (t *Tunnel) wakeLocked() {
	close(t.wake)
	t.wake = make(chan struct{})
}

func (t *Tunnel) connected() bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.connectedLocked() > 0
}

func (t *Tunnel) connectedLocked() (n int) {
	for _, c := range t.conns {
		if c != nil && c.registered {
			n++
		}
	}
	return n
}

// NetworkChanged is called when Android reports another network. Connections
// from an address the phone no longer has are dead, though nothing says so on
// the socket; with all set none of them is trusted. Every wait ends, since
// what failed on the old network may work on this one.
func (t *Tunnel) NetworkChanged(all bool, removed []netip.Addr) (dropped int) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for _, c := range t.conns {
		if c == nil {
			continue
		}
		drop := all
		for _, ip := range removed {
			drop = drop || c.local == ip.Unmap()
		}
		if drop {
			c.cancel()
			dropped++
		}
	}
	t.wakeLocked()
	return dropped
}

// CheckRoutes replaces the connections that are on a network the phone no
// longer uses, and has to be called every few seconds. While a VPN is on, it
// stays the default network when the phone moves between Wi-Fi and mobile
// data, and the old address may remain for a while: NetworkChanged then has
// nothing to go by, and the edge sends requests to a connection that is stuck.
//
// A connection has to fail two checks, since there may be no route for a
// moment while Android switches.
func (t *Tunnel) CheckRoutes() (dropped int) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for _, c := range t.conns {
		if c == nil || !c.local.IsValid() || !c.remote.IsValid() {
			continue
		}
		if sameNetwork(c.local, t.source(c.remote)) {
			c.strayed = false
		} else if c.strayed {
			c.cancel()
			dropped++
		} else {
			c.strayed = true
		}
	}
	if dropped > 0 {
		t.wakeLocked()
	}
	return dropped
}

// sourceAddr is the address a new connection to remote would come from, or
// the zero Addr without a route. Connecting a UDP socket sends nothing.
func sourceAddr(remote netip.Addr) netip.Addr {
	conn, err := net.DialUDP("udp", nil, net.UDPAddrFromAddrPort(netip.AddrPortFrom(remote, 7844)))
	if err != nil {
		return netip.Addr{}
	}
	defer conn.Close()
	return conn.LocalAddr().(*net.UDPAddr).AddrPort().Addr().Unmap()
}

// sameNetwork tells a move to another network from a new temporary IPv6
// address on the same one, which leaves connections alone.
func sameNetwork(a, b netip.Addr) bool {
	if a == b {
		return true
	}
	if !a.Is6() || !b.Is6() {
		return false
	}
	p, err := a.Prefix(64)
	return err == nil && p.Contains(b)
}

// dialEdge connects to the edge. With avoid set the last address of this slot
// did not work, and another one is taken.
func (t *Tunnel) dialEdge(ctx context.Context, slot int, avoid bool) (*edgeConn, error) {
	addr, err := t.edgeAddr(slot, avoid)
	if err != nil {
		return nil, tunnelError{DNSFailed, false}
	}
	cfg, err := tlsconfig.CreateTunnelConfig("", connection.HTTP2.TLSSettings().ServerName)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, edgeDialTimeout)
	defer cancel()
	// The HTTP/2 pings notice a dead connection; TCP keep-alives on top of
	// them would only wake the radio more often.
	raw, err := (&net.Dialer{KeepAlive: -1, Timeout: edgeConnectTimeout}).DialContext(ctx, "tcp", addr.TCP.String())
	if err != nil {
		return nil, err
	}
	conn := tls.Client(raw, cfg)
	if err := conn.HandshakeContext(ctx); err != nil {
		_ = raw.Close()
		return nil, err
	}
	return &edgeConn{conn, addr.TCP.IP}, nil
}

func (t *Tunnel) edgeAddr(slot int, avoid bool) (*allregions.EdgeAddr, error) {
	t.edgeMu.Lock()
	defer t.edgeMu.Unlock()
	if t.edge != nil {
		get := func() (*allregions.EdgeAddr, error) { return t.edge.GetAddr(slot) }
		if avoid {
			get = func() (*allregions.EdgeAddr, error) { return t.edge.GetDifferentAddr(slot, true) }
		}
		if addr, err := get(); err == nil {
			return addr, nil
		}
		// Every address has been tried: look them up again.
		t.edge = nil
	}
	edge, err := edgediscovery.ResolveEdge(&t.log, t.creds.Endpoint, allregions.Auto)
	if err != nil {
		return nil, err
	}
	t.edge = edge
	return edge.GetAddr(slot)
}

// tunnelError is a failure with its code for the app. refused says that
// trying again soon is pointless.
type tunnelError struct {
	code    string
	refused bool
}

func (e tunnelError) Error() string { return e.code }

// classifyRegisterError maps the edge's answer to a registration to a code.
func classifyRegisterError(err error) tunnelError {
	if errors.Is(err, connection.ErrRateLimitExceeded) {
		return tunnelError{ConnectionLimit, true}
	}
	lower := strings.ToLower(err.Error())
	switch {
	case strings.Contains(lower, "tunnel not found"):
		return tunnelError{NotFound, true}
	case strings.Contains(lower, "unauthorized"), strings.Contains(lower, "invalid tunnel secret"):
		return tunnelError{TokenRejected, true}
	}
	return tunnelError{RegisterFailed, false}
}

// serveOnce opens a connection and serves it until it ends. It returns the
// code of what went wrong, or "" for a connection that had worked.
func (t *Tunnel) serveOnce(ctx context.Context, slot int, avoid bool) (code string, refused bool) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	start := time.Now()
	t.OnDial(start)
	conn, err := t.dial(ctx, slot, avoid)
	if err != nil {
		if ctx.Err() != nil {
			return "", false
		}
		te := tunnelError{EdgeUnreachable, false}
		_ = errors.As(err, &te)
		t.OnEdge(time.Since(start), err)
		t.failed(slot, te.code)
		return te.code, false
	}
	defer conn.Close()

	live := &liveConn{cancel: cancel}
	if ap, err := netip.ParseAddrPort(conn.LocalAddr().String()); err == nil {
		live.local = ap.Addr().Unmap()
	}
	if ip, ok := netip.AddrFromSlice(conn.ip); ok {
		live.remote = ip.Unmap()
	}
	t.mu.Lock()
	t.conns[slot] = live
	t.mu.Unlock()

	s := &edgeSession{t: t, cancel: cancel, start: start}
	s.control = connection.NewControlStream(t.observer, fuse(func() { t.registered(slot, s) }),
		&connection.TunnelProperties{Credentials: t.creds}, uint8(slot), conn.ip, t.register,
		edgeRegisterTimeout, nil, 0, connection.HTTP2)
	s.options = &pogs.ConnectionOptions{
		Client: pogs.ClientInfo{ClientID: t.connector[:], Version: cloudflaredVersion,
			Arch: runtime.GOOS + "_" + runtime.GOARCH},
	}

	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	srv := &http2.Server{ReadIdleTimeout: edgeIdleCheck, PingTimeout: edgePingTimeout,
		MaxConcurrentStreams: 1000}
	srv.ServeConn(conn, &http2.ServeConnOpts{
		Context: ctx,
		Handler: s,
		BaseConfig: &http.Server{
			MaxHeaderBytes: maxHeader,
			ErrorLog:       log.New(io.Discard, "", 0), // may name peers
		},
	})

	registered, regErr := s.result()
	t.mu.Lock()
	t.conns[slot] = nil
	t.updateLocked()
	t.mu.Unlock()
	if registered || ctx.Err() != nil && regErr == nil {
		return "", false
	}
	te := tunnelError{RegisterFailed, false}
	if regErr != nil {
		te = classifyRegisterError(regErr)
	}
	t.OnEdge(time.Since(start), te)
	// Another connection of ours is on that server already; the next address
	// will do, and there is nothing to tell the owner.
	if !errors.Is(regErr, connection.ErrDuplicateConnection) {
		t.failed(slot, te.code)
	}
	return te.code, te.refused
}

// registered is called by the control stream once the edge accepted slot.
func (t *Tunnel) registered(slot int, s *edgeSession) {
	s.mu.Lock()
	s.registered = true
	s.mu.Unlock()
	t.OnEdge(time.Since(s.start), nil)
	t.mu.Lock()
	defer t.mu.Unlock()
	first := t.connectedLocked() == 0
	if c := t.conns[slot]; c != nil {
		c.registered = true
	}
	t.failure = ""
	if t.ownHost == "" && !t.configured && t.configTimer == nil {
		t.configTimer = time.AfterFunc(tunnelConfigWait, func() {
			t.mu.Lock()
			defer t.mu.Unlock()
			t.configWaited = true
			t.updateLocked()
		})
	}
	t.updateLocked()
	if first {
		t.wakeLocked() // the other connections may start
	}
}

func (t *Tunnel) failed(slot int, code string) {
	log.Printf("[Tunnel] connection %d failed: %s", slot, code)
	t.mu.Lock()
	defer t.mu.Unlock()
	t.failure = code
	t.updateLocked()
}

// configure takes the tunnel's configuration as the edge sends it: when a
// connection registers, and whenever the owner changes it in the dashboard.
// Only the hostnames matter here.
func (t *Tunnel) configure(raw []byte) {
	var cfg struct {
		Ingress []struct {
			Hostname string `json:"hostname"`
		} `json:"ingress"`
	}
	if json.Unmarshal(raw, &cfg) != nil {
		return
	}
	seen := map[string]bool{}
	var hosts []string
	for _, rule := range cfg.Ingress {
		h := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(rule.Hostname), "."))
		if h != "" && !seen[h] {
			seen[h] = true
			hosts = append(hosts, h)
		}
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	t.routed, t.configured = hosts, true
	t.updateLocked()
}

// routesHost reports whether one of the hostnames, "*.example.com" included,
// covers host.
func routesHost(routed []string, host string) bool {
	for _, r := range routed {
		if r == host || r == "*" {
			return true
		}
		if suffix, ok := strings.CutPrefix(r, "*"); ok && strings.HasSuffix(host, suffix) {
			return true
		}
	}
	return false
}

// hostnameLocked decides which hostname the phone answers to.
func (t *Tunnel) hostnameLocked() (host, problem string) {
	if t.ownHost != "" {
		// A tunnel that is not managed in the dashboard sends no
		// configuration; then the owner's word is all there is.
		if t.configured && !routesHost(t.routed, t.ownHost) {
			return t.ownHost, NotRouted
		}
		return t.ownHost, ""
	}
	if !t.configured {
		if t.configWaited {
			return "", NoHostname
		}
		return "", ""
	}
	for _, r := range t.routed {
		h := cleanHostname(r)
		if h == "" {
			continue
		}
		if host != "" {
			return "", ManyHostnames
		}
		host = h
	}
	if host == "" {
		return "", NoHostname
	}
	return host, ""
}

// updateLocked works out what changed for the app and tells it.
func (t *Tunnel) updateLocked() {
	n := t.connectedLocked()
	host, problem := t.hostnameLocked()
	if host != "" && host != t.host && (n > 0 || t.host == "") {
		t.host = host
		t.OnHostname(host)
	}
	if n == 0 {
		problem = t.failure
	}

	if n > 0 {
		t.offlineSince = time.Time{}
		if t.graceTimer != nil {
			t.graceTimer.Stop()
			t.graceTimer = nil
		}
	} else if t.offlineSince.IsZero() {
		t.offlineSince = time.Now()
		if t.state.Ready {
			t.graceTimer = time.AfterFunc(tunnelOfflineGrace, func() {
				t.mu.Lock()
				defer t.mu.Unlock()
				if t.connectedLocked() == 0 {
					t.setStateLocked(State{Error: t.state.Error})
				}
			})
		}
	}

	next := State{Ready: n > 0 && host != "" && problem == "", Error: problem}
	if n == 0 {
		// Still ready until the grace period is over.
		next.Ready = t.state.Ready
		if !t.HostOnline() || next.Ready {
			// Without a network there is nothing wrong with the tunnel.
			next.Error = t.state.Error
		}
	}
	t.setStateLocked(next)
}

func (t *Tunnel) setStateLocked(s State) {
	if s != t.state {
		t.state = s
		t.OnState(s)
	}
}

// serves reports whether the request is for the published hostname. The
// tunnel may carry others, which are none of this phone's business.
func (t *Tunnel) serves(r *http.Request) bool {
	t.mu.Lock()
	host := t.host
	t.mu.Unlock()
	return host != "" && strings.EqualFold(hostOnly(r.Host), host)
}

// fuse tells when the edge has accepted a connection.
type fuse func()

func (f fuse) Connected()      { f() }
func (fuse) IsConnected() bool { return false }

// edgeSession answers what arrives on one connection to the edge.
type edgeSession struct {
	t       *Tunnel
	control connection.ControlStreamHandler
	options *pogs.ConnectionOptions
	cancel  context.CancelFunc
	start   time.Time

	mu         sync.Mutex
	registered bool
	err        error
}

func (s *edgeSession) result() (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.registered, s.err
}

// GetConfigJSON is asked for when the tunnel is not managed in the dashboard.
func (s *edgeSession) GetConfigJSON() ([]byte, error) { return []byte("{}"), nil }

func (s *edgeSession) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	switch upgrade := r.Header.Get(connection.InternalUpgradeHeader); {
	case upgrade == connection.ConfigurationUpdate:
		s.serveConfiguration(w, r)
	case upgrade == connection.ControlStreamUpgrade:
		s.serveControl(w, r)
	case upgrade != "" || connection.IsTCPStream(r):
		// No WebSocket, and never a TCP stream into the phone's network.
		w.Header().Set(connection.CanonicalResponseMetaHeader, edgeMetaConnector)
		w.WriteHeader(http.StatusBadGateway)
	default:
		s.servePublic(w, r)
	}
}

func (s *edgeSession) serveControl(w http.ResponseWriter, r *http.Request) {
	// The connection is of no use once this returns.
	defer s.cancel()
	rw, err := connection.NewHTTP2RespWriter(r, w, connection.TypeControlStream, &s.t.log)
	if err == nil {
		err = s.control.ServeControlStream(r.Context(), rw, s.options, s, connection.TLSInfo{})
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.registered && s.err == nil {
		s.err = err
	}
}

func (s *edgeSession) serveConfiguration(w http.ResponseWriter, r *http.Request) {
	var body connection.ConfigurationUpdateBody
	if json.NewDecoder(io.LimitReader(r.Body, maxTunnelConfig)).Decode(&body) != nil {
		w.Header().Set(connection.CanonicalResponseMetaHeader, edgeMetaConnector)
		w.WriteHeader(http.StatusBadGateway)
		return
	}
	s.t.configure(body.Config)
	_ = json.NewEncoder(w).Encode(pogs.UpdateConfigurationResponse{LastAppliedVersion: body.Version})
}

func (s *edgeSession) servePublic(w http.ResponseWriter, r *http.Request) {
	ew := &edgeWriter{raw: w, header: make(http.Header)}
	defer ew.finish()
	if !s.t.serves(r) {
		http.Error(ew, "not found", http.StatusNotFound)
		return
	}
	// The edge also takes plain HTTP unless the zone forbids it. A token or a
	// pairing code must not travel that way even once.
	if strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "http") {
		if r.Method == http.MethodGet || r.Method == http.MethodHead {
			ew.Header().Set("Location", "https://"+hostOnly(r.Host)+r.URL.RequestURI())
			ew.WriteHeader(http.StatusPermanentRedirect)
			return
		}
		http.Error(ew, "HTTPS is required", http.StatusForbidden)
		return
	}
	if s.t.KeepAlive(r) {
		defer ew.keepAlive(keepAliveAfter)()
	}
	s.t.Handler.ServeHTTP(ew, r)
}

// How the edge tells an answer of the server from one of the connector.
const (
	edgeMetaOrigin    = `{"src":"origin"}`
	edgeMetaConnector = `{"src":"cloudflared"}`
)

// The edge answers for a server that sends nothing for about 100 seconds.
// Upstream lets a script run for as long as it likes, so an answer that takes
// longer than keepAliveAfter is preceded by line breaks, which JSON ignores.
// It is longer than any request body may take to arrive, so what is refused
// for its body still gets its own status.
const keepAliveAfter = 40 * time.Second

// edgeWriter writes a response the way the edge expects it: the headers
// travel encoded in one header of their own. Unwrap gives
// http.ResponseController the stream's deadlines.
type edgeWriter struct {
	raw    http.ResponseWriter
	header http.Header

	mu    sync.Mutex
	wrote bool // the headers are out
	// answered is whether the handler has begun its answer. From then on
	// nothing may be put between its writes.
	answered bool
}

func (w *edgeWriter) Unwrap() http.ResponseWriter { return w.raw }
func (w *edgeWriter) Header() http.Header         { return w.header }

func (w *edgeWriter) WriteHeader(status int) {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.answered = true
	w.writeHeaderLocked(status, w.header)
}

func (w *edgeWriter) writeHeaderLocked(status int, header http.Header) {
	if w.wrote {
		return
	}
	w.wrote = true
	user := make(http.Header, len(header))
	for name, values := range header {
		lower := strings.ToLower(name)
		if lower == "content-length" {
			w.raw.Header()["Content-Length"] = values
		}
		if !connection.IsControlResponseHeader(lower) {
			user[name] = values
		}
	}
	w.raw.Header().Set(connection.CanonicalResponseUserHeaders, connection.SerializeHeaders(user))
	w.raw.Header().Set(connection.CanonicalResponseMetaHeader, edgeMetaOrigin)
	w.raw.WriteHeader(status)
}

func (w *edgeWriter) Write(p []byte) (int, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.answered = true
	if !w.wrote {
		if w.header.Get("Content-Type") == "" && len(p) > 0 {
			w.header.Set("Content-Type", http.DetectContentType(p))
		}
		w.writeHeaderLocked(http.StatusOK, w.header)
	}
	return w.raw.Write(p)
}

func (w *edgeWriter) Flush() { _ = w.FlushError() }

func (w *edgeWriter) FlushError() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.answered = true
	w.writeHeaderLocked(http.StatusOK, w.header)
	return http.NewResponseController(w.raw).Flush()
}

func (w *edgeWriter) finish() { w.WriteHeader(http.StatusOK) }

// keepAlive sends a line break every interval until the handler answers or
// the returned function is called. After the first one the status is 200 and
// the headers are fixed; the handler's own no longer count.
func (w *edgeWriter) keepAlive(every time.Duration) (stop func()) {
	done := make(chan struct{})
	var wg sync.WaitGroup
	wg.Go(func() {
		ticker := time.NewTicker(every)
		defer ticker.Stop()
		for {
			select {
			case <-done:
				return
			case <-ticker.C:
			}
			w.mu.Lock()
			if w.answered {
				w.mu.Unlock()
				return
			}
			w.writeHeaderLocked(http.StatusOK, http.Header{
				"Content-Type": {"application/json; charset=utf-8"},
				// A proxy that compresses would hold the line breaks back.
				"Cache-Control":               {"no-store, no-transform"},
				"Access-Control-Allow-Origin": {"*"},
			})
			_, _ = w.raw.Write([]byte("\n"))
			_ = http.NewResponseController(w.raw).Flush()
			w.mu.Unlock()
		}
	})
	return func() {
		close(done)
		wg.Wait()
	}
}

// hostOnly is the host of an authority such as "phone.example.com:443".
func hostOnly(authority string) string {
	if host, _, err := net.SplitHostPort(authority); err == nil {
		authority = host
	}
	return strings.TrimSuffix(authority, ".")
}
