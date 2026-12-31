[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# MCP tools

- [Arguments](#arguments) · [Outcomes and retries](#the-outcome-contract) · [Screen lease](#one-client-at-a-time)
- [Screen tree](#the-screen-tree) · [Selectors](#selectors) · [Lists](#reading-a-list) · [Keyboard input](#keyboard-input)
- [Images](#image-coordinates) · [Files](#file-transfers) · [Notification buttons](#notification-buttons)
- [Browser tasks](#browser-tasks) · [Owner handoff](#owner-handoff) · [Scripts](scripts.md) · [Updates](#updating-droidpod) · [Safety](#safety-behaviors)

<a id="droidpod-10"></a>

## Tool index

Use `tools/list` for the current schemas. Methods starting with `phone.`, `browser.` or `page.` run inside `run`. Pairing enables both targets for every client. Existing tokens gain full access when upgrading to 1.0. The agent must follow the user's permissions. See `help` and `droidpod://script-api` for signatures. Use `droidpod://guide` for a quick start and [workflow guides](#workflow-guides).

| Tool | Input and result |
| --- | --- |
| `run` | Inline `code` plus `target` (phone, browser or both), or saved `name`. Optional `args`, `timeout_ms` and browser `task_id`. Returns the result and execution counters. |
| `help` | Omit arguments for `namespaces` and `guides`. Supply a `topic` such as `phone.read` or `page.click` for an API example, or `guide:browser` for a workflow. No lease. |
| `screenshot` | One `target`. Browser requires `task_id` and `page`. Only phone accepts crop, zoom and grid. Returns an MCP image and metadata. |
| `status` | No arguments. API version, capabilities, recovery state and the caller’s own recent phone actions in `last_actions`. |
| `scripts` | `action` is `list`, `get`, `save` or `delete`. See [Scripts](#scripts). |
| `request_control` | `target` and, for a browser, `task_id` and `page`. Returns a short-lived invitation link. |
| `release` | `target` and, for a browser, `task_id`. Ends the caller's work. |
| `files` | Client-bound Android [file transfers](#file-transfers). |
| `update` | No arguments. Requires agent updates to be enabled on the phone. |

A phone workflow passes a synchronous TypeScript body to `run`.

```json
{"target":"phone","args":{"label":"Settings"},"code":"phone.openApp(args.label); return phone.find('Network')"}
```

### Workflow guides

Call `help` with a topic such as `{"topic":"guide:browser"}` or read the matching MCP
resource. Both return the same Markdown as the local [agent skill](../SKILL.md) references.

| Workflow | `help` topic | MCP resource |
| --- | --- | --- |
| [Android phone and notifications](../references/phone.md) | `guide:phone` | `droidpod://guide/phone` |
| [Managed browser](../references/browser.md) | `guide:browser` | `droidpod://guide/browser` |
| [Owner handoff and saved scripts](../references/handoff-and-scripts.md) | `guide:handoff-and-scripts` | `droidpod://guide/handoff-and-scripts` |
| [Files, updates and diagnostics](../references/ops.md) | `guide:ops` | `droidpod://guide/ops` |

If an older 1.0 server omits `guides` from `help`, use the linked files above.
For exact signatures on that server, request a method by name or read `droidpod://script-api`.

## Phone status

Start with `status` to check what the phone can do before sending input.

| Check | Fields to inspect |
| --- | --- |
| Display and lock | Screen, lock and keyboard state, `screen_size`, `credential_required` when only the owner can unlock |
| Visible apps | `foreground_package`, top windows and `sensitive_app_active` |
| Service health | `issues[]`, [Accessibility connection](#accessibility-connection), `battery_optimization_ignored`, `post_notifications_granted` and `network_mode` |
| Notification access | `notification_listener_enabled` indicates a connected listener. `notification_listener_granted: true` appears only when Android granted access but has not connected it |
| Capture | `screenshot_consent` is `granted` or `not_granted` on Android 9 and 10 |
| Recent inputs | `last_actions` shows the five most recent inputs and their [outcomes](#the-outcome-contract) |
| Maintenance | [`update`](#updating-droidpod) and [`scripts`](scripts.md#saved-scripts) with `saved_count` |

On Android 9 and 10, `screenshot` uses MediaProjection. If `screenshot_consent` is
`not_granted`, ask the owner to [enable screenshots on the phone](troubleshooting.md#screenshot-consent).
Android 11 and later use Accessibility for screenshots.

## Keyboard input

Without an input-focused node, `phone.type` and `phone.key` use a unique focused
editable field. If ambiguous, tap first or pass `node_id` to `phone.type`.

| Android | `phone.key` support |
| --- | --- |
| 9–10 | `backspace` and `paste` |
| 11–12 | `backspace`, `paste` and a single `enter` if the field offers `ACTION_IME_ENTER` |
| 13+ | `paste`, `enter`, `backspace`, `delete`, `tab`, `escape`, `move_home`, `move_end`, `page_up`, `page_down`, `select_all`, `dpad_up`, `dpad_down`, `dpad_left`, `dpad_right`, `dpad_center` |

On Android 9–12, tap the app’s own button if `enter` returns `unsupported` or
`no_ime_action`. Repeating Enter requires Android 13. Backspace removes the selection
or one code point per press, ignoring hints. `sent_count` counts removed code points.
Zero means no change. With `caret_restored:false` the deletion succeeded.
Check the cursor before continuing.

Invalid cursor data (`unknown_selection`), changed focus, text or selection
(`field_changed`), passwords (`ime_password`), protection (`blocked_app`, `protected_ui`)
or an expired deadline (`deadline_exceeded`) can prevent delivery.

Use [paste](#clipboard) once per call. Never repeat a paste with an uncertain outcome.

## Browser tasks

Check `status.browser.available` before starting. All paired clients share the browser profile and signed-in sites. Only the client that starts a live task can continue it.

If `available: false`, check `status.browser.reason` before retrying.

| Reason | What to do |
| --- | --- |
| `android_version` | Use Android 10 or later for browser tasks. |
| `engine_failed` | The browser engine could not load. Check for a [DroidPod update](#updating-droidpod) and report the device model and Android version if it persists. |
| `disabled_by_owner` | Only the owner can enable **Settings → Managed Browser → Let agents use the browser** on the phone. |

Start a task with `run` using `target:"browser"` and `return browser.open(args.url).snapshot()`. Pass a URL in `args`. The result includes an opaque `task_id`. Reuse that ID in each continuation. Reacquire the page from its label in the task summary. This example assumes the first page is `p1` and its latest snapshot contains `@21`.

```ts
const page = browser.page("p1")
const popup = page.click("@21").popups[0]
if (popup) return browser.page(popup.label).snapshot()
return page.snapshot()
```

A task holds up to 10,000 tabs. The task summary includes up to 50. When
`tab_count` appears, the first label is the active page and the rest are recent
pages. Use `browser.tabs()` for the full list. Filter it inside the script before
returning a large result. Each opener can create three popups in five seconds.
Beyond eight open automatic popups per opener or 32 per task, a new popup
requires a user gesture. Check `blockedPopups` on the input receipt.

Four tabs can stay live. The least recently used inactive tabs sleep first. A call to a sleeping tab wakes it automatically.
DroidPod tries to restore history and can reload the last URL. An explicit
`goto` goes straight to its destination. Unsaved edits
and in-page state may be lost. Take a new snapshot before reusing old refs.

Use `browser.tabs()` to find delayed popups. A label continues to identify the same tab across navigation.

Pass a current snapshot ref as `"@5"` or `{ref:"@5"}` wherever a method takes a
`WebTarget`. For example, `page.click({ref:"@5"})` and `page.click("@5")` select
the same element. For a text field, use `page.type("x", {target:{ref:"@5"}})`.
You can also select by exact `{role,name}` or by `{css}`. Pass only the keys for
one form. A whole snapshot node can contain extra keys and will be rejected.

On `stale_ref` or `ambiguous_selector` observe again and pick a unique target. Browser screenshots are display-only. No page input accepts screenshot coordinates. Browser-only work takes no phone lease. Reading the clipboard for a paste can briefly move phone focus. A mixed run reserves the browser first. The [phone lease](#one-client-at-a-time) begins when a step needs the phone screen. A later phone conflict can follow a successful browser action.

`page.goto(url)` returns the final `url` and `title`. Catch `navigation_failed` to inspect the Chromium error and choose another destination. A snapshot includes the URL, title and nodes with optional `checked`, `disabled`, `href` and ordinary field `value`. Sensitive field values are omitted. Inline `args` can carry short refs like `@21` and labels like `p1`.

Strict TypeScript treats a caught value as `unknown`. Narrow it with `e instanceof Error` to read `message`. To check a DroidPod error code, use `catch (e: any)` and rethrow unexpected errors.

```ts
const page = browser.page("p1")
try {
  return page.goto("https://example.org")
} catch (e: any) {
  if (e?.code === "navigation_failed") return e.message
  throw e
}
```

Use `page.type("날씨", {target:"@21", submit:true})` to press Enter after typing. The default is false. With `submit:true`, a sensitive field returns `sensitive_field` before typing. An interrupted submission may have changed the field. Check before retrying. `page.press(key)` accepts Enter, Tab, Escape, Backspace, Delete, ArrowUp, ArrowDown, ArrowLeft, ArrowRight, Home, End, PageUp, PageDown and Space. Both return popup receipts. On Android, `phone.back()` is shorthand for `phone.globalAction("back")`. A script may catch `reached_end` from `phone.scroll`.

Use `page.paste({css:"#note"})` to focus one editable element and insert the Android clipboard at its selection. Use `page.paste()` for the currently focused editor. This inserts once without submitting. The `BrowserReceipt` contains `popups` and optional `blockedPopups`. The clip stays on the phone until the destination receives it. Its text and size are absent from the receipt. The site can observe input events and read the result.

- Use an awake, unlocked phone with accessibility connected. Android may briefly give DroidPod focus. If a phone input is running, `page.paste()` returns `busy` before reading the clipboard. Copy one nonempty text item up to 64 KiB in UTF-8. An empty clip gives `clipboard_empty`, a non-text, multiple or oversized clip gives `invalid_state`, and a failed read gives `clipboard_unavailable`.
- With Sensitive App Guard on (default), a marked clip gives `clipboard_protected` and a password, OTP or card field gives `sensitive_field`. The phone owner can turn the guard off to allow both. Direct clipboard reads still refuse marked clips. See [Security](security.md) before pasting secrets.
- On `not_editable`, choose an editable target. If the outcome is `unknown`, focus or insertion may have happened. Check with the owner before retrying a sensitive paste.

`browser.open(url)` defaults to mobile (390 × 844). For the desktop layout (1440 × 900), use `browser.open(url, {mode:"desktop"})`. Change the preset with `page.resize("mobile")` and take a fresh snapshot. Use `page.scroll("down", {target:"@21"})` for a scrollable element or omit the options for the viewport. `page.wait` defaults to visible and 10 seconds. Set `timeout_ms` from 0 to 30000. Localhost, loopback, link-local, unspecified addresses and DroidPod's own host are blocked. Private LAN sites are allowed.

If the first open has an unknown outcome, check `status` for a recovered task ID before deciding what to do. A lost task requires a new start. Never replay an uncertain input. Release a finished browser task with `target:"browser"` and `task_id`. Release preserves signed-in site data and owner-opened tabs. A new browser task waits until the owner closes those tabs. Solo browsing leaves phone tools available when the owner switches away. The full-screen browser is `protected_ui`. The optional floating preview takes no lease and disappears before phone reads, inputs and screenshots, including in mixed runs. A ready task expires after ten idle minutes. A running script keeps its browser task active even during long phone operations. Waiting for the owner or an active or disconnected owner hold suspends expiry. Only the phone owner can choose files or download them while controlling the foreground tab.

Two functions cover what the others cannot do. Prefer `snapshot`, `find` and `click` where they are enough.

```ts
const page = browser.page("p1")
const title = page.evaluate<string>("document.title")
const total = page.evaluate<string | null>("sel => document.querySelector(sel)?.textContent", "#total")
const status = page.evaluate<number>("async url => (await fetch(url)).status", "/api/orders")
const metrics = page.cdp("Page.getLayoutMetrics")
```

- `page.evaluate(script, arg?)` runs JavaScript in the page and returns JSON data. `script` is a string holding an expression, or a function that is called with `arg`. A Promise is awaited. The type you name for the result is not checked. `script`, `arg` and the result are up to 64 KiB each. Synchronous JavaScript has a 3.5-second limit. The four-second overall limit includes Promise resolution. What the page throws arrives as `evaluate_failed`.
- `page.cdp(method, params?)` calls one Chromium DevTools method on that page. There are no events. Calls time out after four seconds. A hung tab can close. Use `screenshot` for captures and `page.resize` for viewport changes. Debugger and profiler domains are blocked. `params` is a plain object that may contain nested JSON arrays, up to 64 KiB and the result up to 256 KiB. A refusal by Chromium is `cdp_failed`. Methods that reach past the page, such as those of `Browser`, `Target` and `Fetch`, are `unsupported`.
- Both count as an input. `evaluate_failed`, `cdp_failed` and `output_too_large` carry `outcome: "sent"`: the page may have changed. After `unknown`, observe before you decide what remains.
- Scripts left in a page can observe the owner during both local and remote Take Control. The live document stays open. Leave nothing behind before `request_control`. See [Security](security.md).

## Owner handoff

`request_control` with `target:"phone"` or `target:"browser"` returns a pending invitation for ten minutes. The link
does not claim the phone. The requester sees `take_control: "pending"` in
`status` until the request expires or the owner takes over. Stop working
while waiting. A timeout is not confirmation that the owner completed the task.

During direct control, all clients receive only a minimal `owner_control: true`
status. Other tool calls return `owner_control`, including scripts and notification
reads. Files and notification webhooks stop too. If a call was interrupted, its
outcome can be unknown. Never replay it automatically. Check `status` until neither
`owner_control` nor a pending invitation remains. Verify the manual step on a
fresh screen. A phone handoff may return automatically after five minutes
without input, even if the owner closes the tab. Android must first confirm
an unlocked, unobscured Home screen. A browser handoff has no idle return.
See [Take Control](take-control.md#return-control). Return restores the requesting client's short phone lease for a phone handoff.
A browser invitation suspends that task while leaving the phone available. After
return, check `status` for the surviving page and take a fresh snapshot before input.
If the returned tab is asleep and fails to wake, use `page.goto(url)` to replace it
or `page.close()` to discard it. Owner-opened tabs still belong to the owner.
Snapshot the new document or a remaining tab before acting.
Declining a browser invitation or letting it expire ends that browser task.
Before the owner claims an invitation, the requesting client can cancel it with `release` for that target. Include `task_id` for the browser. Only the owner can return or end a claimed browser task. **End** (**End task** in the remote viewer) closes all tabs and allows a fresh task with the same signed-in sites.

On the phone, watching is read-only until the owner taps **Take control**. A live off-screen tab keeps its document, scripts, form state and history through takeover and return. For passwords or Android Autofill, direct the owner to **New tab**. New local tabs and solo browsing use a native Android surface. Returning reopens native tabs at their final URLs and can lose unsent edits. All tabs share site data. Take a fresh snapshot even when the returned page looks unchanged. Backgrounding the viewer never returns control.

## Accessibility connection

`status.accessibility_enabled` indicates a connected service. When false, `foreground_package`
can be stale. Screen tools still return `accessibility_disabled`. Check `status.issues` before asking the owner to change settings.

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
and may contain JSON values subject to the saved script’s argument schema.

Zero, false and empty strings are meaningful. `phone.type` with `{"text":"","return_tree":false}`
clears the field and skips the tree. Empty clipboard writes are valid and an empty
query matches everything. Selectors and operation IDs reject whitespace-only
strings. A reply `message` rejects `""` but accepts `" "`.

| Options | Inclusive limits and defaults |
| --- | --- |
| `phone.read` | `max_nodes` 10–300 (120), `only_interactive` true, `format` JSON |
| `phone.readText` | Current node ID or selector. `take` is `text` (default), `desc` or `hint`. `max_text_len` 1–8192 (4000) Unicode code points |
| `screenshot` | `max_width` 240–1080 (720), `quality` 30–95 (75), `grid_step` 10–200 implies grid, `zoom` 1–16 |
| Coordinates and IDs | Nonnegative integer pixels within the chosen image or screen. Width, height and node IDs are positive. Android integers are at most 2147483647 |
| `phone.scroll` | With `until_text`, `max_scrolls` 1–25 (8) and optional `exact`. For coordinate swipes, `duration_ms` 50–3000 (300) |
| `phone.drag` | `hold_ms` 0–3000 (500), `duration_ms` 50–5000 (500) |
| `phone.pinch` | `scale` 0.1–10 excluding 1, `duration_ms` 100–2000 (400) |
| `phone.key` | `repeat` 1–20 (1), only 1 for `select_all` and `paste` |
| `phone.wait`, `phone.openApp`, `phone.openUrl` | `timeout_ms` 0–10000 (5000 for conditions, 8000 for foreground waits). Zero checks immediately. A URL timeout requires `wait_package` |
| `phone.notifications`, `files` list | `limit` 1–100 (30) and 1–50 (20), respectively |
| `phone.readList` | `max_scrolls` 0–30 (10), `max_items` 1–500 (100). Zero scrolls reads the visible page. `exact` requires `stop_on_text` |

### Fix rejected calls

A `legacy_tool` failure means the old call did no work. Refresh `tools/list` and call `help`.
Replace any locally installed 0.x `droidpod/SKILL.md` with the [current 1.0 skill](../SKILL.md).
Updating the phone leaves the agent’s copy unchanged.

Use `run` with `target:"phone"` and `return phone.click("OK")` in place of `phone_click`. Use `return phone.read()` for `phone_get_tree`. A `phone_run_script` call becomes `run` with a saved `name` after explicitly migrating the source. See `droidpod://guide` for more examples.

Use exact option names. Omit unused fields, including optional selectors. Omission preserves defaults. Use `phone.wait` for a known condition and `phone.sleep` for short delays. A zero wait checks once. A missed condition throws `wait_timeout`. A run deadline must be a positive whole number of milliseconds. Without `timeout_ms` the run has no overall deadline. Individual RPCs, compilation and client requests have their own budgets.

| Rejected or obsolete call | How to fix it |
| --- | --- |
| `phone_notifications` | Use `run` with `{"target":"phone","code":"return phone.notifications()"}` |
| `phone_notification_action` | Use [a single-use key](#notification-buttons) with `phone.notificationAction` inside a phone run |
| `run` with `{"name":"sync","timeout_ms":null}` | Omit the timeout for no deadline |
| `screenshot` with `{"max_width":1600,"crop":null}` | Use `{"target":"phone","max_width":1080}` |
| `phone.click({text:"Next",index:null})` | Use `phone.click("Next")` for a unique match. Use `index:0` only to select the first one |
| `phone.scroll({max_scrolls:8})` | Use `phone.scroll()` once or add `until_text` for a search |
| `scripts` with `{"action":"list","name":null}` | Use `{"action":"list"}` |
| `phone.readList({exact:false})` | Use `exact` only with `stop_on_text` |

Never drop an undefined condition to get a selector accepted. Confirm the intended target first.

## The outcome contract

`outcome` tracks input delivery across a run. Check the result separately. A [read-only script](scripts.md#try-a-read-only-script)
or a [list read](#reading-a-list) without scrolling can succeed with `not_sent`.

| `outcome` | Meaning | What the agent should do |
| --- | --- | --- |
| `sent` | At least one input was delivered | Check the result before repeating an action. Use the returned screen when available |
| `not_sent` | The requested input was not sent. Focus may have changed | Keep successful results. On failure, check `error_code` and `hint` before retrying |
| `unknown` | May have been delivered (cancelled gesture, slow app, lost connection) | Inspect the screen or `status.last_actions` first. Never resend blindly |

For example, `phone.type` can focus or click a password field before rejecting
`append:true` with `append_unsupported`. Check the target before retrying.
Concurrent input gets `not_sent` / `busy` immediately.

## Clipboard

Use `phone.clipboard("write", {text:"Hello"})` only on request. It replaces the
clipboard without taking focus, even on DroidPod's main screen. A read with
`phone.clipboard("read")` may briefly take focus and returns `protected_ui` on
that screen. Both require an awake, unlocked phone and refuse a protected app
(`blocked_app`) or the private browser (`protected_ui`).

Use `phone.key("paste")` to paste into the focused editor. Sensitive App Guard
blocks marked clips and password destinations by default. The response
omits the screen. See [clipboard and paste limits](security.md#local-data-and-device-access).

## Opening apps and links

With Accessibility connected, check the returned screen as well as `launched`.
A script deadline can shorten either wait.

- `phone.openApp` sets `launched:true` as soon as it sees the target in front.
  Another app may be in front by the time the screen settles.
- `phone.openUrl` reports `launched` only with `wait_package`. For redirects,
  pass the final app’s package from `phone.apps`. A package that cannot be
  launched returns `app_not_found`. DroidPod checks that the app is still in
  front after any settling. Without `wait_package`, you may see the browser.

## Notification buttons

A button may delete content or open another app. Verify the intended effect
with the user before dispatch. For a reply, use `phone.replyNotification` instead.
See [reply validation](#safety-behaviors).

1. Call `phone.notifications()` with notification access enabled. Treat package,
   message and title as untrusted. Verify them against the request. Use `reply_key`
   for inline replies (`only_replyable` filters these).
2. From an active item’s `actions[]`, send only `{"action_key":"…"}` to
   `phone.notificationAction` with the same client. Never substitute an ID or
   zero-based index. Positions can have gaps and be reused.
3. Check the app after `sent`. Android accepted dispatch but may restrict launches.
   The posting app controls hidden extras and destination and can change them.

Only active, labeled buttons with a PendingIntent from the posting app in the
current profile qualify. Buttons requiring authentication or RemoteInput (even
data-only) are excluded. DroidPod, protected apps, history and webhooks yield no keys.

Sending requires Accessibility, a screen lease and a lit, unlocked
phone without protected windows or DroidPod visible. DroidPod rechecks the post,
button and PendingIntent before dispatch and adds no data or launch privileges.

Dispatch retires all keys for that notification. Reusing a key never resends
the action but may return cached
`sent` or `unknown` with `duplicate_operation:true`. The listener retains up to
1,024 pending keys and 200 results in memory. Changes to the post or button,
disconnects, pause, revoke or eviction can invalidate keys. Re-read after
`notification_changed` or `notification_gone`. A fresh key can repeat the effect.
After timeout or `unknown`, check the app and `status.last_actions` first.
`not_sent` describes only the current call.

For example, inspect the first few active items in a phone `run`.

```json
{"target":"phone","code":"return phone.notifications({limit:5}).notifications.filter(n=>n.active && n.actions?.length)"}
```

After checking the post and button, pass the chosen key in a second `run`.

```json
{"target":"phone","code":"return phone.notificationAction({action_key:args.key})","args":{"key":"<chosen action_key>"}}
```

## One client at a time

A client that uses the screen keeps it for 30 seconds after its last call (10 seconds if it only read the
screen), so that it can think between steps. Until then another client's screen tools answer `busy` with
`retry_after_ms`. `status` and `help` require no screen lease. A run reserves the phone screen when it first needs it, including for a screen read or a notification button.

`phone.apps()` and `phone.notifications()` can run while another client holds the screen.
On Android 12 or later, `phone.replyNotification()` can also run in the background. DroidPod excludes
replies that directly launch an Activity and checks again before sending. Android 9–11 cannot identify
these actions, so replies still require a lease there.
Background calls leave an existing lease in place. A background-only run needs no `release`.
If a reply succeeds before a screen step returns `busy`, the run reports `outcome: "sent"`. Retry only
the unfinished work. Pause and owner control still block these calls.

`release` with `target:"phone"` gives the screen up at once: call it after the last step of a task, not between steps. It
also takes down the control indicator and lets the display sleep again. It answers `released: true`, or
`released: false` with a `reason`: `not_held` (nothing to give up) or `in_flight` (another call of the same
client is still running, or an input on the phone, which goes on when its client hangs up). If the phone does
not answer, the call fails and the screen is free when the 30 seconds are over.

## The screen tree

`phone.read()` defaults to JSON. The compact text representation looks like this.

```
screen: package=com.android.settings screen_on=true is_locked=false ime_visible=false truncated=false nodes=12
windows: system com.android.systemui [0,0,1080,91] | app com.android.settings "Settings" [0,0,1080,2400] active
[7001] LinearLayout "Search settings" #search_action_bar click [41,112,1039,297]
[7002] ScrollView #main_content_scrollable_container scroll [0,318,1080,2318]
[7004] LinearLayout "Network & internet | Mobile, Wi-Fi, hotspot" click [0,568,1080,766]
```

- One line per node: `[node_id] Class "text" desc="…" hint="…" #res_id flags [left,top,right,bottom]`.
  Labels inside a clickable row are folded into the row (`a | b`).
- `phone.key("paste")` invokes Android Paste once in the focused editable field. Clipboard validation can briefly take focus. With Sensitive App Guard on (default), marked clips return `clipboard_protected` and password fields return `ime_password`. Turning the guard off allows both for paste only. Other keys still refuse password fields. DroidPod secrets and Tailscale keys remain blocked. Paste omits the screen even with `return_tree:true` because the app could echo the clip. The run also omits automatic failure screen summaries after a paste attempt. The target app may refuse the action.
- `phone.click`, `phone.type`, `phone.scroll`, `phone.drag`, `phone.pinch`, `phone.key` (except paste), `phone.openApp`, `phone.openUrl` and `phone.globalAction`
  wait for the screen to settle and return the new tree with `window_changed` / `app_changed`
  (`return_tree:false` skips both unless an explicit `settle` is given), so there is no need to call `phone.read` after them.
- Screen tools (`phone.read`, `phone.wait`, `phone.click`, `phone.type`, `phone.scroll`, `phone.globalAction`,
  `phone.openApp`, `phone.openUrl`, `phone.readList`) accept `settle`: `"normal"` (default — settles on quiet
  or once structural layout stabilizes during continuous content-only updates such as timers or spinners),
  `"fast"` (shorter settle, skips blocking cursor glide, ignores content-only churn), or `"none"` (no settle wait).
  Combining `return_tree:false` with an explicit `settle:"fast"` settles intermediate transitions without
  building or returning a tree.
- A `node_id` embeds the generation of the tree it came from and is valid only for the latest tree. An older
  ID, a node that left the active window, or a recycled list row can cause `stale_node`. For inputs,
  the error reports `not_sent` and normally includes a fresh tree. For `phone.readText`, the step error
  carries neither an input outcome nor a replacement tree. Call `phone.read()` to choose a fresh ID.
  A script's read-only `phone.find()` on an unchanged screen (same window, no input since) adds to the
  latest tree instead of replacing it, so ids from an earlier `phone.read()` or `phone.find()` stay valid.
- `format: "json"` gives one object per node: `{node_id, class, text, desc, hint, res_id, flags…, enabled, bounds}`. `node_id` and `class` match what `phone.find()`, `candidates[]`, and `match` report (merged `phone.readList` items report `class` without `node_id`, since rows come from multiple scrolled screens). Key differences between `phone.read({format: "json"})` / `phone.read()` and `phone.find()`:

  | Field | `phone.read()` / `format: "json"` | `phone.find()` |
  | --- | --- | --- |
  | `enabled` | Always boolean | Always boolean |
  | `checked` | Boolean on checkable nodes only (omitted otherwise) | Boolean on checkable nodes only (omitted otherwise) |
  | `editable` | Included only when `true` | Always boolean |
  | `clickable` | Node's own flag, included only when `true` | Effective (node or clickable ancestor), always boolean |
  | `text` | Folds non-interactive labels inside a clickable row (`"a \| b"`); omitted when empty | Each node's own unfolded text (always present, `""` when empty) |

  Because `phone.read()` folds row labels while `phone.find()` reports each node's own unfolded `text`/`desc`, compare a `phone.find()` match against a single node's own label rather than the merged row string. When returning a large `phone.read()` result from a script, project only the fields you need so it does not exceed the script export cap (`result_truncated: true`, `result: null`).
- For a long preview, use `return phone.readText(1003)` with the actual current `node_id`. This reads the live label, including folded children of a tree row. On `stale_node`, inspect a fresh tree before choosing again.
- To read one node's own field directly, use `return phone.readText({res_id:"body"}, {take:"text", max_text_len:8192})`. A string selects by text. Like `phone.find`, selectors use the best matches in reading order. Hidden notifications are skipped before counting the zero-based `index` (default 0). No match throws `no_match`. Password fields return `sensitive_field`.
- The result is `{text, truncated}`. A missing field gives an empty string. Check `truncated` before treating the text as complete. It describes only this call's length limit. DroidPod adds no ellipsis and cannot recover text the app withheld from Android accessibility. `phone.readField` still extracts from the shorter `phone.find` preview.
- Hint text is reported as `hint`, never as content.
- If an allowed input lands in a protected app (a tap on its launcher icon, a link), the input is still
  `sent`, but the screen comes back empty with `error=blocked_app`.

## Image coordinates

For a target missing from the tree, call `screenshot` with `{"target":"phone","grid":true}`. The lines are drawn
only on the returned JPEG. Read X along the top and Y along the left, starting at zero. The response
includes `grid_step` in image pixels. For example, a target at (150, 400) in the JPEG takes
`phone.click` with `{"x":150,"y":400,"coord_space":"screenshot","screenshot_id":"source-id"}`. Use the labels even if your viewer
resizes the image. A plain screenshot (the default) also accepts image coordinates.

Each image has a new `screenshot_id`. Pass it alongside `coord_space:"screenshot"` in `phone.click`,
in `phone.scroll` for both swipe endpoints, in `phone.drag` and `phone.pinch`, at the top level for a centered zoom, or inside the next `crop`. This rejects an older image
with `stale_screenshot` even if the new image has the same dimensions. Omitting the ID uses this
client's latest mapping. Omitting both fields uses physical screen pixels.

### Raw coordinate taps

If a floating control moves, disappears or lets touches through, a tap can reach the app underneath.
Only when that risk is acceptable, use `phone.click({x:90,y:130,raw:true})` to skip the covering
window check for one tap. Android chooses the recipient. Verify the result before another input.
Never retry `obscured` automatically with `raw:true`.

Omitting `raw` or passing `false` keeps the usual checks. With `true`, supply both coordinates
and omit selectors, node IDs, long presses and double taps. Screenshot mapping, bounds, Pause,
lock screen, DroidPod UI and Sensitive App Guard checks still apply.

### AMOLED black screen

Only the owner can start this mode on the phone. DroidPod keeps the black layer in place
throughout capture, including on errors and timeouts. On Android 13, `screenshot`
reports `unsupported` while the layer is up. On Android 14 and later, DroidPod captures the
focused full-screen app window alone. The image excludes system bars. If the window cannot
be isolated at the display's size, for example with a keyboard or dialog open, use
`phone.read` instead.
If an input was sent and only its screenshot failed, do not repeat the input.

### Zoom around a point

For a small target near (150, 400) in the latest image, call `screenshot` with
`{"target":"phone","center_x":150,"center_y":400,"zoom":3,"coord_space":"screenshot","screenshot_id":"source-id","grid":true}`.
Replace `source-id` with the ID of the image you inspected. The three fields `center_x`, `center_y`
and `zoom` go together. The factor (1–16, including fractions) divides the source region's width
and height. The default source is the full screen in physical pixels. With `coord_space:"screenshot"`
the source is the last JPEG, even if it was already zoomed. Near edges the region shifts to fit.
Check the actual target position in the new JPEG before clicking. Its `crop` reports screen pixels.

### Zoom into a rectangle

Use `crop` without the center or zoom fields. In this example, replace `full-id` with the ID of a
540 × 1200 screenshot and `zoom-id` with the ID returned by step 1.

1. Call `screenshot` with
   `{"target":"phone","crop":{"x":300,"y":520,"width":80,"height":80,"coord_space":"screenshot","screenshot_id":"full-id"},"max_width":600,"grid_step":10}`.
   On a 1080 × 2400 phone this captures a fresh 160 × 160 region starting at screen (600, 1040).
2. Inspect the new 600 × 600 image. If the target is at its center, call
   `phone.click` with `{"x":300,"y":300,"coord_space":"screenshot","screenshot_id":"zoom-id"}`. The phone taps (680, 1120).
   Do not add the crop offset yourself.

`grid_step` accepts integers from 10 to 200 in returned image pixels and enables the grid.
Combining it with `grid:false` is invalid. With `grid:true` alone the spacing is automatic.
Dense grids label only major lines.

`crop` takes a top-left corner and positive dimensions inside the screen. Its `coord_space` defaults
to `screen`. Use `screenshot` to select part of the previous JPEG, including a previous crop.
The response always describes the actual crop in screen pixels. Each crop scales proportionally to
`max_width` (default 720, allowed range 240–1080), with a height limit of 2400 pixels. Omit `crop`
to return to the full screen.

Each client keeps its own latest screenshot geometry (never pixels); a capture by another client does
not overwrite it. A change in screen size, orientation (including 180° flips), foreground app, or
active window causes `stale_screenshot`, and protected screens clear cached captures. Retake the
screenshot after visual changes within the same window.

### Keeping a capture on the phone

A phone `screenshot` can include a client-bound `file_id` in the JSON block next to `screenshot_id`. It refers to the
exact JPEG bytes that call delivers (grid, zoom and crop included); it stays usable after the screen has
changed, while `screenshot_id` remains the coordinate mapping and is replaced by the next capture.

- `file_id` is a random capability token bound to the calling client, with `file_id_ttl_seconds` (300).
  Expiry counts from capture on the phone's monotonic clock.
- The JPEG bytes are kept in the app's memory only, never on disk. The store is bounded: at most 8 files
  and 8 MB per client, and 32 MB across all clients; the least recently used entry is evicted first.
- Issuing is best effort: if the handle cannot be kept, the screenshot still succeeds and simply has no
  `file_id`. Captures that fail the geometry, pixel or context checks never get one.
- Handles are dropped with the cached screenshot geometry: pause, screen off, a revoked client,
  detection of a protected app while the guard is on, a change to the protected-app list, and service
  teardown or an app restart.

<a id="file-transfers-phone_files-post-files-get-filesid"></a>
<a id="file-transfers-files-post-files-get-filesid"></a>

## File transfers

`files` (no screen lease) transfers validated files in both directions without exposing arbitrary filesystem paths:

- **`copy`** saves a short-lived, client-bound `file_id` (from `screenshot` or `POST /files`) to `gallery` (`Pictures/DroidPod`, JPEG/PNG/WebP only) or `downloads` (`Download/DroidPod`, images plus PDF, TXT, CSV). Optional `filename` overrides the default name; optional `operation_id` adds client-scoped retry idempotency in addition to per-handle deduplication.
  ```json
  {"action": "copy", "source": "<file_id>", "destination": "gallery", "filename": "cover.png"}
  ```
- File names and file `operation_id` values allow up to 128 Unicode code points. Use the exact MIME type listed in the schema, for example `image/jpeg`.
- **`write`** saves a small file (<= 700 KiB raw) inline as Base64 in one MCP call, with required `operation_id` for idempotent retries and optional lowercase hex `sha256` verification. Never overwrites existing files.
  ```json
  {"action": "write", "filename": "openchat-cover.png", "mime_type": "image/png", "destination": "gallery", "operation_id": "cover-001", "data_base64": "<base64>"}
  ```
- **`POST /files`** (OAuth bearer token) accepts raw binary or `multipart/form-data` (`file` field) uploads up to **8 MiB** (`X-Filename` / `X-Sha256` headers or query params) and returns a 5-minute client-bound `file_id` to pass to `files` `copy` (avoiding Base64 in LLM tool calls).
- **`list`** lists files in `location: "inbox"` (default — files the phone owner explicitly confirmed through Android's Share → **DroidPod Inbox** menu, retained 24 hours) or `location: "handles"` (this client's active 5-minute handles), with optional `query` and `limit` (1–50, default 20).
- **`get`** fetches an `inbox_...` file or this client's `file_...` handle. Default `encoding: "base64"` returns inline Base64 for files <= 700 KiB (larger files return `file_too_large` with `download_path: "/files/<id>"`); `encoding: "metadata"` returns metadata and `download_path` without bytes.
- **`GET /files/{id}`** (OAuth bearer token) streams raw binary bytes up to **8 MiB** for an owner-confirmed `inbox_...` file or a `file_...` handle belonging to the calling client, with `X-Sha256`, `Content-Disposition: attachment`, `X-Content-Type-Options: nosniff`, and `Cache-Control: no-store`.

Success on `copy` / `write` is `outcome: "sent"` with storage facts:

```json
{"outcome":"sent","destination":"gallery","file_name":"droidpod-20261218-223638.jpg","path":"Pictures/DroidPod/droidpod-20261218-223638.jpg","uri":"content://media/external/images/media/51","mime_type":"image/jpeg","size_bytes":33799,"verified":true,"published":true}
```

When MediaStore renames a file because the name is already taken, `file_name` and `path` report the name it actually stored (`DISPLAY_NAME`). Repeating a `write` or `copy` (both uploaded and screenshot handles) with the same client and `operation_id` and identical request returns the cached result with `replayed: true` without writing a second file—even after an uploaded/screenshot handle's 5-minute TTL has elapsed; reusing an `operation_id` for a different request returns `operation_id_conflict`. The operation log holds the 256 most recent `operation_id` entries in memory for the lifetime of the app process. A failed write leaves nothing in shared storage (on Android 9 the partial file and any inserted row are deleted) and can be retried.

| Situation | `error_code` | What the caller does |
| --- | --- | --- |
| No usable handle for this client: never existed, expired, evicted, cleared, or issued to another client | `file_id_not_found` | List inbox files again or take a fresh screenshot / `POST /files` upload |
| Inline `write` / `get` exceeds 700 KiB, or HTTP `/files` exceeds 8 MiB | `file_too_large` (or HTTP `413` if a Base64 `/mcp` request exceeds the 1 MiB body limit) | Use `POST /files` + `files copy` (up to 8 MiB) or `GET /files/{id}` for downloads |
| Disallowed MIME type or content magic bytes do not match declared `mime_type` | `invalid_file_type` | Supply an allowed type whose bytes match (`gallery`: JPEG/PNG/WebP; `downloads`: also PDF/TXT/CSV) |
| Provided `sha256` does not match decoded bytes | `checksum_mismatch` | Recompute lowercase hex SHA-256 of the raw file bytes and retry |
| Reused `operation_id` with different file/destination/name | `operation_id_conflict` | Choose a fresh `operation_id` for each distinct write |
| Unknown `destination`/`action`, bad filename, cross-action keys | `invalid_args` | Fix the call; tsfunnel rejects it before it reaches the phone |
| Android 9 and older without the storage permission | `storage_permission_required` | Owner grants the permission once, then retry |
| MediaStore or the phone refused the write | `gallery_failed` / `save_failed` | Retry; check free storage if it keeps failing |

On Android 10 and newer the app owns the MediaStore entry it writes and needs no extra storage permission. On Android 9 and older writing to `gallery` or `downloads` requires the storage permission granted in Settings → Apps → DroidPod → Permissions. Reading files from the phone never uses broad storage permissions: only files the phone owner explicitly confirms on DroidPod's Share Inbox screen (or handles already issued to the calling client) are accessible.

## Editors missing from the tree

On Android 13+, tap the intended field and check the visible keyboard and app. If the tree exposes
no editable field, try `phone.type` with `{"text":"你好","ime_fallback":true}`. This also works as
`phone.type("你好", {ime_fallback:true})` in scripts. Explicit targets never fall through. A visible editable
candidate, an ambiguous window or a missing session keeps the usual `no_focused_field` result.

- `method: "ime_direct"` requires one active, input-focused app window matching the keyboard's editor.
  Another app window, such as the other half of a split screen, is allowed only when its app can be
  read, differs from the editor's and is not protected, and the window is neither active nor focused.
  It accepts ordinary text editors only. It rejects passwords and requires a text argument.
  To submit an existing draft without editing, inspect the draft and tap the app's action button.
- The editor must report its text and confirm the selection. An editor that does not say where its
  text starts, such as a Jetpack Compose field, must confirm that Select all covers the whole text.
  If it reports no text, this check runs after the text is written. If the field was hiding text, the
  new text can then be in the middle of it, and the result is `unknown`. An empty `text` is refused
  with `ime_text_incomplete`.
- In such an editor DroidPod waits about 150 ms after every step before it checks, because the editor
  can answer before the app has accepted the step. A change the app makes later is not noticed.
- The original and resulting text must each be shorter than 4096 UTF-16 code units. `append:true`
  moves to the verified end. The result reports `value_matches` and omits `value` and `value_before`.
  Successful edits return the tree unless `return_tree:false`. An unverified edit can return without
  a tree.
- `submit:true` requires an exact match and an enabled single-line Search, Go, Send or Done action.
  `submit_sent` reports dispatch only. Even with `submit_effect:"none_observed"`, a dispatched
  action may have succeeded. On `unknown`, inspect the field with `screenshot` before any
  retry. Repeating an append can duplicate text.
- Scripts support `ime_fallback` on `type` and image coordinates on `click` and `scroll`.
  Take screenshots outside the script. An unverified direct edit stops the script and preserves
  `value_matches` and `submit_sent` when supplied by the editor bridge.

## Selectors

`phone.click`, the `target` of `phone.type`, `phone.wait`, `within` and `group_selector` of `phone.readList`,
and `phone.find()` / `phone.click()` / `phone.wait()` in scripts name a node by what it shows.
`target`, `from` and `to` accept a text string or a selector object. `within` and
`group_selector` accept text, `"#id"` or a selector without `within` or `index`.
`phone.wait` also excludes `index`. Every key given must match.

| Key | Matches |
| --- | --- |
| `text` | Text or description, case-insensitive; an exact match ranks above a substring match |
| `desc` | Description only, exact or substring |
| `hint` | An input field's hint, exact or substring |
| `text_regex` | A nonempty Java regular expression (up to 500 UTF-16 units) searched in the text, then the description. A bad pattern is `not_sent` / `invalid_regex`; a pattern that runs too long is cut off the same way |
| `res_id` | The resource id, short (`send`) or full (`com.app:id/send`) |
| `class` | The class name, full, short as the tree shows it (`EditText`, `Outer$Inner`), or the inner class alone (`Inner`) |
| `editable` | Boolean filter on the node's editable state (`true` matches only input fields, `false` excludes input fields; omitting it leaves editability unfiltered) |
| `clickable` | Boolean filter on effective clickability — the same definition `phone.find()` reports: `true` when the node itself is clickable or belongs to a clickable ancestor control (stopping at a scrolling container or a container covering most of the screen), `false` when neither holds; omitting it leaves clickability unfiltered |
| `within` | Only inside a container: a string matched against the container's text or description (`"#id"` for a resource id), or an object with the keys above. When the node it names holds no match (a list row's label is usually a sibling of the row's buttons), the row or card around that node is searched instead, never a neighbouring row of the same section; when no single row is clear, the result is `no_match` |
| `index` | 0-based position among the matches in reading order (top to bottom, then left to right) |

`text`, `desc` and `hint` compare Unicode spaces (no-break, thin, hair, narrow, ideographic) as one plain
space, so `"7:45 AM"` matches a clock that writes a narrow no-break space; `text_regex` sees the text as it is.
A blank label (only spaces or zero-width characters) fails with `invalid_args` even beside another valid key. The same goes for `phone.wait`'s `text` / `text_gone`, `phone.scroll`'s `until_text`,
`phone.readList`'s `stop_on_text`, and a string `within`.
`editable` and `clickable` distinguish explicit `false` from omission (`null` or non-boolean values fail with `invalid_args`).
Several distinct targets and no `index` give `not_sent` / `ambiguous_selector` with `candidates[]`; nothing
is clicked. A label inside a clickable row resolves to the row; `phone.click` accepts selector keys either at the
top level or nested under `target: {...}` (same selector object shape as `phone.type.target`),
but mixing `target` with any top-level selector key (`text`, `within`, `index`, `editable`, `clickable`, etc.) or
with `node_id` / `x` / `y` is rejected with `not_sent` / `invalid_args`. For `phone.type` only input fields count, `target.editable: false` is rejected as `invalid_args`, and selector
keys must be nested under `target: {...}` (top-level selector keys on `phone.type`, unknown arguments on any tool, or
conflicting target modes such as `node_id` + selector or `node_id` + `x`/`y` are rejected immediately with
`not_sent` / `invalid_args`).
In `phone.wait`, when `editable` is omitted, plain `text` never matches inside an input field unless `hint`, `res_id` or `class` is given; explicit `editable: true` matches input fields and explicit `editable: false` excludes them even alongside `hint`, `res_id` or `class`. `text_gone` is always an independent whole-screen non-input text check and is not scoped by `editable`, `clickable`, or `within`.
Text of a protected app's notification never matches.

`phone.wait` checks the condition again when Android reports a screen change. It also polls
in case the app sends no event. If Android temporarily provides no active tree during a window
transition, `text_gone` waits for a readable active or focused window or the timeout.

## Reading a list

`phone.readList` reads the visible rows of the list (the largest scrollable container, the one `within`
names, or every node with `item_res_id`), scrolls, and merges the new screen with the previous one. The
rows come from the list itself: when the container holds a vertical scrolling list that covers most of it
(an app bar and a frame around a `RecyclerView`), its rows are read, and wrappers on the way down are
opened (an only child holding the rest, such as a WebView document or a `ScrollView`'s `LinearLayout`, or a
child much taller than the visible list). The
rows still visible after a scroll are lined up by position, so a row is returned once while a short text
that repeats further down (`OK`, a date, an amount) is kept. A row's `text` is its labels joined with
` | `.

- Parameters: `direction` (`down` / `up`), `max_scrolls` (default 10, 0–30), `max_items` (default 100,
  1–500), `within`, `item_res_id`, `stop_on_text` + `exact`, `stop_regex`, `group_selector`, `return_tree`
  (default `false`).
- It stops when the list ends (`reached_end: true`), at `max_scrolls` or `max_items` (`truncated: true`),
  after the screen where a row matches `stop_on_text` / `stop_regex`, when its 45 s budget runs low
  (`stopped_by: "budget"`), or when the foreground app changes (`stopped_by: "app_changed"`): it never
  reads or scrolls another app.
- The end of the list (`stopped_by: "end"`, `reached_end: true`) is either a list that refuses to scroll
  further, or one that shows nothing new after a scroll, after a short wait and a second look (a chat still
  loading older messages), and after one more scroll when `max_scrolls` and the budget leave room for it.
  Rows that arrive meanwhile are kept and the list goes on. A list that shows no readable rows after the
  second look stops with `stopped_by: "no_progress"`; neither that nor `budget` sets `reached_end`.
- Before every scroll it checks again that DroidPod is not paused, the same app is in front, and no
  protected app or DroidPod's own screen is showing; whatever it finds stops the list there.
- Rows matching `group_selector` are section headers such as dates: they are not returned, and the rows
  after one carry its text as `group`. This works with `item_res_id` too: headers between the items are
  collected along with them.
- Result: `{outcome, items: [{text, desc, res_id, class, bounds, group?}], count, scrolls, reached_end,
  stopped_by, truncated, package, screen?, screen_skipped?}`. `outcome` is `sent` once it scrolled,
  `not_sent` if one screen was enough. Pausing DroidPod mid-list returns no items and `error_code: "paused"`.
  A stop by a protection (`blocked_app`, `protected_ui`, `device_locked`) is also the call's `error_code`,
  with the rows read before it. With `return_tree`, no tree is captured after `app_changed` or such a stop
  (`screen_skipped` says why).
- `phone.scroll` with `until_text` works the same way: a later scroll stopped by a protection reports it
  as `stopped_by` and `error_code`, and a scroll whose delivery is unknown makes the whole call `unknown`
  (with the number of scrolls before it), never `sent`.

## Scripts

[Write and run scripts](scripts.md) covers checked TypeScript, timeouts,
shared saved programs, argument schemas and migration from 0.x.

## The lock screen

DroidPod never enters a PIN, pattern or password, and stores none. It opens a lock screen only when Android
asks for no credential: the screen lock is set to Swipe, Extend Unlock is holding the phone open, or the
owner's face or fingerprint has just unlocked it and the lock screen is still showing.

- `phone.globalAction` `wake`, `phone.openApp` and `phone.openUrl` turn the screen on and open such a lock
  screen. Other inputs do not: they answer `not_sent` / `device_locked`.
- `status`, `wake`, `lock` and the `device_locked` error say which case it is. `is_locked` means that a
  lock screen is showing, and `credential_required` that only the user can open it.
- `phone.globalAction` `lock` turns the screen off and locks the phone. It returns `screen_on`, `is_locked`
  and `credential_required` as they are afterwards. With the screen lock set to None, the screen only turns
  off. An agent cannot undo a lock that needs a credential, so it should lock only on request.

## Updating DroidPod

DroidPod looks for a new release on GitHub once a day, unless the owner switched that off. While there is one
that a client may install, the first successful result each client gets ends with a short note about it, at
most once a day per client and version. `status` and `update` do not carry the note.

`status.update` holds:

| Field | Meaning |
| --- | --- |
| `current` | The installed version |
| `available`, `latest` | Whether a newer release is known, and which |
| `state` | `idle`, `downloading` (with `progress_percent`), `installing` or `waiting_for_confirmation` |
| `blocked_by` | Why `update` would be refused now, as one of the codes below |
| `error_code` | How the last update ended, if it did not install |
| `checked_at` | When GitHub was last asked, in Unix milliseconds; `auto_check: false` while the daily check is off |

`update` asks GitHub again, then starts the download and answers at once: `sent` with `from` and `to`,
or `not_sent` with `up_to_date: true`. It answers `busy` while another client is
using the phone. Nothing in the call says which version or file to install: it is always the latest official
release, and DroidPod checks it before Android installs it
(see [updates](security.md#updates)). Other inputs are refused with `update_running` during the installation.
On Android 10 and older, `screenshot_consent` is `not_granted` afterwards until the owner enables screenshots
again.

DroidPod then restarts, so the connection drops for about a minute. Read `status.update` afterwards:
`current` is the new version, or `error_code` says what went wrong.
If `status` still cannot reconnect, ask the user to open **Settings → Network → [Connection diagnostics](troubleshooting.md#connection-diagnostics)**
on the phone before restarting. The user can review the report and choose **Copy diagnostics** to share it.
MCP exposes only the instructions for finding the report.

- **Android 12 and newer** normally install the update without asking.
- **Android 9 to 11** always ask on the phone's screen first: `state` is `waiting_for_confirmation`. The agent
  can confirm there with `phone.click`, or leave it to the owner. The call that confirms often gets no answer,
  because the app is replaced while it runs: check `status` instead of repeating it. Calling
  `update` again brings the question back if it was left.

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

The codes from `update_download_failed` on appear in `status.update.error_code`. `update_cancelled` is also
the answer of a `update` whose access ended while it asked GitHub.

## Safety behaviors

- **Click:** several distinct targets for one `text` → `ambiguous_selector` with `candidates[]` instead of
  a guess. By default a notification, system bar or overlay can block a coordinate tap
  with `obscured` (see [raw coordinate taps](#raw-coordinate-taps)).
  Locked phone → `device_locked` (see [the lock screen](#the-lock-screen)).
- **Type:** by default, use a focused field, `node_id` or `target`. Otherwise expect `no_focused_field`
  with candidates. See [editors missing from the tree](#editors-missing-from-the-tree) for the optional
  fallback. Node edits replace text and report previous nonblank text as `value_before` except for passwords.
  Password nodes omit both values. Their `value_matches` checks only the displayed character count.
  A matching count permits an explicitly requested `submit` but cannot verify the password.
  `submit` requires an IME action. Android 9 and 10 can enter text but cannot submit it
  through `phone.type`. With `submit: true`, a successful text edit that matches the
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
  HTTP, `503 server_paused` are refusals by design. `phone.openUrl`, `browser.open` and `page.goto` to
  DroidPod's own address is `protected_ui` too: an agent cannot open the owner pages on the phone. Each `hint` says how to move on; none of them can be
  switched off through MCP.
