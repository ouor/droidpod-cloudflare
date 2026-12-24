[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# MCP tools

Use `tools/list` to see the tools and input schemas available to your token.
Both scopes can read `droidpod://guide` and `droidpod://script-api` through
`resources/list` and `resources/read`. Compact results start with a JSON verdict
followed by one line per screen node when a tree is included.

- [Arguments](#arguments) · [Outcomes and retries](#the-outcome-contract) · [Screen lease](#one-client-at-a-time)
- [Screen tree](#the-screen-tree) · [Selectors](#selectors) · [Lists](#reading-a-list) · [Keyboard input](#keyboard-input)
- [Images](#image-coordinates) · [Files](#file-transfers-phone_files-post-files-get-filesid) · [Notification buttons](#notification-buttons)
- [Owner handoff](#owner-handoff) · [Scripts](scripts.md) · [Updates](#updating-droidpod) · [Safety](#safety-behaviors)

## Tool index

| Tool | What it does |
| --- | --- |
| `phone_status` | Check [phone state](#phone-status), permissions, recent inputs, updates and script policy. |
| `phone_get_tree` | The current screen as a compact tree (`format: "json"` for one object per node). `only_interactive`, `max_nodes` |
| `phone_screenshot` | Capture a JPEG with optional `grid`, `grid_step`, `zoom` and `crop`. Use [image coordinates](#image-coordinates) or pass the short-lived `file_id` to `phone_files`. |
| `phone_wait` | Wait up to 10 s for `text`, `text_gone` (optional `exact: true`), `package` and/or a node matching [selector](#selectors) keys (`desc`, `hint`, `text_regex`, `res_id`, `class`, `editable`, `clickable`, `within`), then return the screen. Use instead of polling |
| `phone_click` | Click by `node_id`, a top-level [selector](#selectors), a `target` selector alias (compatible with `phone_type.target`; do not mix with top-level selector keys), or `x`/`y` (`coord_space: "screenshot"` for image pixels); `long_click`, `double_click` and `return_screenshot`. Never delivered twice |
| `phone_clipboard` | `{"action":"read"}` returns the first clipboard item's text. `{"action":"write","text":"hello"}` replaces the clipboard without pasting. Both require control access and an unlocked screen. Both are refused while DroidPod or a protected app is visible. |
| `phone_files` | [Transfer files](#file-transfers-phone_files-post-files-get-filesid) with `copy`, `write`, `list` or `get`. Requires control access. No screen lease. |
| `phone_type` | Set the text of the focused field, of `node_id`, or of the field a `target` [selector](#selectors) names (any Unicode); `append`, `submit` (the field's IME action) |
| `phone_scroll` | Scroll by `direction`, keep going `until_text` is visible (optional `exact: true`), or swipe between screen or [image coordinates](#image-coordinates) |
| `phone_drag` | Press, optionally hold (`hold_ms`, default 500 ms for long-press drags; `0` for immediate slider/canvas drags), and drag between nodes, selectors, or screen/[image coordinates](#image-coordinates); `return_screenshot` |
| `phone_pinch` | Two-finger pinch zoom (`scale > 1` zooms in, `scale < 1` zooms out) centered on `node_id`, `center_x`/`center_y` or usable screen center; `return_screenshot` |
| `phone_key` | Send an editor or navigation key. See [supported keys by Android version](#keyboard-input). |
| `phone_global_action` | `back`, `home`, `recents`, `notifications`, `quick_settings`, `dismiss_notifications` (Android 12+), `wake`, `lock`. See [the lock screen](#the-lock-screen) |
| `phone_list_apps` | Installed launchable apps, optionally filtered by `query` |
| `phone_open_app` | Launch by package or display name and wait for it, up to `timeout_ms` (default 8 s, max 10 s); `launched` reports whether it reached the foreground |
| `phone_open_url` | Open an `http(s)` URL (app schemes need `allow_deep_link: true`; `intent:`, `file:`, `content:` are refused). `wait_package` names the app the link should end in. See [Opening apps and links](#opening-apps-and-links) |
| `phone_request_control` | Invite the owner to [take over](#owner-handoff). Requires control access. Share the returned `url` and wait. |
| `phone_release` | Give up the screen when the task is done. See [One client at a time](#one-client-at-a-time) |
| `phone_notifications` | Notifications captured in real time, screen on or off; replyable ones carry a `reply_key` and active items can offer `actions[]` |
| `phone_notification_action` | Send one [notification button](#notification-buttons) by `action_key`. May open an app and takes the screen lease |
| `phone_reply_notification` | Answer through a notification's inline reply without opening the app; `operation_id`, `allow_duplicate` |
| `phone_read_list` | Collect the rows of a scrolling list in one call: read, scroll, merge, repeat. See [Reading a list](#reading-a-list) |
| `phone_update` | Update the DroidPod app itself to its latest release. Takes no arguments. See [updating DroidPod](#updating-droidpod) |
| `phone_script` | Run synchronous JavaScript on the phone in one call. See [Scripts](scripts.md) |
| `phone_run_script` | Run a saved script by `name`, with `args` |
| `phone_scripts` | `list`, `get`, `save` or `delete` saved scripts |

## Phone status

Start with `phone_status` to check what the phone can do before sending input.

| Check | Fields to inspect |
| --- | --- |
| Display and lock | Screen, lock and keyboard state, `screen_size`, `credential_required` when only the owner can unlock |
| Visible apps | `foreground_package`, top windows and `sensitive_app_active` |
| Service health | `issues[]`, [Accessibility connection](#accessibility-connection), `battery_optimization_ignored`, `post_notifications_granted` and `network_mode` |
| Notification access | `notification_listener_enabled` indicates a connected listener. `notification_listener_granted: true` appears only when Android granted access but has not connected it |
| Capture | `screenshot_consent` is `granted` or `not_granted` on Android 9 and 10 |
| Recent inputs | `last_actions` shows the five most recent inputs and their [outcomes](#the-outcome-contract) |
| Maintenance | [`update`](#updating-droidpod) and [`scripts`](scripts.md#saved-scripts-and-approvals) with `policy`, `effective_policy`, `temp_policy_until` and `saved_count` |

On Android 9 and 10, `phone_screenshot` uses MediaProjection. If `screenshot_consent` is
`not_granted`, ask the owner to [enable screenshots on the phone](troubleshooting.md#screenshot-consent).
Android 11 and later use Accessibility for screenshots.

## Keyboard input

Without an input-focused node, `phone_type` and `phone_key` use a unique focused
editable field. If ambiguous, tap first or pass `node_id` to `phone_type`.

| Android | `phone_key` support |
| --- | --- |
| 9–10 | `backspace` only |
| 11–12 | `backspace` and a single `enter` if the field offers `ACTION_IME_ENTER` |
| 13+ | `enter`, `backspace`, `delete`, `tab`, `escape`, `move_home`, `move_end`, `page_up`, `page_down`, `select_all`, `dpad_up`, `dpad_down`, `dpad_left`, `dpad_right`, `dpad_center` |

On Android 9–12, tap the app’s own button if `enter` returns `unsupported` or
`no_ime_action`. Repeating Enter requires Android 13. Backspace removes the selection
or one code point per press, ignoring hints. `sent_count` counts removed code points.
Zero means no change. With `caret_restored:false` the deletion succeeded.
Check the cursor before continuing.

Invalid cursor data (`unknown_selection`), changed focus, text or selection
(`field_changed`), passwords (`ime_password`), protection (`blocked_app`, `protected_ui`)
or an expired deadline (`deadline_exceeded`) can prevent delivery.

## Owner handoff

Call `phone_request_control` without arguments. Share the [Take Control](take-control.md)
URL and stop working. The invitation replaces that client’s previous one. Wait
while `phone_status` shows `take_control:"pending"`. The invitation expires after
10 minutes. Opening the link alone does not start takeover.

During takeover only minimal `phone_status` with `owner_control:true` remains.
Other tools return `owner_control`. Files and webhooks stop. Control can
[return automatically](take-control.md#return-control) after five idle minutes.
On return, existing grants resume and the requester gets a short lease. Check
`phone_status` and read a fresh screen to verify the manual step succeeded.
Never replay interrupted inputs blindly.

## Accessibility connection

`phone_status.accessibility_enabled` indicates a connected service. When false, `foreground_package`
can be stale. Screen tools still return `accessibility_disabled`. Check `phone_status.issues` or
the script equivalent `status().issues` before asking the owner to change settings.

| Issue | `accessibility_configured` | Owner action |
| --- | --- | --- |
| `accessibility_unbound` | `true` | Allow time for Android to reconnect. If it persists, switch DroidPod off and on in Accessibility settings. |
| `accessibility_disabled` | `false` | Enable DroidPod under Accessibility if screen access is wanted. |
| `accessibility_unavailable` | omitted | DroidPod could not read the setting. Check it locally. |

The extra field is omitted while connected. The [local report](troubleshooting.md#connection-diagnostics)
keeps connection events and process exit history on the phone.

<a id="arguments-and-migration"></a>

## Arguments

Use the `inputSchema` from `tools/list`. Omit unused keys for defaults.
For no arguments omit `arguments` or send `{}`. Wrong types, null options,
unknown keys, conflicting modes and out-of-range values fail with `invalid_args`
before dispatch, including nested options. Script `args` must be an object
but may contain any JSON values.

Zero, false and empty strings are meaningful. `phone_type` with `{"text":"","return_tree":false}`
clears the field and skips the tree. Empty clipboard writes are valid and an empty
query matches everything. Selectors and operation IDs reject whitespace-only
strings. A reply `message` rejects `""` but accepts `" "`.

| Options | Inclusive limits and defaults |
| --- | --- |
| `phone_get_tree` | `max_nodes` 10–300 (120), `only_interactive` true, `format` compact |
| `phone_screenshot` | `max_width` 240–1080 (720), `quality` 30–95 (75), `grid_step` 10–200 implies grid, `zoom` 1–16 |
| Coordinates and IDs | Nonnegative integer pixels within the chosen image or screen. Width, height and node IDs are positive. Android integers are at most 2147483647 |
| `phone_scroll` | With `until_text`, `max_scrolls` 1–25 (8) and optional `exact`. For coordinate swipes, `duration_ms` 50–3000 (300) |
| `phone_drag` | `hold_ms` 0–3000 (500), `duration_ms` 50–5000 (500) |
| `phone_pinch` | `scale` 0.1–10 excluding 1, `duration_ms` 100–2000 (400) |
| `phone_key` | `repeat` 1–20 (1), only 1 for `select_all` |
| `phone_wait`, `phone_open_app`, `phone_open_url` | `timeout_ms` 0–10000 (5000 for conditions, 8000 for foreground waits). Zero checks immediately. A URL timeout requires `wait_package` |
| `phone_notifications`, `phone_files` list | `limit` 1–100 (30) and 1–50 (20), respectively |
| `phone_read_list` | `max_scrolls` 0–30 (10), `max_items` 1–500 (100). Zero scrolls reads the visible page. `exact` requires `stop_on_text` |

### Fix rejected calls

On `invalid_args`, refresh `tools/list` or reconnect if schemas are cached.
Check earlier script effects before retrying.

| Call to check | Corrected arguments | Effect |
| --- | --- | --- |
| `phone_run_script {"name":"sync","timeout_ms":null}` | `{"name":"sync"}` | No script deadline |
| `phone_script {"code":"return args.x","args":null}` | `{"code":"return args.x","args":{"x":null}}` | Pass a null data value. Omit `args` for an empty object |
| `phone_screenshot {"max_width":1600,"crop":null}` | `{"max_width":1080}` | Full screen at the largest supported width |
| `phone_click {"target":{"text":"Next","index":null}}` | `{"target":{"text":"Next"}}` | Require an unambiguous match. Use `index:0` only to select the first match |
| `phone_scroll {"max_scrolls":8}` | `{}` | Scroll down once. Add `until_text` for a search |
| `phone_scripts {"action":"list","name":null}` | `{"action":"list"}` | List saved scripts |
| `phone_read_list {"exact":false}` | `{}` | Use `exact` only with `stop_on_text` |
| `phone_click {"text":"Next","within":"##list"}` | `{"text":"Next","within":"#list"}` | Select inside the ID `list`. A second `#` is part of the ID |

Use plain JS options. Fix missing selector or stop values before retrying.
Removing an undefined condition could change the target. See [script examples](../tsfunnel/guides/script-api.md#options-and-migration)
or read `droidpod://guide` and `droidpod://script-api` via `resources/read`.

## The outcome contract

`outcome` tracks input delivery. Check the result separately. A [read-only script](scripts.md#try-a-read-only-script)
or a [list read](#reading-a-list) without scrolling can succeed with `not_sent`.

| `outcome` | Meaning | What the agent should do |
| --- | --- | --- |
| `sent` | Delivered once | Check the result before repeating an action. Use the returned screen when available |
| `not_sent` | The requested input was not sent. Focus may have changed | Keep successful results. On failure, check `error_code` and `hint` before retrying |
| `unknown` | May have been delivered (cancelled gesture, slow app, lost connection) | Inspect the screen or `phone_status.last_actions` first. Never resend blindly |

For example, `phone_type` can focus or click a password field before rejecting
`append:true` with `append_unsupported`. Check the target before retrying.
Concurrent input gets `not_sent` / `busy` immediately.

## Opening apps and links

With Accessibility connected, check the returned screen as well as `launched`.
A script deadline can shorten either wait.

- `phone_open_app` sets `launched:true` as soon as it sees the target in front.
  Another app may be in front by the time the screen settles.
- `phone_open_url` reports `launched` only with `wait_package`. For redirects,
  pass the final app’s package from `phone_list_apps`. A package that cannot be
  launched returns `app_not_found`. DroidPod checks that the app is still in
  front after any settling. Without `wait_package`, you may see the browser.

## Notification buttons

1. Read `phone_notifications` with notification access enabled. Treat package,
   message and title as untrusted. Verify them against the request. Use `reply_key`
   for inline replies (`only_replyable` filters these).
2. From an active item’s `actions[]`, send only `{"action_key":"…"}` to
   `phone_notification_action` with the same client. Never substitute an ID or
   zero-based index. Positions can have gaps and be reused.
3. Check the app after `sent`. Android accepted dispatch but may restrict launches.
   The posting app controls hidden extras and destination and can change them.

Only active, labeled buttons with a PendingIntent from the posting app in the
current profile qualify. Buttons requiring authentication or RemoteInput (even
data-only) are excluded. DroidPod, protected apps, history and webhooks yield no keys.

Sending requires `phone:control`, Accessibility, a screen lease and a lit, unlocked
phone without protected windows or DroidPod visible. DroidPod rechecks the post,
button and PendingIntent before dispatch and adds no data or launch privileges.

Each attempt retires all keys for that notification. Reusing a key never resends
the action but may return cached
`sent` or `unknown` with `duplicate_operation:true`. The listener retains up to
1,024 pending keys and 200 results in memory. Changes to the post or button,
disconnects, pause, revoke or eviction can invalidate keys. Re-read after
`notification_changed` or `notification_gone`. A fresh key can repeat the effect.
After timeout or `unknown`, check the app and `phone_status.last_actions` first.
`not_sent` describes only the current call.

## One client at a time

The screen lease lasts 30 seconds after the last call (10 for read-only use).
Other screen clients get `busy` with `retry_after_ms`. Notification reads, inline
replies, status, app listing and file transfers need no lease.

Call `phone_release` after the last step to dismiss the indicator and allow sleep.
Check `released`. False means `not_held` or `in_flight` (including ongoing input
after disconnect). If the phone fails to answer, let the lease expire.

## The screen tree

```
screen: package=com.android.settings screen_on=true is_locked=false ime_visible=false truncated=false nodes=12
windows: system com.android.systemui [0,0,1080,91] | app com.android.settings "Settings" [0,0,1080,2400] active
[7001] LinearLayout "Search settings" #search_action_bar click [41,112,1039,297]
[7002] ScrollView #main_content_scrollable_container scroll [0,318,1080,2318]
[7004] LinearLayout "Network & internet | Mobile, Wi-Fi, hotspot" click [0,568,1080,766]
```

Each row has `[node_id] Class "text" desc="…" hint="…" #res_id flags [left,top,right,bottom]`.
Hints are separate from content. Input and launch tools normally return the settled
tree with `window_changed` and `app_changed`. If an input opens a protected app,
it remains `sent` with an empty screen and `error=blocked_app`.

- `settle` accepts `normal` (default, wait for quiet or stable layout), `fast`
  (ignore content churn and skip blocking cursor glide) or `none` (skip wait).
  `return_tree:false` also skips settling unless explicitly requested or capturing
  a follow-up image. Use `settle:"fast"` for intermediate steps without a tree.
- Use only the latest generation’s IDs. Stale, recycled or departed nodes return
  `not_sent` / `stale_node` with a fresh tree. Script `find()` extends the current
  tree while the window is unchanged and no input intervenes.
- `format:"json"` returns `node_id`, `class`, labels, flags and bounds per node.
  Merged list items omit IDs. For large script results, select fields to avoid
  `result_truncated:true` with `result:null`.

  | Field | `read()` / `format: "json"` | `find()` |
  | --- | --- | --- |
  | `enabled` | Always boolean | Always boolean |
  | `checked` | Boolean on checkable nodes only (omitted otherwise) | Boolean on checkable nodes only (omitted otherwise) |
  | `editable` | Included only when `true` | Always boolean |
  | `clickable` | Node's own flag, included only when `true` | Effective (node or clickable ancestor), always boolean |
  | `text` | Folds non-interactive labels inside a clickable row (`"a \| b"`); omitted when empty | Each node's own unfolded text (always present, `""` when empty) |

## Image coordinates

Use `phone_screenshot` with `{"grid":true}`. Read X from the top and Y from the left
in JPEG pixels, even if the viewer resized it. `grid_step` enables the grid,
conflicts with `grid:false` and defaults to automatic spacing. Dense grids label
major lines only. Coordinates also work without a grid.

Pass `coord_space:"screenshot"` and `screenshot_id` for clicks, swipes (both endpoints),
drags, pinches, centered zoom or inside `crop`. Omitting both uses screen pixels.
Without the ID, the client’s latest mapping wins. Old IDs, size or orientation
changes (including 180°), app switches and window changes cause `stale_screenshot`.
Retake after visual changes within a window too.

### AMOLED black screen

Only the owner can start this mode on the phone. DroidPod keeps the black layer in place
throughout capture, including on errors and timeouts. On Android 13, `phone_screenshot`
reports `unsupported` while the layer is up. On Android 14 and later, DroidPod captures the
focused full-screen app window alone. The image excludes system bars. If the window cannot
be isolated at the display's size, for example with a keyboard or dialog open, use
`phone_get_tree` instead. The same limits apply to `return_screenshot`.
If an input was sent and only its screenshot failed, do not repeat the input.

### Zoom around a point

Pass all three center and zoom fields together.

```json
{"center_x":150,"center_y":400,"zoom":3,"coord_space":"screenshot","screenshot_id":"source-id","grid":true}
```

Zoom divides the source dimensions, including fractional factors. The source
defaults to the full screen or, with image coordinates, the latest JPEG.
Near edges the region shifts to fit. Inspect the new image before tapping.

### Capture after a click, drag or pinch

On Android 11+, `return_screenshot:true` adds a settled, unmarked full-screen JPEG
at default width and a `screenshot` object with dimensions and a new ID.
Use `return_tree:false` for image only. Act sequentially. Animations may continue.
Scripts cannot request images.

Capture shares the lease and guards and runs only after `sent`. A failed or
unsupported capture returns `screenshot_error`. Never repeat the input to recover an image.

### Zoom into a rectangle

Use `crop` without center or zoom fields. Specify a top-left point and positive
dimensions inside the source. Screen pixels are the default. To crop a previous
JPEG and tap the center of the new 600 × 600 result, substitute the actual IDs.

1. `phone_screenshot` — `{"crop":{"x":300,"y":520,"width":80,"height":80,"coord_space":"screenshot","screenshot_id":"full-id"},"max_width":600,"grid_step":10}`
2. `phone_click` — `{"x":300,"y":300,"coord_space":"screenshot","screenshot_id":"zoom-id"}`

The phone applies the offset. Results report `crop` in screen pixels and scale
proportionally to `max_width` with a 2400-pixel height cap. Omit cropping and zoom
to return to full screen.

### Keeping a capture on the phone

`phone_screenshot` requires only `phone:read`. Both standalone and attached images
can include a `file_id` for the exact JPEG, including grid and crop. Handle storage
is best effort. Unlike `screenshot_id`, the file can survive a screen change.

Handles are client-bound and expire after 300 seconds (`file_id_ttl_seconds`).
Memory holds up to eight images or 8 MiB per client, 32 MiB total, evicting
least recently used images first. Pause, screen-off, revocation, protected-app
detection or rule changes, service teardown and restart clear captures.

## File transfers (`phone_files`, `POST /files`, `GET /files/{id}`)

Transfers require `phone:control` without taking the screen lease. Clients can
read their own five-minute handles and files the owner confirms via Android’s
**Share → DroidPod Inbox** ([retention limits](security.md#local-data-and-device-access)).
Use the exact schema MIME type. Names and operation IDs allow 128 Unicode code points.

- `copy` publishes a capture or upload to `gallery` (`Pictures/DroidPod`, JPEG/PNG/WebP)
  or `downloads` (`Download/DroidPod`, also PDF/TXT/CSV). A handle is deduplicated.
  Optional `filename` and `operation_id` override the name and protect retries.
  `{"action":"copy","source":"<file_id>","destination":"gallery","filename":"cover.png"}`
- `write` requires `operation_id` and inline Base64 (up to 700 KiB raw).
  Optional `sha256` verifies the bytes against a lowercase hex digest.
  `{"action":"write","filename":"cover.png","mime_type":"image/png","destination":"gallery","operation_id":"cover-001","data_base64":"<base64>"}`
- `list` accepts `location` (`inbox` by default or `handles`), `query` and `limit`.
  `get` takes an `inbox_...` or `file_...` ID. Default `encoding:"base64"` returns up
  to 700 KiB. Larger files return `file_too_large` and `download_path`.
  Use `encoding:"metadata"` for the path without bytes.

**Binary HTTP** uses OAuth Bearer and an 8 MiB limit. `POST /files` accepts raw
bytes or multipart field `file`, with `X-Filename` and `X-Sha256` headers or query
parameters. Use the returned `file_id` with `copy`. Uploads stay in memory
(16 MiB per client, 32 MiB total) until expiry, pause, revocation or service restart.
`GET /files/{id}` returns an attachment with `X-Sha256`, `nosniff` and `no-store`.

Successful writes return `sent`, `destination`, actual `file_name` and `path`,
`uri`, `mime_type`, `size_bytes`, `verified` and `published`. Name collisions never
overwrite files. A failed write leaves no partial file. Identical retries with
the same client and `operation_id` return `replayed:true` even after handle expiry
while cached (256 recent IDs per process).

| Situation | `error_code` | What the caller does |
| --- | --- | --- |
| No usable handle for this client: never existed, expired, evicted, cleared, or issued to another client | `file_id_not_found` | List inbox files again or take a fresh screenshot / `POST /files` upload |
| Inline `write` / `get` exceeds 700 KiB, or HTTP `/files` exceeds 8 MiB | `file_too_large` (or HTTP `413` if a Base64 `/mcp` request exceeds the 1 MiB body limit) | Use `POST /files` + `phone_files copy` (up to 8 MiB) or `GET /files/{id}` for downloads |
| Disallowed MIME type or content magic bytes do not match declared `mime_type` | `invalid_file_type` | Supply an allowed type whose bytes match (`gallery`: JPEG/PNG/WebP; `downloads`: also PDF/TXT/CSV) |
| Provided `sha256` does not match decoded bytes | `checksum_mismatch` | Recompute lowercase hex SHA-256 of the raw file bytes and retry |
| Reused `operation_id` with different file/destination/name | `operation_id_conflict` | Choose a fresh `operation_id` for each distinct write |
| Unknown `destination`/`action`, bad filename, cross-action keys | `invalid_args` | Fix the call; tsfunnel rejects it before it reaches the phone |
| Token has only `phone:read` | `insufficient_scope` | Existing scope gate; never sent to the phone |
| Android 9 and older without the storage permission | `storage_permission_required` | Owner grants the permission once, then retry |
| MediaStore or the phone refused the write | `gallery_failed` / `save_failed` | Retry; check free storage if it keeps failing |

Android 9 needs storage permission under **Settings → Apps → DroidPod → Permissions**
for writes. Android 10+ needs no extra permission.

## Editors missing from the tree

On Android 13+, tap the intended editor and verify the keyboard and app.
If no editable field appears, try `{"text":"你好","ime_fallback":true}` with
`phone_type` or `type("你好", {ime_fallback:true})` in scripts.

- `ime_direct` needs ordinary non-password text and a matching active, focused
  app window. Explicit targets never fall through. Visible candidates, ambiguous
  windows or missing sessions can return `no_focused_field`. A second window must
  be readable, unprotected, inactive, unfocused and from another app.
- Original and final text must each be under 4096 UTF-16 units. `append:true`
  requires a verified end. Editors without a known text origin must confirm
  Select all. Empty input there returns `ime_text_incomplete`. An apparently
  empty editor may hide text and insert mid-draft before verification fails.
  Delayed app changes can escape detection.
- Results omit `value` and `value_before`. Check `value_matches`. `submit:true` needs
  an exact match and an enabled single-line Search, Go, Send or Done action.
  `submit_sent` means dispatched even if `submit_effect:"none_observed"`.
  Inspect existing drafts and tap the app button to submit without editing.
- An unverified edit can omit the tree and stops a script, preserving available
  `value_matches` and `submit_sent`. After `unknown` inspect a screenshot outside
  the script before retrying. A repeated append can duplicate text.

## Selectors

All keys must match. Use text or a selector for `target`, `from` or `to`.
Containers (`within`, `group_selector`) accept text, `"#id"` or a selector
without `within` or `index`. `phone_wait` also excludes `index`.

| Key | Matches |
| --- | --- |
| `text` | Text or description, case-insensitive; an exact match ranks above a substring match |
| `desc` | Description only, exact or substring |
| `hint` | An input field's hint, exact or substring |
| `text_regex` | A nonempty Java regular expression (up to 500 UTF-16 units) searched in the text, then the description. A bad pattern is `not_sent` / `invalid_regex`; a pattern that runs too long is cut off the same way |
| `res_id` | The resource id, short (`send`) or full (`com.app:id/send`) |
| `class` | The class name, full, short as the tree shows it (`EditText`, `Outer$Inner`), or the inner class alone (`Inner`) |
| `editable` | True for input fields |
| `clickable` | True for a clickable node or ancestor control, stopping at a scrolling or near-full-screen container |
| `within` | Container label, `"#id"` or selector. A sibling label can identify a single row or card. Ambiguous rows return `no_match` |
| `index` | Zero-based reading order, top to bottom then left to right |

- Text, description and hint normalize Unicode spaces. Regex sees original text.
  Blank and invisible labels fail with `invalid_args`, including wait and stop
  strings. Protected notification text never matches.
- Boolean filters accept explicit false to exclude matches. Omission leaves
  the filter open. Null and other types fail.
- `phone_click` accepts top-level keys or `target`. Labels can resolve to their
  clickable row. Multiple targets without `index` return `ambiguous_selector`
  and `candidates[]`. Mixing selector modes, node IDs or coordinates is invalid.
- `phone_type` accepts selectors only under `target` and rejects `editable:false`.
- `phone_wait` excludes input fields from plain text matching unless `hint`,
  `res_id` or `class` is supplied. Explicit `editable` overrides this default.
  `text_gone` always checks non-input text across the screen independently.

## Reading a list

`phone_read_list` scrolls `down` or `up` through the largest scrollable list
or one selected by `within`. Use `item_res_id` for specific rows. It follows
nested lists, merges overlapping rows by position and preserves repeated
labels farther down. Row text joins labels with ` | `. Headers matching
`group_selector` supply `group` for following items, even with `item_res_id`.

Results include `items` (`text`, `desc`, `res_id`, `class`, `bounds`, optional `group`),
`count`, `scrolls`, `package`, `outcome`, `reached_end`, `stopped_by` and `truncated`.
A single screen can succeed with `not_sent`. Scrolling yields `sent`.

- `stop_on_text` (optional `exact`) or `stop_regex` includes the matching screen.
  Hitting `max_scrolls` or `max_items` sets `truncated:true`.
- `end` sets `reached_end:true` after a refused scroll or repeated unchanged
  results, allowing for loading. If no rows were readable (`no_progress`) or the
  45-second limit was near (`budget`), the list may continue.
- `app_changed` stops before reading another app. Pause returns `paused` without
  items. `blocked_app`, `protected_ui` and `device_locked` retain prior rows and
  set `error_code`. `return_tree` defaults off. When requested, `screen_skipped`
  explains missing trees after protection or app switches.
- `phone_scroll` with `until_text` also reports protection in `stopped_by` and
  `error_code`. Uncertain delivery returns `unknown` with prior scroll count.

## Scripts

See [Write and run scripts](scripts.md) for examples, recovery and the owner’s approval policy.
The [JavaScript reference](../tsfunnel/guides/script-api.md) lists the functions available inside a script.

## The lock screen

`is_locked` indicates a visible lock screen. With `credential_required:true`,
only the owner can unlock. DroidPod never stores or enters credentials.
`wake`, `phone_open_app` and `phone_open_url` can dismiss Swipe, Extend Unlock
or a lock screen after biometric authentication. Other inputs return
`not_sent` / `device_locked`. Lock only on request. `phone_global_action`
`lock` reports `screen_on` and both lock flags. With no screen lock it only turns off the display.

## Updating DroidPod

Eligible clients see an update note on the first successful result at most
once per day per version, excluding `phone_status` and `phone_update`.

Read `phone_status.update` to track progress.

| Field | Meaning |
| --- | --- |
| `current` | The installed version |
| `available`, `latest` | Whether a newer release is known, and which |
| `state` | `idle`, `downloading` (with `progress_percent`), `installing` or `waiting_for_confirmation` |
| `blocked_by` | Why `phone_update` would be refused now, as one of the codes below |
| `error_code` | How the last update ended, if it did not install |
| `checked_at` | When GitHub was last asked, in Unix milliseconds; `auto_check: false` while the daily check is off |

`phone_update` requires control and rechecks the [latest official release](security.md#updates).
It returns `sent` with `from` and `to` when downloading starts, `not_sent` with
`up_to_date:true` if current, or `busy` during another client’s lease.
Other inputs get `update_running` during installation.

Android 9–11 require confirmation (`waiting_for_confirmation`). The owner or
`phone_click` can confirm. Calling `phone_update` reopens a dismissed prompt.
Android 12+ normally installs directly. Confirmation can lose its response.
Wait about a minute, then check `current` and `error_code` before retrying.
If unreachable, request [diagnostics](troubleshooting.md#connection-diagnostics).
Android 9–10 need [screenshot consent](troubleshooting.md#screenshot-consent) again.

| Code | Meaning |
| --- | --- |
| `update_agents_off` | The owner keeps updates to themselves (**Settings → Updates**) |
| `update_permission_missing` | Android does not let DroidPod install its updates yet. The owner allows it once under **Settings → Updates** |
| `update_not_official` | This copy is not signed with the release key, so no release can be installed over it |
| `update_running` | An update is already in progress |
| `update_check_failed` | GitHub did not answer |
| `update_download_failed`, `update_no_apk`, `update_storage_full` | The file could not be fetched, the release has none for this phone, or there is no room for it |
| `update_verify_failed` | The file is damaged, or not a newer DroidPod from the same signer. It was not installed |
| `update_declined`, `update_cancelled`, `update_install_failed` | Someone declined Android's question, the client's access ended (pause, revoke, switch), or Android refused the file |

The codes from `update_download_failed` on appear in `phone_status.update.error_code`. `update_cancelled` is also
the answer of a `phone_update` whose access ended while it asked GitHub.

## Safety behaviors

- **Click:** several distinct targets for one `text` → `ambiguous_selector` with `candidates[]` instead of
  a guess. A coordinate tap under a heads-up notification, the status bar or another overlay → `obscured`.
  Locked phone → `device_locked` (see [the lock screen](#the-lock-screen)).
- **Type:** by default, use a focused field, `node_id` or `target`. Otherwise expect `no_focused_field`
  with candidates. See [editors missing from the tree](#editors-missing-from-the-tree) for the optional
  fallback. Node edits replace text and report previous nonblank text as `value_before` except for passwords.
  Password nodes omit both values. Their `value_matches` checks only the displayed character count.
  A matching count permits an explicitly requested `submit` but cannot verify the password.
  `submit` requires an IME action. Android 9 and 10 can enter text but cannot submit it
  through `phone_type`. With `submit: true`, a successful text edit that matches the
  requested value returns `submit_sent: false` and `submit_reason: "no_ime_action"`.
  Asking only to submit an existing draft in a focused field returns `not_sent`
  with `no_ime_action` on those versions. On any version, a multiline field may lack
  a submit action. Check the draft before tapping the app’s own send button.
- **Notification reply:** the `reply_key` is bound to the conversation and re-checked against the live
  notification before sending (`notification_changed` / `notification_gone`). The same message to the same
  conversation within 60 s is refused (`duplicate_suspected`) unless `allow_duplicate`; `operation_id`
  makes retries idempotent, belongs to the client that chose it and stands for one message (another
  message under the same id is refused with `operation_id_conflict`); `app_acknowledged` says whether the app updated its notification within 2 s.
- **Protections:** `blocked_app` and `blocked_notification` (Sensitive App Guard), `protected_ui` (DroidPod's own screen) and, over
  HTTP, `503 server_paused` are refusals by design. `phone_open_url` (and a script's `openUrl`) to
  DroidPod's own address is `protected_ui` too: an agent cannot open the owner pages on the phone. Each `hint` says how to move on; none of them can be
  switched off through MCP.
