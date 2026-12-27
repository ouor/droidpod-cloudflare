package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
)

// A PC approves Device Flow and saves a passkey on the owner's phone. A
// second browser, with no cookies from the PC, must be able to take and
// explicitly return the screen using that passkey. The only substitutes
// here are the authenticator and Android, behind the normal sealed link.
func TestPasskeyTakeControlHTTPS(t *testing.T) {
	var inputs atomic.Int32
	app := newBridgeApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "pairing_code":
			return map[string]string{"code": testCode}
		case "take_begin", "take_end", "browser_status", "browser_revoke":
			return map[string]bool{"ok": true}
		case "take_frame":
			return map[string]any{"screenshot_id": "frame", "image_width": 300, "image_height": 600, "base64": "YWJj"}
		case "take_input":
			if req.Params["text"] != "안녕하세요" || req.Params["screenshot_id"] != "frame" || req.Params["action"] != "text" {
				t.Error("owner input did not match the frame")
			}
			inputs.Add(1)
			return map[string]string{"outcome": outcomeSent}
		default:
			t.Errorf("unexpected bridge action %q", req.Action)
			return nil
		}
	})
	app.publicBase = passkeyOrigin
	app.state.Clients["client_dev"] = OAuthClient{ClientID: "client_dev", ClientName: "Pickle", GrantTypes: []string{deviceGrantType}}
	app.devices["k"] = &deviceGrant{clientID: "client_dev", userCode: "ABCD-EFGH-IJKL", expires: app.now().Add(deviceTTL)}

	srv := httptest.NewTLSServer(app)
	defer srv.Close()
	// httptest's certificate includes *.example.com. Use DNS-style host,
	// Origin and secure cookies while keeping all traffic on loopback.
	client := srv.Client()
	client.Transport.(*http.Transport).DialContext = func(ctx context.Context, network, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, network, srv.Listener.Addr().String())
	}
	client.Jar, _ = cookiejar.New(nil)
	resp, err := client.PostForm(passkeyOrigin+"/oauth/verify", url.Values{"user_code": {"ABCD-EFGH-IJKL"}, "pairing_code": {testCode}, "remember_owner": {"1"}})
	if err != nil {
		t.Fatal(err)
	}
	page, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil || resp.StatusCode != 200 || !strings.Contains(string(page), `href="/take#setup">`+esc(defaultCatalog.T("take_setup"))+`</a>`) {
		t.Fatal("pairing did not offer passkey enrollment")
	}
	type answer struct {
		passkeyAnswer
		State        string
		Session      string
		ScreenshotID string `json:"screenshot_id"`
		OK           bool
	}
	post := func(path string, body any, want int) answer {
		t.Helper()
		raw, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		req, err := http.NewRequest("POST", passkeyOrigin+"/take/"+path, bytes.NewReader(raw))
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Origin", passkeyOrigin)
		req.Header.Set("Content-Type", "application/json")
		res, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		var out answer
		if res.StatusCode != want || res.Header.Get("Cache-Control") != "no-store" || json.NewDecoder(res.Body).Decode(&out) != nil {
			t.Fatalf("%s: status %d, want %d and a non-cacheable JSON response", path, res.StatusCode, want)
		}
		return out
	}
	empty := map[string]any{}
	var phone testPasskey
	reg := post("auth/register-begin", empty, 200)
	post("auth/register-finish", phone.response(t, reg.passkeyAnswer, true), 200)

	client.Jar, _ = cookiejar.New(nil)
	post("api/status", empty, 401)
	signIn := func(want int) {
		opt := post("auth/login-begin", empty, 200)
		post("auth/login-finish", phone.response(t, opt.passkeyAnswer, true), want)
	}
	signIn(200)
	if post("api/status", empty, 200).State != "idle" {
		t.Fatal("an owner login must not claim the phone")
	}
	session := post("api/claim", empty, 200).Session
	if session == "" || post("api/status", empty, 200).State != "active" || !app.take.blocked() {
		t.Fatal("claim did not reserve the phone")
	}
	view := map[string]string{"session": session}
	frame := post("api/frame", view, 200)
	post("api/input", map[string]any{"session": session, "action": "text", "text": "안녕하세요", "seq": 1, "screenshot_id": frame.ScreenshotID}, 200)
	if inputs.Load() != 1 || !post("api/release", view, 200).OK || app.take.blocked() {
		t.Fatal("expected a single input and explicit return")
	}
	if post("api/status", empty, 200).State != "idle" {
		t.Fatal("release did not return to idle")
	}

	if s, _ := control(t, newControlServer(t, app), "secret", "POST", "/control/revoke_all", "{}"); s != 200 {
		t.Fatal("revoke failed")
	}
	post("api/status", empty, 401)
	signIn(401)
	post("api/claim", empty, 401)
}
