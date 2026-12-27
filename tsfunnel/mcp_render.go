package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
)

// errorHints tell the agent what to do next for each error_code.
var errorHints = map[string]string{
	"ime_password":                   "Direct input is disabled for passwords. Ask the user to enter it locally.",
	"unknown_selection":              "Tap inside the text to place the cursor, then try again.",
	"field_changed":                  "Nothing was sent. The field changed before the key was sent; read the screen again and tap the intended field before retrying.",
	"deadline_exceeded":              "Nothing was sent. Retry the call.",
	"ime_unsupported":                "Use a matching editable node or ask the user to edit locally.",
	"stale_screenshot":               "Take a fresh screenshot and use its image coordinates.",
	"file_id_not_found":              "Nothing was transferred. Use a valid inbox file_id from files list, or a fresh file_id from screenshot / POST /files (handles work only for the client that received them and expire after 5 minutes).",
	"file_too_large":                 "Nothing was transferred. Inline Base64 is limited to 700 KiB; use POST /files (up to 8 MiB) then files copy, or GET /files/{id} for downloads.",
	"invalid_file_type":              "Nothing was saved. Use an allowed MIME type whose content matches its magic bytes (gallery: image/jpeg, image/png, image/webp; downloads: also application/pdf, text/plain, text/csv).",
	"checksum_mismatch":              "Nothing was saved. Recompute the lowercase hex SHA-256 of the raw file bytes and retry.",
	"gallery_failed":                 "Nothing was written to the gallery. Retry the same files call; check free storage if it keeps failing.",
	"save_failed":                    "Nothing was written to Downloads. Retry the same files call; check free storage if it keeps failing.",
	"save_unconfirmed":               "The write could not be confirmed. Check the phone or retry with the same operation_id.",
	"insufficient_storage":           "Nothing was written because the phone is out of storage. Free space on the phone and retry.",
	"storage_permission_required":    "Nothing was written. On Android 9 and older DroidPod needs the storage permission: ask the user to grant it in Settings > Apps > DroidPod > Permissions, then retry.",
	"no_screenshot":                  "Take a screenshot with this client before using coord_space \"screenshot\".",
	"no_pinch_area":                  "Center the pinch further from the screen edges and keyboard, or target a larger container.",
	"unsupported":                    "This action is not supported on this device's Android version.",
	"ime_text_incomplete":            "The full text range cannot be checked. A field that already looks empty needs no clearing. Otherwise use a visible editable node or ask the user to edit locally.",
	"ime_text_unavailable":           "The editor cannot provide text for verification. Use a visible editable node or ask the user to edit locally.",
	"sensitive_field":                "Call request_control and let the owner enter sensitive information.",
	"busy":                           "This target is busy. Check status before continuing.",
	"stale_node":                     "Use a node_id from the screen attached to this result.",
	"ambiguous_selector":             "Pick one of candidates[].node_id and call again with node_id.",
	"no_match":                       "Check the attached screen for the exact text, or scroll with until_text.",
	"reached_end":                    "Already at the end in this direction; scroll the other way or look elsewhere.",
	"obscured":                       "Another window covers that point. Dismiss it or wait, then retry.",
	"device_locked":                  "DroidPod never enters a PIN, pattern or password. Ask the user to unlock the phone.",
	"screen_off":                     "Call phone.globalAction with action \"wake\" first.",
	"wake_failed":                    "Ask the user to turn the screen on.",
	"no_focused_field":               "Tap the intended field. Use a candidate node_id only if it identifies that field.",
	"no_ime_action":                  "Click the app's send or search button instead of submit.",
	"node_disabled":                  "The control is disabled; something else on screen must be completed first.",
	"notification_changed":           "Call phone.notifications() again and verify the conversation or button before using a fresh key.",
	"notification_gone":              "Call phone.notifications() again and verify the current notification. A missing key says nothing about a previous attempt.",
	"not_replyable":                  "Open the app to reply instead.",
	"duplicate_suspected":            "Pass allow_duplicate:true only if repeating the message is intended.",
	"in_flight":                      "Repeat the same call shortly to get the first call's result.",
	"ambiguous_app":                  "Call again with one of candidates[].package.",
	"app_not_found":                  "Use phone.apps() to find the package.",
	"deep_link_not_allowed":          "Pass allow_deep_link:true if opening an app link is intended.",
	"accessibility_disabled":         "Check status. If accessibility_configured is true, wait briefly for reconnection. Follow the accessibility issue in issues[] if it persists.",
	"notification_listener_disabled": "Ask the user to enable notification access for DroidPod.",
	"notification_listener_unbound":  "Notification access is granted but Android has not connected the listener. Try again in a few seconds; if it stays, ask the user to turn notification access for DroidPod off and on again.",
	"bridge_unreachable":             "Nothing was sent. The phone app is restarting; retry in a few seconds.",
	"bridge_unverified":              "Nothing was sent. The phone app is restarting; retry in a few seconds. If it keeps failing, ask the user to open the DroidPod app.",
	"blocked_app":                    "This app is protected by Sensitive App Guard in the DroidPod settings on the phone, so its screen is neither read nor touched. Leave it with phone.globalAction home or phone.openApp; only the user can change the setting.",
	"operation_id_conflict":          "Nothing was sent. This operation_id was already used for a different request. Use a new operation_id for each new operation, and repeat an id only to retry the very same call.",
	"blocked_notification":           "A notification from an app protected by Sensitive App Guard is showing (notification shade, lock screen or a banner), so no screenshot is taken. phone.read() still reads this screen with that notification left out. Close the shade or wait for the banner to go, then retry.",
	"protected_ui":                   "Leave this screen with phone.globalAction home or phone.openApp. Its tree can still be read with phone.read(); the pairing code is never included.",
	"update_running":                 "DroidPod is being updated. Wait about a minute, then read status.update. If its state is waiting_for_confirmation, Android is asking on the phone screen: confirm there, or ask the user to.",
	"update_check_failed":            "Nothing was installed. The phone could not reach GitHub; try again later.",
	"update_permission_missing":      "Android does not let DroidPod install its updates yet. Ask the user to open the DroidPod app > Settings > Updates and tap Allow, then call update.",
	"update_cancelled":               "Nothing was installed. The owner paused DroidPod or took this access away while the call ran. Do not start the update again unless the user asks for it.",
	"update_agents_off":              "Nothing was installed. The owner keeps updates to themselves: let the user know that they can update in the DroidPod app.",
	"update_not_official":            "Nothing was installed. This copy does not come from the official releases, so the user has to update it the way they installed it.",
	"paused":                         "DroidPod is paused on the phone. Ask the user to tap Resume in the DroidPod app.",
	"screenshot_consent":             "On Android 10 and older, screenshots need the user's consent in the DroidPod app. Ask the user to open DroidPod on the phone and tap Enable screenshots, then retry. While that consent dialog is showing, remote reads and inputs are refused (protected_ui) until the user answers it.",
	"invalid_args":                   "Check help for method options or tools/list for tool arguments.",
	"wait_timeout":                   "The condition did not hold within timeout_ms. Check the screen or screen_summary for dialogs or an unexpected screen.",
}

// hiddenProtectedNote explains rows that are missing from a tree: content of a
// protected app shown outside its own windows, such as its notifications.
const hiddenProtectedNote = "content of an app protected by Sensitive App Guard (such as its notifications) is on this screen and was left out of the tree."

// blockedScreenNote replaces the tree of a screen an input led into but that
// Sensitive App Guard does not let the client see.
const blockedScreenNote = "this screen belongs to an app protected by Sensitive App Guard and is not shown. Leave it with phone.globalAction home or phone.openApp."

const unknownHint = "The input may have been delivered. Check the screen and status.last_actions before retrying."

// noScreenHints replace the errorHints that point at an attached screen,
// for a result that carries none (return_tree:false, a script step).
var noScreenHints = map[string]string{
	"no_match":   "Use phone.read() for the exact text, or scroll with until_text.",
	"stale_node": "Use phone.read() or phone.find() and use a node_id from it.",
}

// openLockScreenHint replaces the device_locked hint when the phone says that
// its lock screen asks for no credential.
const openLockScreenHint = "This lock screen needs no PIN, pattern or password: call phone.globalAction with action \"wake\" to open it, then retry. If it stays, ask the user to open it."

// hintFor is the hint for code in a result m (which may be nil).
func hintFor(code string, m map[string]any) string {
	if code == "device_locked" && m["credential_required"] == false {
		return openLockScreenHint
	}
	if h, ok := noScreenHints[code]; ok && !hasScreen(m) {
		return h
	}
	return errorHints[code]
}

func hasScreen(m map[string]any) bool {
	if _, ok := m["screen"]; ok {
		return true
	}
	_, ok := m["screen_summary"]
	return ok
}

func addHint(m map[string]any, code string) {
	if _, has := m["hint"]; has {
		return
	}
	if code == "ime_unverified" && m["outcome"] == outcomeUnknown {
		m["hint"] = "Text or selection may have changed. Inspect the field with screenshot before any retry. Repeating append can duplicate text."
	} else if m["outcome"] == outcomeUnknown && code != "in_flight" {
		m["hint"] = unknownHint
	} else if h := hintFor(code, m); h != "" {
		if m["outcome"] == outcomeSent {
			switch {
			case strings.HasPrefix(h, "Nothing was sent. "):
				h = "Earlier inputs were sent; check the screen before retrying. " + strings.TrimPrefix(h, "Nothing was sent. ")
			case strings.HasPrefix(h, "Nothing ran. "):
				h = "Earlier inputs were sent; check the screen before retrying. " + strings.TrimPrefix(h, "Nothing ran. ")
			}
		}
		m["hint"] = h
	}
}

// compactJSON marshals without indentation or HTML escaping: tool results are
// read by a model, where every byte of padding is paid for in tokens.
func compactJSON(v any) []byte {
	var b bytes.Buffer
	enc := json.NewEncoder(&b)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return []byte("null")
	}
	return bytes.TrimRight(b.Bytes(), "\n")
}

var (
	leadKeys = []string{"outcome", "error_code", "error", "hint"}
	tailKeys = []string{"candidates", "screen", "screen_summary"}
)

// marshalResult writes the verdict first and the bulky parts last.
func marshalResult(m map[string]any) string {
	placed := map[string]bool{}
	for _, k := range leadKeys {
		placed[k] = true
	}
	for _, k := range tailKeys {
		placed[k] = true
	}
	var middle []string
	for k := range m {
		if !placed[k] {
			middle = append(middle, k)
		}
	}
	sort.Strings(middle)

	var b bytes.Buffer
	b.WriteByte('{')
	first := true
	for _, group := range [][]string{leadKeys, middle, tailKeys} {
		for _, k := range group {
			v, ok := m[k]
			if !ok {
				continue
			}
			if !first {
				b.WriteByte(',')
			}
			first = false
			b.Write(compactJSON(k))
			b.WriteByte(':')
			b.Write(compactJSON(v))
		}
	}
	b.WriteByte('}')
	return b.String()
}

func field(v any) string {
	if v == nil {
		return "?"
	}
	return fmt.Sprint(v)
}

// renderScreen prints a compact screen: one metadata line, one windows line,
// then the tree the phone already formatted, one node per line.
func renderScreen(sc map[string]any) string {
	var b strings.Builder
	fmt.Fprintf(&b, "screen: package=%s", field(sc["package"]))
	if tp, _ := sc["tree_package"].(string); tp != "" {
		fmt.Fprintf(&b, " tree_package=%s", tp)
	}
	fmt.Fprintf(&b, " screen_on=%s is_locked=%s ime_visible=%s truncated=%s nodes=%s",
		field(sc["screen_on"]), field(sc["is_locked"]), field(sc["ime_visible"]),
		field(sc["truncated"]), field(sc["node_count"]))
	if om, ok := sc["omitted"]; ok {
		fmt.Fprintf(&b, " omitted=%s", field(om))
	}
	hidden, hasHidden := sc["hidden_protected"]
	if hasHidden {
		fmt.Fprintf(&b, " hidden_protected=%s", field(hidden))
	}
	screenErr, _ := sc["error"].(string)
	if screenErr != "" {
		fmt.Fprintf(&b, " error=%s", screenErr)
	}
	if ws, _ := sc["windows"].([]any); len(ws) > 0 {
		b.WriteString("\nwindows:")
		for i, raw := range ws {
			w, _ := raw.(map[string]any)
			if w == nil {
				continue
			}
			if i > 0 {
				b.WriteString(" |")
			}
			fmt.Fprintf(&b, " %s", field(w["type"]))
			if pkg, _ := w["package"].(string); pkg != "" {
				fmt.Fprintf(&b, " %s", pkg)
			}
			if title, _ := w["title"].(string); title != "" {
				fmt.Fprintf(&b, " %q", title)
			}
			if bounds, ok := w["bounds"]; ok {
				b.WriteByte(' ')
				b.Write(compactJSON(bounds))
			}
			if w["active"] == true {
				b.WriteString(" active")
			}
		}
	}
	if tree, _ := sc["tree"].(string); tree != "" {
		b.WriteByte('\n')
		b.WriteString(tree)
	}
	if screenErr == "blocked_app" {
		b.WriteString("\nnote: " + blockedScreenNote)
	}
	if hasHidden {
		b.WriteString("\nnote: " + hiddenProtectedNote)
	}
	return b.String()
}

// renderToolResult turns a bridge result into the tool's text. A result that
// carries an error_code is a tool error.
func renderToolResult(raw json.RawMessage) (string, bool) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		var buf bytes.Buffer
		if json.Compact(&buf, raw) == nil {
			return buf.String(), false
		}
		return string(raw), false
	}
	return renderResultMap(m)
}

func renderResultMap(m map[string]any) (string, bool) {
	isError := false
	if code, _ := m["error_code"].(string); code != "" {
		isError = true
		addHint(m, code)
	}
	screenText := ""
	if sc, ok := m["screen"].(map[string]any); ok {
		if f, _ := sc["format"].(string); f == "json" {
			delete(sc, "format")
		} else {
			screenText = renderScreen(sc)
			delete(m, "screen")
		}
	}
	var parts []string
	if len(m) > 0 {
		parts = append(parts, marshalResult(m))
	}
	if screenText != "" {
		parts = append(parts, screenText)
	}
	return strings.Join(parts, "\n"), isError
}
