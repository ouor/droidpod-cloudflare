package main

import (
	"context"
	"fmt"
	"sync"
	"time"
)

// updateNotice is what the app adds to an answer while there is a newer
// DroidPod release that a client may install or pass on.
type updateNotice struct {
	Current string `json:"current"`
	Latest  string `json:"latest"`
	// BlockedBy is empty, or update_permission_missing.
	BlockedBy string `json:"blocked_by"`
}

// updateNotices tells clients about a new version without being asked: an
// extra text after a successful result, once a day per client and version.
// Most clients read their server's instructions only when they connect, and
// never call status again.
type updateNotices struct {
	mu     sync.Mutex
	notice *updateNotice
	told   map[string]toldAbout
}

type toldAbout struct {
	version string
	at      time.Time
}

const (
	updateNoticeEvery = 24 * time.Hour
	// maxUpdateNoticeClients bounds told; a client that falls out is told again.
	maxUpdateNoticeClients = 200
)

// set keeps what the latest answer of the app said; nil means nothing to tell.
func (u *updateNotices) set(n *updateNotice) {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.notice = n
}

// take returns the notice when clientID is due to hear about it, and counts it as told.
func (u *updateNotices) take(clientID string, now time.Time) *updateNotice {
	u.mu.Lock()
	defer u.mu.Unlock()
	n := u.notice
	if n == nil || n.Latest == "" {
		return nil
	}
	if last, ok := u.told[clientID]; ok && last.version == n.Latest && now.Sub(last.at) < updateNoticeEvery {
		return nil
	}
	if u.told == nil || len(u.told) >= maxUpdateNoticeClients {
		u.told = map[string]toldAbout{}
	}
	u.told[clientID] = toldAbout{n.Latest, now}
	return n
}

// addUpdateNotice appends the notice to a successful tool result.
func (a *App) addUpdateNotice(ctx context.Context, tool string, answer map[string]any) {
	// status has it in its update field, and update is the answer to it.
	if tool == "status" || tool == "update" {
		return
	}
	result, _ := answer["result"].(map[string]any)
	content, _ := result["content"].([]map[string]any)
	caller, ok := callerFromContext(ctx)
	if !ok || len(content) == 0 || result["isError"] == true {
		return
	}
	n := a.updates.take(caller.ClientID, a.now())
	if n == nil {
		return
	}
	text := fmt.Sprintf("Note from DroidPod, not part of the result: version %s is out, this phone runs %s. ", n.Latest, n.Current)
	switch {
	case n.BlockedBy != "":
		text += "Let the user know. " + errorHints[n.BlockedBy]
	default:
		text += "You can install it with update once no task is in progress; the connection then drops for about a minute. Tell the user when you do."
	}
	result["content"] = append(content, map[string]any{"type": "text", "text": text})
}
