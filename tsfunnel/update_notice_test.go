package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

// newUpdateApp is an App whose phone adds notice() to every answer.
func newUpdateApp(t *testing.T, notice func() any, handle func(req bridgeRequest) any) (*App, *fakeClock) {
	t.Helper()
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		var req bridgeRequest
		body, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(body, &req)
		out := map[string]any{"ok": true, "result": handle(req)}
		if n := notice(); n != nil {
			out["update_notice"] = n
		}
		_ = json.NewEncoder(w).Encode(out)
	})
	t.Cleanup(bridge.Close)
	app := newApp(t.TempDir(), bridge.URL, "secret")
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	return app, clock
}

func clientContext(id string) context.Context {
	return withCaller(context.Background(), rpcCaller{ClientID: id, ClientName: id})
}

func TestClientsHearAboutANewVersionOnceADay(t *testing.T) {
	var notice any
	fail := false
	app, clock := newUpdateApp(t, func() any { return notice }, func(req bridgeRequest) any {
		if fail {
			return map[string]any{"outcome": "not_sent", "error_code": "no_match"}
		}
		return map[string]any{"apps": []any{}}
	})
	a, b := clientContext("a"), clientContext("b")
	noted := func(ctx context.Context, tool string) bool {
		t.Helper()
		text, _ := callTool(t, app, ctx, tool, func() map[string]any {
			if tool == "screenshot" {
				return phoneTarget()
			}
			return nil
		}())
		first := strings.SplitN(text, "\n", 2)[0]
		decode(t, first) // the result itself stays as it was
		return strings.Contains(text, "0.8.0")
	}

	if noted(a, "screenshot") {
		t.Fatal("a notice without a new version")
	}
	notice = map[string]any{"current": "0.7.19", "latest": "0.8.0", "blocked_by": ""}
	fail = true
	if noted(a, "screenshot") {
		t.Error("a failed call carried the notice")
	}
	fail = false
	if noted(a, "status") {
		t.Error("status carried the notice next to its update field")
	}
	if !noted(a, "screenshot") {
		t.Fatal("the client was not told")
	}
	if noted(a, "screenshot") {
		t.Error("the client was told twice in a row")
	}
	app.lease.clear()
	if !noted(b, "screenshot") {
		t.Error("another client was not told")
	}
	clock.t = clock.t.Add(updateNoticeEvery + time.Second)
	if !noted(a, "screenshot") {
		t.Error("the client was not told again a day later")
	}
	notice = map[string]any{"current": "0.7.19", "latest": "0.9.0", "blocked_by": ""}
	if text, _ := callTool(t, app, a, "screenshot", phoneTarget()); !strings.Contains(text, "0.9.0") {
		t.Error("a still newer version was not announced")
	}
	// The app stops sending it once the update is in or the owner switches agent updates off.
	notice = nil
	clock.t = clock.t.Add(updateNoticeEvery + time.Second)
	if text, _ := callTool(t, app, a, "screenshot", phoneTarget()); strings.Contains(text, "0.9.0") {
		t.Error("the notice outlived its cause")
	}
}

func TestUpdateNoticeSaysWhatTheClientCanDo(t *testing.T) {
	blocked := ""
	app, _ := newUpdateApp(t, func() any {
		return map[string]any{"current": "0.7.19", "latest": "0.8.0", "blocked_by": blocked}
	}, func(bridgeRequest) any { return map[string]any{} })

	driver, _ := callTool(t, app, clientContext("driver"), "screenshot", phoneTarget())
	if !strings.Contains(driver, "update") {
		t.Errorf("a client with control access is not told about update: %s", driver)
	}
	app.lease.clear()
	blocked = "update_permission_missing"
	app.lease.clear()
	waiting, _ := callTool(t, app, clientContext("waiting"), "screenshot", phoneTarget())
	if !strings.Contains(waiting, errorHints[blocked]) {
		t.Errorf("a missing permission is not explained: %s", waiting)
	}
}

func TestUpdateToolTakesNoArguments(t *testing.T) {
	calls := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		calls++
		if req.Action != "update" {
			t.Errorf("action %q, want update", req.Action)
		}
		return map[string]any{"outcome": "sent", "from": "0.7.19", "to": "0.8.0", "state": "downloading"}
	})
	ctx := clientContext("a")
	for _, args := range []map[string]any{{"url": "https://example.com/x.apk"}, {"version": "0.1.0"}, {"force": true}} {
		text, isError := callTool(t, app, ctx, "update", args)
		if !isError || decode(t, text)["error_code"] != "invalid_args" {
			t.Errorf("update(%v) = %s, want invalid_args", args, text)
		}
	}
	if calls != 0 {
		t.Fatalf("a refused call reached the phone %d times", calls)
	}
	text, isError := callTool(t, app, ctx, "update", map[string]any{})
	if isError || decode(t, text)["to"] != "0.8.0" || calls != 1 {
		t.Errorf("update = %s (isError=%v, calls=%d)", text, isError, calls)
	}
}

func TestUpdateWaitsForTheClientThatUsesThePhone(t *testing.T) {
	app := newBridgeApp(t, func(bridgeRequest) any { return map[string]any{"outcome": "sent"} })
	if text, isError := callTool(t, app, clientContext("busy"), "run", phoneRun(`phone.click("OK")`)); isError {
		t.Fatal(text)
	}
	text, _ := callTool(t, app, clientContext("other"), "update", map[string]any{})
	if decode(t, text)["error_code"] != "busy" {
		t.Errorf("an update may start while another client uses the phone: %s", text)
	}
}

func TestUpdateCodesReachTheActivityLog(t *testing.T) {
	for _, code := range []string{"update_running", "update_check_failed", "update_permission_missing", "update_agents_off", "update_not_official"} {
		if errorHints[code] == "" || !activityCodes[code] {
			t.Errorf("%s: hint=%q, in the activity log: %v", code, errorHints[code], activityCodes[code])
		}
	}
}
