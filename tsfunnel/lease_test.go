package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func newLeasedBridgeApp(t *testing.T, handle func(req bridgeRequest) any) (*App, *fakeClock) {
	t.Helper()
	app := newBridgeApp(t, handle)
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	return app, clock
}

func TestScreenLeaseControlBlocksOtherClientAndExpires(t *testing.T) {
	var calls atomic.Int32
	app, clock := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		calls.Add(1)
		if req.Action == "status" {
			return map[string]any{"screen_on": true}
		}
		if req.Action == "get_notifications" {
			return map[string]any{"count": 0, "notifications": []any{}}
		}
		return map[string]any{"outcome": "sent"}
	})

	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Bot B"})

	// Bot A acquires the 30s control lease.
	_, isErr := callTool(t, app, ctxA, "run", phoneRun(`phone.click("OK")`))
	if isErr {
		t.Fatal("Bot A phone_click unexpectedly failed")
	}

	// 5 seconds later, Bot B's screen tools (both control and read) are rejected
	// before reaching the Android bridge.
	clock.t = clock.t.Add(5 * time.Second)
	beforeCalls := calls.Load()

	text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("Cancel")`))
	if !isErr {
		t.Fatalf("Bot B phone_click should be rejected as busy: %s", text)
	}
	m := decode(t, text)
	if m["outcome"] != "not_sent" || m["error_code"] != "busy" {
		t.Fatalf("unexpected busy payload for click: %s", text)
	}
	if m["busy_by"] != "Bot A" {
		t.Errorf("busy_by = %v, want Bot A", m["busy_by"])
	}
	if m["retry_after_ms"] != float64(25000) {
		t.Errorf("retry_after_ms = %v, want 25000", m["retry_after_ms"])
	}
	if m["hint"] == nil || m["hint"] == "" {
		t.Errorf("busy result missing hint: %s", text)
	}

	if body, failed := callTool(t, app, ctxB, "run", phoneRun(`phone.notificationAction({action_key:"k"})`)); !failed || decode(t, body)["error_code"] != "busy" {
		t.Fatalf("notification button must respect Bot A's screen lease: %s", body)
	}

	readCalls := []struct {
		tool string
		args map[string]any
	}{
		{"run", phoneRun("phone.read()")},
		{"screenshot", phoneTarget()},
		{"run", phoneRun(`phone.wait("Done")`)},
	}
	for _, rc := range readCalls {
		rText, rErr := callTool(t, app, ctxB, rc.tool, rc.args)
		if !rErr {
			t.Fatalf("Bot B %s should be rejected while Bot A holds lease: %s", rc.tool, rText)
		}
		rm := decode(t, rText)
		if rm["error_code"] != "busy" || rm["busy_by"] != "Bot A" {
			t.Errorf("Bot B %s unexpected payload: %s", rc.tool, rText)
		}
		if _, hasOutcome := rm["outcome"]; hasOutcome && rc.tool == "screenshot" {
			t.Errorf("non-mutating tool %s should not carry outcome: %s", rc.tool, rText)
		}
	}
	if calls.Load() != beforeCalls {
		t.Fatalf("rejected calls reached bridge: got %d, want %d", calls.Load()-beforeCalls, 0)
	}

	// Non-screen tools still succeed for Bot B while Bot A holds the screen.
	nonScreenCalls := []struct {
		tool string
		args map[string]any
	}{
		{"help", nil}, {"files", map[string]any{"action": "copy", "source": "file_example", "destination": "gallery"}},
	}
	for _, nc := range nonScreenCalls {
		if nText, nErr := callTool(t, app, ctxB, nc.tool, nc.args); nErr {
			t.Fatalf("non-screen tool %s failed for Bot B: %s", nc.tool, nText)
		}
	}

	// status reports screen_lease with mine=false for Bot B and mine=true for Bot A.
	stBText, stBErr := callTool(t, app, ctxB, "status", nil)
	if stBErr {
		t.Fatalf("status failed for Bot B: %s", stBText)
	}
	stB := decode(t, stBText)
	leaseB, ok := stB["screen_lease"].(map[string]any)
	if !ok {
		t.Fatalf("status missing screen_lease: %s", stBText)
	}
	if leaseB["owner"] != "Bot A" || leaseB["mine"] != false || leaseB["in_flight"] != false || leaseB["expires_in_ms"] != float64(25000) {
		t.Errorf("unexpected screen_lease for Bot B: %v", leaseB)
	}

	stAText, _ := callTool(t, app, ctxA, "status", nil)
	leaseA := decode(t, stAText)["screen_lease"].(map[string]any)
	if leaseA["mine"] != true {
		t.Errorf("screen_lease.mine for Bot A = %v, want true", leaseA["mine"])
	}

	// Sliding TTL: Bot A acts again at t=25s, extending the lease to t=55s.
	clock.t = clock.t.Add(20 * time.Second)
	if _, isErr := callTool(t, app, ctxA, "run", phoneRun(`phone.type("hi")`)); isErr {
		t.Fatal("Bot A phone_type failed while holding lease")
	}

	// At t=35s (past the original 30s expiry), Bot B is still blocked with 20s left.
	clock.t = clock.t.Add(10 * time.Second)
	text, isErr = callTool(t, app, ctxB, "run", phoneRun(`phone.click("Go")`))
	if !isErr {
		t.Fatalf("Bot B should still be blocked after sliding renewal: %s", text)
	}
	if got := decode(t, text)["retry_after_ms"]; got != float64(20000) {
		t.Errorf("retry_after_ms = %v, want 20000", got)
	}

	// At t=55s (30s after Bot A's last call), the lease expires and Bot B takes over.
	clock.t = clock.t.Add(20 * time.Second)
	stFreeText, _ := callTool(t, app, ctxB, "status", nil)
	if _, hasLease := decode(t, stFreeText)["screen_lease"]; hasLease {
		t.Errorf("expired lease should not appear in status: %s", stFreeText)
	}
	if text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("Go")`)); isErr {
		t.Fatalf("Bot B should acquire lease after expiry: %s", text)
	}
	stAfterText, _ := callTool(t, app, ctxA, "status", nil)
	leaseAfter := decode(t, stAfterText)["screen_lease"].(map[string]any)
	if leaseAfter["owner"] != "Bot B" || leaseAfter["mine"] != false {
		t.Errorf("Bot B should now own screen_lease: %v", leaseAfter)
	}
}

func TestScreenLeaseReadShortHoldAndPromotion(t *testing.T) {
	app, clock := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": "sent"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Reader"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Driver"})

	// A read-only start holds the screen for 10s so node_ids stay intact for a follow-up.
	if text, isErr := callTool(t, app, ctxA, "screenshot", phoneTarget()); isErr {
		t.Fatalf("Bot A get_tree failed: %s", text)
	}
	clock.t = clock.t.Add(3 * time.Second)
	text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("Send")`))
	if !isErr {
		t.Fatalf("Bot B should be blocked during 10s read hold: %s", text)
	}
	if got := decode(t, text)["retry_after_ms"]; got != float64(7000) {
		t.Errorf("retry_after_ms = %v, want 7000", got)
	}

	// After 10s total, the read hold expires and Bot B can take over.
	clock.t = clock.t.Add(7 * time.Second)
	if text, isErr := callTool(t, app, ctxB, "screenshot", phoneTarget()); isErr {
		t.Fatalf("Bot B get_tree should succeed after 10s read hold: %s", text)
	}
	// Bot B promotes its read hold to a 30s control lease, then reads the screen again.
	// The read must NOT shrink the 30s control lease back down to 10s.
	clock.t = clock.t.Add(2 * time.Second)
	if text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("Send")`)); isErr {
		t.Fatalf("Bot B click failed: %s", text)
	}
	clock.t = clock.t.Add(2 * time.Second)
	if text, isErr := callTool(t, app, ctxB, "screenshot", phoneTarget()); isErr {
		t.Fatalf("Bot B follow-up get_tree failed: %s", text)
	}

	clock.t = clock.t.Add(15 * time.Second)
	text, isErr = callTool(t, app, ctxA, "screenshot", phoneTarget())
	if !isErr {
		t.Fatalf("Bot A should still be blocked (control lease should remain 30s): %s", text)
	}
	if got := decode(t, text)["retry_after_ms"]; got != float64(15000) {
		t.Errorf("retry_after_ms = %v, want 15000", got)
	}
}

func TestScreenLeaseInFlightDoesNotExpire(t *testing.T) {
	started := make(chan struct{})
	finish := make(chan struct{})
	app, clock := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "status" {
			return map[string]any{"screen_on": true}
		}
		if req.Action == "scroll" {
			close(started)
			<-finish
		}
		return map[string]any{"outcome": "sent"}
	})
	var clockMu sync.Mutex
	app.now = func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return clock.t
	}
	advance := func(d time.Duration) {
		clockMu.Lock()
		clock.t = clock.t.Add(d)
		clockMu.Unlock()
	}

	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Bot B"})

	done := make(chan bool, 1)
	go func() {
		_, isErr := callTool(t, app, ctxA, "run", phoneRun(`phone.scroll("down")`))
		done <- isErr
	}()
	<-started

	// Even if 45s pass while the tool is still in flight, the lease stays active.
	advance(45 * time.Second)
	text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("Next")`))
	if !isErr {
		t.Fatalf("Bot B should be rejected while Bot A is in flight: %s", text)
	}
	m := decode(t, text)
	if m["error_code"] != "busy" || m["in_flight"] != true || m["busy_by"] != "Bot A" {
		t.Errorf("unexpected in-flight busy payload: %s", text)
	}

	stText, _ := callTool(t, app, ctxB, "status", nil)
	lease := decode(t, stText)["screen_lease"].(map[string]any)
	if lease["in_flight"] != true || lease["active_tool"] != "run" {
		t.Errorf("unexpected in-flight screen_lease: %v", lease)
	}
	if _, hasExp := lease["expires_in_ms"]; hasExp {
		t.Errorf("in-flight screen_lease should not report expires_in_ms: %v", lease)
	}

	close(finish)
	if <-done {
		t.Fatal("Bot A phone_scroll failed")
	}

	// Idle TTL starts when the call finishes: 29s later still held, 30s later free.
	advance(29 * time.Second)
	if _, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("Next")`)); !isErr {
		t.Fatal("Bot B should still be blocked 29s after Bot A finished")
	}
	advance(1 * time.Second)
	if text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("Next")`)); isErr {
		t.Fatalf("Bot B should succeed 30s after Bot A finished: %s", text)
	}
}

func TestRevokeAllClearsScreenLease(t *testing.T) {
	app, _ := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": "sent"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	if _, isErr := callTool(t, app, ctxA, "run", phoneRun(`phone.openApp("Chrome")`)); isErr {
		t.Fatal("Bot A open_app failed")
	}
	if app.lease.snapshot("") == nil {
		t.Fatal("expected active lease before revokeAll")
	}
	if _, _, err := app.revokeAll(); err != nil {
		t.Fatalf("revokeAll failed: %v", err)
	}
	if snap := app.lease.snapshot(""); snap != nil {
		t.Fatalf("lease survived revokeAll: %+v", snap)
	}
}

func TestHTTPMultiBotScreenLeaseEndToEnd(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		var req bridgeRequest
		_ = json.NewDecoder(r.Body).Decode(&req)
		if req.Action == "get_notifications" {
			_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": map[string]any{"count": 0, "notifications": []any{}}})
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": map[string]any{"outcome": "sent"}})
	})
	t.Cleanup(bridge.Close)

	app := newApp(t.TempDir(), bridge.URL, "secret")
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)

	pairNamedBot := func(name string) string {
		t.Helper()
		regBody, _ := json.Marshal(map[string]any{
			"client_name":                name,
			"redirect_uris":              []string{testRedirect},
			"token_endpoint_auth_method": "none",
		})
		regResp, err := http.Post(srv.URL+"/oauth/register", "application/json", bytes.NewReader(regBody))
		if err != nil {
			t.Fatal(err)
		}
		defer regResp.Body.Close()
		var reg struct {
			ClientID string `json:"client_id"`
		}
		_ = json.NewDecoder(regResp.Body).Decode(&reg)
		code := approve(t, srv, reg.ClientID)
		status, tok := exchange(t, srv, url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {reg.ClientID},
			"code_verifier": {testVerifier},
		})
		if status != http.StatusOK {
			t.Fatalf("token exchange for %s failed: %d %v", name, status, tok)
		}
		return tok["access_token"].(string)
	}

	tokAlpha := pairNamedBot("Alpha Bot")
	tokBeta := pairNamedBot("Beta Bot")

	postTool := func(token, name string, args map[string]any) (map[string]any, bool) {
		t.Helper()
		if args == nil {
			args = map[string]any{}
		}
		payload, _ := json.Marshal(map[string]any{
			"jsonrpc": "2.0",
			"id":      1,
			"method":  "tools/call",
			"params":  map[string]any{"name": name, "arguments": args},
		})
		req, _ := http.NewRequest(http.MethodPost, srv.URL+"/mcp", bytes.NewReader(payload))
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Content-Type", "application/json")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("HTTP %d for %s", resp.StatusCode, name)
		}
		var rpc struct {
			Result struct {
				IsError bool `json:"isError"`
				Content []struct {
					Text string `json:"text"`
				} `json:"content"`
			} `json:"result"`
		}
		if err := json.NewDecoder(resp.Body).Decode(&rpc); err != nil {
			t.Fatal(err)
		}
		return decode(t, rpc.Result.Content[0].Text), rpc.Result.IsError
	}

	if _, isErr := postTool(tokAlpha, "run", phoneRun(`phone.openApp("Messages")`)); isErr {
		t.Fatal("Alpha Bot open_app failed")
	}

	// Beta Bot cannot inspect or touch the screen while Alpha holds the lease.
	m, isErr := postTool(tokBeta, "screenshot", phoneTarget())
	if !isErr || m["error_code"] != "busy" || m["busy_by"] != "Alpha Bot" {
		t.Fatalf("Beta Bot get_tree = (%v, isErr=%v), want busy by Alpha Bot", m, isErr)
	}

	// Beta Bot can still read notifications.
	if m, isErr := postTool(tokBeta, "run", phoneRun("return phone.notifications()")); isErr {
		t.Fatalf("Beta Bot notifications failed: %v", m)
	}

	// After 30s idle, Beta Bot takes over cleanly.
	clock.t = clock.t.Add(30 * time.Second)
	if m, isErr := postTool(tokBeta, "run", phoneRun(`phone.openApp("Calendar")`)); isErr {
		t.Fatalf("Beta Bot open_app should succeed after expiry: %v", m)
	}
}

func TestScreenLeaseConcurrentRace(t *testing.T) {
	lease := newScreenLease(time.Now)
	callers := []rpcCaller{
		{ClientID: "c1", ClientName: strings.Repeat("A", 80)},
		{ClientID: "c2", ClientName: "Bot 2"},
		{ClientID: "c3", ClientName: "Bot 3"},
	}

	var activeOwner atomic.Value
	activeOwner.Store("")

	var wg sync.WaitGroup
	for i := 0; i < 12; i++ {
		caller := callers[i%len(callers)]
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 100; j++ {
				use := screenControl
				if j%2 == 0 {
					use = screenRead
				}
				rel, _, conflict := lease.acquire(caller, "phone_click", use)
				if conflict == nil {
					prev := activeOwner.Swap(caller.ClientID).(string)
					if prev != "" && prev != caller.ClientID {
						t.Errorf("concurrent owners overlapped: %s and %s", prev, caller.ClientID)
					}
					_ = lease.snapshot(caller.ClientID)
					activeOwner.CompareAndSwap(caller.ClientID, "")
					rel()
				}
			}
		}()
	}
	wg.Wait()
	lease.clear()
	if snap := lease.snapshot(""); snap != nil {
		t.Fatalf("expected cleared lease, got %+v", snap)
	}
}

func TestScreenLeaseForwardsCallerMetaToBridge(t *testing.T) {
	var seen []bridgeRequest
	app, _ := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		return map[string]any{"outcome": "sent"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Muse"})
	callTool(t, app, ctxA, "screenshot", phoneTarget())
	callTool(t, app, ctxA, "run", phoneRun(`phone.click("OK")`))
	callTool(t, app, ctxA, "screenshot", phoneTarget())
	callTool(t, app, ctxA, "status", nil)

	if len(seen) != 5 || seen[4].Action != "browser_status" || seen[4].LeaseTTLMs != 0 {
		t.Fatalf("expected 5 calls including browser status, got %v", seen)
	}
	// The phone keys a client's operation_ids by this id, so it has to come
	// from the token and never from the tool's arguments.
	for i, req := range seen {
		if req.CallerID != "client_a" {
			t.Errorf("call %d went out as caller %q, want client_a", i, req.CallerID)
		}
	}
	if seen[0].CallerName != "Muse" || seen[0].LeaseTTLMs != 10000 {
		t.Errorf("read call meta = (%q, %d), want (Muse, 10000)", seen[0].CallerName, seen[0].LeaseTTLMs)
	}
	if seen[1].CallerName != "Muse" || seen[1].LeaseTTLMs != 30000 {
		t.Errorf("control call meta = (%q, %d), want (Muse, 30000)", seen[1].CallerName, seen[1].LeaseTTLMs)
	}
	if seen[2].CallerName != "Muse" || seen[2].LeaseTTLMs != 30000 {
		t.Errorf("post-control read meta = (%q, %d), want (Muse, 30000)", seen[2].CallerName, seen[2].LeaseTTLMs)
	}
	if seen[3].CallerName != "Muse" || seen[3].LeaseTTLMs != 0 {
		t.Errorf("non-screen call meta = (%q, %d), want (Muse, 0)", seen[3].CallerName, seen[3].LeaseTTLMs)
	}
}

func TestReleaseHandsTheScreenOverAtOnce(t *testing.T) {
	var seen []bridgeRequest
	app, _ := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		seen = append(seen, req)
		return map[string]any{"outcome": "sent", "released": req.Action == "release"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Bot B"})
	// A client taking a screenshot holds the screen too, so it can give it up.
	ctxR := withCaller(context.Background(), rpcCaller{ClientID: "client_r", ClientName: "Reader"})

	release := func(ctx context.Context) map[string]any {
		t.Helper()
		text, isErr := callTool(t, app, ctx, "release", phoneTarget())
		if isErr {
			t.Fatalf("release failed: %s", text)
		}
		return decode(t, text)
	}
	refused := func(ctx context.Context) {
		t.Helper()
		if text, isErr := callTool(t, app, ctx, "screenshot", phoneTarget()); !isErr || decode(t, text)["error_code"] != "busy" {
			t.Fatalf("the screen should be taken: %s", text)
		}
	}

	callTool(t, app, ctxA, "run", phoneRun(`phone.click("OK")`))

	// Nobody else can give up A's screen, and the phone does not hear of it.
	before := len(seen)
	if m := release(ctxB); m["released"] != false || m["reason"] != "not_held" {
		t.Fatalf("release by a client that holds nothing = %v", m)
	}
	if len(seen) != before {
		t.Fatalf("a release that gave nothing up reached the phone: %+v", seen[before:])
	}
	refused(ctxB)

	if m := release(ctxA); m["released"] != true {
		t.Fatalf("release = %v", m)
	}
	if last := seen[len(seen)-1]; last.Action != "release" || last.CallerID != "client_a" || last.LeaseTTLMs != 0 {
		t.Errorf("the phone was told %+v", last)
	}
	if text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("OK")`)); isErr {
		t.Fatalf("Bot B after the release: %s", text)
	}
	// A second release by A must not take the screen from B.
	if m := release(ctxA); m["released"] != false || m["reason"] != "not_held" {
		t.Fatalf("second release = %v", m)
	}
	refused(ctxA)

	release(ctxB)
	callTool(t, app, ctxR, "screenshot", phoneTarget())
	refused(ctxA)
	if m := release(ctxR); m["released"] != true {
		t.Fatalf("release by a read-only client = %v", m)
	}
}

// A release waits for the phone, and the screen is nobody else's until then.
func TestReleaseKeepsOthersOutUntilThePhoneKnows(t *testing.T) {
	entered, proceed := make(chan struct{}), make(chan struct{})
	app, _ := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "release" {
			close(entered)
			<-proceed
		}
		return map[string]any{"outcome": "sent", "released": req.Action == "release"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Bot B"})
	callTool(t, app, ctxA, "run", phoneRun(`phone.click("OK")`))

	done := make(chan string)
	go func() {
		resp := app.handleRPC(ctxA, map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/call",
			"params": map[string]any{"name": "release", "arguments": phoneTarget()}})
		done <- resp["result"].(map[string]any)["content"].([]map[string]any)[0]["text"].(string)
	}()
	<-entered
	if text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("OK")`)); !isErr {
		t.Errorf("Bot B got in before the release was done: %s", text)
	}
	close(proceed)
	if text := <-done; decode(t, text)["released"] != true {
		t.Fatalf("release = %s", text)
	}
	if text, isErr := callTool(t, app, ctxB, "run", phoneRun(`phone.click("OK")`)); isErr {
		t.Fatalf("Bot B after the release: %s", text)
	}
}

func TestReleaseLeavesACallInFlightAlone(t *testing.T) {
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	lease := newScreenLease(clock.now)
	a := rpcCaller{ClientID: "client_a"}

	end, _, _ := lease.acquire(a, "phone_wait", screenRead)
	if finish, reason := lease.beginRelease("client_a", "release"); finish != nil || reason != releaseInFlight {
		t.Fatalf("release during a call = %v", reason)
	}
	end()

	// A call that starts while the release is on its way keeps the screen.
	finish, reason := lease.beginRelease("client_a", "release")
	if finish == nil {
		t.Fatalf("release = %v", reason)
	}
	end, _, _ = lease.acquire(a, "phone_click", screenControl)
	if finish(true) {
		t.Error("the release took the screen from a running call")
	}
	if snap := lease.snapshot("client_a"); snap == nil || !snap.InFlight {
		t.Fatalf("lease after the release = %+v", snap)
	}
	end()

	// So does one that has ended again by then: its 30 s have just begun.
	finish, _ = lease.beginRelease("client_a", "release")
	end, _, _ = lease.acquire(a, "phone_click", screenControl)
	end()
	if finish(true) {
		t.Error("the release took the screen from a client that went on using it")
	}
	if snap := lease.snapshot("client_a"); snap == nil || snap.InFlight || *snap.ExpiresInMs != 30_000 {
		t.Fatalf("lease after the release = %+v", snap)
	}

	// Revoked while the release was on its way, and the next client is in.
	finish, _ = lease.beginRelease("client_a", "release")
	lease.clearOwner("client_a")
	end, _, _ = lease.acquire(rpcCaller{ClientID: "client_b"}, "phone_click", screenControl)
	if !finish(true) {
		t.Error("a revoked client still holds the screen")
	}
	if snap := lease.snapshot("client_b"); snap == nil || !*snap.Mine {
		t.Fatalf("the next client lost the screen: %+v", snap)
	}

	end()
	clock.t = clock.t.Add(screenLeaseControlTTL - time.Millisecond)
	finish, reason = lease.beginRelease("client_b", "release")
	if finish == nil {
		t.Fatalf("release just before the end = %v", reason)
	}
	// The phone did not agree: the lease ends when it would have anyway.
	if finish(false) {
		t.Error("released although the phone did not agree")
	}
	if snap := lease.snapshot("client_b"); snap == nil || snap.InFlight || *snap.ExpiresInMs != 1 {
		t.Fatalf("lease after a release that failed = %+v", snap)
	}
	clock.t = clock.t.Add(time.Millisecond)
	if finish, reason := lease.beginRelease("client_b", "release"); finish != nil || reason != releaseNotHeld {
		t.Fatalf("release of an expired lease = %v", reason)
	}
}

// An input goes on when the client that sent it hangs up. The next client must
// not meet it, so without the phone's word the lease just runs out.
func TestReleaseNeedsThePhoneToAgree(t *testing.T) {
	answer := map[string]any{"error_code": "busy", "error": "An input (phone_read_list) is still running on the phone."}
	app, clock := newLeasedBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "release" {
			return answer
		}
		return map[string]any{"outcome": "sent"}
	})
	ctxA := withCaller(context.Background(), rpcCaller{ClientID: "client_a", ClientName: "Bot A"})
	ctxB := withCaller(context.Background(), rpcCaller{ClientID: "client_b", ClientName: "Bot B"})
	callTool(t, app, ctxA, "run", phoneRun(`phone.click("OK")`))

	text, isErr := callTool(t, app, ctxA, "release", phoneTarget())
	if m := decode(t, text); isErr || m["released"] != false || m["reason"] != "in_flight" {
		t.Fatalf("release while an input runs = %s", text)
	}
	answer = map[string]any{"error_code": "protected_ui", "error": "DroidPod is asking for something on the phone."}
	if text, isErr = callTool(t, app, ctxA, "release", phoneTarget()); !isErr || decode(t, text)["error_code"] != "protected_ui" {
		t.Fatalf("release that the phone refuses = %s", text)
	}
	app.localRPCURL = "http://127.0.0.1:1/rpc"
	if text, isErr = callTool(t, app, ctxA, "release", phoneTarget()); !isErr || decode(t, text)["error_code"] != "bridge_unreachable" {
		t.Fatalf("release without the phone = %s", text)
	}
	if text, isErr = callTool(t, app, ctxB, "run", phoneRun(`phone.click("OK")`)); !isErr || decode(t, text)["error_code"] != "busy" {
		t.Fatalf("Bot B got in: %s", text)
	}
	clock.t = clock.t.Add(screenLeaseControlTTL)
	if snap := app.lease.snapshot(""); snap != nil {
		t.Fatalf("the lease outlived its time: %+v", snap)
	}
}
