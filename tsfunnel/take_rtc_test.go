package main

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pion/webrtc/v4"
)

// Browser side of the direct path. Only the answer carries candidates.
// Keep the original HTTP response open throughout the negotiation.
type rtcBrowser struct {
	pc       *webrtc.PeerConnection
	dc       *webrtc.DataChannel
	messages chan webrtc.DataChannelMessage
	pending  string
	closed   chan struct{}
}

type rtcRecord struct {
	takeFrame
	Ack   uint64 `json:"ack"`
	Error string `json:"error"`
}

func connectRTC(t *testing.T, view takeMessage, post func(string, takeMessage, int) *http.Response) *rtcBrowser {
	t.Helper()
	// Exercise host candidates on the LAN, without STUN or IPv6 routing.
	var engine webrtc.SettingEngine
	engine.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	api := webrtc.NewAPI(webrtc.WithSettingEngine(engine))
	pc, err := api.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { pc.Close() })
	dc, err := pc.CreateDataChannel("take", nil)
	if err != nil {
		t.Fatal(err)
	}
	b := &rtcBrowser{pc: pc, dc: dc, messages: make(chan webrtc.DataChannelMessage, 64), closed: make(chan struct{})}
	ctx := t.Context()
	dc.OnMessage(func(msg webrtc.DataChannelMessage) {
		select {
		case b.messages <- msg:
		case <-ctx.Done():
		}
	})
	dc.OnClose(func() { close(b.closed) })
	offer, err := pc.CreateOffer(nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := pc.SetLocalDescription(offer); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(offer.SDP, "a=candidate:") {
		t.Fatal("unexpected candidates in original offer")
	}
	view.SDP = offer.SDP
	post("rtc", takeMessage{Session: "wrong", SDP: offer.SDP}, 409)
	resp := post("rtc", view, 200)
	var answer takeMessage
	if json.NewDecoder(resp.Body).Decode(&answer) != nil || !strings.Contains(answer.SDP, "a=candidate:") {
		t.Fatal("missing ICE candidates in answer")
	}
	post("rtc", view, 409)
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.SDP}); err != nil {
		t.Fatal(err)
	}
	return b
}

func (b *rtcBrowser) read(t *testing.T) rtcRecord {
	t.Helper()
	timeout := time.After(3 * time.Second)
	for {
		if line, rest, ok := strings.Cut(b.pending, "\n"); ok {
			b.pending = rest
			var r rtcRecord
			if err := json.Unmarshal([]byte(line), &r); err != nil {
				t.Fatalf("invalid RTC record: %v", err)
			}
			return r
		}
		select {
		case msg := <-b.messages:
			if !msg.IsString || len(msg.Data) > 12<<10 {
				t.Fatalf("invalid RTC text chunk: %d bytes", len(msg.Data))
			}
			b.pending += string(msg.Data)
		case <-b.closed:
			t.Fatal("unexpected RTC closure")
		case <-timeout:
			t.Fatalf("RTC timeout: ICE %v, peer %v, channel %v, partial bytes %d", b.pc.ICEConnectionState(), b.pc.ConnectionState(), b.dc.ReadyState(), len(b.pending))
		}
	}
}

func (b *rtcBrowser) waitAck(t *testing.T, seq uint64, wantError string) {
	t.Helper()
	// A later frame can reach the viewer before the input acknowledgement.
	for i := 0; i < 5; i++ {
		r := b.read(t)
		if r.Ack == 0 && r.ScreenshotID != "" {
			continue
		}
		if r.Ack != seq || r.Error != wantError {
			t.Fatalf("unexpected RTC acknowledgement %d, error %q", r.Ack, r.Error)
		}
		return
	}
	t.Fatal("no RTC acknowledgement")
}

func TestTakeRTCInputAndRelay(t *testing.T) {
	pixels := strings.Repeat("YWJj", 8192) // large enough for multiple SCTP messages
	var inputs atomic.Int32
	a := takeTestApp(t, func(q bridgeRequest) any {
		switch q.Action {
		case "take_frame":
			f := map[string]any{"image_width": 360, "image_height": 720, "screenshot_id": "current"}
			if q.Params["base_id"] != "" {
				f["unchanged"] = true
			} else {
				f["base64"] = pixels
			}
			return f
		case "take_input":
			inputs.Add(1)
			if q.Params["seq"] != float64(1) || q.Params["action"] != "tap" || q.Params["screenshot_id"] != "current" {
				t.Error("wrong direct input")
			}
		}
		return nil
	})
	view, post := takeBrowser(t, a)
	stream := post("stream", view, 200)
	httpFrames := json.NewDecoder(stream.Body)
	var f rtcRecord
	if httpFrames.Decode(&f) != nil || f.Path != 0 || f.Image != pixels {
		t.Fatal("missing initial HTTP image")
	}
	b := connectRTC(t, view, post)
	first := b.read(t)
	if first.Path != 1 || first.Image != pixels || first.Sequence != 0 || first.ScreenshotID != "current" {
		t.Fatal("new direct path did not start with a complete image")
	}
	post("heartbeat", view, 200)
	if err := b.dc.SendText(`{"seq":1,"screenshot_id":"current","action":"tap","x":12,"y":34}`); err != nil {
		t.Fatal(err)
	}
	b.waitAck(t, 1, "")
	if inputs.Load() != 1 {
		t.Fatal("expected one input")
	}
	post("relay", takeMessage{Session: "wrong"}, 409)
	post("relay", view, 200)
	// Ignore HTTP frames already in flight before the RTC channel opened.
	for {
		var next rtcRecord
		if err := httpFrames.Decode(&next); err != nil {
			t.Fatal(err)
		}
		if next.Path == 0 {
			continue
		}
		if next.Path != 2 || next.Sequence != 1 || next.Image != pixels {
			t.Fatal("HTTP fallback reused an old image or lost the input sequence")
		}
		break
	}
	post("release", view, 200)
	if _, err := io.Copy(io.Discard, stream.Body); err != nil || a.take.blocked() {
		t.Fatalf("release after relay failed: %v", err)
	}
}

func TestTakeRTCRelease(t *testing.T) {
	a := takeTestApp(t, func(q bridgeRequest) any {
		if q.Action == "take_input" {
			return map[string]string{"outcome": "not_sent", "error_code": "stale_screenshot"}
		}
		return nil
	})
	view, post := takeBrowser(t, a)
	stream := post("stream", view, 200)
	b := connectRTC(t, view, post)
	if first := b.read(t); first.Image == "" || first.Path != 1 {
		t.Fatal("direct path unavailable")
	}
	if err := b.dc.SendText(`{"seq":1,"screenshot_id":"expired","action":"tap","x":10,"y":20}`); err != nil {
		t.Fatal(err)
	}
	b.waitAck(t, 1, "stale_screenshot")
	post("release", view, 200)
	if _, err := io.Copy(io.Discard, stream.Body); err != nil || a.take.blocked() {
		t.Fatalf("release with active direct path failed: %v", err)
	}
	post("heartbeat", view, 409)
}

func TestTakeRTCRevoke(t *testing.T) {
	a := takeTestApp(t, nil)
	view, post := takeBrowser(t, a)
	stream := post("stream", view, 200)
	b := connectRTC(t, view, post)
	if first := b.read(t); first.Image == "" || first.Path != 1 {
		t.Fatal("direct path unavailable")
	}
	a.revokeAll()
	select {
	case <-b.closed:
	case <-time.After(2 * time.Second):
		t.Fatal("RTC channel stayed open after revocation")
	}
	if _, err := io.Copy(io.Discard, stream.Body); err != nil || a.take.blocked() {
		t.Fatalf("revocation failed to end viewer: %v", err)
	}
	post("rtc", view, 401)
	post("release", view, 401)
}

func TestTakeRTCInvalidOfferKeepsHTTP(t *testing.T) {
	a := takeTestApp(t, nil)
	view, post := takeBrowser(t, a)
	resp := post("stream", view, 200)
	frames := json.NewDecoder(resp.Body)
	var first, second takeFrame
	if frames.Decode(&first) != nil || first.Image == "" {
		t.Fatal("missing initial frame")
	}
	post("rtc", takeMessage{Session: view.Session, SDP: "invalid"}, 409)
	if frames.Decode(&second) != nil || second.ScreenshotID == "" || second.Path != 0 || !second.Unchanged {
		t.Fatal("failed negotiation interrupted HTTP stream")
	}
	post("release", view, 200)
}

func TestTakeRTCTailnetOnly(t *testing.T) {
	a := takeTestApp(t, nil)
	a.takeTailnetOnly = true
	view, post := takeBrowser(t, a)
	stream := post("stream", view, 200)
	frames := json.NewDecoder(stream.Body)
	var f takeFrame
	if frames.Decode(&f) != nil || f.Image == "" {
		t.Fatal("missing HTTPS image")
	}
	post("relay", view, 409)
	post("rtc", view, 409)
	post("release", view, 200)
}

func TestTakePublicMapping(t *testing.T) {
	for _, ip := range []string{"", "invalid:1234", "127.0.0.1:1234", "0.0.0.0:1234", "169.254.1.2:1234", "10.0.0.1:1234", "100.65.1.2:1234", "224.0.0.1:1234", "[::1]:1234", "192.168.1.1:1234", "203.0.113.1:53", "203.0.113.1:5000\r\n"} {
		if publicMapping(ip) != "" {
			t.Errorf("unexpected mapping %q", ip)
		}
	}
	if got := publicMapping("203.0.113.2:43210"); got != "candidate:1 1 udp 1694498815 203.0.113.2 43210 typ srflx raddr 0.0.0.0 rport 0" {
		t.Errorf("unexpected public mapping %q", got)
	}
}
