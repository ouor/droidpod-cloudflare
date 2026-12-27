package cloudflare

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/cloudflare/cloudflared/connection"
	"github.com/cloudflare/cloudflared/tunnelrpc"
	"github.com/cloudflare/cloudflared/tunnelrpc/pogs"
	"github.com/google/uuid"
	"golang.org/x/net/http2"
)

const testHost = "phone.example.com"

func testToken() string {
	raw, _ := json.Marshal(map[string]any{"a": "account", "t": uuid.New(), "s": []byte("a secret of the tunnel")})
	return base64.StdEncoding.EncodeToString(raw)
}

// fakeEdge stands in for Cloudflare: it accepts the connector's connections
// and speaks the edge's side of the protocol on them.
type fakeEdge struct {
	t   *testing.T
	tun *Tunnel
	// refuse is what the edge answers to a registration.
	refuse error
	config string // sent after a registration, if not empty

	mu     sync.Mutex
	dials  int
	fail   error // what a dial fails with
	conns  []*http2.ClientConn
	states []State
	hosts  []string
	ended  bool
}

type fakeRegistration struct{ e *fakeEdge }

func (f fakeRegistration) RegisterConnection(_ context.Context, auth pogs.TunnelAuth, _ uuid.UUID, _ *pogs.ConnectionOptions, _ uint8, _ net.IP) (*pogs.ConnectionDetails, error) {
	if auth.AccountTag != "account" || string(auth.TunnelSecret) != "a secret of the tunnel" {
		return nil, errors.New("Unauthorized: Invalid tunnel secret")
	}
	f.e.mu.Lock()
	defer f.e.mu.Unlock()
	if f.e.refuse != nil {
		return nil, f.e.refuse
	}
	return &pogs.ConnectionDetails{UUID: uuid.New(), Location: "test", TunnelIsRemotelyManaged: true}, nil
}
func (fakeRegistration) SendLocalConfiguration(context.Context, []byte) error  { return nil }
func (fakeRegistration) GracefulShutdown(context.Context, time.Duration) error { return nil }
func (fakeRegistration) Close()                                                {}

func startEdge(t *testing.T, hostname, config string, h http.Handler, tweak func(*fakeEdge)) *fakeEdge {
	t.Helper()
	e := &fakeEdge{t: t, config: config}
	if tweak != nil {
		tweak(e)
	}
	tun, err := New(Options{Token: testToken(), Hostname: hostname, Handler: h,
		OnHostname: func(host string) { e.mu.Lock(); e.hosts = append(e.hosts, host); e.mu.Unlock() },
		OnState:    func(s State) { e.mu.Lock(); e.states = append(e.states, s); e.mu.Unlock() },
	})
	if err != nil {
		t.Fatal(err)
	}
	e.tun = tun
	tun.dial = e.dial
	tun.register = func(context.Context, io.ReadWriteCloser, time.Duration) tunnelrpc.RegistrationClient {
		return fakeRegistration{e}
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { tun.Run(ctx); close(done) }()
	t.Cleanup(func() {
		e.mu.Lock()
		e.ended = true
		e.mu.Unlock()
		cancel()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			t.Error("Run did not end with its context")
		}
	})
	return e
}

func (e *fakeEdge) dial(ctx context.Context, _ int, _ bool) (*edgeConn, error) {
	e.mu.Lock()
	e.dials++
	fail := e.fail
	e.mu.Unlock()
	if fail != nil {
		return nil, fail
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	defer ln.Close()
	// Which end dialed does not matter to either side. The edge speaks first,
	// and some filters on a developer's machine garble a connection on which
	// the accepting end does.
	edge, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		return nil, err
	}
	phone, err := ln.Accept()
	if err != nil {
		return nil, err
	}
	go e.accept(edge)
	return &edgeConn{phone, net.IPv4(127, 0, 0, 1)}, nil
}

func (e *fakeEdge) accept(c net.Conn) {
	cc, err := (&http2.Transport{AllowHTTP: true}).NewClientConn(c)
	if err != nil {
		return
	}
	// The control stream stays open for as long as the connection.
	pr, _ := io.Pipe()
	req, _ := http.NewRequest("POST", "http://edge/", pr)
	req.Header.Set(connection.InternalUpgradeHeader, connection.ControlStreamUpgrade)
	go func() {
		if resp, err := cc.RoundTrip(req); err == nil {
			_, _ = io.Copy(io.Discard, resp.Body)
		}
	}()
	e.mu.Lock()
	e.conns = append(e.conns, cc)
	config := e.config
	e.mu.Unlock()
	if config != "" {
		e.configure(cc, config)
	}
}

func (e *fakeEdge) configure(cc *http2.ClientConn, config string) {
	req, _ := http.NewRequest("POST", "http://edge/", strings.NewReader(`{"version":3,"config":`+config+`}`))
	req.Header.Set(connection.InternalUpgradeHeader, connection.ConfigurationUpdate)
	resp, err := cc.RoundTrip(req)
	if err != nil {
		return
	}
	defer resp.Body.Close()
	var out struct {
		Version int32 `json:"lastAppliedVersion"`
	}
	err = json.NewDecoder(resp.Body).Decode(&out)
	// The end of a test cuts off an answer that is still on its way.
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.ended && (err != nil || out.Version != 3) {
		e.t.Errorf("the configuration was not acknowledged: %+v", out)
	}
}

func (e *fakeEdge) live() *http2.ClientConn {
	e.mu.Lock()
	defer e.mu.Unlock()
	for _, cc := range e.conns {
		if cc.CanTakeNewRequest() {
			return cc
		}
	}
	return nil
}

// do sends a visitor's request and returns the answer as the visitor sees it.
func (e *fakeEdge) do(req *http.Request) (*http.Response, http.Header) {
	e.t.Helper()
	cc := e.live()
	if cc == nil {
		e.t.Fatal("no connection to the phone")
	}
	resp, err := cc.RoundTrip(req)
	if err != nil {
		e.t.Fatal(err)
	}
	e.t.Cleanup(func() { resp.Body.Close() })
	pairs, err := connection.DeserializeHeaders(resp.Header.Get(connection.ResponseUserHeaders))
	if err != nil {
		e.t.Fatal(err)
	}
	h := http.Header{}
	for _, p := range pairs {
		h.Add(p.Name, p.Value)
	}
	return resp, h
}

func (e *fakeEdge) until(what string, ok func(states []State, hosts []string) bool) {
	e.t.Helper()
	for deadline := time.Now().Add(8 * time.Second); time.Now().Before(deadline); time.Sleep(5 * time.Millisecond) {
		e.mu.Lock()
		done := ok(e.states, e.hosts)
		e.mu.Unlock()
		if done {
			return
		}
	}
	e.t.Fatalf("not reached: %s; states %+v, hosts %v", what, e.states, e.hosts)
}

func ready(states []State, _ []string) bool {
	return len(states) > 0 && states[len(states)-1] == State{Ready: true}
}

func failedWith(code string) func([]State, []string) bool {
	return func(states []State, _ []string) bool {
		return len(states) > 0 && states[len(states)-1] == State{Error: code}
	}
}

func visitor(method, path string, body io.Reader) *http.Request {
	r, _ := http.NewRequest(method, "https://"+testHost+path, body)
	r.Header.Set("X-Forwarded-Proto", "https")
	return r
}

const oneHost = `{"ingress":[{"hostname":"phone.example.com","service":"http://localhost:1"},{"service":"http_status:404"}]}`

func TestServesRequestsInProcess(t *testing.T) {
	e := startEdge(t, "", oneHost, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		w.Header().Set("X-Seen", r.Method+" "+r.Host+" "+r.URL.RequestURI()+" "+r.Header.Get("Authorization"))
		w.Header().Add("Set-Cookie", "a=1")
		w.Header().Add("Set-Cookie", "b=2")
		w.WriteHeader(http.StatusTeapot)
		_, _ = w.Write(body)
	}), nil)
	e.until("ready", ready)
	if e.hosts[0] != testHost || len(e.hosts) != 1 {
		t.Fatalf("published %v", e.hosts)
	}
	req := visitor("POST", "/mcp?x=1", strings.NewReader("hello"))
	req.Header.Set("Authorization", "Bearer t")
	resp, h := e.do(req)
	body, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != http.StatusTeapot || string(body) != "hello" ||
		h.Get("X-Seen") != "POST phone.example.com /mcp?x=1 Bearer t" || len(h.Values("Set-Cookie")) != 2 {
		t.Fatalf("%d %q %v", resp.StatusCode, body, h)
	}
	if resp.Header.Get(connection.ResponseMetaHeader) != edgeMetaOrigin {
		t.Error("the answer is not marked as the server's")
	}
}

func TestRefusesWhatIsNotForThePhone(t *testing.T) {
	e := startEdge(t, testHost, `{"ingress":[{"hostname":"*.example.com","service":"x"}]}`,
		http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write([]byte("in")) }), nil)
	e.until("ready", ready)
	check := func(name string, req *http.Request, want int) http.Header {
		t.Helper()
		resp, h := e.do(req)
		body, _ := io.ReadAll(resp.Body)
		if resp.StatusCode != want || (string(body) == "in") != (want == 200) {
			t.Errorf("%s: %d %q, want %d", name, resp.StatusCode, body, want)
		}
		return h
	}
	check("own host", visitor("GET", "/", nil), 200)
	other := visitor("GET", "/", nil)
	other.Host = "nas.example.com"
	check("another host of the tunnel", other, 404)
	plain := visitor("GET", "/take?a=b", nil)
	plain.Header.Set("X-Forwarded-Proto", "http")
	if got := check("plain HTTP", plain, 308).Get("Location"); got != "https://phone.example.com/take?a=b" {
		t.Errorf("redirected to %q", got)
	}
	post := visitor("POST", "/mcp", strings.NewReader("{}"))
	post.Header.Set("X-Forwarded-Proto", "http")
	check("plain HTTP with a body", post, 403)
	ws := visitor("GET", "/", nil)
	ws.Header.Set(connection.InternalUpgradeHeader, connection.WebsocketUpgrade)
	check("WebSocket", ws, 502)
	tcp := visitor("GET", "/", nil)
	tcp.Header.Set(connection.InternalTCPProxySrcHeader, "x")
	check("TCP stream", tcp, 502)
}

func TestStreamsAndDeadlines(t *testing.T) {
	gone := make(chan struct{})
	e := startEdge(t, "", oneHost, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/slow-body" {
			if err := http.NewResponseController(w).SetReadDeadline(time.Now().Add(50 * time.Millisecond)); err != nil {
				t.Error(err)
			}
			if _, err := io.ReadAll(r.Body); err == nil {
				t.Error("the read deadline did not end a stalled body")
			}
			w.WriteHeader(http.StatusRequestTimeout)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = w.Write([]byte(": connected\n\n"))
		w.(http.Flusher).Flush()
		<-r.Context().Done()
		close(gone)
	}), nil)
	e.until("ready", ready)

	ctx, cancel := context.WithCancel(t.Context())
	resp, _ := e.do(visitor("GET", "/mcp", nil).WithContext(ctx))
	buf := make([]byte, 13)
	if _, err := io.ReadFull(resp.Body, buf); err != nil || string(buf) != ": connected\n\n" {
		t.Fatalf("stream: %q %v", buf, err)
	}
	cancel()
	select {
	case <-gone:
	case <-time.After(5 * time.Second):
		t.Fatal("the handler did not notice that the visitor left")
	}

	body, w := io.Pipe()
	defer w.Close()
	if resp, _ := e.do(visitor("POST", "/slow-body", body)); resp.StatusCode != http.StatusRequestTimeout {
		t.Fatalf("slow body: %d", resp.StatusCode)
	}
}

func TestHostnameFromTheConfiguration(t *testing.T) {
	for _, tc := range []struct {
		name, own, config string
		host              string
		want              State
	}{
		{"none", "", `{"ingress":[{"service":"http_status:404"}]}`, "", State{Error: NoHostname}},
		{"wildcard only", "", `{"ingress":[{"hostname":"*.example.com"}]}`, "", State{Error: NoHostname}},
		{"several", "", `{"ingress":[{"hostname":"a.example.com"},{"hostname":"b.example.com"}]}`, "", State{Error: ManyHostnames}},
		{"one with paths", "", `{"ingress":[{"hostname":"a.example.com","path":"/x"},{"hostname":"A.example.com."}]}`, "a.example.com", State{Ready: true}},
		{"chosen", "b.example.com", `{"ingress":[{"hostname":"a.example.com"},{"hostname":"b.example.com"}]}`, "b.example.com", State{Ready: true}},
		{"chosen but not routed", "c.example.com", `{"ingress":[{"hostname":"a.example.com"}]}`, "c.example.com", State{Error: NotRouted}},
		{"not managed in the dashboard", "c.example.com", "", "c.example.com", State{Ready: true}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			e := startEdge(t, tc.own, tc.config, http.NotFoundHandler(), nil)
			e.until("the state", func(states []State, hosts []string) bool {
				return len(states) > 0 && states[len(states)-1] == tc.want &&
					(tc.host == "" && len(hosts) == 0 || len(hosts) == 1 && hosts[0] == tc.host)
			})
		})
	}
}

func TestConfigurationChangeIsFollowed(t *testing.T) {
	e := startEdge(t, "", oneHost, http.NotFoundHandler(), nil)
	e.until("ready", ready)
	e.configure(e.live(), `{"ingress":[{"service":"http_status:404"}]}`)
	e.until("hostname gone", failedWith(NoHostname))
	e.configure(e.live(), oneHost)
	e.until("ready again", ready)
	e.configure(e.live(), `{"ingress":[{"hostname":"new.example.com"}]}`)
	e.until("moved", func(_ []State, hosts []string) bool { return len(hosts) == 2 && hosts[1] == "new.example.com" })
}

func TestRefusalsHaveFixedCodes(t *testing.T) {
	for code, err := range map[string]error{
		TokenRejected:   errors.New("Unauthorized: Invalid tunnel secret"),
		NotFound:        errors.New("Unauthorized: Tunnel not found"),
		ConnectionLimit: errors.New(connection.RateLimitExceededRegistrationCode),
		RegisterFailed:  errors.New("something\nREADY else"),
	} {
		t.Run(code, func(t *testing.T) {
			t.Parallel()
			e := startEdge(t, testHost, "", http.NotFoundHandler(), func(e *fakeEdge) { e.refuse = err })
			e.until("the code", failedWith(code))
			if code != RegisterFailed {
				time.Sleep(1200 * time.Millisecond)
				e.mu.Lock()
				defer e.mu.Unlock()
				if e.dials != 1 {
					t.Errorf("a refusal was tried again %d times within a second", e.dials-1)
				}
			}
		})
	}
}

func TestNetworkChange(t *testing.T) {
	e := startEdge(t, "", oneHost, http.NotFoundHandler(), nil)
	e.until("both connections", func([]State, []string) bool { return e.dials == tunnelConns })
	e.until("ready", ready)
	for deadline := time.Now().Add(5 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		e.tun.mu.Lock()
		n := e.tun.connectedLocked()
		e.tun.mu.Unlock()
		if n == tunnelConns {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("the connections did not register")
		}
	}
	if n := e.tun.NetworkChanged(false, nil); n != 0 {
		t.Fatalf("a change that kept the address dropped %d connections", n)
	}
	if n := e.tun.NetworkChanged(true, nil); n != tunnelConns {
		t.Fatalf("another network dropped %d connections", n)
	}
	e.until("new connections", func(states []State, _ []string) bool { return e.dials == 2*tunnelConns })
	// The gap was shorter than the grace period, so nobody hears of it.
	e.until("no offline state", ready)
	if len(e.states) != 1 {
		t.Errorf("states %+v", e.states)
	}
}

func TestCheckRoutes(t *testing.T) {
	e := startEdge(t, "", oneHost, http.NotFoundHandler(), nil)
	e.until("both connections", func([]State, []string) bool { return e.dials == tunnelConns })
	for deadline := time.Now().Add(5 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		e.tun.mu.Lock()
		n := e.tun.connectedLocked()
		e.tun.mu.Unlock()
		if n == tunnelConns {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("the connections did not register")
		}
	}
	from := func(ip string) {
		e.tun.mu.Lock()
		defer e.tun.mu.Unlock()
		e.tun.source = func(netip.Addr) netip.Addr {
			a, _ := netip.ParseAddr(ip)
			return a
		}
	}
	check := func(what string, want int) {
		t.Helper()
		if n := e.tun.CheckRoutes(); n != want {
			t.Fatalf("%s dropped %d connections, want %d", what, n, want)
		}
	}
	from("127.0.0.1")
	check("the same network", 0)
	from("")
	check("a moment without a route", 0)
	from("127.0.0.1")
	check("the route coming back", 0)
	from("192.0.2.1")
	check("the first check on another network", 0)
	check("the second one", tunnelConns)
	e.until("new connections", func([]State, []string) bool { return e.dials == 2*tunnelConns })
}

func TestSameNetwork(t *testing.T) {
	for _, c := range []struct {
		a, b string
		want bool
	}{
		{"192.0.2.1", "192.0.2.1", true},
		{"192.0.2.1", "192.0.2.2", false},
		{"2001:db8:0:1::1", "2001:db8:0:1::2", true},
		{"2001:db8:0:1::1", "2001:db8:0:2::1", false},
		{"2001:db8:0:1::1", "192.0.2.1", false},
	} {
		if got := sameNetwork(netip.MustParseAddr(c.a), netip.MustParseAddr(c.b)); got != c.want {
			t.Errorf("sameNetwork(%s, %s) = %v", c.a, c.b, got)
		}
	}
	if got := sourceAddr(netip.MustParseAddr("127.0.0.1")); got != netip.MustParseAddr("127.0.0.1") {
		t.Errorf("sourceAddr(loopback) = %v", got)
	}
}

func TestUnreachableEdge(t *testing.T) {
	e := startEdge(t, testHost, "", http.NotFoundHandler(), func(e *fakeEdge) { e.fail = errors.New("no route") })
	e.until("unreachable", failedWith(EdgeUnreachable))
	e.mu.Lock()
	e.fail = nil
	e.mu.Unlock()
	e.tun.NetworkChanged(true, nil) // ends the wait
	e.until("ready", ready)
}

func TestKeepAlive(t *testing.T) {
	release := make(chan struct{})
	w := &edgeWriter{header: http.Header{}}
	e := startEdge(t, "", oneHost, http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		w.raw = rw.(*edgeWriter).raw
		stop := w.keepAlive(20 * time.Millisecond)
		defer stop()
		if r.URL.Path == "/slow" {
			<-release
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusAccepted)
		_, _ = w.Write([]byte(`{"ok":true}`))
		rw.(*edgeWriter).wrote = true
	}), nil)
	e.until("ready", ready)
	resp, h := e.do(visitor("POST", "/slow", nil))
	first := make([]byte, 1)
	if _, err := io.ReadFull(resp.Body, first); err != nil || first[0] != '\n' || resp.StatusCode != 200 ||
		!strings.HasPrefix(h.Get("Content-Type"), "application/json") {
		t.Fatalf("no line break before the answer: %d %q %v %v", resp.StatusCode, first, h, err)
	}
	close(release)
	var out map[string]bool
	if json.NewDecoder(resp.Body).Decode(&out) != nil || !out["ok"] {
		t.Fatalf("the answer after line breaks: %v", out)
	}
	w.wrote, w.answered, w.header = false, false, http.Header{}
	if resp, _ := e.do(visitor("POST", "/fast", nil)); resp.StatusCode != http.StatusAccepted {
		t.Fatalf("a prompt answer lost its status: %d", resp.StatusCode)
	}
}

func TestToken(t *testing.T) {
	good := testToken()
	if _, err := parseToken(" " + good + "\n"); err != nil {
		t.Error("a good token was refused")
	}
	if _, err := parseToken(strings.TrimRight(good, "=")); err != nil {
		t.Error("a token without padding was refused")
	}
	for _, bad := range []string{"x", "eyJhIjoiYiJ9", base64.StdEncoding.EncodeToString([]byte(`{"a":"x","t":"nope","s":"eA=="}`)), strings.Repeat("A", 5000)} {
		_, err := New(Options{Token: bad})
		if err == nil || err.Error() != BadToken {
			t.Errorf("%.20q: %v", bad, err)
		}
	}
	if _, err := New(Options{}); err == nil || err.Error() != NoToken {
		t.Errorf("no token: %v", err)
	}
}

func TestCleanHostname(t *testing.T) {
	for in, want := range map[string]string{
		" Phone.Example.com. ": testHost, "localhost": "", "1.2.3.4": "", "https://a.b": "", "a..b": "",
		"-a.example.com": "", "a_b.example.com": "", "a.example.com:443": "", "": "",
	} {
		if got := cleanHostname(in); got != want {
			t.Errorf("%q -> %q, want %q", in, got, want)
		}
	}
}
