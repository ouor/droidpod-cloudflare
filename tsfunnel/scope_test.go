package main

import (
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestOneGrantForAllPairedClients(t *testing.T) {
	_, _, srv := newTestApp(t)
	for _, scope := range []string{"", "phone:read", "browser:control", "openid profile arbitrary"} {
		id := registerClient(t, srv, testRedirect)
		form := authorizeForm(id, "")
		form.Del("scope")
		if scope != "" {
			form.Set("scope", scope)
		}
		_, page := getPage(t, noRedirect, srv.URL+"/oauth/authorize?"+form.Encode())
		if !strings.Contains(page, "full access") || !strings.Contains(page, "managed browser") || strings.Contains(page, "grant_scope") || strings.Contains(page, "type=\"radio\"") || !strings.Contains(page, "name=\"deny\"") {
			t.Fatal(page)
		}
		form.Set("deny", "1")
		resp, _ := postAuthorize(t, srv, form)
		dest, err := resp.Location()
		if err != nil || dest.Query().Get("error") != "access_denied" || dest.Query().Get("state") != "state-xyz" || dest.Query().Has("code") || ownerCookie(resp) != nil {
			t.Fatal(resp.StatusCode)
		}
		form.Del("deny")
		form.Set("pairing_code", testCode)
		resp, _ = postAuthorize(t, srv, form)
		dest, err = resp.Location()
		if err != nil {
			t.Fatal(err)
		}
		status, out := exchange(t, srv, url.Values{"grant_type": {"authorization_code"}, "code": {dest.Query().Get("code")}, "redirect_uri": {testRedirect}, "client_id": {id}, "code_verifier": {testVerifier}})
		if status != 200 || out["scope"] != oauthScope || mcpStatus(t, srv, out["access_token"].(string)) != 200 {
			t.Fatal(status, out)
		}
	}
}

// A revoked 0.x client, policy and old profile must not participate in pairing.
// The intentionally unreachable Android endpoint also catches any grant RPC.
func TestDevicePairingWithStaleProfile(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "mcp-state.json"), []byte("{\"browser_profile\":\"revoked\",\"script_policy\":\"off\"}"), 0600); err != nil {
		t.Fatal(err)
	}
	app := newApp(dir, "http://127.0.0.1:1/rpc", "secret")
	clock := &fakeClock{t: time.Now()}
	app.now = clock.now
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	defer srv.Close()
	for _, scope := range []string{"browser:control", "default read", "phone:read", ""} {
		c := deviceClient(t, srv, "none")
		poll, form := deviceRequest(t, srv, url.Values{"client_id": {c.ClientID}, "scope": {scope}}, 200)
		page := verifyDevice(t, srv, form, false, 200)
		if strings.Contains(page, "grant_scope") || !strings.Contains(page, "managed browser") {
			t.Fatal(page)
		}
		form.Set("pairing_code", testCode)
		verifyDevice(t, srv, form, true, 200)
		clock.t = clock.t.Add(deviceInterval)
		status, m := exchange(t, srv, poll)
		if status != 200 || m["scope"] != oauthScope {
			t.Fatal(status, m)
		}
		status, body := postMCPBody(t, srv, m["access_token"].(string), scriptCall(1, "return 42"))
		if status != 200 || resultText(t, decode(t, string(body)))["result"] != float64(42) {
			t.Fatal(status, string(body))
		}
		if _, _, err := app.revokeAll(); err != nil {
			t.Fatal(err)
		}
	}
}

func TestClientRevokedDuringPairing(t *testing.T) {
	app, _, srv := newTestApp(t)
	id := registerClient(t, srv, testRedirect)
	form := authorizeForm(id, testCode)
	form.Set("remember_owner", "1")
	app.pairingCode = func() (string, error) {
		app.revokeClient(id)
		return testCode, nil
	}
	resp, _ := postAuthorize(t, srv, form)
	if resp.StatusCode != 400 || resp.Header.Get("Location") != "" || ownerCookie(resp) != nil {
		t.Fatal("revoked client received a redirect or owner session")
	}
}
