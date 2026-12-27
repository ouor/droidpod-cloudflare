package main

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func takeTestApp(t *testing.T, phone func(bridgeRequest) any) *App {
	t.Helper()
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if strings.HasPrefix(req.Action, "take_") && req.CallerID != "" {
			t.Error("owner RPC carries agent metadata")
		}
		if phone != nil {
			if resp := phone(req); resp != nil {
				return resp
			}
		}
		switch req.Action {
		case "take_begin", "take_end", "browser_status", "browser_revoke":
			return map[string]bool{"ok": true}
		case "take_frame":
			return map[string]any{"base64": "ownerPixels", "screenshot_id": "current", "image_width": 360, "image_height": 720}
		case "take_input":
			return map[string]string{"outcome": "sent"}
		}
		t.Errorf("unexpected bridge action %s", req.Action)
		return nil
	})
	t.Cleanup(app.take.interrupt)
	app.publicBase = "https://phone.example.com"
	for _, name := range []string{"owner", "second"} {
		app.state.OwnerSessions[name] = OwnerSessionRecord{ExpiresAt: app.now().Add(time.Hour).UnixMilli()}
	}
	app.state.Clients["agent"] = OAuthClient{ClientID: "agent", ClientName: "Pickle"}
	app.state.Tokens[tokenHash("example")] = TokenRecord{ClientID: "agent"}
	return app
}

func takeDo(t *testing.T, a *App, op string, m takeMessage, want string) any {
	t.Helper()
	data, code := a.takeOperation(context.Background(), op, "owner", m)
	if code != want {
		t.Fatalf("%s: got %q want %q", op, code, want)
	}
	return data
}

func takeClaim(t *testing.T, a *App, request string) takeMessage {
	t.Helper()
	m := takeDo(t, a, "claim", takeMessage{Request: request}, "").(map[string]string)
	if m["session"] == "" {
		t.Fatal("missing session")
	}
	return takeMessage{Session: m["session"]}
}

func takeLink(t *testing.T, a *App) string {
	t.Helper()
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "agent", ClientName: "Pickle"})
	text, failed := callTool(t, a, ctx, "request_control", phoneTarget())
	if failed {
		t.Fatal(text)
	}
	url := decode(t, text)["url"].(string)
	key, ok := strings.CutPrefix(url, a.publicBase+"/take#")
	if !ok || key == "" || a.take.blocked() {
		t.Fatal("invalid invitation or premature block")
	}
	return key
}

func TestTakeInvitationAndControl(t *testing.T) {
	var inputs atomic.Int32
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_input" {
			inputs.Add(1)
			return map[string]string{"outcome": "unknown", "error_code": "gesture_timeout"}
		}
		return nil
	})
	key := takeLink(t, a)
	for _, method := range []string{"GET", "POST"} {
		r := httptest.NewRequest(method, a.publicBase+"/take/api/claim", strings.NewReader(`{"request":"`+key+`"}`))
		r.Header.Set("Origin", a.publicBase)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Authorization", "Bearer example")
		w := httptest.NewRecorder()
		a.ServeHTTP(w, r)
		if w.Code < 400 || a.take.blocked() || w.Header().Get("Access-Control-Allow-Origin") != "" {
			t.Fatal("claim without owner")
		}
	}
	takeDo(t, a, "claim", takeMessage{Request: "expired"}, "request_expired")
	view := takeClaim(t, a, key)
	takeDo(t, a, "claim", takeMessage{}, "busy")
	if _, code := a.takeOperation(context.Background(), "frame", "second", view); code != "disconnected" {
		t.Fatal("second owner could view")
	}
	if takeDo(t, a, "frame", view, "").(*takeFrame).Image != "ownerPixels" {
		t.Fatal("no frame")
	}
	view.ScreenshotID = "current"
	if next := takeDo(t, a, "frame", view, "").(*takeFrame); !next.Unchanged || next.Image != "" {
		t.Fatal("repeated identical pixels")
	}
	view.Action = "tap"
	view.Seq = 1
	takeDo(t, a, "input", view, "unknown")
	takeDo(t, a, "input", view, "stale_input")
	if inputs.Load() != 1 {
		t.Fatal("duplicate input")
	}
	takeDo(t, a, "disconnect", view, "")
	takeDo(t, a, "frame", view, "disconnected")
	next := takeClaim(t, a, key)
	takeDo(t, a, "release", view, "disconnected")
	if next.Session == view.Session || !a.controlStatus().TakeBlocked {
		t.Fatal("failed to freeze")
	}
	takeDo(t, a, "release", next, "")
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
	if s := a.lease.snapshot("agent"); s == nil || !*s.Mine || a.take.blocked() {
		t.Fatal("lease not returned")
	}
}

func TestTakeBlocksEveryClientAndNotification(t *testing.T) {
	a := takeTestApp(t, nil)
	epoch := a.take.epoch.Load()
	view := takeClaim(t, a, "")
	for _, id := range []string{"agent", "other"} {
		ctx := withCaller(context.Background(), rpcCaller{ClientID: id})
		for name := range toolActions {
			text, bad := callTool(t, a, ctx, name, nil)
			if name == "status" {
				if bad || decode(t, text)["owner_control"] != true {
					t.Errorf("unsafe status %s", text)
				}
			} else if !bad || !strings.Contains(text, "owner_control") {
				t.Fatalf("%s not blocked: %s", name, text)
			}
		}
	}
	for _, p := range []string{"/health", "/files", "/files/abc"} {
		method := "GET"
		if p == "/files" {
			method = "POST"
		}
		r := httptest.NewRequest(method, a.publicBase+p, nil)
		r.Header.Set("Authorization", "Bearer example")
		w := httptest.NewRecorder()
		a.ServeHTTP(w, r)
		if !strings.Contains(w.Body.String(), "owner_control") {
			t.Errorf("unexpected %s: %s", p, w.Body)
		}
	}
	ctl := newControlServer(t, a)
	status, _ := control(t, ctl, "secret", "POST", "/control/webhook", `{"event":"notification","url":"https://example.com","notification":{"text":"hidden","package":"test"}}`)
	if status != 409 {
		t.Fatal("webhook not blocked", status)
	}
	takeDo(t, a, "release", view, "")
	if a.take.enter(epoch) {
		t.Fatal("old request admitted after return")
	}
	job := webhookJob{epoch: epoch, event: eventNotification}
	if result := a.webhooks.deliver(context.Background(), job); result.Error != "owner_control" {
		t.Fatal("stale webhook")
	}
	if !a.take.enter(a.take.epoch.Load()) {
		t.Fatal("new agent request refused")
	}
	a.take.leave()
}

func TestTakeSurvivesInterruption(t *testing.T) {
	a := takeTestApp(t, nil)
	now := time.Now()
	a.now = func() time.Time { return now }
	key := takeLink(t, a)
	now = now.Add(takeRequestTTL)
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
	view := takeClaim(t, a, "")
	now = now.Add(takeHeartbeat)
	takeDo(t, a, "input", view, "disconnected")
	for _, interrupt := range []func(){
		func() { a.setPaused(true); a.setPaused(false) },
	} {
		view = takeClaim(t, a, "")
		interrupt()
		if _, code := a.takeOperation(context.Background(), "release", "owner", view); code == "" || !a.take.blocked() {
			t.Fatal("interruption returned access")
		}
	}
	restarted := newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
	if !restarted.take.blocked() {
		t.Fatal("restart returned access")
	}
	ctl := newControlServer(t, restarted)
	if status, _ := control(t, ctl, "secret", "POST", "/control/take-end", "{}"); status != 200 || restarted.take.blocked() {
		t.Fatal("local recovery failed", status)
	}
}

func TestTakeDrainsAndCancelsBeforeFirstFrame(t *testing.T) {
	started, done := make(chan struct{}), make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			close(started)
			<-done
			return map[string]string{"text": "old_result"}
		}
		return nil
	})
	defer close(done)
	w := httptest.NewRecorder()
	r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(`[{"id":1,"method":"tools/call","params":{"name":"run","arguments":{"code":"phone.read()","target":"phone"}}},{"id":2,"method":"tools/call","params":{"name":"run","arguments":{"code":"phone.click({x:1,y:2})","target":"phone"}}}]`))
	r.Header.Set("Authorization", "Bearer example")
	sent := make(chan struct{})
	go func() { a.ServeHTTP(w, r); close(sent) }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("agent never started")
	}
	takeClaim(t, a, "")
	select {
	case <-sent:
	case <-time.After(2 * time.Second):
		t.Fatal("agent response not drained")
	}
	if strings.Contains(w.Body.String(), "old_result") || !strings.Contains(w.Body.String(), "owner_control") {
		t.Fatal("late response", w.Body)
	}
}

func TestTakeRevokeDuringFrame(t *testing.T) {
	started, done := make(chan struct{}), make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_frame" {
			close(started)
			<-done
		}
		return nil
	})
	defer close(done)
	view := takeClaim(t, a, "")
	result := make(chan string, 1)
	go func() { _, code := a.takeOperation(context.Background(), "frame", "owner", view); result <- code }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("capture never started")
	}
	a.revokeAll()
	select {
	case code := <-result:
		if code != "unauthorized" {
			t.Fatal("frame released", code)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("revoke waited for the phone")
	}
}

func TestTakeStorageFailureStaysClosed(t *testing.T) {
	a := takeTestApp(t, nil)
	a.stateReadOnly = true
	takeDo(t, a, "claim", takeMessage{}, "save_failed")
	if a.take.blocked() {
		t.Fatal("failed initial save claimed control")
	}
	a.stateReadOnly = false
	view := takeClaim(t, a, "")
	a.stateReadOnly = true
	takeDo(t, a, "release", view, "save_failed")
	if !a.take.blocked() {
		t.Fatal("failed release let agent in")
	}
}

func TestTakeStopsScriptBeforeOwnerInput(t *testing.T) {
	started := make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			close(started)
			return map[string]any{"screen_on": true}
		}
		return nil
	})
	w := httptest.NewRecorder()
	r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(marshalResult(scriptCall(1, `phone.read(); phone.sleep(5000); phone.click("submit");`))))
	r.Header.Set("Authorization", "Bearer example")
	sent := make(chan struct{})
	go func() { a.ServeHTTP(w, r); close(sent) }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("script never started")
	}
	before := time.Now()
	view := takeClaim(t, a, "")
	<-sent
	if time.Since(before) >= 4*time.Second || !strings.Contains(w.Body.String(), "owner_control") {
		t.Fatal("script not interrupted", w.Body)
	}
	takeDo(t, a, "release", view, "")
}

func TestTakeWaitingStatusIsCallerSpecific(t *testing.T) {
	a := takeTestApp(t, func(q bridgeRequest) any {
		if q.Action == "status" {
			return map[string]bool{"screen_on": true}
		}
		return nil
	})
	key := takeLink(t, a)
	check := func(client string, want bool) {
		t.Helper()
		text, failed := callTool(t, a, withCaller(context.Background(), rpcCaller{ClientID: client}), "status", nil)
		if failed || (decode(t, text)["take_control"] == "pending") != want {
			t.Fatal("unexpected invitation status", text)
		}
	}
	check("agent", true)
	check("other", false)
	takeDo(t, a, "release", takeClaim(t, a, key), "")
	check("agent", false)
}

func TestTakeLocalReturnRestoresRequestingClient(t *testing.T) {
	a := takeTestApp(t, nil)
	takeClaim(t, a, takeLink(t, a))
	if status, _ := control(t, newControlServer(t, a), "secret", "POST", "/control/take-end", "{}"); status != 200 {
		t.Fatalf("local release: %d", status)
	}
	if s := a.lease.snapshot("agent"); s == nil || !*s.Mine || a.take.blocked() {
		t.Fatal("local return lost the original lease")
	}
}

func TestTakePauseEpochInterruptsWithoutAVisiblePause(t *testing.T) {
	a := takeTestApp(t, nil)
	key := takeLink(t, a)
	view := takeClaim(t, a, key)
	a.passkeyFlows = map[string]passkeyFlow{"pending": {}}
	epoch := a.pauseEpoch.Load() + 1
	a.syncPause(false, &epoch)
	if !a.take.blocked() || len(a.passkeyFlows) != 0 || a.take.request != "" || a.take.client.ClientID != "" {
		t.Fatal("pause between polls must freeze the viewer and clear pending authentication and return address")
	}
	takeDo(t, a, "frame", view, "disconnected")
	next := takeClaim(t, a, "")
	a.syncPause(false, &epoch)
	takeDo(t, a, "frame", next, "")
}

func TestTakeDoesNotWaitForUploadBody(t *testing.T) {
	a := takeTestApp(t, nil)
	body, sender := io.Pipe()
	defer sender.Close()
	defer body.Close()
	r := httptest.NewRequest("POST", a.publicBase+"/files", body)
	r.Header.Set("Authorization", "Bearer example")
	r.Header.Set("Content-Type", "text/plain")
	w := httptest.NewRecorder()
	done := make(chan struct{})
	go func() { defer close(done); a.ServeHTTP(w, r) }()
	// The read has begun, but the client has not finished sending its body.
	if _, err := sender.Write([]byte("pending")); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	result, code := a.takeOperation(ctx, "claim", "owner", takeMessage{})
	if code != "" {
		t.Fatalf("upload delayed claim: %s", code)
	}
	takeDo(t, a, "release", takeMessage{Session: result.(map[string]string)["session"]}, "")
	sender.Close()
	<-done
	if w.Code != 409 || !strings.Contains(w.Body.String(), "owner_control") {
		t.Fatalf("old upload crossed handoff: %d", w.Code)
	}
}

type stalledTakeResponse struct {
	*httptest.ResponseRecorder
	started  chan struct{}
	deadline chan time.Time
}

func (w *stalledTakeResponse) SetWriteDeadline(d time.Time) error {
	w.deadline <- d
	return nil
}

func (w *stalledTakeResponse) Write(p []byte) (int, error) {
	close(w.started)
	select {
	case d := <-w.deadline:
		if !d.IsZero() && time.Until(d) <= 2*time.Second {
			return 0, context.DeadlineExceeded
		}
	case <-time.After(4 * time.Second):
	}
	return w.ResponseRecorder.Write(p)
}

func TestTakeStopsStalledAgentResponses(t *testing.T) {
	for _, path := range []string{"/files/file_uploaded01", "/mcp", "/health"} {
		t.Run(path, func(t *testing.T) {
			a := takeTestApp(t, nil)
			bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/rpc/file-download" {
					payload, _ := encodeFileFrame([]byte(`{"filename":"test.txt","mime_type":"text/plain"}`), []byte("hello"))
					_, _ = w.Write(payload)
					return
				}
				_, _ = io.WriteString(w, `{"ok":true,"result":{"ok":true}}`)
			})
			defer bridge.Close()
			a.localRPCURL = bridge.URL + "/rpc"
			r := httptest.NewRequest("GET", a.publicBase+path, nil)
			if path == "/mcp" {
				r = httptest.NewRequest("POST", a.publicBase+path, strings.NewReader(`{"id":1,"method":"tools/list"}`))
			}
			r.Header.Set("Authorization", "Bearer example")
			w := &stalledTakeResponse{httptest.NewRecorder(), make(chan struct{}), make(chan time.Time, 1)}
			done := make(chan struct{})
			go func() { defer close(done); a.ServeHTTP(w, r) }()
			select {
			case <-w.started:
			case <-time.After(2 * time.Second):
				t.Fatal("write never started")
			}
			ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
			defer cancel()
			_, code := a.takeOperation(ctx, "claim", "owner", takeMessage{})
			<-done
			if code != "" || w.Code != 200 || w.Body.Len() != 0 {
				t.Fatalf("write not interrupted: %s, status %d, bytes %d", code, w.Code, w.Body.Len())
			}
		})
	}
}

func TestTakeIdleAfterDisconnect(t *testing.T) {
	calls := make(chan string, 1)
	var claims atomic.Int32
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_begin" && claims.Add(1) == 2 {
			return map[string]string{"error_code": "busy"}
		}
		if req.Action == "take_idle_end" {
			if req.Params["valid_until_ms"].(float64) <= float64(time.Now().UnixMilli()) {
				t.Error("expired Home request")
			}
			calls <- req.Params["session"].(string)
			return map[string]bool{"ok": true}
		}
		return nil
	})
	view := takeClaim(t, a, "")
	first := a.take.idle
	takeDo(t, a, "heartbeat", view, "")
	takeDo(t, a, "frame", view, "")
	takeDo(t, a, "input", takeMessage{Session: view.Session, Seq: 1, Action: "home"}, "stale_screenshot")
	if first == nil || takeIdleLimit != 5*time.Minute || a.take.idle != first {
		t.Fatal("only successful input should renew the five-minute timer")
	}
	takeDo(t, a, "input", takeMessage{Session: view.Session, Seq: 2, Action: "tap", ScreenshotID: "current"}, "")
	takeDo(t, a, "disconnect", view, "")
	takeDo(t, a, "claim", takeMessage{}, "busy")
	view.idle = first
	takeDo(t, a, "release", view, "disconnected")
	if len(calls) != 0 || a.take.idle == nil {
		t.Fatal("stale timer fired or failed reconnect cancelled return")
	}
	a.take.idle.timer.Reset(time.Millisecond)
	select {
	case session := <-calls:
		if session != view.Session {
			t.Fatal("wrong viewer")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no idle return")
	}
	a.take.op.Lock()
	defer a.take.op.Unlock()
	if a.take.blocked() || a.take.idle != nil {
		t.Fatal("control not returned")
	}
}

func TestTakeIdleCannotReopenAccess(t *testing.T) {
	for _, cause := range []string{"reconnect", "pause", "revoked", "pause_during_return", "expired", "home_failed", "response_lost", "save_failed"} {
		t.Run(cause, func(t *testing.T) {
			var a *App
			a = takeTestApp(t, func(req bridgeRequest) any {
				if req.Action != "take_idle_end" {
					return nil
				}
				switch cause {
				case "home_failed":
					return map[string]string{"error_code": "device_locked"}
				case "response_lost":
					return map[string]any{}
				case "pause_during_return":
					a.setPaused(true)
					a.setPaused(false)
				case "expired":
					a.endOwnerSessions("owner")
				case "save_failed":
					a.mu.Lock()
					a.stateReadOnly = true
					a.mu.Unlock()
				default:
					t.Error("cancelled timer reached Android")
				}
				return map[string]bool{"ok": true}
			})
			view := takeClaim(t, a, "")
			old := a.take.idle
			switch cause {
			case "reconnect":
				takeDo(t, a, "disconnect", view, "")
				takeClaim(t, a, "")
			case "pause":
				a.setPaused(true)
				a.setPaused(false)
			case "revoked":
				a.revokeAll()
			}
			view.idle = old
			// Revoke All explicitly ends both kinds of turn in 1.0. The old
			// timer must neither reach Android nor grant the revoked client a lease.
			if _, code := a.takeOperation(t.Context(), "release", "owner", view); code == "" || a.take.blocked() != (cause != "revoked") || a.take.idle == old || a.lease.snapshot("agent") != nil {
				t.Fatal("unconfirmed return or stale timer")
			}
		})
	}
}
