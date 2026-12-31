# Managed browser: the `browser_*` RPC actions

What `tsfunnel` can ask the app to do with the managed browser. The actions go
over the same sealed local link as every other RPC (`{action, params,
deadline_ms, caller_id, auth_gen}` to `127.0.0.1:18787`). `BrowserRpc.java` reads and
answers them, `browser/BrowserSessionManager.java` holds the rules, and
`browser/ManagedBrowserEngine.java` is all that is known about the engine.

The `run` tool uses these actions for browser scripts. The browser targets of
`status`, `screenshot`, `request_control` and `release` use the same bridge.
The owner takes control on `/take` or in the private Android viewer.

## Who calls

- An **agent action** needs a client: `caller_id` is the OAuth client id, which
  `tsfunnel` sets and no argument can replace.
- An **owner action** needs an empty `caller_id`. `tsfunnel` has to check the
  owner session first; the app only checks that no client is named.

An action of the other kind, or one that does not exist, fails with
`owner_control`.

`browser_open`, `browser_goto`, `browser_back`, `browser_reload` and
`browser_wait` may use a `deadline_ms` of up to 45,000. All others are cut to
15,000, `browser_owner_tab` included. A page counts as loaded after 20 seconds
at the latest, or one second before the deadline.

## Answers

When `browser_status` reports `available: false`, check `reason`:

- `android_version` means the phone runs a version below Android 10.
- `engine_failed` means the engine could not load.
- `disabled_by_owner` means the owner switched off **Let agents use the browser**.

Success is `{"ok": true, ...}`. Failure is `{"error_code", "error", "outcome"?}`:

- `outcome: "sent"`: `browser_click`, `browser_type`, `browser_paste`, `browser_press`, `browser_scroll`,
  `browser_evaluate`, `browser_cdp` or `browser_owner_input` was delivered once.
  With `evaluate_failed`, `cdp_failed` or `output_too_large` it was delivered as
  well and may have changed the page. Such an answer has no `task`.
- `outcome: "not_sent"`: refused, nothing happened.
- `outcome: "unknown"`: it may have reached the page. Look first, never repeat.
- No `outcome`: a page did not load, or something could not be read.

Every agent action but `browser_status`, `browser_touch`, `browser_release` and `browser_invite`
also answers with the task as it is by now:

```json
"task": {"task_id": "...", "state": "ready",
         "tabs": [{"label": "p1", "openedBy": "agent"},
                  {"label": "p2", "openedBy": "site", "opener": "p1"}],
         "newPages": ["p2"], "blockedPopups": 1, "returnedPage": "p1"}
```

For more than 50 tabs, `task.tab_count` gives the total and `task.tabs` lists
the active page first and then the most recently used pages, up to 50 in all.
The separate `browser_tabs` inventory includes every label. Owner views include
all tabs. For large lists the remote owner sees up to 32 code points per title.
`newPages` keeps the latest 50 popup labels.

`newPages` and `blockedPopups` are told once and left out when there is nothing
to tell. `returnedPage` stays until the client has taken a snapshot of that
page or the tab closes. An input that was sent and interrupted right after has no `task`.

`state` is `idle`, `ready`, `waiting_for_owner`, `owner_active`,
`owner_disconnected` or `owner_tabs` (the agent released, and tabs of the
owner's are still open). Retained tabs stay private. A new browser task gets
`busy` while these tabs remain open.
A ready task expires after ten idle minutes. Invitations and owner turns suspend expiry.
During a run, Go renews the task every three minutes, including while the script
works on the phone. A continuation renews it at the start as well. Passive
status checks do not renew it.
Every sealed browser envelope includes `auth_gen`. Android checks this generation and
single-client revocations under the task lock before an initial open. Local Stop and Clear
send the ended `task_id` to `/control/browser-ended`. A late completion cannot cancel a new reservation.
Only owner tab lists include titles. Sensitive snapshot nodes omit `value`.
WebKey accepts Enter, Tab, Escape, Backspace, Delete, ArrowUp, ArrowDown, ArrowLeft,
ArrowRight, Home, End, PageUp, PageDown and Space.

## Agent actions

| Action | Arguments (`?` optional, `=` default) | Adds to the answer |
| --- | --- | --- |
| `browser_status` | | `available`, `reason?`, `busy`, `state`, `take_blocked?`, `task?` |
| `browser_open` | `url`, `mode?="mobile"`, `task_id?` | `page` |
| `browser_touch` | `task_id` | Renews idle time for this run without consuming popup receipts. Returns only `ok`. |
| `browser_tabs` | `task_id` | `tabs` |
| `browser_goto` | `task_id`, `page`, `url` | final `url`, `title` |
| `browser_back`, `browser_reload`, `browser_close` | `task_id`, `page` | |
| `browser_resize` | `task_id`, `page`, `mode` | |
| `browser_snapshot` | `task_id`, `page` | `page`, `url`, `title`, `nodes`: `[{role, name, ref?, checked?, disabled?, href?, value?}]`, `truncated` |
| `browser_find` | `task_id`, `page`, `target` | `page`, `nodes` (at most 50), `truncated` |
| `browser_read_field` | `task_id`, `page`, `target` | `value` (20,000 characters), `truncated` |
| `browser_click` | `task_id`, `page`, `target` | `outcome`, `popups`: `[{label, openedBy, opener}]`, `blockedPopups?` |
| `browser_type` | `task_id`, `page`, `target`, `text` (10,000 characters), `submit?=false` | the same, optional Enter after typing |
| `browser_paste` | `task_id`, `page`, `target?` | the same popup receipt, no clipboard data |
| `browser_press` | `task_id`, `page`, `key` (WebKey) | the same |
| `browser_scroll` | `task_id`, `page`, `direction`: `up` or `down`, `target?` | the same, `moved` |
| `browser_wait` | `task_id`, `page`, `target`, `state?="visible"` or `"hidden"`, `timeout_ms?=10000` (30,000) | |
| `browser_screenshot` | `task_id`, `page`, `format?="jpeg"` or `"png"` | `mime_type`, `base64`, `image_width`, `image_height` |
| `browser_evaluate` | `task_id`, `page`, `script`, `arg?` | `outcome`, `json?` |
| `browser_cdp` | `task_id`, `page`, `method`, `params?={}` | `outcome`, `json` |
| `browser_release` | `task_id` | `owner_tabs`: how many tabs the owner keeps |
| `browser_invite` | `task_id`, `page` | `state`: `waiting_for_owner` |

- `browser_open` without `task_id` starts the one task there can be. The id is
  random and works only for the client that started it.
- `mode` is `mobile` (390 x 844, the default for open) or `desktop` (1440 x 900).
- `target` accepts a snapshot reference as `"@5"` or `{"ref":"@5"}`, an exact
  role and accessible name such as `{"role":"button","name":"Save"}`, or a
  selector such as `{"css":"#save"}`. Use exactly the keys of one form.
  An action takes only a single match.
- A reference is good for one page, one document and that page's newest
  snapshot. A navigation, a resize, another snapshot or a turn of the owner's
  ends it. No reference is given twice in a task.
  If the page navigates before dispatch, the input fails with `stale_ref`.
- A snapshot holds up to 400 visible nodes. Short ordinary field values may appear.
  Fields recognized as sensitive never include a value.
- Fields for passwords, one-time codes, card details and identity numbers
  are recognized by type, `autocomplete`, and what their name, id,
  placeholder and labels say, elements with `contenteditable` included.
  `browser_read_field` refuses them, no name in an answer repeats what they
  hold, and `browser_screenshot` refuses the whole page while one is on it, all
  with `sensitive_field`. The way on is `browser_invite`: the owner signs in and
  gives the page back.
- `browser_type` replaces a field's contents or selects an option by text.
  With `submit:true`, a sensitive target is refused with `sensitive_field`
  before typing. Enter also checks the focused field before dispatch.
- `browser_paste` implements `page.paste(target?: WebTarget): BrowserReceipt`.
  It pins the target or focused editor, checks the clipboard locally, focuses
  an explicit target and rechecks focus, editability, document and policy before
  Chromium inserts at the selection. It never submits. Focus can change before
  an `unknown` result. Never retry automatically. Android may briefly take focus
  for the read. It requires accessibility and an awake, unlocked phone.
  If a phone input is running, `browser_paste` returns `busy` with
  `outcome: "not_sent"` before the clipboard read takes focus.
  An empty clip gives `clipboard_empty`. Non-text, multiple or over 64 KiB
  (UTF-8) gives `invalid_state`. An inaccessible clip gives `clipboard_unavailable`.
  Sensitive App Guard defaults on and refuses marked clips (`clipboard_protected`)
  and sensitive editors (`sensitive_field`). Off permits both for paste.
  DroidPod secrets and Tailscale keys stay blocked. The site receives the text.
  Neither the text nor its length crosses the sealed link or enters logs.
- A task holds up to 10,000 tabs including site windows. Labels are never
  reused within a task. Each opener can create three site windows per rolling
  five seconds. Up to eight automatic popups per opener and 32 per task may
  remain open. Further popups require a Chromium user gesture. Explicit owner
  and agent opens do not consume these allowances.
- At most four renderers stay live. Before opening or waking a tab, the
  manager flushes cookies and discards the least recently used inactive
  renderer outside the active opener chains first. If only those chains
  remain, an allocation can discard the most distant opener. The selected,
  displayed and executing tabs and the tab being opened or restored stay live.
  Memory pressure alone never discards their openers. A discard invalidates
  refs and frames.
  The label, opener, ownership, agent-use warning and mode survive.
- Navigation state stays in memory only, up to 64 KiB per tab and 8 MiB in
  total. Older state falls back to the last URL. A wake checks that address
  against the current URL policy and uses the same profile. A missing or
  rejected history reloads the checked URL. A main-frame document POST
  disables history serialization for that renderer to avoid a repost on
  restore. Background POSTs from the page, such as beacons, do not.
  Off-screen wake has a seven-second budget. An explicit `goto` loads only
  the new address. Closing or listing a sleeping tab never wakes it.
  After owner return, a sleeping tab can be replaced with `browser_goto`
  or discarded with `browser_close` before a snapshot. The new document
  still needs a snapshot before input. DevTools has no such exception.
  Session history, form edits and page scripts can be lost.
- An agent cannot close a tab the owner opened, and leaves it open on release.

Arguments are taken literally: an unknown name or a wrong type is
`invalid_args`.

### Scripts and DevTools methods

`browser_evaluate` and `browser_cdp` are for what the other actions cannot do.
Both count as an input: they need a fresh snapshot after a turn of the owner's,
and stop for a pause, a revocation and a takeover. Neither opens a debugging
port. The engine is asked inside the app.

- `script` is an expression, or a function that is called with `arg`, any JSON
  value. A Promise is awaited. The script runs among the page's own scripts and
  can do what they can. An `arg` for something that is not a function is
  `evaluate_failed`.
- `method` is the name of a DevTools method, such as `DOM.getDocument`, and
  `params` an object. Events are not delivered.
- `json` is the result as JSON text. It is absent when a script comes to
  `undefined`. `NaN` and infinities are `null`; a BigInt is `evaluate_failed`.
- `script`, `arg` and `params` take up to 64 KiB of UTF-8 each. A result over
  64 KiB for a script or 256 KiB for a method is `output_too_large`.
- `error` of `evaluate_failed` and `cdp_failed` is the page's or Chromium's own
  message, up to a limit. It is for the client and in no log.
- V8 gets up to 3.5 seconds for synchronous JavaScript in `browser_evaluate`.
  Both calls have a four-second deadline including Promise waits. A stalled renderer
  can cost the tab. Success requires `outcome: "sent"`. CDP also requires `json`.
  Nested JSON arrays are allowed inside the params object. Debugger, profilers,
  screenshot and viewport overrides are refused. Use screenshot or resize instead.
- `url` of `Page.navigate` and `Target.createTarget` is checked like the `url` of
  `browser_goto`. On a sleeping tab, `Page.navigate` starts with a blank
  renderer and skips the previous URL. All requests still pass URL checks.
- `DevToolsRules.java` refuses the following domains and methods with
  `unsupported`. A valid URL still cannot authorize `Target.createTarget`.
  - Domains include `Browser`, `Cast`, `Debugger`, `DeviceAccess`, `DOMDebugger`,
    `EventBreakpoints`, `Extensions`, `Fetch`, `HeadlessExperimental`,
    `HeapProfiler`, `Memory`, `Preload`, `Profiler`, `PWA`, `Security`, `SystemInfo`,
    `Target`, `Tethering` and `Tracing`.
  - File and input methods include `DOM.setFileInputFiles`, `Input.dispatchDragEvent`,
    `Input.setIgnoreInputEvents`, `Page.handleFileChooser` and `Page.setDownloadBehavior`.
  - Network methods include `Network.setRequestInterception`,
    `Network.continueInterceptedRequest`, `Network.loadNetworkResource`,
    `Network.emulateNetworkConditions`, `Network.emulateNetworkConditionsByRule`
    and `Network.overrideNetworkState`.
  - Page and runtime methods include `Page.close`, `Page.crash`, `Page.setWebLifecycleState`,
    `Page.stopLoading`, `Page.waitForDebugger`, `Page.startScreencast`, `Page.printToPDF`,
    `Page.captureSnapshot`, `Page.captureScreenshot`, `Runtime.terminateExecution` and
    `Runtime.setMaxCallStackSizeToCapture`.
  - Emulation methods include `Emulation.setCPUThrottlingRate`,
    `Emulation.setVirtualTimePolicy`, `Emulation.setScriptExecutionDisabled`,
    `Emulation.setVisibleSize`, `Emulation.setPageScaleFactor` and
    `Emulation.setDisplayFeaturesOverride`. `setDeviceMetricsOverride` and
    `clearDeviceMetricsOverride` are blocked in every domain.

## Owner actions

| Action | Arguments | |
| --- | --- | --- |
| `browser_owner_status` | | |
| `browser_owner_invite` | `page?` | Suspends the agent's task before the owner has confirmed. |
| `browser_invite_end` | | Declined or expired: ends the agent's task. |
| `browser_owner_begin` | `session`, `page?`, `task_id?`, `prepare_token?` | Takes control. Also how a lost connection comes back. See below. |
| `browser_owner_frame` | `session`, `after?=0`, `wait_ms?=10000` | The next picture, see below. |
| `browser_owner_tabs` | `session`, `offset?=-1` | At most 200 owner tab rows. The default offset follows the active tab. |
| `browser_owner_input` | `session`, `page`, `document`, `seq`, `kind`, ... | One input, see below. |
| `browser_owner_tab` | `session`, `op`, ... | `select`, `back`, `reload` or `close` with `page`; `goto` with `page`, `url`; `resize` with `page`, `mode`; `open` with `url`, `mode?="mobile"`. |
| `browser_owner_disconnect` | `session`, `takeover?` | Nobody has the browser until the owner comes back or ends the task. |
| `browser_owner_return` | `session`, `page`, `takeover?` | Gives the task back. Take a snapshot before input. A sleeping tab may first be replaced or closed under the [agent action rules](#agent-actions). |
| `browser_owner_end` | `session?`, `takeover?` | Ends the task, closes all tabs and preserves site data. Any paired client may start a new task. |
| `browser_revoke` | `client_id?` | Detaches that client, or all clients when omitted. A single revoke preserves the owner viewer. Revoke All also sends an unbound `take_end`. |

Except for frames, tab inventory and input, owner actions answer with
`available`, `reason?`, `state`, `client_id`, `task_id?`, `locked`, `used`,
`tabs`, `page?` with `origin?` for the page in view, `prepare_token?` and
`takeover?`. The begin and tab commands substitute `tabs_version` and
`tab_count` for `tabs`. Ready status identifies the active page.

`session` is chosen by `tsfunnel`, one for each connection of a viewer.
The local identity `local-phone` and its turn-specific suffix are reserved and
refused on the wire. Only `browser_owner_status` can report `local: true`.
An empty-session browser end cannot terminate an active local turn.

### Taking over, and who may end it

1. `browser_owner_invite` or `browser_owner_status` answers with `task_id` and
   `prepare_token`. Show the owner that task, and pass both to
   `browser_owner_begin` when they confirm. The token is good until the task
   changes hands or ends, and for one successful begin. A task that has ended
   is `task_not_found`, a token that is over `stale_input`; the agent that is at
   work by then is not disturbed. Both arguments may be left out, and then
   nothing is compared.
2. `browser_owner_begin` first cancels what the agent does, its page loads and
   pressed buttons included, and waits up to 5 seconds until the pages have let
   go. A hung tab is closed. The owner receives control before a sleeping
   tab wakes. A failed wake leaves the hold and all tabs intact. The owner
   can select, close, retry or explicitly return a tab before it paints.
   If only the origin changed, Go disconnects the new viewer and asks for
   confirmation again without closing the tabs.
   Other failed first claims are reconciled before the server lifts its hold.
   A failed reconnect disconnects only its own session and preserves the hold.
3. A viewer in control is never replaced: another `session` gets
   `owner_control` until the first one is disconnected or has ended. After a
   disconnect any new `session` may begin again.
4. `takeover` in the answer is the number of this turn. It only grows while the
   app runs. `browser_owner_disconnect`, `browser_owner_return` and
   `browser_owner_end` act on the turn of their `session` only. If they name a
   `takeover` as well, it has to be that turn's. Anything else is `owner_control`
   and changes nothing: a viewer that comes late neither unlocks the profile nor
   lets agents back to the phone while another turn is on.

`browser_owner_tabs` returns `offset`, `tab_count`, `tabs_version` and `tabs`.
Offsets run from 0 to 9,999. A missing range after a close follows the
selection. Owner titles are limited to 32 Unicode code points. The viewer
fetches one range at a time via `POST /take/api/tabs` under the same session.

`browser_owner_frame` carries only `tabs_version` and `tab_count` for the
inventory. If a tab command returns `busy`, the viewer keeps the session and uses
the returned `version` to resume the stream without replaying the command.
An idle response includes `unchanged: true`, current `page` and
`origin`, and `wake_failed: true` if the selected tab failed to wake.
A user-gesture popup from the active tab takes the remote view immediately and
returns to its opener when closed; automatic popups stay in the tab list without
taking focus.
A new picture has an `id` greater than `after` and includes `page`, `document`,
`origin`, `mime_type`, `base64`, `image_width` and `image_height`.
One pixel is one viewport pixel (one CSS pixel when page scale is 1). A picture
that was drawn before a navigation, a resize or a change of the page in view is
never delivered after it.

`browser_owner_input` names the `page` and `document` of the picture it answers
to and a `seq` that grows with every input of the session. An input to a page
that has changed or been resized is refused with `stale_input`, also when that
happens while the input is on its way to the page. Typed text and keys still
arrive when a page has only changed its own address.

| `kind` | Arguments |
| --- | --- |
| `touch` | `phase`: `down`, `move`, `up` or `cancel`; `x`, `y`; `pointer?=0` |
| `mouse` | `phase`, `x`, `y` |
| `wheel` | `x`, `y`, `dx`, `dy`; a positive `dy` moves down the page |
| `key` | `key`: `enter`, `tab`, `backspace`, `delete`, `escape`, `left`, `right`, `up`, `down`, `home`, `end`, `page_up`, `page_down`, `space` |
| `compose` | `text` still being put together, such as a Korean syllable; replaces the one before |
| `commit` | `text` that is finished; takes the place of what was composed |
| `finish_composing`, `cancel_composing` | |

## On the phone

The owner has a **Settings → Managed Browser** card, which calls `BrowserRpc` directly.
None of this can be changed over this link or MCP.

- **Let agents use the browser** is on by default. Off closes everything at once,
  a turn of the owner's included. `available` is then `false` with the `reason`
  `disabled_by_owner`, and `browser_open`, `browser_owner_begin` and opening a tab
  fail with `browser_unavailable`.
- **Floating browser preview** defaults to on. While an agent task is ready
  or waiting, Accessibility can show a secure, card-sized overlay on an awake,
  unlocked phone. Browser-only and mixed runs use the same path. No background
  activity launch or phone lease check is involved. The preview borrows raw
  off-screen pixels for the selected document and shows only its committed
  host. Long hosts are truncated at the start to keep the suffix visible.
  Missing or sleeping renderers show a placeholder. The preview requests
  frames on watch changes and agent actions. Its border stays static at
  rest. Watching never wakes a tab, renews a task or claims a turn.
  The preview is excluded from phone trees and removed before phone actions
  and captures, including nested calls. A removal timeout prevents the call.
  The preview can return one second after the last call finishes.
  It stays hidden during Take Control, Black screen, capture consent, pause,
  lock, a protected app under Sensitive App Guard or a foreground browser.
  With the guard enabled, a background check must identify every app window
  before showing or expanding the card. A timeout or unknown app hides it
  until a retry succeeds. Ending phone-only Take Control restores the preview
  if the browser task is still ready or waiting.
  Tap to open the private viewer, drag to reposition or tap **×** to hide
  only this task. Ending the task or disconnecting Accessibility stops the
  frame listener and polling.
- **DroidPod Browser** in the launcher and **Open browser** on Home, in Settings
  and in the ongoing notification open the same private activity in its own
  task. The launcher discards all incoming data and extras. Phone tools see
  only the main DroidPod entry so an app launch cannot claim a browser turn.
  The watch view uses a local listener that borrows raw pixels on the UI
  thread at up to 15 fps. The JPEG stream is
  independent. Watching consumes no agent observations. The control indicator
  reuses the phone overlay and maps viewport points through the current zoom,
  pan and window position. The glow stays on while the visible task is ready.
  The interactive pill supplies the only label. Takeover, pause, leaving the
  viewer or disabling the indicator stops the glow. Android autofill reaches
  page fields on native surfaces only and skips the address bar.
  The tab sheet shows which tabs an agent has used.
  A dismissible warning appears only on those tabs during local control.
  Popups inherit this flag. **New tab** starts without it.
- **Take control** and **Return to agent** use the same persisted Android hold and
  transition lock as a remote viewer. The app sends `claim` or `return` with
  the resulting prepare token, task ID and return page to the sealed
  `POST /control/browser-local`. Go checks Android's current status under
  the viewer operation lock, retires invitations and reservations on claim,
  and requires a fresh snapshot on return. A local turn has no remote session
  or heartbeat. Leaving the activity detaches the display and preserves the hold. If a local claim
  fails before control changes hands, a previously ready task resumes and
  requires a fresh snapshot. An existing invitation stays pending.
  Failed receipts are retried at control sync. **Return to agent** and **End**
  also retry after one second, doubling the delay up to 30 seconds.
  **End** and a return whose task has since expired use
  `/control/browser-ended` with the original task ID.
- **Stop** ends what is open like `browser_owner_end` without a `session`.
- **Clear** does the same, then deletes cookies and site data.

The app sends the ended task ID to `tsfunnel`. If the control link is down, the
next attempt to start a task checks the actual state on Android.

## Local rendering and handoff

Opening the private Android viewer from idle is passive. The first URL,
Google search or **New tab** starts solo browsing. With no agent task there
is no control pill, persisted takeover or phone block. The foreground browser
remains `protected_ui`. Closing the last local tab restores idle. A previous
locked session with no tabs can be ended explicitly from the start screen.

Watching, including during remote control, permits inspection gestures only.
**Take control** persists the hold before enabling local input. A live
off-screen tab keeps its renderer, history, form state and page scripts.
Only the selected foreground tab receives touch and keyboard input. The
canvas fits the viewport above the keyboard, maps one finger to page
coordinates and cancels that touch for two-finger zoom and pan. Local frames
are paced at 16 ms during control and 66 ms while watching. Input is ordered
per turn and checked again against the selection, document and screen lock at
delivery. An address change can leave the previous picture visible until the
next paint. Touch waits for a frame from the current document and viewport.
A change of owner alone can reuse the same picture.

On the off-screen canvas, changing fields starts a fresh editing session.
Each paste or composition accepts up to 10,000 UTF-16 units. The keyboard
bridge keeps no copy of the page text. It declines requests to delete more
than one UTF-16 unit on either side of the cursor because a surrogate pair
can represent one character. Explicit code point requests are limited to 64
per side. A failed delivery resets the input connection without replaying text.

**New tab** and solo browsing use a native Android surface for Autofill and
fullscreen video. Switching between live tabs preserves both renderers.
During an agent task, sleeping agent and site tabs wake off screen. Owner
tabs and parked surfaces reopen on a native surface. All tabs share one
profile, four renderer slots and the same URL checks. Popups from the
selected page become active and inherit its warning about prior agent use.

Only the foreground, unlocked local owner gets audio, page dialogs, file
selection, context menus and confirmed external app links. A missing app can
fall back to a checked web URL. Single and multiple selection lists use the
viewer's secure dialog. Native date, time and color pickers are cancelled.
Pages cannot launch Android printing or the engine's account chooser.
A file choice can return before the viewer resumes. Only the original
activity, renderer, turn and document can receive it. A script dialog shows
the calling frame’s verified origin or a generic embedded-content label.
From the second script dialog in a document, the owner can suppress further
dialogs until the next navigation. The browser
uses the device languages by default and preserves explicit request headers.
Completed HTTP and HTTPS downloads appear in Android Downloads. Downloads
from `blob:` and `data:` URLs are unsupported.

Native navigation returns once dispatched. The address bar and tab origins
show only committed addresses. A popup's requested URL can be retried on
restore, but the address stays blank until a non-blank document commits.
Off-screen calls still wait for navigation. Home, switching apps and root Back keep the current tab.
Back exits transient UI first, then follows history or closes a popup and
selects its opener. When a site goes back to the initial bootstrap
`about:blank`, the tab moves forward to the first allowed page again.
This preserves later history entries. **Close all tabs** requires confirmation. Agent release
keeps owner-opened tabs and their native popups. Process death can lose live tabs.

**Return to agent** detaches the local host, flushes cookies and rechecks
committed or pending restore addresses before releasing the hold. Reopening
the viewer during this step cannot restore local input or dialogs. Live
off-screen tabs stay in place. Native tabs reopen off screen at their
checked addresses and can lose edits, scroll position, POST bodies and
history. If a renderer closes before its first navigation commits, the next renderer
retries the checked target URL. A failure to restore the selected page keeps
the owner hold. A background tab can retain a load error without blocking
the return. A blocked background address is never loaded and its tab stays
blank. The returned page keeps its label and the agent needs a new snapshot.
Leaving the viewer or locking the phone never returns control. **End**
(**End task** in the remote viewer) closes all tabs. Local touch and keyboard
events stay on the phone.

## What always holds

- During a browser takeover (`locked`, including disconnects),
  agents are kept out of the phone as well: the phone tools answer
  `owner_control`, as during a Take Control of the phone. The two handoffs begin
  and end separately. `take_end` without a `session`, the way out on the phone,
  ends both.
- All paired clients share Chromium site data. Pairing and token refresh never
  depend on browser availability. The agent handles user permissions.
  A live task requires the matching `caller_id` and `task_id`. Other clients
  see `busy` without any task details. When Go evaluates browser status,
  `take_blocked`, `owner_active` and `owner_disconnected` take precedence over
  `busy` and return `owner_control`. Retained owner tabs without a hold still
  return `busy`. A client ID is never saved with the profile.
- `locked` records an owner hold before the first frame. A disconnect or restart
  never returns control. Explicit return requires a fresh snapshot. Ending the
  task retires its ID. **Cookies and site data → Clear** on the phone also wipes cookies and
  site storage. After Stop, Clear or disabling the browser, the app sends a
  sealed `POST /control/browser-ended`. Go checks for an idle browser with no
  owner hold before discarding its cached task and browser invitations.
- A pause refuses every agent action and `browser_owner_begin`, and
  disconnects a takeover viewer. Page loads and pressed buttons are cancelled in the
  engine. A stopped agent run cannot resume. JavaScript already sent to
  Chromium may finish even after its caller has been interrupted.
- Browser calls never acquire a screen lease. The Android bridge holds the
  phone input lock only during the clipboard read for `browser_paste`.
  Neither the engine nor the optional viewer wakes or unlocks the display.
- Addresses, by where they are used (`blocked_scheme` otherwise):

  | Where | Schemes |
  | --- | --- |
  | `url` in an action | `http`, `https` |
  | Page and frame navigations, including redirects and popups | `http`, `https`, `about:blank` (including fragments), `about:srcdoc` |
  | Subresources and WebSockets | `http`, `https`, `ws`, `wss`, `data`, `blob` |

  A page or frame made of `blob:` or `data:` is refused, since it has no host
  that the owner could judge it by.
- Hosts, in every one of these places: never DroidPod's own (`protected_ui`),
  nor loopback, link-local or unspecified addresses (`blocked_address`). They are
  compared after percent-decoding and IDNA mapping, as a browser does it, and
  `phone.openUrl` uses the same code. Private networks (`192.168.x.x`) are
  allowed. A name that resolves to a blocked address is not recognized; the
  local links are sealed for that reason.
- DroidPod logs the action's name, the class of an exception, how many tabs were
  closed on the phone, and the way a page's process ended: never an address, a
  page's content or an input, and nothing of a script, its `arg`, `params`, a
  result or a page's error. Cefrium 0.23 logs addresses passed to
  `loadUrl`, so it receives only constants. A new tab starts with `about:blank`.
  Off-screen history restore uses an empty string to create the renderer
  without adding a history entry. Explicit addresses go through
  `Page.navigate` with the same navigation and request checks.

## What scripts and DevTools methods give up

`browser_evaluate` and `browser_cdp` give a client what a page's own scripts and
Chromium's developer tools have. The rules above stop new calls. They cannot take
back what an earlier one has done:

- **The owner can be watched during Take Control.** A listener, timer or
  observer that a script has left in the page, a script added with
  `Page.addScriptToEvaluateOnNewDocument` and a DevTools domain left switched on
  can stay active during both local and remote takeover. They can read what
  the owner types, passwords included. Treat any tab used by an agent as
  untrusted. Use **New tab** for passwords and Android Autofill.
- **`sensitive_field` does not hold for them.** They can read password, code and
  card fields and picture a page that `browser_screenshot` refuses.
- **They reach sign-ins.** `browser_cdp` can read, set and delete cookies of all
  sites in the shared profile, `HttpOnly` ones included. A copied cookie stays
  good after Revoke All, until the site ends that session.
- **They can hang a page.** The engine closes a stalled tab on timeout or during handoff.

A tab that the owner opens during the takeover (`browser_owner_tab` with `open`)
starts without the scripts of the agent's pages, so it is the better place for a
password. It shares the profile: a client can have changed what a site has
stored, and only **Clear** on the phone removes that.

## Known limits

- A sensitive field is recognized by what the page says about it. One that says
  nothing, one inside a closed shadow root, and one in a frame of another site
  whose address and title say nothing are not.
- The check errs on the side of the owner. Four to ten boxes of one character
  each count as a code, for example, so a word puzzle has no screenshot.
- Upstream Cefrium 0.23.0 logs `CanDownload: <url>` and `Download: <url> -> <path>`
  at INFO in native code (`libcef.so`) before invoking the Java download callback
  that accepts or cancels them. Those lines stay in local device logcat only and never
  reach MCP clients.

## Error codes

Refusals: `invalid_args`, `invalid_url`, `blocked_scheme`, `blocked_address`,
`protected_ui`, `paused`, `browser_unavailable`, `busy`, `tab_limit`, `task_not_found`,
`page_not_found`, `owner_tab`, `stale_ref`, `ambiguous_selector`, `no_match`,
`snapshot_required`, `page_crashed`, `page_closed`, `waiting_for_owner`,
`owner_control`, `stale_input`, `no_agent`, `node_disabled`, `not_editable`,
`not_visible`, `obscured`, `sensitive_field`, `no_history`, `unsupported`,
`clipboard_empty`, `clipboard_protected`, `clipboard_unavailable`, `invalid_state`,
`accessibility_disabled`, `screen_off`, `device_locked`, `blocked_app`,
`update_running`.

Failures: `navigation_failed`, `navigation_timeout`, `page_changed`,
`page_too_large`, `evaluate_failed`, `cdp_failed`, `output_too_large`,
`wait_timeout`, `screenshot_failed`, `browser_failed`, `deadline_exceeded`,
`request_cancelled`, `storage_error`, `internal_error`.
