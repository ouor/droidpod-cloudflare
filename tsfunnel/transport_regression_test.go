package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func transportMCP(base, token, body string) *http.Request {
	method := http.MethodPost
	if body == "" {
		method = http.MethodGet
	}
	req, _ := http.NewRequest(method, base+"/mcp", strings.NewReader(body))
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	req.Header.Set("Content-Type", "application/json")
	return req
}

const transportPing = `{"jsonrpc":"2.0","id":1,"method":"ping"}`

func checkTransportResponse(t *testing.T, resp *http.Response, proto, status int, want string) {
	t.Helper()
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err != nil || resp.ProtoMajor != proto || resp.StatusCode != status || !strings.Contains(string(body), want) {
		t.Fatalf("%s: got %s %d (read error %v), want HTTP/%d %d containing %q", resp.Request.URL.Path, resp.Proto, resp.StatusCode, err, proto, status, want)
	}
}

// Hold a real RPC at the mock phone while two event streams are open.
// Pin the client to one socket so even an automatic retry cannot hide a reset.
func TestFunnelCancelOneStreamDuringRPC(t *testing.T) {
	started, resume := make(chan struct{}), make(chan struct{})
	release := sync.OnceFunc(func() { close(resume) })
	app := newBridgeApp(t, func(req bridgeRequest) any {
		close(started)
		<-resume
		return map[string]any{"ok": true, "marker": "rpc-finished"}
	})
	auth := ownerServer(t, app)
	token, _ := issueToken(t, auth, registerClient(t, auth, testRedirect))
	streams := make(chan context.Context, 2)
	c, base, stats := testTransport(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodGet {
			streams <- r.Context()
		}
		app.ServeHTTP(w, r)
	}), true)
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	cc, err := c.Transport.(*http.Transport).NewClientConn(ctx, "https", strings.TrimPrefix(base, "https://"))
	if err != nil {
		t.Fatal(err)
	}
	defer cc.Close()
	c.Transport = cc
	open := func() (*http.Response, context.Context) {
		t.Helper()
		resp, err := c.Do(transportMCP(base, token, ""))
		if err != nil {
			t.Fatal(err)
		}
		const greeting = ": connected\n\n"
		buf := make([]byte, len(greeting))
		if _, err := io.ReadFull(resp.Body, buf); err != nil || string(buf) != greeting || resp.ProtoMajor != 2 || resp.StatusCode != 200 {
			resp.Body.Close()
			t.Fatalf("opening event stream: %s %d, %q, %v", resp.Proto, resp.StatusCode, buf, err)
		}
		return resp, <-streams
	}
	first, live := open()
	defer first.Body.Close()
	if got := cc.Available(); got != 7 {
		t.Fatalf("with one event stream open, got %d available streams, want 7", got)
	}
	second, closing := open()
	defer second.Body.Close()
	defer release()
	type rpcResult struct {
		resp *http.Response
		err  error
	}
	result := make(chan rpcResult, 1)
	go func() {
		resp, err := c.Do(transportMCP(base, token, `{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"status","arguments":{}}}`))
		result <- rpcResult{resp, err}
	}()
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("RPC did not reach the phone")
	}
	second.Body.Close()
	select {
	case <-closing.Done():
	case <-ctx.Done():
		t.Fatal("closing the event stream did not cancel its handler")
	}
	resp, err := c.Do(transportMCP(base, token, transportPing))
	if err != nil {
		t.Fatal(err)
	}
	checkTransportResponse(t, resp, 2, 200, `"result":{}`)
	release()
	rpc := <-result
	if rpc.err != nil {
		t.Fatal(rpc.err)
	}
	checkTransportResponse(t, rpc.resp, 2, 200, "rpc-finished")
	if live.Err() != nil {
		t.Fatal("the other event stream was canceled")
	}
	if w := stats.take(); w.ok != 1 || w.h2 != 4 || w.reused != 3 || w.failed != 0 {
		t.Fatalf("multiplexed RPC and streams: %+v", w)
	}
}

// A browser and two paired callers share a connection. Neither the socket
// nor the owner cookie carries the previous request's MCP authorization.
func TestFunnelAccessChangesOnReusedConnection(t *testing.T) {
	for _, proto := range []int{1, 2} {
		t.Run(fmt.Sprintf("HTTP%d", proto), func(t *testing.T) {
			app, _, auth := newTestApp(t)
			id := registerClient(t, auth, testRedirect)
			a, _ := issueToken(t, auth, id)
			b, _ := issueToken(t, auth, registerClient(t, auth, testRedirect))
			client, base, stats := testTransport(t, app, proto == 2)
			client.CheckRedirect = noRedirect.CheckRedirect
			client.Jar, _ = cookiejar.New(nil)
			form := authorizeForm(id, testCode)
			form.Set("remember_owner", "1")
			resp, err := client.PostForm(base+"/oauth/authorize", form)
			if err != nil {
				t.Fatal(err)
			}
			checkTransportResponse(t, resp, proto, 302, "")
			if c := ownerCookie(resp); c == nil || !c.Secure || !c.HttpOnly || c.SameSite != http.SameSiteStrictMode {
				t.Fatal("missing or insecure owner cookie")
			}
			ping := func(token string, status int, want string) {
				t.Helper()
				resp, err := client.Do(transportMCP(base, token, transportPing))
				if err != nil {
					t.Fatal(err)
				}
				checkTransportResponse(t, resp, proto, status, want)
			}
			ping(a, 200, `"result":{}`)
			ping("", 401, "unauthorized")
			app.setPaused(true)
			ping(a, 503, "server_paused")
			app.setPaused(false)
			ping(a, 200, `"result":{}`)
			if _, _, err := app.revokeClient(id); err != nil {
				t.Fatal(err)
			}
			ping(a, 401, "unauthorized")
			ping(b, 200, `"result":{}`)
			app.publicBase = base
			checkOwner := func(status int) {
				req, _ := http.NewRequest("POST", base+"/take/api/status", strings.NewReader("{}"))
				req.Header.Set("Origin", base)
				req.Header.Set("Content-Type", "application/json")
				resp, err := client.Do(req)
				if err != nil {
					t.Fatal(err)
				}
				checkTransportResponse(t, resp, proto, status, "")
			}
			checkOwner(200)
			if _, _, err := app.revokeAll(); err != nil {
				t.Fatal(err)
			}
			ping(b, 401, "unauthorized")
			checkOwner(401)
			w := stats.take()
			if w.ok != 1 || w.failed != 0 || w.reused != 9 || w.h1+w.h2 != 10 ||
				(proto == 1 && w.h1 != 10) || (proto == 2 && w.h2 != 10) {
				t.Fatalf("access changes on one socket: %+v", w)
			}
		})
	}
}

// Unlike the single-slot testTransport, allow many live connections.
func sharedTransport(t *testing.T, h http.Handler) (*http.Client, string, *transportStats) {
	t.Helper()
	seed := httptest.NewTLSServer(http.NotFoundHandler())
	cert := seed.TLS.Certificates[0]
	tr := seed.Client().Transport.(*http.Transport).Clone()
	seed.Close()
	tr.Protocols = new(http.Protocols)
	tr.Protocols.SetHTTP1(true)
	tr.Protocols.SetHTTP2(true)
	client := &http.Client{Transport: tr, Timeout: 10 * time.Second}
	getCert := func(*tls.ClientHelloInfo) (*tls.Certificate, error) { return &cert, nil }
	cfg := publicTLSConfig(getCert)
	ln, err := tls.Listen("tcp", "127.0.0.1:0", cfg)
	if err != nil {
		t.Fatal(err)
	}
	public := limitListener(ln, maxPublicConns)
	srv := newPublicServer(h)
	go srv.Serve(public)
	t.Cleanup(func() {
		client.CloseIdleConnections()
		srv.Close()
	})
	return client, "https://" + ln.Addr().String(), &public.stats
}

// Occupy 255 slots over HTTP/2, then the last over HTTP/1.1. The next
// HTTP/2 request must be refused promptly and can retry on the same socket.
func TestFunnelHandlerLimitSharedAcrossProtocols(t *testing.T) {
	release := make(chan struct{})
	h2, base, stats := sharedTransport(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/hold" {
			w.WriteHeader(204)
			return
		}
		w.(http.Flusher).Flush()
		if r.ProtoMajor == 2 {
			<-r.Context().Done()
			return
		}
		select {
		case <-r.Context().Done():
		case <-release:
		}
	}))
	// Avoid speculative dials while the last stream slot is being returned.
	// An unused socket would contribute a handshake but no request.
	h2.Transport.(*http.Transport).MaxConnsPerHost = 32
	tr := h2.Transport.(*http.Transport).Clone()
	tr.Protocols.SetHTTP2(false)
	tr.TLSClientConfig.NextProtos = []string{"http/1.1"}
	h1 := &http.Client{Transport: tr, Timeout: h2.Timeout}
	defer h1.CloseIdleConnections()
	hold := func(c *http.Client, proto int) *http.Response {
		t.Helper()
		resp, err := c.Get(base + "/hold")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { resp.Body.Close() })
		if resp.ProtoMajor != proto || resp.StatusCode != 200 {
			t.Fatalf("holding request: got %s %d, want HTTP/%d 200", resp.Proto, resp.StatusCode, proto)
		}
		return resp
	}
	for range 255 {
		hold(h2, 2)
	}
	last := hold(h1, 1)
	check := func(status int, text string) {
		t.Helper()
		resp, err := h2.Get(base)
		if err != nil {
			t.Fatal(err)
		}
		checkTransportResponse(t, resp, 2, status, text)
	}
	check(503, "server busy")
	close(release)
	checkTransportResponse(t, last, 1, 200, "")
	check(204, "")
	if w := stats.take(); w.ok != 33 || w.h1 != 1 || w.h2 != 257 || w.reused != 225 || w.failed != 0 {
		t.Fatalf("expected 32 multiplexed connections and one HTTP/1.1: %+v", w)
	}
}

// An unavailable certificate is a failed handshake, not a request or
// a successful timing sample. Wait for server-side accounting to complete.
func TestFunnelCertificateFailureTiming(t *testing.T) {
	const delay = 2 * time.Millisecond
	ln, err := tls.Listen("tcp", "127.0.0.1:0", publicTLSConfig(func(hi *tls.ClientHelloInfo) (*tls.Certificate, error) {
		time.Sleep(delay)
		return nil, errors.New("certificate unavailable")
	}))
	if err != nil {
		t.Fatal(err)
	}
	public := limitListener(ln, 1)
	srv := newPublicServer(http.NotFoundHandler())
	closed := make(chan struct{})
	srv.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateClosed {
			close(closed)
		}
	}
	go srv.Serve(public)
	defer srv.Close()
	conn, err := tls.DialWithDialer(&net.Dialer{Timeout: 3 * time.Second}, "tcp", ln.Addr().String(), &tls.Config{ServerName: "phone.example"})
	if err == nil {
		conn.Close()
		t.Fatal("unexpected handshake success")
	}
	select {
	case <-closed:
	case <-time.After(3 * time.Second):
		t.Fatal("failed handshake did not close")
	}
	w := public.stats.take()
	if w.failed != 1 || w.timedOut != 0 || w.helloMax <= 0 || w.certMax < delay || w.failedMax < w.helloMax+w.certMax ||
		w.ok != 0 || w.resumed != 0 || w.longest != 0 || w.total != 0 || w.h1+w.h2 != 0 {
		t.Fatalf("certificate failure: %+v", w)
	}
}

// Input can reuse a TLS connection even while its screen response is open.
func TestPublicTLSInputDuringScreenStream(t *testing.T) {
	client, base, stats := sharedTransport(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/stream" {
			w.(http.Flusher).Flush()
			<-r.Context().Done()
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	client.Transport.(*http.Transport).MaxConnsPerHost = 1
	stream, err := client.Post(base+"/stream", "application/json", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Body.Close()
	if stream.ProtoMajor != 2 {
		t.Fatalf("screen stream used %v", stream.Proto)
	}
	reply, err := client.Post(base+"/input", "application/json", nil)
	if err != nil {
		t.Fatal(err)
	}
	checkTransportResponse(t, reply, 2, 204, "")
	w := stats.take()
	if w.ok != 1 || w.h1 != 0 || w.h2 != 2 || w.reused != 1 || w.total <= 0 {
		t.Fatalf("shared TLS: %+v", w)
	}
}
