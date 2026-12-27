package main

import (
	"context"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

// ownerServer serves app over HTTP with the test pairing code.
func ownerServer(t *testing.T, app *App) *httptest.Server {
	t.Helper()
	app.pairingCode = func() (string, error) { return testCode, nil }
	srv := httptest.NewServer(app)
	t.Cleanup(srv.Close)
	return srv
}

// ownerBrowser is a browser that opted in to an owner cookie via OAuth consent.
func ownerBrowser(t *testing.T, srv *httptest.Server) *http.Client {
	t.Helper()
	clientID := registerClient(t, srv, testRedirect)
	form := authorizeForm(clientID, testCode)
	form.Set("remember_owner", "1")
	jar, _ := cookiejar.New(nil)
	c := &http.Client{
		Jar: jar,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	resp, err := c.PostForm(srv.URL+"/oauth/authorize", form)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusFound || ownerCookie(resp) == nil {
		t.Fatalf("owner sign-in via consent: status %d\n%s", resp.StatusCode, body)
	}
	c.CheckRedirect = nil
	return c
}

func getPage(t *testing.T, c *http.Client, u string) (int, string) {
	t.Helper()
	resp, err := c.Get(u)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(b)
}

func postPage(t *testing.T, c *http.Client, u string, form url.Values) (int, string) {
	t.Helper()
	resp, err := c.PostForm(u, form)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(b)
}

func callScriptTool(t *testing.T, app *App, caller rpcCaller, name string, args map[string]any) (map[string]any, bool) {
	t.Helper()
	text, isError := callTool(t, app, withCaller(context.Background(), caller), name, args)
	return decode(t, text), isError
}

func TestPhoneStatusReportsScripts(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	app.scripts.put("one", "", "return 1;", "x")
	text, _ := callTool(t, app, withCaller(context.Background(), fullCaller), "status", nil)
	sc, _ := decode(t, text)["scripts"].(map[string]any)
	if sc["policy"] != nil || sc["saved_count"] != float64(1) || sc["manage_url"] != nil {
		t.Errorf("status.scripts = %v", sc)
	}
}

func TestScriptStoreFileAndLimits(t *testing.T) {
	dir := t.TempDir()
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	st := newScriptStore(filepath.Join(dir, scriptsFileName), clock.now)
	if _, err := st.put("a", "", "// first line\nreturn 1;", "client"); err != nil {
		t.Fatal(err)
	}
	fi, err := os.Stat(filepath.Join(dir, scriptsFileName))
	if err != nil || fi.Mode().Perm() != 0600 {
		t.Fatalf("scripts.json mode = %v (%v)", fi, err)
	}
	re := newScriptStore(filepath.Join(dir, scriptsFileName), clock.now)
	s, ok := re.get("a")
	if !ok || s.Description != "first line" || s.CreatedBy != "client" {
		t.Fatalf("reloaded = %+v", s)
	}
	// Replacing the code retains its history.
	re.recordRun("a")
	clock.t = clock.t.Add(time.Minute)
	s, _ = re.put("a", "new", "return 2;", "client")
	if s.RunCount != 1 || s.CreatedAt == s.UpdatedAt {
		t.Errorf("replaced = %+v", s)
	}
	for i := 1; i < maxSavedScripts; i++ {
		if _, err := re.put("s"+strconv.Itoa(i), "", "return 1;", "c"); err != nil {
			t.Fatalf("put %d: %v", i, err)
		}
	}
	if _, err := re.put("overflow", "", "return 1;", "c"); err == nil {
		t.Error("the store took more than its cap")
	}
	if long := scriptDescription(strings.Repeat("é", 600), ""); len([]rune(long)) != maxScriptDescRunes {
		t.Errorf("description not cut: %d runes", len([]rune(long)))
	}
	// A damaged file is kept aside and the store starts empty.
	bad := filepath.Join(dir, "bad.json")
	os.WriteFile(bad, []byte("{not json"), 0600)
	if st := newScriptStore(bad, clock.now); st.count() != 0 {
		t.Error("damaged file loaded")
	}
	if m, _ := filepath.Glob(bad + ".unreadable-*"); len(m) != 1 {
		t.Error("damaged file not kept aside")
	}
}

func TestHelpWorkflowGuides(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	// Help must work even while another client is using the phone.
	release, _, conflict := app.lease.acquire(rpcCaller{ClientID: "other"}, "run", screenControl)
	if conflict != nil {
		t.Fatal(conflict)
	}
	defer release()

	index, failed := callScriptTool(t, app, fullCaller, "help", nil)
	if failed || testJSONV1(index["namespaces"]) != `["phone","browser","page"]` ||
		testJSONV1(index["guides"]) != `["guide:phone","guide:browser","guide:handoff-and-scripts","guide:ops"]` {
		t.Fatalf("help index = %v", index)
	}
	ctx := withCaller(t.Context(), fullCaller)
	for _, g := range workflowGuides {
		text, failed := callTool(t, app, ctx, "help", map[string]any{"topic": g.Name})
		if failed || text != g.Text {
			t.Errorf("help for %s did not return the embedded guide", g.Name)
		}
	}
	if text, failed := callTool(t, app, ctx, "help", map[string]any{"topic": "  guide:phone  "}); failed || text != phoneWorkflow {
		t.Errorf("help with surrounding whitespace failed: failed=%v", failed)
	}
	for _, topic := range []string{"Guide:phone", "guide:missing", "guide:migration", "guide:../guide"} {
		out, failed := callScriptTool(t, app, fullCaller, "help", map[string]any{"topic": topic})
		if !failed || out["error_code"] != "invalid_args" || out["outcome"] != outcomeNotSent ||
			!strings.Contains(out["error"].(string), "Unavailable topic") {
			t.Errorf("help for %s = %v", topic, out)
		}
	}
	if len(bridge.list()) != 0 || app.browser.active != nil {
		t.Fatal("help accessed a target", bridge.list())
	}
}
