package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/types/key"
)

// Use one HTTP/2 connection for the live response and requests in the
// opposite direction. A recorder can't tell if frames have been flushed.
func takeBrowser(t *testing.T, a *App) (takeMessage, func(string, takeMessage, int) *http.Response) {
	t.Helper()
	return takeBrowserWithClaim(t, a, takeMessage{})
}
func takeBrowserWithClaim(t *testing.T, a *App, claim takeMessage) (takeMessage, func(string, takeMessage, int) *http.Response) {
	t.Helper()
	srv := httptest.NewUnstartedServer(a)
	srv.EnableHTTP2 = true
	srv.StartTLS()
	t.Cleanup(srv.Close)
	srv.Client().Timeout = 5 * time.Second
	a.publicBase = srv.URL
	w := httptest.NewRecorder()
	a.issueOwnerSession(w, httptest.NewRequest("POST", srv.URL, nil), "test")
	cookie := ownerCookie(w.Result())
	post := func(op string, msg takeMessage, want int) *http.Response {
		t.Helper()
		body, err := json.Marshal(msg)
		if err != nil {
			t.Fatal(err)
		}
		req, err := http.NewRequest("POST", srv.URL+"/take/api/"+op, bytes.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Origin", srv.URL)
		req.AddCookie(cookie)
		resp, err := srv.Client().Do(req)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { resp.Body.Close() })
		if resp.ProtoMajor != 2 || resp.StatusCode != want || resp.Header.Get("Cache-Control") != "no-store" || resp.Header.Get("Access-Control-Allow-Origin") != "" {
			t.Fatalf("%s: %s %s %v", op, resp.Proto, resp.Status, resp.Header)
		}
		return resp
	}
	var view takeMessage
	if err := json.NewDecoder(post("claim", claim, 200).Body).Decode(&view); err != nil || view.Session == "" {
		t.Fatalf("claim failed: %v", err)
	}
	return view, post
}

func TestTakeStreamFramesAndInput(t *testing.T) {
	var captures atomic.Int32
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_frame" && captures.Add(1) == 1 {
			return map[string]any{"ok": true, "retry_ms": 10}
		}
		if req.Action == "take_input" && req.Params["seq"] != float64(1) {
			t.Error("missing input sequence on phone")
		}
		return nil
	})
	view, post := takeBrowser(t, a)
	post("stream", takeMessage{Session: "expired"}, 409)
	resp := post("stream", view, 200)
	if !strings.HasPrefix(resp.Header.Get("Content-Type"), "application/x-ndjson") {
		t.Fatal(resp.Header)
	}
	lines := bufio.NewScanner(resp.Body)
	read := func() takeFrame {
		t.Helper()
		var frame takeFrame
		if !lines.Scan() || json.Unmarshal(lines.Bytes(), &frame) != nil || frame.ScreenshotID == "" || frame.RetryMS != 0 {
			t.Fatalf("expected a frame, got %q: %v", lines.Text(), lines.Err())
		}
		return frame
	}
	first := read()
	if first.Image != "ownerPixels" || first.Sequence != 0 || first.Unchanged {
		t.Fatal("missing initial frame")
	}
	post("stream", view, 409)
	post("frame", view, 409)
	view.Action, view.ScreenshotID, view.Seq = "tap", first.ScreenshotID, 1
	post("input", view, 200)
	// A frame sent before the input may still be in transit.
	frame := read()
	for frame.Sequence == 0 {
		frame = read()
	}
	if frame.Sequence != 1 || frame.Image != first.Image || frame.Unchanged {
		t.Fatal("input must force a full frame even for identical pixels")
	}
	if same := read(); same.Sequence != 1 || !same.Unchanged || same.Image != "" {
		t.Fatal("unchanged pixels retransmitted")
	}
	post("release", view, 200)
	if _, err := io.Copy(io.Discard, resp.Body); err != nil || a.take.blocked() {
		t.Fatalf("release failed to end live stream: %v", err)
	}
}

func TestTakeStreamRequiresBrowserHeartbeat(t *testing.T) {
	a := takeTestApp(t, nil)
	start := time.Now()
	var elapsed atomic.Int64
	a.now = func() time.Time { return start.Add(time.Duration(elapsed.Load())) }
	view, post := takeBrowser(t, a)
	resp := post("stream", view, 200)
	frames := json.NewDecoder(resp.Body)
	next := func() {
		t.Helper()
		var f takeFrame
		if err := frames.Decode(&f); err != nil || f.ScreenshotID == "" {
			t.Fatalf("missing frame: %v", err)
		}
	}
	next()
	elapsed.Store(int64(10 * time.Second))
	post("heartbeat", view, 200)
	elapsed.Store(int64(20 * time.Second))
	next()
	a.take.mu.Lock()
	until := a.take.until
	a.take.mu.Unlock()
	if !until.Equal(start.Add(10*time.Second + takeHeartbeat)) {
		t.Fatal("server extended its own heartbeat")
	}
	elapsed.Store(int64(until.Sub(start)))
	if _, err := io.Copy(io.Discard, resp.Body); err != nil || !a.take.blocked() {
		t.Fatalf("timeout must end the stream but keep agents blocked: %v", err)
	}
	post("heartbeat", view, 409)
	post("release", view, 409)
}

func TestTakeStreamCancelFreezesViewer(t *testing.T) {
	a := takeTestApp(t, nil)
	view, post := takeBrowser(t, a)
	resp := post("stream", view, 200)
	var f takeFrame
	if err := json.NewDecoder(resp.Body).Decode(&f); err != nil || f.Image == "" {
		t.Fatal("missing first frame")
	}
	a.take.mu.Lock()
	done := a.take.stream.done
	a.take.mu.Unlock()
	resp.Body.Close()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("lost viewer not frozen")
	}
	if !a.take.blocked() {
		t.Fatal("lost viewer returned access")
	}
	post("release", view, 409)
}

func TestTakeStreamInputWaitsOnlyForCapture(t *testing.T) {
	capturing := make(chan struct{})
	capture, finish := context.WithCancel(t.Context())
	defer finish()
	var inputs atomic.Int32
	a := takeTestApp(t, func(r bridgeRequest) any {
		switch r.Action {
		case "take_frame":
			close(capturing)
			<-capture.Done()
		case "take_input":
			inputs.Add(1)
		}
		return nil
	})
	view := takeClaim(t, a, "")
	run := func(op string, msg takeMessage) <-chan string {
		result := make(chan string, 1)
		go func() {
			_, code := a.takeOperation(context.Background(), op, "owner", msg)
			result <- code
		}()
		return result
	}
	frame := run("frame", view)
	select {
	case <-capturing:
	case <-time.After(2 * time.Second):
		t.Fatal("no capture")
	}
	view.Action, view.ScreenshotID, view.Seq = "tap", "previous", 1
	first := run("input", view)
	// Confirm the input has arrived while the local RPC is in flight.
	end := time.Now().Add(time.Second)
	for a.take.command.TryLock() {
		a.take.command.Unlock()
		if time.Now().After(end) {
			t.Fatal("input did not wait for capture")
		}
		time.Sleep(time.Millisecond)
	}
	view.Seq++
	second := run("input", view)
	select {
	case code := <-second:
		if code != "busy" || inputs.Load() != 0 {
			t.Error("competing input admitted during capture", code)
		}
	case <-time.After(time.Second):
		t.Error("second input queued behind first")
	}
	finish()
	if captureCode, inputCode := <-frame, <-first; captureCode != "" || inputCode != "" || inputs.Load() != 1 {
		t.Fatalf("capture=%q input=%q count=%d", captureCode, inputCode, inputs.Load())
	}
}

func TestTakeStreamGuardAndSignOut(t *testing.T) {
	var captures atomic.Int32
	waiting := make(chan struct{})
	capture, complete := context.WithCancel(t.Context())
	defer complete()
	a := takeTestApp(t, func(r bridgeRequest) any {
		if r.Action == "take_frame" {
			switch captures.Add(1) {
			case 2:
				return map[string]string{"error_code": "protected_ui"}
			case 4:
				close(waiting)
				<-capture.Done()
			}
		}
		return nil
	})
	view, post := takeBrowser(t, a)
	resp := post("stream", view, 200)
	frames := json.NewDecoder(resp.Body)
	read := func() (takeFrame, string) {
		t.Helper()
		var record struct {
			takeFrame
			Error string `json:"error"`
		}
		if err := frames.Decode(&record); err != nil {
			t.Fatal(err)
		}
		return record.takeFrame, record.Error
	}
	first, errCode := read()
	if first.Image == "" || errCode != "" {
		t.Fatal("no initial image")
	}
	if guarded, code := read(); guarded != (takeFrame{}) || code != "protected_ui" {
		t.Fatal("protected screen must clear all frame data", code)
	}
	if restored, code := read(); restored.Image != first.Image || restored.Unchanged || code != "" {
		t.Fatal("resuming from a protected screen requires a full image")
	}
	select {
	case <-waiting:
	case <-time.After(2 * time.Second):
		t.Fatal("capture did not resume")
	}
	a.endOwnerSessions("")
	complete()
	var result takeFrame
	if err := frames.Decode(&result); err != io.EOF || !a.take.blocked() {
		t.Fatalf("signed-out viewer received a late frame or returned access: %v", err)
	}
	post("stream", view, 401)
}

func TestTakeStreamPatchBase(t *testing.T) {
	var captures atomic.Int32
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action != "take_frame" {
			return nil
		}
		n := captures.Add(1)
		if n == 1 {
			if req.Params["base_id"] != "" {
				t.Error("unexpected initial frame base")
			}
			return nil
		}
		if n == 2 {
			if req.Params["base_id"] != "current" {
				t.Error("missing frame base")
			}
			return map[string]any{"base64": "strip", "patch_y": 64, "patch_height": 64,
				"image_width": 360, "image_height": 720, "screenshot_id": "patched"}
		}
		return map[string]any{"unchanged": true, "image_width": 360, "image_height": 720, "screenshot_id": "same"}
	})
	view, post := takeBrowser(t, a)
	resp := post("stream", view, 200)
	decoder := json.NewDecoder(resp.Body)
	var first, patch, same takeFrame
	if decoder.Decode(&first) != nil || decoder.Decode(&patch) != nil || decoder.Decode(&same) != nil ||
		first.Image == "" || patch.PatchY != 64 || patch.PatchHeight != 64 || patch.Image != "strip" || !same.Unchanged || same.Image != "" {
		t.Fatal("invalid patch chain")
	}
	post("release", view, 200)
}

// HTTP/2 can deliver the second tap first. It never reaches Android before
// its predecessor, or at all after an unconfirmed gesture.
func TestTakeStreamOrdersBurst(t *testing.T) {
	for _, fail := range []bool{false, true} {
		t.Run(map[bool]string{false: "success", true: "unknown"}[fail], func(t *testing.T) {
			var count atomic.Int32
			a := takeTestApp(t, func(req bridgeRequest) any {
				if req.Action == "take_input" {
					if float64(count.Add(1)) != req.Params["seq"] {
						t.Error("reordered input")
					}
					if fail {
						return map[string]string{"outcome": "unknown"}
					}
				}
				return nil
			})
			view, post := takeBrowser(t, a)
			post("stream", view, 200)
			m := view
			m.Seq, m.After, m.Action, m.ScreenshotID = 2, 1, "tap", "current"
			done := make(chan string, 1)
			a.take.mu.Lock()
			owner := a.take.owner
			a.take.mu.Unlock()
			go func() {
				_, code := a.streamInput(t.Context(), owner, m)
				done <- code
			}()
			deadline := time.Now().Add(time.Second)
			for {
				a.take.mu.Lock()
				waiting := a.take.stream.waiting
				a.take.mu.Unlock()
				if waiting == 1 {
					break
				}
				if time.Now().After(deadline) {
					t.Fatal("no pending input")
				}
				time.Sleep(time.Millisecond)
			}
			view.Action, view.ScreenshotID, view.Seq = "tap", "current", 1
			if fail {
				post("input", view, 409)
				if <-done != "stale_input" || count.Load() != 1 {
					t.Fatal("tap after unknown")
				}
			} else {
				post("input", view, 200)
				if <-done != "" || count.Load() != 2 {
					t.Fatal("missed tap")
				}
			}
			post("release", view, 200)
		})
	}
}

func TestTakeStreamWindowChange(t *testing.T) {
	var captures atomic.Int32
	a := takeTestApp(t, func(r bridgeRequest) any {
		if r.Action == "take_frame" {
			switch captures.Add(1) {
			case 2:
				return map[string]string{"error_code": "stale_screenshot"}
			case 3:
				if r.Params["base_id"] != "" {
					t.Error("stale screenshot was reused as the patch base")
				}
			}
		}
		return nil
	})
	view, post := takeBrowser(t, a)
	resp := post("stream", view, 200)
	frames := json.NewDecoder(resp.Body)
	var first, replacement takeFrame
	var stale struct {
		takeFrame
		Error     string `json:"error"`
		Switching bool   `json:"switching"`
	}
	if frames.Decode(&first) != nil || first.Image == "" || frames.Decode(&stale) != nil ||
		stale.Error != "screenshot_failed" || !stale.Switching || stale.takeFrame != (takeFrame{}) {
		t.Fatal("window switch should discard the entire capture")
	}
	started := time.Now()
	if frames.Decode(&replacement) != nil || replacement.Image == "" || replacement.Unchanged {
		t.Fatal("window switch did not produce a new full frame")
	}
	if time.Since(started) >= 900*time.Millisecond {
		t.Error("window switch used the protected-screen delay")
	}
	post("release", view, 200)
}

func TestTakeStreamRechecksKeyguardBeforeAskingToUnlock(t *testing.T) {
	var captures atomic.Int32
	a := takeTestApp(t, func(r bridgeRequest) any {
		if r.Action == "take_frame" {
			switch captures.Add(1) {
			case 2, 4, 5:
				return map[string]string{"error_code": "device_locked"}
			case 3:
				if r.Params["base_id"] != "" {
					t.Error("lock retained patch base")
				}
			}
		}
		return nil
	})
	view, post := takeBrowser(t, a)
	resp := post("stream", view, 200)
	frames := json.NewDecoder(resp.Body)
	for i, want := range []string{"", "screenshot_failed", "", "screenshot_failed", "device_locked"} {
		var record struct {
			takeFrame
			Error    string `json:"error"`
			Checking bool   `json:"checking_lock"`
		}
		if frames.Decode(&record) != nil || record.Error != want || record.Checking != (want == "screenshot_failed") {
			t.Fatalf("unexpected lock state at frame %d", i)
		}
		if want == "" && record.Image == "" || want != "" && record.takeFrame != (takeFrame{}) {
			t.Fatalf("unexpected pixels or geometry at frame %d", i)
		}
	}
	post("release", view, 200)
}

func TestTakeRouteForCurrentViewer(t *testing.T) {
	addr := netip.MustParseAddr("100.64.1.2")
	peer := &ipnstate.PeerStatus{TailscaleIPs: []netip.Addr{addr}, Active: true, Relay: "region"}
	st := &ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{key.NewNode().Public(): peer}}
	if takeRoute(st, addr) != "relay" || takeRoute(st, addr.Next()) != "" || takeRoute(nil, addr) != "" {
		t.Fatal("route must refer only to the active viewer")
	}
	peer.CurAddr = "endpoint"
	if takeRoute(st, addr) != "direct" {
		t.Fatal("preferred home DERP over direct connection")
	}
	peer.Active = false
	if takeRoute(st, addr) != "" {
		t.Fatal("reported an inactive connection")
	}
	peer.Active, peer.CurAddr, peer.Relay, peer.PeerRelay = true, "", "", "endpoint"
	if takeRoute(st, addr) != "relay" {
		t.Fatal("missing peer relay")
	}
}

func TestTakeRouteRefreshAndStop(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		addr := netip.MustParseAddr("fd7a:115c:a1e0::7")
		count := 0
		a := &App{takeStatus: func(ctx context.Context) (*ipnstate.Status, error) {
			count++
			p := &ipnstate.PeerStatus{Active: true, TailscaleIPs: []netip.Addr{addr}, Relay: "region"}
			if count > 1 {
				p.CurAddr = "endpoint"
			}
			return &ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{key.NewNode().Public(): p}}, nil
		}}
		s := &takeStream{done: make(chan struct{})}
		route := func() string {
			a.take.mu.Lock()
			defer a.take.mu.Unlock()
			return s.route
		}
		go a.watchTakeRoute(t.Context(), s, addr)
		synctest.Wait()
		if got := route(); got != "relay" {
			t.Fatalf("wrong initial route %q", got)
		}
		time.Sleep(8 * time.Second)
		synctest.Wait()
		if got := route(); got != "direct" {
			t.Fatalf("route did not update: %q", got)
		}
		close(s.done)
		synctest.Wait()
		time.Sleep(16 * time.Second)
		if count != 2 {
			t.Fatalf("unexpected status calls after disconnect: %d", count)
		}
	})
}
