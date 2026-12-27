package main

import (
	"errors"
	"log"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"time"
)

// ownerLogin checks the pairing code from a sign-in form, with the same
// attempt limit as the consent page, and starts a session when it matches.
// It returns the status and message to show when it does not.
func (a *App) ownerLogin(w http.ResponseWriter, r *http.Request, cat *catalog, code string) (int, string) {
	gen := a.authGen.Load()
	switch res, wait := a.checkPairingCode(code); res {
	case pairingOK:
		if !a.unlessRevoked(gen, func() { a.issueOwnerSession(w, r, "owner page") }) {
			return http.StatusUnauthorized, ""
		}
		log.Printf("[Owner] signed in on an owner page")
		return 0, ""
	case pairingLocked:
		w.Header().Set("Retry-After", strconv.Itoa(int(wait/time.Second)+1))
		return http.StatusTooManyRequests, cat.Tf("err_pairing_locked", formatWaitWith(cat, wait))
	case pairingUnavailable:
		return http.StatusServiceUnavailable, cat.T("err_pairing_unavailable")
	default:
		log.Printf("[Owner] pairing code mismatch on an owner page")
		return http.StatusUnauthorized, cat.T("err_pairing_mismatch")
	}
}

const (
	ownerCookieName    = "droidpod_owner"
	ownerSessionTTL    = 30 * 24 * time.Hour
	maxOwnerSessions   = 10
	ownerSessionPrefix = "os_"
)

// OwnerSessionRecord is one browser signed in by the owner with a private
// pairing code or a registered passkey. Times are Unix ms.
type OwnerSessionRecord struct {
	CreatedAt  int64  `json:"created_at"`
	LastUsedAt int64  `json:"last_used_at"`
	ExpiresAt  int64  `json:"expires_at"`
	Label      string `json:"label,omitempty"`
}

// purgeOwnerSessionsLocked drops expired sessions and keeps the newest
// maxOwnerSessions. The caller holds a.mu.
func (a *App) purgeOwnerSessionsLocked(now time.Time) {
	ms := now.UnixMilli()
	for k, s := range a.state.OwnerSessions {
		if ms >= s.ExpiresAt {
			delete(a.state.OwnerSessions, k)
		}
	}
	if len(a.state.OwnerSessions) <= maxOwnerSessions {
		return
	}
	keys := make([]string, 0, len(a.state.OwnerSessions))
	for k := range a.state.OwnerSessions {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool {
		si, sj := a.state.OwnerSessions[keys[i]], a.state.OwnerSessions[keys[j]]
		if si.CreatedAt != sj.CreatedAt {
			return si.CreatedAt < sj.CreatedAt
		}
		return keys[i] < keys[j]
	})
	for _, k := range keys[:len(keys)-maxOwnerSessions] {
		delete(a.state.OwnerSessions, k)
	}
}

// requestIsHTTPS reports whether the browser reached us over HTTPS, so the
// cookie can be marked Secure. The public listener (Funnel or tailnet) only
// ever serves HTTPS. Keep the connection marker as an independent check
// through the listener wrapper (connIsTLS). Only a plain-HTTP test server with
// no public base gets a cookie without Secure.
func (a *App) requestIsHTTPS(r *http.Request) bool {
	if strings.HasPrefix(a.publicBase, "https://") || r.TLS != nil || connIsTLS(r.Context()) {
		return true
	}
	return strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https")
}

// unlessRevoked runs fn, the part of an approval that gives access, unless
// Revoke All ran since the caller read gen from authGen, which it does before
// it checks the client or the pairing code. Revoke All takes ownerGate
// exclusively, so it comes either before fn, which then does not run, or after
// it, and then takes away what fn gave.
func (a *App) unlessRevoked(gen uint64, fn func()) bool {
	a.ownerGate.RLock()
	defer a.ownerGate.RUnlock()
	if gen != a.authGen.Load() {
		return false
	}
	fn()
	return true
}

// issueOwnerSession starts an owner session and sets its cookie on w. It is
// called after a pairing code or passkey was verified. On a consent page only
// issue one if the owner ticked remember_owner. The caller runs it in unlessRevoked,
// so a racing Revoke All cannot be outlived by a newly minted session.
func (a *App) issueOwnerSession(w http.ResponseWriter, r *http.Request, label string) {
	if a.isPaused() {
		return
	}
	raw := ownerSessionPrefix + randomB64(32)
	now := a.now()
	a.mu.Lock()
	a.state.OwnerSessions[tokenHash(raw)] = OwnerSessionRecord{
		CreatedAt:  now.UnixMilli(),
		LastUsedAt: now.UnixMilli(),
		ExpiresAt:  now.Add(ownerSessionTTL).UnixMilli(),
		Label:      clipRunes(label, 64),
	}
	a.purgeOwnerSessionsLocked(now)
	_ = a.saveStateLocked()
	a.mu.Unlock()
	a.recordEvent(activityOwnerSignedIn, "", "", "", "")
	http.SetCookie(w, &http.Cookie{
		Name:     ownerCookieName,
		Value:    raw,
		Path:     "/",
		MaxAge:   int(ownerSessionTTL / time.Second),
		HttpOnly: true,
		Secure:   a.requestIsHTTPS(r),
		SameSite: http.SameSiteStrictMode,
	})
}

// ownerSession returns the hash of the owner session the request carries,
// or "" when it has none that is valid. Only a POST notes the session's last
// use (in memory, between saves; it is only shown, never checked): a GET
// changes nothing.
func (a *App) ownerSession(r *http.Request) string {
	c, err := r.Cookie(ownerCookieName)
	if err != nil || !strings.HasPrefix(c.Value, ownerSessionPrefix) || len(c.Value) > 128 {
		return ""
	}
	key := tokenHash(c.Value)
	now := a.now()
	a.mu.Lock()
	defer a.mu.Unlock()
	s, ok := a.state.OwnerSessions[key]
	if !ok || now.UnixMilli() >= s.ExpiresAt {
		return ""
	}
	if r.Method == http.MethodPost {
		s.LastUsedAt = now.UnixMilli()
		a.state.OwnerSessions[key] = s
	}
	return key
}

// ownerSessionValidLocked reports whether the session key is still signed
// in. The caller holds a.mu.
func (a *App) ownerSessionValidLocked(key string) bool {
	if key == "" {
		return false
	}
	s, ok := a.state.OwnerSessions[key]
	return ok && a.now().UnixMilli() < s.ExpiresAt
}

// errOwnerSignedOut refuses an owner form whose session ended (sign-out,
// Revoke All, expiry) while the form was on its way.
var errOwnerSignedOut = errors.New("the owner session has ended")

// asOwner runs fn, a change an owner page asked for, only while session is
// still signed in. The check and the change happen under ownerGate, which
// Revoke All takes exclusively, so a form whose body was still arriving when
// the owner tapped Revoke All changes nothing.
func (a *App) asOwner(session string, fn func() error) error {
	a.ownerGate.RLock()
	defer a.ownerGate.RUnlock()
	a.mu.Lock()
	ok := a.ownerSessionValidLocked(session)
	a.mu.Unlock()
	if !ok {
		return errOwnerSignedOut
	}
	return fn()
}

func (a *App) clearOwnerCookie(w http.ResponseWriter, r *http.Request) {
	http.SetCookie(w, &http.Cookie{
		Name: ownerCookieName, Value: "", Path: "/", MaxAge: -1,
		HttpOnly: true, Secure: a.requestIsHTTPS(r), SameSite: http.SameSiteStrictMode,
	})
}

// endOwnerSessions signs out one session (key) or, with key "", all of them.
func (a *App) endOwnerSessions(key string) (int, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	n := 0
	if key == "" {
		n = len(a.state.OwnerSessions)
		a.state.OwnerSessions = make(map[string]OwnerSessionRecord)
	} else if _, ok := a.state.OwnerSessions[key]; ok {
		delete(a.state.OwnerSessions, key)
		n = 1
	}
	return n, a.saveStateLocked()
}

// ownerSessionCount counts the sessions still signed in. It changes nothing.
func (a *App) ownerSessionCount() int {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.ownerSessionCountLocked()
}

func (a *App) ownerSessionCountLocked() int {
	ms := a.now().UnixMilli()
	n := 0
	for _, s := range a.state.OwnerSessions {
		if ms < s.ExpiresAt {
			n++
		}
	}
	return n
}
