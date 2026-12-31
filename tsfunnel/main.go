package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"maps"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/localapi"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
	"tailscale.com/tsweb"
)

// AuthCodeRecord has no challenge method: S256 is the only one accepted.
type AuthCodeRecord struct {
	ClientID      string
	RedirectURI   string
	CodeChallenge string
	ExpiresAt     int64
}

const (
	// maxUnlinkedClients bounds the registrations that never finished pairing.
	// Registering is open to anyone who can reach the endpoint, so without a
	// bound the state file would grow for as long as someone keeps posting.
	maxUnlinkedClients = 50
	// maxRegisterBody bounds a single registration for the same reason.
	maxRegisterBody = 16 << 10
)

// The two ways the MCP endpoint can be served (TS_MODE).
const (
	modeFunnel  = "funnel"  // public internet, through Tailscale Funnel
	modeTailnet = "tailnet" // devices of the user's tailnet only
)

// parseMode reads TS_MODE. An empty value means Funnel, the default; anything
// unknown is an error rather than a guess, since guessing wrong could publish
// a server its owner meant to keep private.
func parseMode(raw string) (string, error) {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "", modeFunnel:
		return modeFunnel, nil
	case modeTailnet:
		return modeTailnet, nil
	}
	return "", fmt.Errorf("TS_MODE must be %q or %q, got %q", modeFunnel, modeTailnet, raw)
}

type App struct {
	// The Android listener can exclude Activity PendingIntents on API 31+.
	backgroundReplies bool

	take            takeControl
	takeSTUN        string
	takeTailnetOnly bool
	takeStatus      func(context.Context) (*ipnstate.Status, error)
	passkeyFlows    map[string]passkeyFlow
	mu              sync.Mutex
	statePath       string
	state           PersistedState
	// stateReadOnly is set when the state file exists but could neither be
	// read nor moved aside. Nothing is written over it.
	stateReadOnly bool
	devices       map[string]*deviceGrant
	authCodes     map[string]AuthCodeRecord
	localRPCURL   string
	// link seals everything exchanged with the Android app over loopback.
	link       *localLink
	publicBase string
	httpClient *http.Client
	// longHTTPClient waits for the actions with a longer budget (read_list).
	longHTTPClient *http.Client
	rpcInFlight    atomic.Int64

	// pairingCode returns the 6-digit code currently shown in the Android app.
	// It is looked up on every approval so rotating it in the app takes effect
	// immediately, without restarting the Funnel.
	pairingCode func() (string, error)
	now         func() time.Time

	// Pairing attempts are limited globally, not per remote address: Funnel
	// traffic arrives through Tailscale's ingress, and a per-IP limit would
	// not slow a distributed guesser anyway.
	pairFailures    int
	pairLastFailure time.Time
	pairLockedUntil time.Time

	// bodyTimeout is how long a request body may take to arrive.
	bodyTimeout time.Duration

	// paused is the kill switch set from the Android app: while it is on,
	// /mcp, new authorizations and token requests are all refused.
	paused     atomic.Bool
	pauseEpoch atomic.Int64

	webhooks *webhookSender
	lease    *screenLease
	// scripts are the saved scripts (scripts.json next to the state file).
	scripts *scriptStore
	// Preflight is local to this server. The declaration cache fills lazily.
	preflightTS tsPreflight
	browser     browserCoordinator
	// activity is the owner's record of tool calls and access changes
	// (mcp-activity.jsonl next to the state file).
	activity *activityLog
	// updates passes on that there is a newer DroidPod.
	updates updateNotices
	// ownerGate orders owner-page changes against Revoke All: a change holds
	// it shared while it checks the session and applies, Revoke All holds it
	// exclusively while it clears the sessions.
	ownerGate sync.RWMutex
	// authGen changes on every Revoke All; a caller authenticated under an
	// earlier generation is no longer valid (see callerRevoked).
	authGen atomic.Uint64
	// runs are the in-flight MCP requests and scripts, by client, so Revoke
	// All and Revoke stop them where they stand.
	runsMu         sync.Mutex
	runs           map[uint64]activeRun
	runSeq         uint64
	net            *networkManager
	watchdog       atomic.Pointer[tsWatchdog]
	transport      atomic.Pointer[transportStats]
	funnelMode     bool
	checkingFunnel atomic.Bool
}

func randomB64(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func sha256B64(s string) string {
	h := sha256.Sum256([]byte(s))
	return base64.RawURLEncoding.EncodeToString(h[:])
}

func init() {
	// Tailscale omits ipn/localapi/cert.go on GOOS=android; register the ACME cert
	// handler directly using the public LocalBackend().GetCertPEMWithValidity API
	// so tsnet.ListenFunnel can automatically provision Let's Encrypt TLS certs on Android.
	// Other platforms (host-side `go test`) already ship the handler, and a second
	// registration panics.
	if runtime.GOOS != "android" {
		return
	}
	localapi.Register("cert/", func(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
		if !h.PermitWrite && !h.PermitCert {
			http.Error(w, "cert access denied", http.StatusForbidden)
			return
		}
		domain, ok := strings.CutPrefix(r.URL.Path, "/localapi/v0/cert/")
		if !ok || domain == "" {
			http.Error(w, "invalid cert domain", http.StatusBadRequest)
			return
		}
		var minValidity time.Duration
		if s := r.URL.Query().Get("min_validity"); s != "" {
			if d, err := time.ParseDuration(s); err == nil {
				minValidity = d
			}
		}
		pair, err := h.LocalBackend().GetCertPEMWithValidity(r.Context(), domain, minValidity)
		if err != nil {
			log.Printf("[ACME] GetCertPEMWithValidity(%s) error: %s", domain, formatCertError(err))
			if hs, ok := errors.AsType[tsweb.HTTPStatuser](err); ok {
				resp := hs.HTTPStatus()
				maps.Copy(w.Header(), resp.Header)
				http.Error(w, resp.Msg, resp.Code)
				return
			}
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "text/plain")
		switch r.URL.Query().Get("type") {
		case "", "crt", "cert":
			_, _ = w.Write(pair.CertPEM)
		case "key":
			_, _ = w.Write(pair.KeyPEM)
		case "pair":
			_, _ = w.Write(pair.KeyPEM)
			_, _ = w.Write(pair.CertPEM)
		default:
			http.Error(w, "invalid type", http.StatusBadRequest)
		}
	})
}

func setupAndroidNetworkEnv() {
	// Android lacks /etc/resolv.conf; configure Go pure-Go DNS resolver to use
	// Android's active LinkProperties DNS servers first, with real-response
	// failover to interleaved IPv4/IPv6 public DNS and IP-literal DoH.
	updateAndroidDNS(os.Getenv("ANDROID_DNS"))
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial:     androidDNS.Dial,
	}

	// Ensure Android Conscrypt / system CA certs are visible to Go's crypto/x509.
	if os.Getenv("SSL_CERT_DIR") == "" {
		candidates := []string{
			"/apex/com.android.conscrypt/cacerts",
			"/system/etc/security/cacerts",
		}
		var found []string
		for _, dir := range candidates {
			if st, err := os.Stat(dir); err == nil && st.IsDir() {
				found = append(found, dir)
			}
		}
		if len(found) > 0 {
			_ = os.Setenv("SSL_CERT_DIR", strings.Join(found, ":"))
		}
	}

	// Avoid netlink_route_socket SELinux denials on Android API 30+.
	// Seed from the launch environment and let /control/network update the
	// snapshot live when Android switches Wi-Fi/cellular interfaces.
	updateAndroidIfaces(os.Getenv("ANDROID_IFACES"), os.Getenv("ANDROID_DEFAULT_IFACE"))
	netmon.RegisterInterfaceGetter(currentAndroidIfaces)

	// Quick sanity check on system cert pool
	if pool, err := x509.SystemCertPool(); err != nil || pool == nil {
		log.Printf("[WARN] SystemCertPool init: err=%v", err)
	}
}

func newApp(stateDir, localRPCURL, localSecret string) *App {
	a := &App{
		statePath:      filepath.Join(stateDir, "mcp-state.json"),
		devices:        make(map[string]*deviceGrant),
		authCodes:      make(map[string]AuthCodeRecord),
		localRPCURL:    localRPCURL,
		link:           newLocalLink(localSecret),
		httpClient:     &http.Client{Timeout: phoneRPCTimeout},
		longHTTPClient: &http.Client{Timeout: longPhoneRPCTimeout},
		now:            time.Now,
		bodyTimeout:    publicBodyTimeout,
		runs:           make(map[uint64]activeRun),
	}
	a.preflightTS = newTSChecker().preflight
	a.authGen.Store(1)
	a.scripts = newScriptStore(filepath.Join(stateDir, scriptsFileName), func() time.Time { return a.now() })
	a.activity = newActivityLog(filepath.Join(stateDir, activityFileName), func() time.Time { return a.now() })
	a.pairingCode = a.fetchPairingCode
	a.webhooks = newWebhookSender(func() bool { return a.isPaused() || a.take.blocked() })
	a.webhooks.take = &a.take
	a.lease = newScreenLease(func() time.Time { return a.now() })
	a.net = newNetworkManager(func() time.Time { return a.now() })
	a.loadState()
	if a.state.BrowserHold || a.state.TakeBlocked || os.Getenv("DROIDPOD_TAKE_BLOCKED") == "1" {
		a.take.epoch.Store(1)
		a.take.browser = a.state.BrowserHold || os.Getenv("DROIDPOD_BROWSER_HELD") == "1"
		a.state.TakeBlocked = true
	}
	return a
}

func (a *App) baseURL(r *http.Request) string {
	if a.publicBase != "" {
		return a.publicBase
	}
	if r != nullRequest && r.Host != "" {
		return "https://" + r.Host
	}
	return "https://localhost"
}

var nullRequest *http.Request = nil

func setCORS(w http.ResponseWriter) {
	w.Header().Set("Access-Control-Allow-Origin", "*")
	w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type, Accept, MCP-Protocol-Version, Mcp-Session-Id, X-Filename, X-Sha256")
	w.Header().Set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	setCORS(w)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (a *App) authenticateBearer(r *http.Request) (rpcCaller, bool) {
	auth := r.Header.Get("Authorization")
	if !strings.HasPrefix(auth, "Bearer ") {
		return rpcCaller{}, false
	}
	tok := strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
	if tok == "" {
		return rpcCaller{}, false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	rec, ok := a.state.Tokens[tokenHash(tok)]
	if !ok {
		return rpcCaller{}, false
	}
	if rec.ExpiresAt > 0 && a.now().UnixMilli() > rec.ExpiresAt {
		return rpcCaller{}, false
	}
	caller := rpcCaller{ClientID: rec.ClientID, TokenHash: tokenHash(tok), AuthGen: a.authGen.Load()}
	if c, ok := a.state.Clients[rec.ClientID]; ok {
		caller.ClientName = c.ClientName
	}
	return caller, true
}

func (a *App) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path == "/take" || strings.HasPrefix(r.URL.Path, "/take/") {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "same-origin")
		switch {
		case strings.HasPrefix(r.URL.Path, "/take/auth/"):
			a.handlePasskey(w, r)
		case strings.HasPrefix(r.URL.Path, "/take/api/"):
			a.handleTakeAPI(w, r)
		default:
			a.handleTakeView(w, r)
		}
		return
	}
	if r.Method == http.MethodOptions {
		setCORS(w)
		w.WriteHeader(http.StatusNoContent)
		return
	}
	log.Printf("[HTTP] %s %s", methodLabel(r.Method), routeLabel(r.URL.Path))

	switch r.URL.Path {
	case "/", "/health":
		a.handleHealth(w, r)
		return
	case "/favicon.ico":
		serveIcon(w, r, "image/x-icon", droidpodFaviconICO)
		return
	case "/favicon.png", "/icon.png", "/apple-touch-icon.png", "/apple-touch-icon-precomposed.png":
		serveIcon(w, r, "image/png", droidpodIconPNG)
		return
	case "/favicon.svg", "/icon.svg":
		serveIcon(w, r, "image/svg+xml", droidpodIconSVG)
		return
	case "/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp":
		a.handleResourceMetadata(w, r)
		return
	case "/.well-known/oauth-authorization-server", "/.well-known/openid-configuration":
		a.handleServerMetadata(w, r)
		return
	case "/oauth/device":
		a.handleDevice(w, r)
		return
	case "/oauth/verify":
		a.handleVerify(w, r)
		return
	case "/oauth/register":
		a.handleRegister(w, r)
		return
	case "/oauth/authorize":
		a.handleAuthorize(w, r)
		return
	case "/oauth/token":
		a.handleToken(w, r)
		return
	case "/mcp":
		if a.handleMCP(w, r) {
			return
		}
	case "/files":
		a.handleFileUpload(w, r)
		return
	}
	if strings.HasPrefix(r.URL.Path, "/files/") {
		a.handleFileDownload(w, r)
		return
	}

	writeJSON(w, http.StatusNotFound, map[string]any{"error": "not_found", "path": r.URL.Path})
}

// classifyStartError maps a tsnet.Up error to a fixed event code so raw
// backend error strings never reach Android notifications or UI state.
func classifyStartError(err error) string {
	if err == nil {
		return ""
	}
	lower := strings.ToLower(err.Error())
	if strings.Contains(lower, "ipv6") || strings.Contains(lower, "no ip available") {
		return "ipv6_unavailable"
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return "timeout"
	}
	return "start_failed"
}

// Android can replace the app without calling Service.onDestroy. A quiet
// child could otherwise keep the control port and the same tsnet identity
// until its next log write. Only the app keeps stdin open as a lifetime pipe.
func watchSupervisor() {
	if os.Getenv("DROIDPOD_SUPERVISED") == "1" {
		go func() {
			_, _ = io.Copy(io.Discard, os.Stdin)
			os.Exit(0)
		}()
	}
}

func main() {
	watchSupervisor()
	setupAndroidNetworkEnv()

	hostname := os.Getenv("TS_HOSTNAME")
	if hostname == "" {
		hostname = "droidpod"
	}
	stateDir := os.Getenv("TS_STATE_DIR")
	if stateDir == "" {
		stateDir = "./tsnet-state"
	}
	_ = os.MkdirAll(stateDir, 0700)

	localRPC := os.Getenv("LOCAL_RPC_URL")
	if localRPC == "" {
		localRPC = "http://127.0.0.1:18787/rpc"
	}
	localSecret := os.Getenv("LOCAL_SECRET")

	setEventTag(localSecret)

	// Checked before anything is brought up: see parseMode.
	mode, err := parseMode(os.Getenv("TS_MODE"))
	if err != nil {
		log.Fatalf("MODE_ERROR=%v", err)
	}
	emit("MODE=%s", mode)

	app := newApp(stateDir, localRPC, localSecret)
	app.funnelMode = mode == modeFunnel
	app.backgroundReplies = os.Getenv("DROIDPOD_BACKGROUND_REPLIES") == "1"
	// The app passes the persisted kill-switch state, so a restart of this
	// process never silently resumes a paused server.
	epoch, _ := strconv.ParseInt(os.Getenv("DROIDPOD_PAUSE_EPOCH"), 10, 64)
	app.pauseEpoch.Store(epoch)
	if gen, err := strconv.ParseUint(os.Getenv("DROIDPOD_AUTH_GEN"), 10, 63); err == nil && gen > 0 {
		app.authGen.Store(gen)
	}
	app.setPaused(os.Getenv("DROIDPOD_PAUSED") == "1")

	// Started before the tailnet login, which can block for hours: the app
	// must be able to pause and revoke whatever state this process is in.
	controlAddr := os.Getenv("LOCAL_CONTROL_ADDR")
	if controlAddr == "" {
		controlAddr = defaultControlAddr
	}
	go app.serveControl(controlAddr)

	if cloudflareOnly {
		app.serveCloudflare()
		return
	}

	srv := &tsnet.Server{
		Hostname: hostname,
		Dir:      stateDir,
		AuthKey:  os.Getenv("TS_AUTHKEY"),
		UserLogf: userLogf,
	}
	defer srv.Close()

	// Up blocks until the node is logged in. Exiting on a short timeout would
	// restart the process and replace the login URL every few minutes, while
	// the user may only get to tap it much later; the long timeout just makes
	// sure a login URL that has gone stale is eventually reissued.
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Hour)
	st, err := srv.Up(ctx)
	cancel()
	if err != nil {
		code := classifyStartError(err)
		emit("TS_START_ERROR=%s", code)
		log.Fatalf("tsnet.Up failed (%s)", code)
	}
	dnsName := strings.TrimSuffix(st.Self.DNSName, ".")
	app.publicBase = "https://" + dnsName
	emit("PUBLIC_BASE=%s", app.publicBase)
	emit("MCP_URL=%s/mcp", app.publicBase)

	lc, err := srv.LocalClient()
	if err != nil {
		log.Fatalf("tsnet.LocalClient failed: %v", err)
	}

	app.takeTailnetOnly = mode == modeTailnet
	app.takeStatus = lc.Status
	if mode == modeFunnel {
		app.takeSTUN = "stun:stun.cloudflare.com:3478"
	}
	app.net.setRebind(func(ctx context.Context) error {
		return triggerLocalRebind(ctx, lc)
	})

	// Webhooks to other tailnet devices leave through this node.
	app.webhooks.setTailnet(srv.Dial, func(ctx context.Context, host string) []netip.Addr {
		st, err := lc.Status(ctx)
		if err != nil {
			return nil
		}
		return tailnetPeerAddrs(st, host)
	})

	var ln net.Listener
	if mode == modeTailnet {
		ln = listenTailnet(srv, lc)
	} else {
		ln = listenFunnel(srv, lc)
	}
	defer ln.Close()

	serveErr := make(chan error, 2)
	public := limitListener(ln, maxPublicConns)
	// Publish only once the listener and publicBase are both set.
	app.transport.Store(&public.stats)
	go func() { serveErr <- newPublicServer(app).Serve(public) }()

	// Monitor runtime Tailscale health: detect key expiry / NeedsLogin,
	// trigger a rebind if stuck offline, and recycle the process if recovery
	// still fails so BridgeService brings up a clean session.
	watchdogCtx, watchdogCancel := context.WithCancel(context.Background())
	defer watchdogCancel()
	go public.stats.report(watchdogCtx)
	wd := newTSWatchdog(
		app.now,
		app.net.isOnline,
		app.net.rebind,
		lc.StartLoginInteractive,
		func(reason string) {
			select {
			case serveErr <- fmt.Errorf("watchdog restart: %s", reason):
			default:
			}
			_ = public.Close()
		},
	)
	app.watchdog.Store(wd)
	go wd.run(watchdogCtx, lc, watchdogPollInterval)

	// Provision the Let's Encrypt cert up front so the first client request
	// does not stall on ACME, and so the app can show progress meanwhile.
	go func() {
		warmCert(lc, dnsName, app.net.certWakeCh())
		if mode == modeTailnet {
			emit("READY Tailnet-only listening on %s/mcp", app.publicBase)
		} else {
			emit("READY Funnel listening on %s/mcp", app.publicBase)
			app.monitorFunnel(watchdogCtx, app.probeFunnel)
		}
	}()

	if err := <-serveErr; err != nil {
		log.Fatalf("http.Serve failed: %v", err)
	}
}

// listenFunnel blocks until the Funnel listener is up. Funnel being disabled
// for the tailnet is a state the user fixes in the Tailscale admin console,
// so it is reported (FUNNEL_ERROR / FUNNEL_HELP_URL) and retried in place
// instead of exiting, which would tear the tsnet node down every few seconds.
func listenFunnel(srv *tsnet.Server, lc *local.Client) net.Listener {
	lastMsg := ""
	cfg := publicTLSConfig(lc.GetCertificate)
	for {
		ln, err := srv.ListenFunnel("tcp", ":443", tsnet.FunnelTLSConfig(cfg))
		if err == nil {
			emit("FUNNEL_LISTENING")
			return ln
		}
		if msg := err.Error(); msg != lastMsg {
			lastMsg = msg
			emit("FUNNEL_ERROR=%s", msg)
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			if resp, qerr := lc.QueryFeature(ctx, "funnel"); qerr == nil && resp != nil && resp.URL != "" {
				emit("FUNNEL_HELP_URL=%s", resp.URL)
			}
			cancel()
		}
		time.Sleep(5 * time.Second)
	}
}

// listenTailnet blocks until the tailnet-only HTTPS listener is up. It serves
// the same handler with the same Let's Encrypt certificate as Funnel mode,
// but only devices of the tailnet can connect. HTTPS being disabled for the
// tailnet is reported (TAILNET_ERROR) and retried, like a missing Funnel.
func listenTailnet(srv *tsnet.Server, lc *local.Client) net.Listener {
	lastMsg := ""
	for {
		// An earlier run in Funnel mode leaves its Funnel switch in the node's
		// stored serve config. Clear it first, so the node stops accepting
		// public traffic before the private listener comes up.
		err := disableFunnel(lc)
		if err != nil {
			err = fmt.Errorf("could not switch Funnel off: %w", err)
		} else {
			var ln net.Listener
			if ln, err = tailnetHTTPS(srv, lc); err == nil {
				emit("TAILNET_LISTENING")
				return ln
			}
		}
		if msg := err.Error(); msg != lastMsg {
			lastMsg = msg
			emit("TAILNET_ERROR=%s", msg)
		}
		time.Sleep(5 * time.Second)
	}
}

// tsnet.ListenTLS has no ALPN option. Keep its prerequisites and private
// listener, and supply the same certificate callback with HTTP/2 enabled.
// Never bind the underlying socket on a physical network interface.
func tailnetHTTPS(srv *tsnet.Server, lc *local.Client) (net.Listener, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	st, err := srv.Up(ctx)
	if err != nil {
		return nil, err
	}
	if st.CurrentTailnet == nil || !st.CurrentTailnet.MagicDNSEnabled {
		return nil, errors.New("tsnet: you must enable MagicDNS in the DNS page of the admin panel to proceed. See https://tailscale.com/s/https")
	}
	if len(st.CertDomains) == 0 {
		return nil, errors.New("tsnet: you must enable HTTPS in the admin panel to proceed. See https://tailscale.com/s/https")
	}
	ln, err := srv.Listen("tcp", ":443")
	if err != nil {
		return nil, err
	}
	return tls.NewListener(ln, publicTLSConfig(lc.GetCertificate)), nil
}

// disableFunnel removes every Funnel permission from the node's serve config.
func disableFunnel(lc *local.Client) error {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	sc, err := lc.GetServeConfig(ctx)
	if err != nil {
		return err
	}
	if !clearFunnel(sc) {
		return nil
	}
	if err := lc.SetServeConfig(ctx, sc); err != nil {
		return err
	}
	emit("FUNNEL_DISABLED")
	return nil
}

// clearFunnel strips the Funnel permissions from sc and reports whether
// there were any.
func clearFunnel(sc *ipn.ServeConfig) bool {
	if sc == nil || len(sc.AllowFunnel) == 0 {
		return false
	}
	sc.AllowFunnel = nil
	return true
}

const (
	certInitialBackoff  = 15 * time.Second
	certMaxBackoff      = 10 * time.Minute
	certWakeMinInterval = 5 * time.Second
	certMaxErrorLen     = 200
)

var certURLPattern = regexp.MustCompile(`https?://[^\s"'<>]+`)

// formatCertError strips redundant in-process localapi HTTP wrappers, removes
// URL paths/queries (keeping only host), and flattens whitespace so CERT_ERROR
// and logs stay concise without leaking URL paths or query parameters.
func formatCertError(err error) string {
	if err == nil {
		return ""
	}
	msg := strings.Join(strings.Fields(err.Error()), " ")
	msg = strings.TrimPrefix(msg, "500 Internal Server Error: ")
	msg = strings.TrimPrefix(msg, "429 Too Many Requests: ")
	msg = certURLPattern.ReplaceAllStringFunc(msg, func(raw string) string {
		trimmed := strings.TrimRight(raw, ".,:;)]}")
		suffix := raw[len(trimmed):]
		u, uerr := url.Parse(trimmed)
		if uerr != nil || u.Host == "" {
			return "[redacted-url]" + suffix
		}
		return u.Host + suffix
	})
	return clipText(strings.TrimSpace(msg), certMaxErrorLen)
}

func certRetryDelay(backoff, retryAfter time.Duration, rateLimited bool) time.Duration {
	if rateLimited && retryAfter > backoff {
		return retryAfter
	}
	return backoff
}

func certRateLimitWait(err error) (time.Duration, bool) {
	if err == nil {
		return 0, false
	}
	if d, ok := local.RateLimitRetryAfter(err); ok {
		return d, true
	}
	lower := strings.ToLower(err.Error())
	if strings.Contains(lower, "429") ||
		strings.Contains(lower, "too many requests") ||
		strings.Contains(lower, "ratelimited") ||
		strings.Contains(lower, "rate limit") {
		return 0, true
	}
	return 0, false
}

func warmCert(lc *local.Client, domain string, wake <-chan struct{}) {
	warmCertLoop(
		context.Background(),
		domain,
		func(ctx context.Context) error {
			cctx, cancel := context.WithTimeout(ctx, 3*time.Minute)
			defer cancel()
			_, _, err := lc.CertPair(cctx, domain)
			return err
		},
		wake,
		certInitialBackoff,
		certMaxBackoff,
		certWakeMinInterval,
	)
}

func warmCertLoop(
	ctx context.Context,
	domain string,
	fetch func(context.Context) error,
	wake <-chan struct{},
	initialBackoff, maxBackoff, wakeMinInterval time.Duration,
) {
	backoff := initialBackoff
	for {
		if ctx.Err() != nil {
			return
		}
		// Drain any stale wake signal from before this attempt starts.
		select {
		case <-wake:
		default:
		}
		emit("CERT_PROVISIONING=%s", domain)
		err := fetch(ctx)
		if err == nil {
			emit("CERT_READY=%s", domain)
			return
		}
		emit("CERT_ERROR=%s", formatCertError(err))

		retryAfter, rateLimited := certRateLimitWait(err)
		wait := certRetryDelay(backoff, retryAfter, rateLimited)
		// Stay well under Let's Encrypt's failed-validation limits.
		if backoff *= 2; backoff > maxBackoff {
			backoff = maxBackoff
		}

		timer := time.NewTimer(wait)
		var minGate <-chan time.Time
		var minTimer *time.Timer
		if !rateLimited && wake != nil && wakeMinInterval > 0 {
			minTimer = time.NewTimer(wakeMinInterval)
			minGate = minTimer.C
		}

		woke := false
		minPassed := wakeMinInterval <= 0
		pendingWake := false
	waitLoop:
		for {
			select {
			case <-ctx.Done():
				timer.Stop()
				if minTimer != nil {
					minTimer.Stop()
				}
				return
			case <-timer.C:
				break waitLoop
			case <-minGate:
				minPassed = true
				minGate = nil
				if pendingWake {
					woke = true
					break waitLoop
				}
			case <-wake:
				if rateLimited {
					continue
				}
				if minPassed {
					woke = true
					break waitLoop
				}
				pendingWake = true
			}
		}
		timer.Stop()
		if minTimer != nil {
			minTimer.Stop()
		}
		if woke {
			backoff = initialBackoff
		}
	}
}
