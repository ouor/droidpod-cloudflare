package main

import (
	_ "embed"
	"encoding/json"
	"html/template"
	"net/http"
)

// The viewer's public shell carries no owner, request or screen data. Its
// same-origin status request also works after an external link navigation
// that omitted the SameSite=Strict owner cookie on the initial GET.
//
//go:embed assets/take.html
var takeHTML string

//go:embed assets/take.css
var takeCSS []byte

//go:embed assets/take.js
var takeJS []byte

// Safari can keep a module from an earlier build when the phone is updated.
// Give the embedded JS and CSS a new URL whenever their contents change.
var takeJSVersion = sha256B64(string(takeJS))[:16]
var takeCSSVersion = sha256B64(string(takeCSS))[:16]

var takeTemplate = template.Must(template.New("take").Parse(takeHTML))

func (a *App) handleTakeView(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("Cache-Control", "no-store")
	h.Set("X-Frame-Options", "DENY")
	h.Set("Referrer-Policy", "same-origin")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Cross-Origin-Resource-Policy", "same-origin")
	h.Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; connect-src 'self'; frame-ancestors 'none'; form-action 'none'; base-uri 'none'")
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		h.Set("Allow", "GET, HEAD")
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	var data []byte
	switch r.URL.Path {
	case "/take", "/take/":
		h.Set("Content-Type", "text/html; charset=utf-8")
		h.Set("Vary", "Accept-Language")
		if r.Method == http.MethodHead {
			return
		}
		cat := catalogForRequest(r)
		labels := make(map[string]string)
		for _, k := range []string{
			"take_browser_end", "take_browser_finish", "take_browser_ended", "take_browser_missing", "take_browser_stale", "take_browser_stale_input", "take_browser_decline", "take_browser_declined", "take_browser_no_origin",
			"take_browser_open", "take_browser_limit", "take_browser_no_history", "take_browser_blocked", "take_browser_navigation_failed", "take_browser_privacy", "take_browser_text", "take_browser_confirm", "take_privacy", "take_text", "take_screen",
			"take_return_short", "take_end_short", "take_ts_direct", "take_ts_relay", "take_claim", "take_reconnect", "take_offline", "take_busy", "take_unknown", "take_input_failed",
			"take_expired", "take_guarded", "take_unavailable", "take_code_locked", "take_auth_failed",
			"take_switching", "take_notification", "take_capture_consent", "take_screen_off", "take_locked", "take_accessibility",
			"take_unsupported", "take_limit", "take_connecting", "take_live", "take_sending", "take_end",
			"take_return", "take_browser_check", "take_check", "take_again", "take_confirm", "take_success", "take_ended",
			"err_pairing_mismatch", "err_pairing_unavailable", "err_paused",
		} {
			labels[k] = cat.T(k)
		}
		raw, _ := json.Marshal(labels)
		_ = takeTemplate.Execute(w, struct {
			*catalog
			Labels, JSVersion, CSSVersion string
		}{cat, string(raw), takeJSVersion, takeCSSVersion})
		return
	case "/take/assets/take.css":
		h.Set("Content-Type", "text/css; charset=utf-8")
		data = takeCSS
	case "/take/assets/take.js":
		h.Set("Content-Type", "text/javascript; charset=utf-8")
		data = takeJS
	default:
		http.NotFound(w, r)
		return
	}
	if r.Method == http.MethodGet {
		_, _ = w.Write(data)
	}
}
