package main

import (
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Treat ordered RTC chunks as a stream just like fetch(). The record boundaries
// need not coincide with either a channel message or an HTTP read.
type binaryRTCReader struct {
	*rtcBrowser
	chunk []byte
}

func (b *binaryRTCReader) Read(dst []byte) (int, error) {
	if len(b.chunk) == 0 {
		select {
		case msg := <-b.messages:
			if msg.IsString || len(msg.Data) == 0 || len(msg.Data) > 12<<10 {
				return 0, errors.New("invalid binary RTC chunk")
			}
			b.chunk = msg.Data
		case <-b.closed:
			return 0, io.EOF
		case <-time.After(3 * time.Second):
			return 0, errors.New("RTC read timeout")
		}
	}
	n := copy(dst, b.chunk)
	b.chunk = b.chunk[n:]
	return n, nil
}

func readTakeBinary(t *testing.T, r io.Reader) (rtcRecord, []byte) {
	t.Helper()
	var sizes [2]uint32
	if err := binary.Read(r, binary.BigEndian, &sizes); err != nil {
		t.Fatal(err)
	}
	if sizes[0] == 0 || sizes[0] > 16<<10 || sizes[1] > 4<<20 {
		t.Fatalf("invalid record sizes %v", sizes)
	}
	raw := make([]byte, sizes[0]+sizes[1])
	if _, err := io.ReadFull(r, raw); err != nil {
		t.Fatal(err)
	}
	var record rtcRecord
	if err := json.Unmarshal(raw[:sizes[0]], &record); err != nil || record.Image != "" {
		t.Fatalf("invalid binary metadata, JSON error %v", err)
	}
	return record, raw[sizes[0]:]
}

func TestTakeBinaryStreamAndRelay(t *testing.T) {
	// More than two SCTP messages, including non-text bytes and base64 padding.
	full := bytes.Repeat([]byte{0xff, 0, '\n', 0x80}, 8192)
	patch := []byte{0, 0xff, 0xfe, 1}
	a := takeTestApp(t, func(q bridgeRequest) any {
		if q.Action != "take_frame" {
			return nil
		}
		if q.Params["crop"] != true {
			t.Error("binary viewer did not request rectangular patches")
		}
		f := takeFrame{Width: 360, Height: 720, ScreenshotID: "full"}
		switch q.Params["base_id"] {
		case "":
			f.Image = base64.StdEncoding.EncodeToString(full)
		case "full":
			f.ScreenshotID, f.Image = "patch", base64.StdEncoding.EncodeToString(patch)
			f.PatchX, f.PatchY, f.PatchWidth, f.PatchHeight = 256, 64, 104, 128
		case "patch":
			f.ScreenshotID, f.Unchanged = "patch", true
		default:
			t.Error("unknown frame base")
		}
		return f
	})
	view, post := takeBrowser(t, a)
	view.Binary = true
	stream := post("stream", view, 200)
	if got := stream.Header.Get("Content-Type"); got != "application/octet-stream" {
		t.Fatalf("unexpected content type %q", got)
	}
	first, image := readTakeBinary(t, stream.Body)
	if first.Path != 0 || first.ScreenshotID != "full" || !bytes.Equal(image, full) {
		t.Fatal("missing initial HTTP image")
	}
	rect, image := readTakeBinary(t, stream.Body)
	if rect.PatchX != 256 || rect.PatchY != 64 || rect.PatchWidth != 104 || rect.PatchHeight != 128 || !bytes.Equal(image, patch) {
		t.Fatal("incorrect patch coordinates or payload")
	}
	same, image := readTakeBinary(t, stream.Body)
	if !same.Unchanged || len(image) != 0 {
		t.Fatal("unchanged frame retransmitted pixels")
	}
	b := &binaryRTCReader{rtcBrowser: connectRTC(t, view, post)}
	first, image = readTakeBinary(t, b)
	if first.Path != 1 || first.ScreenshotID != "full" || !bytes.Equal(image, full) {
		t.Fatal("direct stream did not start with a full image")
	}
	if err := b.dc.SendText(`{"seq":1,"screenshot_id":"full","action":"tap","x":12,"y":34}`); err != nil {
		t.Fatal(err)
	}
	for i := 0; ; i++ {
		rec, image := readTakeBinary(t, b)
		if i < 5 && rec.Ack == 0 && rec.Path == 1 && rec.ScreenshotID != "" {
			continue // A capture may finish before the acknowledgement.
		}
		if rec.Ack != 1 || rec.Error != "" || len(image) != 0 {
			t.Fatal("missing binary input acknowledgement")
		}
		break
	}
	post("relay", view, 200)
	for {
		rec, image := readTakeBinary(t, stream.Body)
		if rec.Path == 0 {
			continue // In flight before the direct channel opened.
		}
		if rec.Path != 2 || rec.Sequence != 1 || rec.ScreenshotID != "full" || !bytes.Equal(image, full) {
			t.Fatal("HTTP fallback lost the input sequence or used an old patch base")
		}
		break
	}
	post("release", view, 200)
}

func TestTakeBinaryRejectsInvalidCrop(t *testing.T) {
	for _, tc := range []struct {
		name             string
		x, width, height int
		binary           bool
	}{
		{"negative origin", -1, 64, 64, true},
		{"negative width", 0, -1, 64, true},
		{"past edge", 300, 61, 64, true},
		{"missing width", 128, 0, 64, true},
		{"missing height", 64, 64, 0, true},
		{"old viewer", 64, 64, 64, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			a := takeTestApp(t, func(q bridgeRequest) any {
				if _, ok := q.Params["crop"]; ok != tc.binary {
					t.Error("crop capability mismatch")
				}
				return takeFrame{Width: 360, Height: 720, ScreenshotID: "patch", Image: "YWJj",
					PatchX: tc.x, PatchWidth: tc.width, PatchHeight: tc.height}
			})
			m := takeMessage{ScreenshotID: "full", stream: &takeStream{binary: tc.binary}}
			if f, code := a.takeRPC(t.Context(), "frame", m); f != nil || code != "screenshot_failed" {
				t.Fatalf("unexpected crop result %q", code)
			}
		})
	}
}

func TestTakeBinaryRecord(t *testing.T) {
	s := &takeStream{binary: true}
	f := &takeFrame{Width: 540, Height: 1200, ScreenshotID: "full", Image: strings.Repeat("YWJj", 32768)}
	old, err := (&takeStream{}).record(f)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := s.record(f)
	if err != nil || len(raw)*100 > len(old)*76 {
		t.Fatalf("unexpected frame sizes %d to %d, err %v", len(old), len(raw), err)
	}
	t.Logf("96 KiB payload, NDJSON %d bytes, binary %d bytes", len(old), len(raw))
	for _, image := range []string{"?", "\r\n", strings.Repeat("YWJj", (4<<20)/3+1)} {
		if data, err := s.record(&takeFrame{Image: image}); err == nil || len(data) != 0 {
			t.Fatal("published invalid or oversized JPEG payload")
		}
	}
}

func TestBrowserBinaryStreamLargeInventory(t *testing.T) {
	for _, n := range []int{6, 200, 10_000} {
		t.Run(strconv.Itoa(n), func(t *testing.T) {
			a, _, f := browserApp(t)
			key := browserLink(t, a, startWeb(t, a, webCaller))
			// Give the bridge the original worst-case owner data, including
			// JSON HTML escapes. Both pixels and idle records must stay small.
			title := strings.Repeat("<", 512)
			if n > 6 {
				title = strings.Repeat("한", 32)
			}
			f.tabs = make([]browserTab, n)
			for i := range f.tabs {
				f.tabs[i] = browserTab{Label: "p" + strconv.Itoa(i+1), OpenedBy: "site", Opener: "p1", Title: title}
			}
			// A bridge receipt carrying the complete private inventory must
			// stay out of both wire formats, even if passed to record directly.
			for _, binary := range []bool{false, true} {
				s := takeStream{binary: binary}
				raw, err := s.record(&takeFrame{Image: "anBlZw==", Tabs: &f.tabs, TabCount: n, TabsVersion: 1})
				if err != nil || len(raw) > 1024 || bytes.Contains(raw, []byte(`"tabs"`)) {
					t.Fatal("tab inventory reached frame metadata")
				}
			}
			view, post := takeBrowserWithClaim(t, a, takeMessage{Request: key, Origin: testOrigin})
			view.Binary = true
			stream := post("stream", view, 200)
			defer stream.Body.Close()
			first, pixels := readTakeBinary(t, stream.Body)
			if first.TabCount != n || first.TabsVersion != 1 || first.ScreenshotID != "1" || string(pixels) != "jpeg" {
				t.Fatal("missing pixels")
			}
			view.Offset = max(0, n-200)
			reply := post("tabs", view, 200)
			var inventory struct {
				Tabs   []browserTab
				Count  int `json:"tab_count"`
				Offset int
			}
			if json.NewDecoder(reply.Body).Decode(&inventory) != nil || inventory.Count != n || inventory.Offset != view.Offset ||
				len(inventory.Tabs) != min(n, 200) || len([]rune(inventory.Tabs[0].Title)) != 32 ||
				inventory.Tabs[len(inventory.Tabs)-1].Label != "p"+strconv.Itoa(n) {
				t.Fatal("bad tab window")
			}
			reply.Body.Close()
			idle, pixels := readTakeBinary(t, stream.Body)
			if !idle.Unchanged || len(pixels) != 0 {
				t.Fatal("lost stream after inventory read")
			}
			post("tabs", takeMessage{Session: "stale"}, 409).Body.Close()
			post("disconnect", view, 200).Body.Close()
		})
	}
}
