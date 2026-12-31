package main

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"net"
	"net/http"
	"sort"
	"strings"
	"time"
)

// The control API is how the Android app manages this process: it lists the
// connected clients, revokes them, pauses the server and hands over webhook
// deliveries. It listens on loopback only and accepts nothing but requests
// sealed with the per-launch LOCAL_SECRET (see locallink.go), so nothing
// reachable through the Funnel or the tailnet can call it, and neither can
// another app on the phone.

const defaultControlAddr = "127.0.0.1:18788"

const pausedMessage = "DroidPod is paused on the device."

type controlClient struct {
	ClientID   string `json:"client_id"`
	ClientName string `json:"client_name"`
	CreatedAt  int64  `json:"created_at"`
}

type controlStatus struct {
	Transport *transportSnapshot `json:"transport,omitempty"`
	// ClientCount counts the clients that hold a token. Registering is open to
	// anyone who can reach the Funnel, so a registration alone is not access.
	ClientCount     int             `json:"client_count"`
	TokenCount      int             `json:"token_count"`
	RegisteredCount int             `json:"registered_count"`
	Clients         []controlClient `json:"clients"`
	PauseEpoch      int64           `json:"pause_epoch"`
	Paused          bool            `json:"paused"`
	// Webhook is the outcome of recent webhook deliveries, for the app's
	// status line. It holds no URL, secret or notification content.
	Webhook webhookStatus `json:"webhook"`
	// Pairing is the state of the wrong-code limiter. The limit is global, so
	// anyone who can reach the consent page can keep it locked; the app shows
	// the lock and lets the owner lift it.
	Pairing controlPairing `json:"pairing"`
	// Tailscale is the live node health (online state, key expiry, runtime
	// auth URL) once tsnet.Up has finished.
	Tailscale *tailscaleHealth `json:"tailscale,omitempty"`
	Scripts   []scriptSummary  `json:"scripts"`
	// OwnerSessionCount is the number of browsers signed in as the owner
	// (/take). Revoke All signs them out too, so the app offers
	// it while any is left even with no client connected.
	OwnerSessionCount int  `json:"owner_session_count"`
	TakeBlocked       bool `json:"take_blocked"`
	PasskeyCount      int  `json:"passkey_count"`
	// Activity is the latest tool call; the log itself is /control/activity.
	Activity activitySummary `json:"activity"`
}

type controlPairing struct {
	// Failures is the number of wrong codes counted at the moment.
	Failures int `json:"failures"`
	// LockedForMS is how much longer pairing stays locked; 0 when it is open.
	LockedForMS int64 `json:"locked_for_ms"`
}

func (a *App) isPaused() bool { return a.paused.Load() }

// setPaused sets the kill switch and reports whether that changed it.
func (a *App) setPaused(paused bool) bool {
	return a.syncPause(paused, nil)
}

// An epoch change survives a pause and resume between two Android polls.
// Serialize cancellation with registration so no old script inherits the new epoch.
func (a *App) syncPause(paused bool, epoch *int64) bool {
	a.runsMu.Lock()
	defer a.runsMu.Unlock()
	changed := a.paused.Swap(paused) != paused
	interrupted := (changed && paused) || (epoch != nil && *epoch != a.pauseEpoch.Load())
	if epoch != nil {
		a.pauseEpoch.Store(*epoch)
	}
	if interrupted {
		a.cancelRunsLocked("", errScriptPaused)
		a.take.mu.Lock()
		dirty := a.dropInvitationsLocked("", false)
		a.take.mu.Unlock()
		a.take.interrupt()
		a.browser.interrupt("")
		if dirty {
			go a.flushInviteEnd()
		}
		a.mu.Lock()
		clear(a.passkeyFlows)
		a.mu.Unlock()
	}
	if !changed {
		return false
	}
	log.Printf("[Control] paused=%v", paused)
	return true
}

// connectedLocked returns the ids of the clients that hold at least one
// token. The caller holds a.mu.
func (a *App) connectedLocked() map[string]bool {
	ids := make(map[string]bool)
	for _, t := range a.state.Tokens {
		ids[t.ClientID] = true
	}
	return ids
}

func (a *App) controlStatus() controlStatus {
	// Before a.mu: the log may be busy writing, and Revoke needs a.mu.
	activity := a.activity.summary()
	a.mu.Lock()
	defer a.mu.Unlock()
	st := controlStatus{
		TokenCount:      len(a.state.Tokens),
		RegisteredCount: len(a.state.Clients),
		Clients:         []controlClient{},
		PauseEpoch:      a.pauseEpoch.Load(),
		Paused:          a.isPaused(),
		Webhook:         a.webhooks.snapshot(),
		Activity:        activity,
	}
	if wd := a.watchdog.Load(); wd != nil {
		st.Tailscale = wd.snapshot()
	}
	if stats := a.transport.Load(); stats != nil {
		st.Transport = stats.snapshot()
	}
	st.Pairing = a.pairingStatusLocked()
	st.TakeBlocked = a.take.blocked()
	if a.state.Passkeys != nil {
		st.PasskeyCount = len(a.state.Passkeys.Keys)
	}
	st.OwnerSessionCount = a.ownerSessionCountLocked()
	if a.scripts != nil {
		st.Scripts = a.scripts.list()
	}
	for id := range a.connectedLocked() {
		c := controlClient{ClientID: id, ClientName: id}
		if rec, ok := a.state.Clients[id]; ok {
			c.CreatedAt = rec.CreatedAt
			if rec.ClientName != "" {
				c.ClientName = rec.ClientName
			}
		}
		st.Clients = append(st.Clients, c)
	}
	sort.Slice(st.Clients, func(i, j int) bool {
		if st.Clients[i].CreatedAt != st.Clients[j].CreatedAt {
			return st.Clients[i].CreatedAt < st.Clients[j].CreatedAt
		}
		return st.Clients[i].ClientID < st.Clients[j].ClientID
	})
	st.ClientCount = len(st.Clients)
	return st
}

var errTakeEnd = errors.New("could not end owner turn")

// revokeAll drops every client registration, access and refresh token,
// pending authorization code, and owner browser session in one step, so nothing issued before the call
// works after it. It reports how many connected clients and tokens were cut
// off. Errors report failure to end the owner turn or persist the reset (the
// in-memory state is cleared either way). Every in-flight MCP request and
// script is cancelled, and an owner-page change still on its way is refused
// (ownerGate).
func (a *App) revokeAll() (clients, tokens int, err error) {
	a.ownerGate.Lock()
	a.take.interrupt()
	defer a.ownerGate.Unlock()
	a.mu.Lock()
	a.authGen.Add(1)
	clients = len(a.connectedLocked())
	tokens = len(a.state.Tokens)
	a.state.Clients = make(map[string]OAuthClient)
	a.state.Tokens = make(map[string]TokenRecord)
	clear(a.devices)
	a.authCodes = make(map[string]AuthCodeRecord)
	a.state.OwnerSessions = make(map[string]OwnerSessionRecord)
	a.passkeyFlows = nil
	a.state.Passkeys = nil
	err = a.saveStateLocked()
	a.mu.Unlock()
	a.cancelRuns("")
	a.browser.interrupt("")
	if a.lease != nil {
		a.lease.clear()
	}
	a.revokeBrowser("")
	if a.take.blocked() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		// An unbound take_end ends either kind of local hold.
		raw, callErr := a.callPhoneRPC(ctx, "take_end", nil)
		var ended struct {
			OK bool `json:"ok"`
		}
		if callErr == nil && json.Unmarshal(raw, &ended) == nil && ended.OK {
			a.take.mu.Lock()
			if a.finishTakeLocked(nil) != "" {
				err = errors.New("could not persist end of owner turn")
			}
			a.take.mu.Unlock()
		} else if err == nil {
			err = errTakeEnd
		}
	}
	a.recordEvent(activityAllRevoked, "", "", "", "")
	return clients, tokens, err
}

// revokeClient drops one client's registration, access/refresh tokens, pending
// authorization codes, and active screen lease without disturbing other clients.
func (a *App) revokeClient(clientID string) (found bool, tokens int, err error) {
	a.mu.Lock()
	client, hadClient := a.state.Clients[clientID]
	delete(a.state.Clients, clientID)
	for tok, rec := range a.state.Tokens {
		if rec.ClientID == clientID {
			delete(a.state.Tokens, tok)
			tokens++
		}
	}
	hadCode := false
	for key, g := range a.devices {
		if g.clientID == clientID {
			delete(a.devices, key)
		}
	}
	for code, rec := range a.authCodes {
		if rec.ClientID == clientID {
			delete(a.authCodes, code)
			hadCode = true
		}
	}
	found = hadClient || tokens > 0 || hadCode
	if found {
		err = a.saveStateLocked()
	}
	a.mu.Unlock()
	// Its scripts and requests in flight stop where they stand.
	a.cancelRuns(clientID)
	a.browser.interrupt(clientID)
	if a.lease != nil {
		a.lease.clearOwner(clientID)
	}
	if found {
		a.take.interruptClient(clientID)
		a.revokeBrowser(clientID)
		a.recordEvent(activityClientRevoked, clientID, client.ClientName, "", "")
	}
	return found, tokens, err
}

func writeControlJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (a *App) controlHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/control/funnel-check", a.controlFunnelCheck)
	mux.HandleFunc("/control/status", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		writeControlJSON(w, http.StatusOK, a.controlStatus())
	})
	mux.HandleFunc("/control/revoke", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		var body struct {
			ClientID string `json:"client_id"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&body); err != nil {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "client_id is required"})
			return
		}
		clientID := strings.TrimSpace(body.ClientID)
		if clientID == "" {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "client_id is required"})
			return
		}
		found, tokens, err := a.revokeClient(clientID)
		if !found {
			writeControlJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "client_not_found"})
			return
		}
		log.Printf("[Control] revoke: client=%s tokens=%d", clientID, tokens)
		if err != nil {
			log.Printf("[Control] revoke could not persist state: %v", err)
			writeControlJSON(w, http.StatusInternalServerError, map[string]any{
				"ok": false, "error": "persist_failed", "client_id": clientID, "revoked_tokens": tokens,
			})
			return
		}
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "client_id": clientID, "revoked_tokens": tokens})
	})
	mux.HandleFunc("/control/revoke_all", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		clients, tokens, err := a.revokeAll()
		log.Printf("[Control] revoke_all: %d clients, %d tokens", clients, tokens)
		if err != nil {
			code := "persist_failed"
			if errors.Is(err, errTakeEnd) {
				code = "take_end_failed"
			}
			log.Printf("[Control] revoke_all: %s", code)
			writeControlJSON(w, http.StatusInternalServerError, map[string]any{
				"ok": false, "error": code, "auth_gen": a.authGen.Load(), "revoked_clients": clients, "revoked_tokens": tokens,
			})
			return
		}
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "auth_gen": a.authGen.Load(), "revoked_clients": clients, "revoked_tokens": tokens})
	})
	mux.HandleFunc("/control/pause", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		var body struct {
			Paused *bool  `json:"paused"`
			Epoch  *int64 `json:"pause_epoch"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&body); err != nil || body.Paused == nil {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "paused (boolean) is required"})
			return
		}
		// The app repeats its setting on every poll that finds it different,
		// and hands it to a new process at launch; only a change is recorded.
		if changed := a.syncPause(*body.Paused, body.Epoch); changed {
			kind := activityResumed
			if *body.Paused {
				kind = activityPaused
			}
			a.recordEvent(kind, "", "", "", "")
		}
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "paused": a.isPaused()})
	})
	mux.HandleFunc("/control/pairing_unlock", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		failures := a.unlockPairing()
		a.recordEvent(activityPairingUnlocked, "", "", "", "")
		log.Printf("[Control] pairing unlocked (wrong codes cleared: %d)", failures)
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "cleared_failures": failures})
	})
	mux.HandleFunc("/control/take-end", a.controlTakeEnd)
	mux.HandleFunc("/control/browser-local", a.controlBrowserLocal)
	mux.HandleFunc("/control/browser-ended", a.controlBrowserEnded)
	mux.HandleFunc("/control/webhook", a.handleControlWebhook)
	mux.HandleFunc("/control/script-stop", func(w http.ResponseWriter, r *http.Request) {
		if !readControlBody(w, r, &struct{}{}) {
			return
		}
		n := a.cancelRunsWithCause("", errOwnerStop)
		writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "stopped": n})
	})
	mux.HandleFunc("/control/script-delete", a.controlScriptDelete)
	mux.HandleFunc("/control/script-get", a.controlScriptGet)
	mux.HandleFunc("/control/activity", a.controlActivity)
	mux.HandleFunc("/control/activity-clear", a.controlActivityClear)
	mux.HandleFunc("/control/network", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
			return
		}
		var body struct {
			Ifaces       string `json:"ifaces"`
			DefaultIface string `json:"default_iface"`
			DNS          string `json:"dns"`
			Online       *bool  `json:"online"`
			Validated    bool   `json:"validated"`
			Reason       string `json:"reason"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&body); err != nil {
			writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid_json"})
			return
		}
		online := true
		if body.Online != nil {
			online = *body.Online
		}
		rctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
		a.net.changes.Add(1)
		a.net.validated.Store(online && body.Validated)
		rebound, err := a.net.applyUpdate(rctx, body.Ifaces, body.DefaultIface, body.DNS, online, strings.TrimSpace(body.Reason))
		cancel()
		if rebound {
			if wd := a.watchdog.Load(); wd != nil {
				wd.recheckSoon()
			}
		}
		resp := map[string]any{
			"ok":      err == nil,
			"online":  online,
			"rebound": rebound,
		}
		if err != nil {
			resp["error"] = err.Error()
			writeControlJSON(w, http.StatusBadGateway, resp)
			return
		}
		writeControlJSON(w, http.StatusOK, resp)
	})
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		writeControlJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "not_found"})
	})

	// Fail closed: only a request sealed with the link secret reaches the mux,
	// and without a configured secret nothing does.
	return a.link.handler(mux)
}

// loopbackAddr rejects a control address that would be reachable from
// anywhere but this device.
func loopbackAddr(addr string) error {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return err
	}
	if ip := net.ParseIP(host); ip == nil || !ip.IsLoopback() {
		return errors.New("LOCAL_CONTROL_ADDR must be a loopback IP address, got " + host)
	}
	return nil
}

// serveControl keeps the control API up for the life of the process. The
// port can still be held for a moment by the instance this one replaces, so
// a failed bind is retried instead of being fatal.
func (a *App) serveControl(addr string) {
	if err := loopbackAddr(addr); err != nil {
		log.Printf("[Control] disabled: %v", err)
		return
	}
	srv := &http.Server{Handler: a.controlHandler(), ReadHeaderTimeout: 5 * time.Second}
	lastErr := ""
	for {
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			if msg := err.Error(); msg != lastErr {
				lastErr = msg
				emit("CONTROL_LISTEN_FAILED")
				log.Printf("[Control] listen %s failed, retrying: %v", addr, err)
			}
			time.Sleep(2 * time.Second)
			continue
		}
		emit("CONTROL_LISTENING=%s", addr)
		err = srv.Serve(ln)
		log.Printf("[Control] stopped: %v", err)
		lastErr = ""
		time.Sleep(time.Second)
	}
}

// readControlBody decodes a small JSON body of a POST to the control API.
func readControlBody(w http.ResponseWriter, r *http.Request, v any) bool {
	if r.Method != http.MethodPost {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return false
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(v); err != nil {
		writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid_json"})
		return false
	}
	return true
}

// writeScriptStoreError answers a failed script change.
func writeScriptStoreError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errScriptNotFound):
		writeControlJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "script_not_found"})
	case errors.Is(err, errScriptChanged):
		writeControlJSON(w, http.StatusConflict, map[string]any{"ok": false, "error": "script_changed"})
	default:
		writeControlJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "persist_failed"})
	}
}

// controlScriptDelete deletes a saved script: {name, code_hash}, bound to the
// version the app showed.
func (a *App) controlScriptDelete(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Name     string `json:"name"`
		CodeHash string `json:"code_hash"`
	}
	if !readControlBody(w, r, &body) {
		return
	}
	if body.CodeHash == "" {
		writeControlJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "code_hash_required"})
		return
	}
	if err := a.scripts.deleteIfHash(body.Name, body.CodeHash); err != nil {
		writeScriptStoreError(w, err)
		return
	}
	a.recordEvent(activityScriptDeleted, "", "", body.Name, "")
	log.Printf("[Control] deleted a saved script")
	writeControlJSON(w, http.StatusOK, map[string]any{"ok": true})
}

// controlScriptGet returns one saved script with its code, for the app to
// show the owner: {name}.
func (a *App) controlScriptGet(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Name string `json:"name"`
	}
	if !readControlBody(w, r, &body) {
		return
	}
	s, ok := a.scripts.get(body.Name)
	if !ok {
		writeControlJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "script_not_found"})
		return
	}
	writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "script": s, "code_hash": s.version()})
}
